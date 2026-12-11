package net.i2p.client.streaming.impl;

import static org.junit.Assert.*;

import org.junit.Test;

/**
 * <p>Pins the SYN-phase decision to rotate a connect onto a fresh outbound tunnel,
 * and the send count that feeds it.
 *
 * <p>A connect picks one outbound tunnel, and the SYN-ACK can go missing because
 * that tunnel is dropping the reply. The established path escapes a sick tunnel
 * via a retransmit stall, but {@link Connection#isRetransmitStalledNow} returns
 * false until the first ACK, so a handshake never
 * gets that recovery. Measured against one remote eepsite, a handshake
 * retransmitted a SYN every ~916 ms for 10,446 ms with every copy on the same
 * outbound tunnel, while handshakes to the same peer opened in 647-1704 ms.
 *
 * <p>The send count is the part that broke when first shipped: counting
 * {@link net.i2p.client.streaming.impl.PacketLocal#getNumSends()} raw rotated
 * healthy connects at the first tail loss probe, 2,656 rotations after a single
 * real SYN, and re-arming on every resend collapsed the SYN cadence to about
 * one send per 9 s. Hence {@link Connection#synHardSends(int, int, int)} and a
 * rotation count bounded by what the handshake's own budget can pay for
 * ({@link Connection#synRotationAllowance(long, long, int)}).
 *
 * <p>A send count is not a measure of time, though. SYN resends are paced at an
 * interval that tracks the path, so the same count means a different amount of
 * patience on every connection, and the count of two rotated at about 2 s on a
 * fast path — one round trip. Hence
 * {@link Connection#synRotationWaitedEnough(long, int)}, which asks the same
 * question in periods of that interval.
 *
 * @since 0.9.72+
 */
public class ConnectionSynRotationDecisionTest {

    /** <p>The production threshold, used by the cases that pin the constant. */
    private static final int ROTATE_AFTER = Connection.SYN_RESEND_ROTATION_SENDS;

    /** <p>The production time floor, used by the cases that pin the constant. */
    private static final int PERIODS = Connection.SYN_ROTATION_MIN_PERIODS;

    /** <p>The periods a rotation must be able to pay for, used by those cases too. */
    private static final int AFFORD = Connection.SYN_ROTATION_AFFORD_PERIODS;

    /**
     * <p>One instance per test method, as JUnit builds a fresh test object for each
     * one; the class carries no per-test state, only the measured send counts the
     * pure decision is called with.
     *
     * @since 0.9.72+
     */
    public ConnectionSynRotationDecisionTest() {}

    // ---------- what counts as an unanswered SYN ----------

    /** <p>One SYN send, no probe, no soft failure: one hard send. */
    @Test
    public void testPlainSendCounts() {
        assertEquals(1, Connection.synHardSends(1, 0, 0));
        assertEquals(3, Connection.synHardSends(3, 0, 0));
    }

    /**
     * <p>A tail loss probe is a PTO loss hypothesis, not a retransmit of loss, and
     * it fires routinely on a healthy connect: 17,700 probes landed on the SYN
     * packet in one log rotation. Counting them made every healthy connect look
     * stalled, so the probe must come back out of the count.
     */
    @Test
    public void testTlpProbeIsNotASynResend() {
        // The measured false positive: one real SYN plus one probe.
        assertEquals(1, Connection.synHardSends(2, 0, 1));
        assertFalse(Connection.synResendNeedsFreshTunnel(true, true,
                                                         Connection.synHardSends(2, 0, 1),
                                                         ROTATE_AFTER));
    }

    /** <p>Soft-failure resends never reached the fabric, so they are not loss. */
    @Test
    public void testSoftResendsAreExcluded() {
        assertEquals(2, Connection.synHardSends(5, 3, 0));
        assertEquals(0, Connection.synHardSends(9, 9, 0));
    }

    /** <p>Both exclusions together, and the clamp at zero. */
    @Test
    public void testExclusionsAndClamp() {
        assertEquals(2, Connection.synHardSends(6, 3, 1));
        assertEquals(0, Connection.synHardSends(2, 3, 4));
        assertEquals(0, Connection.synHardSends(0, 0, 0));
    }

    // ---------- only the SYN phase rotates ----------

