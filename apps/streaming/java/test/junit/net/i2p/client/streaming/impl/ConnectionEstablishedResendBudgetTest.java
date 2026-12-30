package net.i2p.client.streaming.impl;

import static org.junit.Assert.*;

import org.junit.Test;

/**
 * <p>Tests the established-stream per-packet retransmit budget: how the ceiling is
 * derived and how it is applied.
 *
 * <p>{@link Connection#budgetExhaustionClosesConnection(boolean, boolean)} lets a
 * stream that has acknowledged data keep resending past the connect-phase budget,
 * because a head-of-line hole is a temporary path failure and not a dead path.
 * "Past" had no upper bound: the only thing that ended it was the wall-clock
 * liveness backstop, by which point a live router had retransmitted one packet
 * 181 times in 90s. The established budget bounds that at four times the
 * connect-phase budget by default, so one knob still controls both.
 *
 * <p>The multiplier is what it is because of a 16-minute live window in which
 * every one of the 8 established-cap kills landed at 61 or 62 sends - the
 * ceiling ended those streams, not the path - while an IRC stream whose
 * head-of-line packet had been resent 30 times across 61s was acknowledged and
 * carried data again. A ceiling of 60 sat just above the hole that closed and
 * just below the one that did not.
 *
 * <p>The ceiling ends a stream only once the remote has gone silent as well
 * ({@link Connection#establishedCapClosesConnection(long, long, int)}). In a
 * 57-minute window 33 streams died at it, every one at 121 or 122 sends of a cap
 * of 120, while the same window held 60 stalls open because the peer was still
 * sending - so the ceiling, not the path, was what ended those 33, and a
 * download that keeps its remote audible no longer loses its transfer to a
 * head-of-line hole.
 *
 * @since 0.9.72+
 */
public class ConnectionEstablishedResendBudgetTest {

    /** <p>Tuner-default connect-phase budget, the value the established cap derives from. */
    private static final int CONNECT_MAX = 30;

    /**
     * <p>One instance per test method, as JUnit builds a fresh test object for each
     * one; the class carries no per-test state, only the send counts the pure
     * decisions are called with.
     *
     * @since 0.9.72+
     */
    public ConnectionEstablishedResendBudgetTest() {}

    // ---- effectiveEstablishedMaxResends ----

    /** <p>The default derives four times the connect-phase budget. */
    @Test
    public void testDerivedFromConnectBudget() {
        assertEquals(120, Connection.effectiveEstablishedMaxResends(0, CONNECT_MAX));
        assertEquals(4, Connection.effectiveEstablishedMaxResends(0, 1));
    }

    /**
     * <p>The derived ceiling has to clear the stall that recovers. In one live
     * window a stream was acknowledged again after 30 resends of its
     * head-of-line packet, while every established-cap kill in that window
     * landed at 61 or 62 sends.
     */
    @Test
    public void testCeilingClearsAnObservedRecovery() {
        int cap = Connection.effectiveEstablishedMaxResends(0, CONNECT_MAX);
        assertTrue("a stall that recovered had reached 30 resends", cap > 30);
        assertTrue("the ceiling that killed streams sat at 61-62 sends", cap > 62);
    }

    /** <p>A configured value replaces the derived one, including when it is smaller. */
    @Test
    public void testConfiguredOverride() {
        assertEquals(100, Connection.effectiveEstablishedMaxResends(100, CONNECT_MAX));
        assertEquals(5, Connection.effectiveEstablishedMaxResends(5, CONNECT_MAX));
    }

    /**
     * <p>A budget of at least one send is always returned: a 0 maxResends (an app
     * that wants no resends at all) must not make every established resend fatal.
     */
    @Test
    public void testNeverBelowOneSend() {
        assertEquals(1, Connection.effectiveEstablishedMaxResends(0, 0));
        assertEquals(1, Connection.effectiveEstablishedMaxResends(0, -5));
        assertEquals(1, Connection.effectiveEstablishedMaxResends(-1, 0));
    }

    /** <p>A negative override is not a way to disable the ceiling - it derives. */
    @Test
    public void testNegativeOverrideDerives() {
        assertEquals(120, Connection.effectiveEstablishedMaxResends(-1, CONNECT_MAX));
    }

    // ---- the per-connection option ----