    /** <p>A data packet of a live connection is never rotated by this rule. */
    @Test
    public void testNonSynPacketNeverRotates() {
        assertFalse(Connection.synResendNeedsFreshTunnel(false, true, 10, ROTATE_AFTER));
        assertFalse(Connection.synResendNeedsFreshTunnel(false, false, 10, ROTATE_AFTER));
    }

    /** <p>Once the connection is established, the retransmit-stall path owns rotation. */
    @Test
    public void testEstablishedConnectionNeverRotatesHere() {
        assertFalse(Connection.synResendNeedsFreshTunnel(true, false, 10, ROTATE_AFTER));
    }

    /** <p>Both conditions are needed: a SYN on an established connection is a late duplicate. */
    @Test
    public void testRequiresBothSynAndUnacked() {
        assertFalse(Connection.synResendNeedsFreshTunnel(true, false, 100, ROTATE_AFTER));
        assertTrue(Connection.synResendNeedsFreshTunnel(true, true, 100, ROTATE_AFTER));
    }

    // ---------- the original tunnel gets its attempts first ----------

    /** <p>The initial send is one hard send: the first resend stays on the same tunnel. */
    @Test
    public void testFirstResendKeepsTheOriginalTunnel() {
        assertFalse(Connection.synResendNeedsFreshTunnel(true, true, 0, ROTATE_AFTER));
        assertFalse(Connection.synResendNeedsFreshTunnel(true, true, 1, ROTATE_AFTER));
    }

    /** <p>The boundary is inclusive: two hard sends unacked, so the third rotates. */
    @Test
    public void testRotatesAtTheThreshold() {
        assertTrue(Connection.synResendNeedsFreshTunnel(true, true, 2, ROTATE_AFTER));
        assertTrue(Connection.synResendNeedsFreshTunnel(true, true, 3, ROTATE_AFTER));
    }

    /** <p>The measured stall rotates from its third send onward, not at its tenth. */
    @Test
    public void testMeasuredStallRotatesEarly() {
        assertTrue(Connection.synResendNeedsFreshTunnel(true, true, 2, ROTATE_AFTER));
        assertTrue(Connection.synResendNeedsFreshTunnel(true, true, 10, ROTATE_AFTER));
        assertEquals(2, Connection.SYN_RESEND_ROTATION_SENDS);
    }

    /** <p>A negative hard count is treated as none, so nothing rotates. */
    @Test
    public void testNegativeCountStaysPut() {
        assertFalse(Connection.synResendNeedsFreshTunnel(true, true, -1, ROTATE_AFTER));
        assertFalse(Connection.synResendNeedsFreshTunnel(true, true, Integer.MIN_VALUE,
                                                         ROTATE_AFTER));
    }

    /** <p>A threshold of 0 rotates every SYN-phase send, which is what it says. */
    @Test
    public void testZeroThresholdRotatesImmediately() {
        assertTrue(Connection.synResendNeedsFreshTunnel(true, true, 0, 0));
    }

    /** <p>A threshold above the send count never rotates. */
    @Test
    public void testHighThresholdNeverRotates() {
        assertFalse(Connection.synResendNeedsFreshTunnel(true, true, 10, 11));
        assertFalse(Connection.synResendNeedsFreshTunnel(true, true, 10, Integer.MAX_VALUE));
    }

    // ---------- the send count is not a measure of time ----------

    /**
     * <p>The measured false positive: every rotation in a 15-minute window on
     * 2026-11-25 fired with 18s left of a 20s phase, so about 2s in, against
     * RTTs of 600-2,000ms on those same paths — one round trip, plus the retransmit
     * already in flight. The resend interval is floored at
     * {@link Connection#SYN_RTO_MIN}, so even the fastest path now waits 2.25s,
     * past the 1.8s those rotations fired at.
     */
    @Test
    public void testTwoSecondsIsNotEnoughOnAFastPath() {
        assertFalse(Connection.synRotationWaitedEnough(1_830, Connection.SYN_RTO_MIN));
        assertFalse(Connection.synRotationWaitedEnough(2_000, Connection.SYN_RTO_MIN));
        assertTrue(Connection.synRotationWaitedEnough(3L * Connection.SYN_RTO_MIN,
                                                      Connection.SYN_RTO_MIN));
    }

    /** <p>The boundary is inclusive at three periods, on any interval. */
    @Test
    public void testRotatesAtThreePeriods() {
        for (int interval : new int[] {Connection.SYN_RTO_MIN, 1_000, 2_000, 12_000}) {
            long need = (long) PERIODS * interval;
            assertFalse(Connection.synRotationWaitedEnough(need - 1, interval));
            assertTrue(Connection.synRotationWaitedEnough(need, interval));
        }
    }

    /**
     * <p>A slow path paced at a 12s interval has to be waited out in proportion:
     * three probes is 36s, and a handshake that has only run 10s has said nothing
     * about its tunnel.
     */
    @Test
    public void testSlowPathWaitsInProportion() {
        assertFalse(Connection.synRotationWaitedEnough(10_000, 12_000));
        assertTrue(Connection.synRotationWaitedEnough(36_000, 12_000));
    }

    /** <p>No interval to pace by means no clock to wait on — the send count decides. */
    @Test
    public void testNoIntervalMeansNoWait() {
        assertTrue(Connection.synRotationWaitedEnough(0, 0));
        assertTrue(Connection.synRotationWaitedEnough(0, -1));
    }

    /** <p>A clock that stepped backwards has run no time, so it has not waited. */
    @Test
    public void testNegativeAgeHasNotWaited() {
        assertFalse(Connection.synRotationWaitedEnough(-1, 750));
        assertFalse(Connection.synRotationWaitedEnough(Long.MIN_VALUE, 750));
    }

    /**
     * <p>The wait floor stays at three periods. The measured false positive fired
     * every rotation in one window about 2s into a 20s phase, on paths whose RTT
     * was 600-2,000 ms, and three periods at the
     * {@link Connection#SYN_RTO_MIN} interval floor is the shortest wait that
     * stays past it.
     */
    @Test
    public void testWaitFloorStaysPastTheFalsePositive() {
        assertTrue("the wait floor must stay past the 2s false positive",
                   (long) PERIODS * Connection.SYN_RTO_MIN > 2_000);
    }

    /**
     * <p>What a rotation has to be able to pay for is the trigger's own probe count,
     * and that is cheaper than the wait floor. One number serving both rules made
     * the allowance unaffordable on exactly the paths that fail, see
     * {@link Connection#SYN_ROTATION_AFFORD_PERIODS}.
     */
    @Test
    public void testAffordPeriodsIsTheRotationTrigger() {
        assertEquals(ROTATE_AFTER, AFFORD);
        assertTrue("affording a rotation is cheaper than condemning a tunnel",
                   AFFORD < PERIODS);
    }

    // ---------- how many tunnels one handshake may try ----------

    /** <p>The production ceiling, used by the cases that pin the constant. */
    private static final int MAX_ROTATIONS = Connection.SYN_ROTATION_MAX;

    /**
     * <p>The production allowance at the ceiling, spelled short so the cases below
     * stay inside this file's width.
     *
     * @param budgetMs the handshake's wall-clock budget, 0 or less for no bound
     * @param intervalMs the SYN retransmit interval, 0 or less if unknown
     * @return rotations the budget pays for
     * @since 0.9.72+
     */
    private static int allowance(long budgetMs, long intervalMs) {
        return Connection.synRotationAllowance(budgetMs, intervalMs, MAX_ROTATIONS);
    }

    /**
     * <p>The measured shape: the failed connects of a 27-minute live window on
     * 2026-12-04 gave up after 8 unanswered SYN sends in a 48s phase — a SYN
     * every ~6s — and every one of them tried exactly one outbound tunnel, while
     * the rotations that did fire opened their handshake 5.9s later. That budget
     * pays for the ceiling.
     */
    @Test
    public void testMeasuredBudgetPaysForTheCeiling() {
        assertEquals(MAX_ROTATIONS, allowance(48_000, 6_000));
    }

    /**
     * <p>The case the two-period price is for: a connect with no RTT evidence paces
     * at the no-evidence interval cap, and the phase budget's floor is what binds.
     * At three periods per rotation that budget bought exactly one tunnel - no
     * rotation at all - and the connect died on the tunnel it started with.
     * Measured on a live router on 2026-12-06: 22 connects to one hosted
     * destination, none established. At the handshake patience floor it pays for
     * the ceiling instead.
     */
    @Test
    public void testNoEvidenceBudgetBuysARotation() {
        assertEquals(MAX_ROTATIONS, allowance(Connection.SYN_PHASE_BUDGET_MIN_MS,
                                              Connection.SYN_RTO_NO_EVIDENCE_MAX));
    }