    /**
     * <p>A copy carries the configured budget: the option is set per socket and
     * copied onto the connection, so losing it in the copy would silently fall
     * back to the derived cap.
     */
    @Test
    public void testCopyPreservesTheBudget() {
        ConnectionOptions opts = new ConnectionOptions();
        opts.setEstablishedMaxResends(45);
        assertEquals(45, opts.getEstablishedMaxResends());
        assertEquals(45, new ConnectionOptions(opts).getEstablishedMaxResends());
    }

    /** <p>Unset means derive, and a negative set clamps to unset rather than -N. */
    @Test
    public void testUnsetAndClampedValues() {
        ConnectionOptions opts = new ConnectionOptions();
        assertEquals(0, opts.getEstablishedMaxResends());
        opts.setEstablishedMaxResends(-7);
        assertEquals(0, opts.getEstablishedMaxResends());
    }

    // ---- establishedResendBudgetExceeded ----

    /** <p>Exactly the derived cap is not exceeded; one send past it is. */
    @Test
    public void testBoundaryAtTheCap() {
        assertFalse(Connection.establishedResendBudgetExceeded(120, 0, 0, CONNECT_MAX));
        assertTrue(Connection.establishedResendBudgetExceeded(121, 0, 0, CONNECT_MAX));
    }

    /** <p>The measured live case: 181 sends of one packet is far past the cap. */
    @Test
    public void testMeasuredStallIsExceeded() {
        assertTrue(Connection.establishedResendBudgetExceeded(181, 0, 0, CONNECT_MAX));
    }

    /** <p>Soft-failure resends are excluded, exactly as in the connect-phase budget. */
    @Test
    public void testSoftResendsDoNotCount() {
        assertFalse(Connection.establishedResendBudgetExceeded(130, 10, 0, CONNECT_MAX));
        assertTrue(Connection.establishedResendBudgetExceeded(131, 10, 0, CONNECT_MAX));
        assertFalse(Connection.establishedResendBudgetExceeded(100, 100, 0, CONNECT_MAX));
    }

    /** <p>More soft resends than sends clamp to zero rather than going negative. */
    @Test
    public void testSoftResendsAboveTotal() {
        assertFalse(Connection.establishedResendBudgetExceeded(5, 20, 0, CONNECT_MAX));
        assertFalse(Connection.establishedResendBudgetExceeded(-5, 0, 0, CONNECT_MAX));
    }

    /** <p>A configured cap binds instead of the derived one. */
    @Test
    public void testConfiguredCapBounds() {
        assertFalse(Connection.establishedResendBudgetExceeded(40, 0, 40, CONNECT_MAX));
        assertTrue(Connection.establishedResendBudgetExceeded(41, 0, 40, CONNECT_MAX));
        // smaller than the derived cap, so it cuts the resume short
        assertTrue(Connection.establishedResendBudgetExceeded(6, 0, 5, CONNECT_MAX));
    }

    /**
     * <p>The established cap is never below the connect-phase one, so a stream that
     * was allowed to resume past the connect budget is not closed by the very
     * next send.
     */
    @Test
    public void testEstablishedCapAboveConnectCap() {
        for (int max = 1; max <= 60; max++) {
            int est = Connection.effectiveEstablishedMaxResends(0, max);
            assertTrue("max=" + max + " est=" + est, est >= max);
            assertFalse(Connection.establishedResendBudgetExceeded(max + 1, 0, 0, max));
        }
    }

    // ---- what the exhausted ceiling actually ends ----

    /** <p>The remote-silence window the ceiling is gated on, as configured. */
    private static final int SILENCE_WINDOW = 120000;

    /** <p>A clock reading all the gate cases are measured from. */
    private static final long NOW = 1_700_000_000_000L;

    /**
     * <p>A remote that is still sending keeps the stream: the ceiling borrowed its
     * patience from the connect phase, and once data has been acknowledged the
     * remote's own packets are the evidence about the path.
     */
    @Test
    public void testAudiblePeerHoldsTheStream() {
        assertFalse(Connection.establishedCapClosesConnection(NOW, NOW - 4000,
                                                              SILENCE_WINDOW));
        assertFalse(Connection.establishedCapClosesConnection(NOW,
                                                              NOW - SILENCE_WINDOW + 1000,
                                                              SILENCE_WINDOW));
    }

    /**
     * <p>A remote silent for the full window is a dead path, and the ceiling ends
     * the stream exactly where the stall backstop would.
     */
    @Test
    public void testSilentPeerClosesTheStream() {
        assertTrue(Connection.establishedCapClosesConnection(NOW,
                                                             NOW - SILENCE_WINDOW - 1,
                                                             SILENCE_WINDOW));
        assertTrue(Connection.establishedCapClosesConnection(NOW,
                                                             NOW - 10 * 60 * 1000L,
                                                             SILENCE_WINDOW));
    }