    /** <p>One allowance unit is {@code AFFORD} retransmit periods of new tunnel, exactly. */
    @Test
    public void testAllowanceIsPeriodsPerRotation() {
        int interval = 2_000;
        long period = (long) AFFORD * interval;
        for (int want = 1; want <= MAX_ROTATIONS; want++) {
            assertEquals(want, allowance(want * period, interval));
            assertEquals(want, allowance(want * period + period - 1, interval));
        }
    }

    /** <p>A budget shorter than one rotation's patience still gets the first one. */
    @Test
    public void testFirstRotationIsAlwaysPaidFor() {
        assertEquals(1, allowance(1, 12_000));
        assertEquals(1, allowance((long) AFFORD * 12_000 - 1, 12_000));
    }

    /** <p>No wall-clock bound, or no cadence to divide by, means the ceiling applies. */
    @Test
    public void testNoBoundUsesTheCeiling() {
        assertEquals(MAX_ROTATIONS, allowance(0, 6_000));
        assertEquals(MAX_ROTATIONS, allowance(-1, 6_000));
        assertEquals(MAX_ROTATIONS, allowance(48_000, 0));
    }

    /**
     * <p>A long budget is capped: past a few tunnels a connect is only parking a
     * caller thread, and a ceiling of 1 is the pre-existing one-rotation rule.
     */
    @Test
    public void testAllowanceIsCapped() {
        assertEquals(MAX_ROTATIONS, allowance(30 * 60_000L, 1_000));
        assertEquals(1, Connection.synRotationAllowance(48_000, 6_000, 1));
        assertEquals(1, Connection.synRotationAllowance(48_000, 6_000, 0));
    }

    /**
     * <p>A rotation with less than one SYN interval of budget left cannot even put a
     * SYN on the new tunnel. The live rotations recorded 16.5s of room and
     * opened 5.9s later, so the gate that refuses these never refused those.
     */
    @Test
    public void testRotationNeedsRoomToPay() {
        int interval = 8_000;
        assertTrue(Connection.synRotationRoomEnough(48_000, 48_000 - interval, interval));
        assertFalse(Connection.synRotationRoomEnough(48_000, 40_001, interval));
        assertFalse(Connection.synRotationRoomEnough(20_000, 19_000, interval));
        assertTrue(Connection.synRotationRoomEnough(48_000, 31_500, interval));
    }

    /** <p>No budget bound, or no cadence to measure room in, and the gate cannot refuse. */
    @Test
    public void testRoomGateSkippedWithoutABudget() {
        assertTrue(Connection.synRotationRoomEnough(0, 600_000, 8_000));
        assertTrue(Connection.synRotationRoomEnough(48_000, 47_000, 0));
    }

    /**
     * <p>The second rotation waits from the first, not from the SYN: the age gate
     * that cleared for the first rotation clears again on the very next resend,
     * and rotating twice over one lost packet is the pattern that measured as
     * one SYN per ~9s when the latch came off.
     */
    @Test
    public void testRepeatRotationWaitsFromTheLastRotation() {
        assertEquals(30_000, Connection.synRotationWaitMs(30_000, 0, 30_000));
        assertEquals(6_000, Connection.synRotationWaitMs(30_000, 24_000, 30_000));
        assertFalse(Connection.synRotationWaitedEnough(
                        Connection.synRotationWaitMs(30_000, 24_000, 30_000), 6_000));
        assertTrue(Connection.synRotationWaitedEnough(
                        Connection.synRotationWaitMs(42_000, 24_000, 42_000), 6_000));
    }

    /** <p>A clock that stepped backwards past the rotation has waited no time. */
    @Test
    public void testClockStepBackwardsHasWaited() {
        assertEquals(0, Connection.synRotationWaitMs(10_000, 24_000, 30_000));
    }

    /** <p>The ceiling is three tunnels, and it is a ceiling, not an allowance. */
    @Test
    public void testCeilingIsThreeTunnels() {
        assertEquals(3, MAX_ROTATIONS);
    }
}