    /**
     * <p>The boundary is the same exact-inequality one the rest of the liveness
     * code uses: a remote on the edge of the window is still a live peer.
     */
    @Test
    public void testBoundaryOnTheWindowHolds() {
        long edge = NOW - SILENCE_WINDOW;
        assertFalse(Connection.establishedCapClosesConnection(NOW, edge, SILENCE_WINDOW));
        assertTrue(Connection.establishedCapClosesConnection(NOW, edge - 1,
                                                             SILENCE_WINDOW));
    }

    /**
     * <p>A stream that has never received a packet has no live peer to wait for, so
     * the ceiling still ends it - the hold must not make the backstop
     * unreachable.
     */
    @Test
    public void testNeverReceivedAnythingStillCloses() {
        assertTrue(Connection.establishedCapClosesConnection(NOW, 0, SILENCE_WINDOW));
        assertTrue(Connection.establishedCapClosesConnection(NOW, -1, SILENCE_WINDOW));
    }

    /**
     * <p>The measured window: 33 streams died at this ceiling in 57 minutes, every
     * one at 121 or 122 sends of a cap of 120. Run the same sends against a peer
     * that was audible a few seconds earlier - the state a download is in while
     * it streams - and none of them closes.
     */
    @Test
    public void testMeasuredCeilingKillsWouldBeHeld() {
        int cap = Connection.effectiveEstablishedMaxResends(0, CONNECT_MAX);
        assertEquals(120, cap);
        for (int sends = 121; sends <= 122; sends++) {
            boolean over = Connection.establishedResendBudgetExceeded(sends, 0,
                                                                      0, CONNECT_MAX);
            assertTrue("sends=" + sends, over);
            assertFalse("sends=" + sends,
                        Connection.establishedCapClosesConnection(NOW, NOW - 6000,
                                                                  SILENCE_WINDOW));
        }
    }

    /**
     * <p>The hold row says what was passed, how deep the hole is, how long the
     * packet has held the head of line on the path being tried, how long the remote
     * has been silent and how much longer that silence may run - and stays inside the
     * log's width on every line it renders. The durations come from the house
     * formatter, so a four-second silence reads as "4s", not "4000ms".
     */
    @Test
    public void testHoldLineStatesTheHoldAndFitsTheLog() {
        String line = Connection.establishedHoldLine("From: [by7luzwh] * To: [hswsavpm]",
                                                     121, 120, 4000, 95_000, 60_000);
        assertTrue("[" + line + "]", line.contains("held past its bounds"));
        assertTrue("[" + line + "]", line.contains("Sends: 121 * Cap: 120"));
        assertTrue("[" + line + "]", line.contains("Held on this path: 95s"));
        assertTrue("[" + line + "]", line.contains("Peer silent: 4s"));
        assertTrue("[" + line + "]", line.contains("Silence bound: 60s"));
        for (String seg : line.split("\n")) {
            assertTrue("[" + seg.length() + " " + seg + "]", seg.length() <= 100);
        }
    }

    /**
     * <p>The close row prints all three bounds' measurements, so the reader can
     * tell which one ended the stream: sends past the cap is the count bound,
     * held past the deadline is the clock bound, and peer silence past the
     * silence bound is the third. The trial tally is printed beside them because
     * it says whether the escalation was still available when the stream died.
     */
    @Test
    public void testCloseLineShowsWhichBoundFired() {
        String line = Connection.establishedCloseLine("From: [by7luzwh] * To: [hswsavpm]",
                                                      513, 512, 121_000, 91_000, 2,
                                                      Connection.STALL_PATH_TRIALS);
        assertTrue("[" + line + "]", line.contains("given up, closing"));
        assertTrue("[" + line + "]", line.contains("Sends: 513 * Cap: 512"));
        assertTrue("[" + line + "]", line.contains("Held on this path: 121s"));
        assertTrue("[" + line + "]", line.contains("Peer silent: 91s"));
        assertTrue("[" + line + "]",
                   line.contains("Paths tried: 2 of " + Connection.STALL_PATH_TRIALS));
        for (String seg : line.split("\n")) {
            assertTrue("[" + seg.length() + " " + seg + "]", seg.length() <= 100);
        }
    }

    /**
     * <p>The silence bound is the stall grace plus one recovery envelope, floored at
     * twice the grace so a rotation gets a full window to prove itself, and capped
     * at the clock bound so it can only ever release a stream sooner.
     */
    @Test
    public void testHoldSilenceBoundTracksTheRecoveryEnvelope() {
        long grace = Connection.STALL_GRACE_MS;
        long ceiling = Connection.HOL_DEADLINE_MS;
        // no round-trip or emission evidence: the floor, twice the grace
        assertEquals(2 * grace, Connection.holdSilenceBoundMs(grace, 0, 0, ceiling));
        // a small envelope stays on the floor
        assertEquals(2 * grace, Connection.holdSilenceBoundMs(grace, 600, 1500, ceiling));
        // a large one is the envelope itself, while it stays under the ceiling
        assertEquals(grace + 20_000 + 40_000,
                     Connection.holdSilenceBoundMs(grace, 20_000, 40_000, ceiling));
        // never past the clock bound
        assertEquals(ceiling,
                     Connection.holdSilenceBoundMs(grace, 200_000, 200_000, ceiling));
        // a non-positive grace or ceiling disarms the bound
        assertEquals(0, Connection.holdSilenceBoundMs(0, 600, 1500, ceiling));
        assertEquals(0, Connection.holdSilenceBoundMs(grace, 600, 1500, 0));
        // negative evidence adds nothing rather than shrinking the bound
        assertEquals(2 * grace, Connection.holdSilenceBoundMs(grace, -1, -1, ceiling));
    }

    /**
     * <p>The live case: a peer silent 91s against a 60s bound ends the hold, and the
     * same stream held open at 59s. A stream that has never heard from its peer has
     * no silence to measure - the clock and count bounds end that one.
     */
    @Test
    public void testSilencePastTheHoldBoundEndsTheHold() {
        long bound = Connection.holdSilenceBoundMs(Connection.STALL_GRACE_MS, 600, 1500,
                                                   Connection.HOL_DEADLINE_MS);
        assertEquals(60_000, bound);
        assertTrue(Connection.remoteSilentPastHoldBound(NOW, NOW - 91_000, bound));
        assertFalse(Connection.remoteSilentPastHoldBound(NOW, NOW - 59_000, bound));
        // never heard from the peer
        assertFalse(Connection.remoteSilentPastHoldBound(NOW, 0, bound));
        // disarmed
        assertFalse(Connection.remoteSilentPastHoldBound(NOW, NOW - 91_000, 0));
    }

    /**
     * <p>The clock bound is the deadline, inclusive: a packet that has held the head
     * of line for exactly the deadline is expired, one millisecond short is not.
     */
    @Test
    public void testHeadOfLineDeadlineIsInclusive() {
        long created = NOW - Connection.HOL_DEADLINE_MS;
        long deadline = Connection.HOL_DEADLINE_MS;
        assertTrue(Connection.headOfLineDeadlineExceeded(created, NOW, deadline));
        assertFalse(Connection.headOfLineDeadlineExceeded(created + 1, NOW, deadline));
    }

    /**
     * <p>A packet with no clock, and a disabled deadline, are never expired by the
     * clock - the count bound still applies to them, and a stack with the bound
     * turned off must not close a stream on a zero comparison.
     */
    @Test
    public void testNoClockOrNoDeadlineNeverExpires() {
        long deadline = Connection.HOL_DEADLINE_MS;
        assertFalse(Connection.headOfLineDeadlineExceeded(0, NOW, deadline));
        assertFalse(Connection.headOfLineDeadlineExceeded(-1, NOW, deadline));
        assertFalse(Connection.headOfLineDeadlineExceeded(NOW - 600_000, NOW, 0));
        assertFalse(Connection.headOfLineDeadlineExceeded(NOW - 600_000, NOW, -1));
    }

    /**
     * <p>The clock bound sits after the retransmit-stall grace period, so the stall
     * rotation onto a different outbound tunnel is offered first, and it is far
     * shorter than the count bound at the live defaults - 512 sends at a
     * backed-off RTO runs past any caller's patience.
     */
    @Test
    public void testTheClockBoundFollowsTheStallRotation() {
        assertTrue("the stall rotation must get first chance",
                   Connection.HOL_DEADLINE_MS > Connection.STALL_GRACE_MS);
        int countBound = Connection.effectiveEstablishedMaxResends(0, 128);
        assertEquals(512, countBound);
        // 512 sends at the 8s RTO ceiling is 68 minutes of head-of-line blocking.
        assertTrue("the clock bound must be the one that fires first",
                   Connection.HOL_DEADLINE_MS < 512L * 8000);
    }
}
