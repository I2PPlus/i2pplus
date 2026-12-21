package net.i2p.router;

import static org.junit.Assert.*;

import org.junit.Test;

/**
 * <p>Tests the pure CWIN growth/shrink decision {@link Tuner#sendWindowTarget},
 * extracted from {@code MaxSendWindowParam#computeTarget}.
 *
 * <p>Covers priority ordering (memory-critical shrink beats growth; death
 * spiral beats idle shrink; the net-MTU-shrink donors), the collapse-growth
 * branch that replaced the old collapse-shrink death spiral, that ordinary
 * packet loss neither grows the window nor blocks the idle shrink, the
 * stale-ratchet recovery that climbs a parked-below-floor window back up, the
 * clean-path pre-ramp that climbs a healthy, non-idle window toward the
 * ceiling only on a path that is not losing packets, and the anti-ratchet idle
 * floor that keeps idle shrink at the stable default rather than the 64KB min.
 *
 * @since 0.9.71+
 */
public class TunerSendWindowTargetTest {

    private static final int MIN = 64 * 1024, MAX = 4 * 1024 * 1024, STEP = 64 * 1024;
    private static final int DEFAULT = 128 * 1024;
    private static final int IDLE_FLOOR = Math.max(DEFAULT, MIN);
    private static final int BASE = 512 * 1024;

    /**
     * <p>Neat defaults: everything healthy, no signal.
     *
     * @param current the CWIN being adjusted, in bytes
     * @param observed the {@code udp.avgSendWindow} usage in bytes, also fed to the
     *                 collapse check as the current send window; NaN means no data
     * @return the new CWIN target for those inputs, already clamped to [MIN, MAX]
     */
    private static int target(int current, double observed) {
        return Tuner.sendWindowTarget(current, MIN, MAX, STEP, IDLE_FLOOR,
                                      observed, 0.0, 0.2,
                                      0.0, 0.0, observed,
                                      0.0, 0.0, 0.0);
    }

    // ----- memory critical -----

    @Test
    public void memoryPressureShrinksFast() {
        assertEquals(Math.max(MIN, BASE - STEP * 4),
                     Tuner.sendWindowTarget(BASE, MIN, MAX, STEP, IDLE_FLOOR,
                                            0.0, 0.0, 0.9,
                                            0.0, 0.0, 0.0,
                                            0.0, 0.0, 0.0));
    }

    // ----- death spiral -----

    @Test
    public void deathSpiralGrowsWindow() {
        assertEquals(Math.min(MAX, BASE + STEP * 4),
                     Tuner.sendWindowTarget(BASE, MIN, MAX, STEP, IDLE_FLOOR,
                                            0.0, 0.0, 0.2,
                                            0.0, 0.0, 0.0,
                                            0.75, 0.0, 0.0));
    }

    @Test
    public void deathSpiralSuppressedByCpuPressure() {
        assertEquals(BASE, Tuner.sendWindowTarget(BASE, MIN, MAX, STEP, IDLE_FLOOR,
                                                  0.0, 15.0, 0.2,
                                                  0.0, 0.0, 0.0,
                                                  0.75, 0.0, 0.0));
    }

    @Test
    public void deathSpiralSuppressedByMemPressure() {
        assertEquals(BASE, Tuner.sendWindowTarget(BASE, MIN, MAX, STEP, IDLE_FLOOR,
                                                  0.0, 0.0, 0.8,
                                                  0.0, 0.0, 0.0,
                                                  0.75, 0.0, 0.0));
    }

    /**
     * <p>The loss rate, not a per-mille message count, decides this. Measured live the
     * message-count ratio read 6,814 resends per 1000 messages while the byte-weighted
     * ratio read 0.98 per 1000 bytes, and the rate the Tuner now reads from those
     * numbers is 0.001 - ordinary traffic, with a handful of control messages resent
     * over and over. The old test saw 6,814 > 1000 and grew the window for it.
     */
    @Test
    public void aMessageHeavyStreamWithLightByteLossDoesNotGrowTheWindow() {
        double loss = Tuner.streamingLossRate(Double.NaN, Double.NaN, Double.NaN, Double.NaN,
                                              6814.0d, 0.98d);
        assertTrue("loss " + loss, loss < Tuner.STREAM_SEVERE_LOSS_RATE);
        int target = Tuner.sendWindowTarget(BASE, MIN, MAX, STEP, IDLE_FLOOR,
                                            0.0, 0.0, 0.2,
                                            0.0, 0.0, 0.0,
                                            loss, 0.0, 0.0);
        assertTrue("target " + target + " must not grow past " + BASE, target <= BASE);
    }

    // ----- net path-MTU shrink -----

    /**
     * <p>MTU lowered more often than it was raised = the path is closing, so the
     * window pulls back by the 2x step.
     */
    @Test
    public void mtuNetShrinkShrinks() {
        assertEquals(Math.max(MIN, BASE - STEP * 2),
                     Tuner.sendWindowTarget(BASE, MIN, MAX, STEP, IDLE_FLOOR,
                                            0.0, 0.0, 0.2,
                                            0.0, 0.0, 0.0,
                                            0.0, 3.0, 7.0));
    }

    /**
     * <p>The measured case. Over 52 min the transport lowered a peer's MTU 362
     * times and raised it 2,442 times, so the peer set was net widening while the
     * old {@code mtuDecrease > 0} test called that extreme congestion on nearly
     * every pass and walked the window to its floor. A pass with that shape must
     * decide exactly as a pass with no MTU signal at all decides.
     */
    @Test
    public void mtuOscillationDoesNotShrinkTheWindow() {
        int oscillating = Tuner.sendWindowTarget(BASE, MIN, MAX, STEP, IDLE_FLOOR,
                                                 0.0, 0.0, 0.2,
                                                 0.0, 0.0, 0.0,
                                                 0.0, 47.0, 7.0);
        int noSignal = Tuner.sendWindowTarget(BASE, MIN, MAX, STEP, IDLE_FLOOR,
                                              0.0, 0.0, 0.2,
                                              0.0, 0.0, 0.0,
                                              0.0, Double.NaN, Double.NaN);
        assertEquals(noSignal, oscillating);
    }

    /** <p>Lowerings with no raisings in the window are a one-way path closing.</p> */
    @Test
    public void mtuLoweringWithNoRaisingShrinks() {
        assertEquals(Math.max(MIN, BASE - STEP * 2),
                     Tuner.sendWindowTarget(BASE, MIN, MAX, STEP, IDLE_FLOOR,
                                            0.0, 0.0, 0.2,
                                            0.0, 0.0, 0.0,
                                            0.0, Double.NaN, 7.0));
    }

    /**
     * <p>The predicate on its own: equal counts are the ordinary up-and-down of
     * PMTU discovery, and no lowering is not a closing path.
     */
    @Test
    public void onlyANetDecreaseCountsAsShrinking() {
        assertTrue(Tuner.pathMtuNetShrinking(7.0, 3.0));
        assertTrue(Tuner.pathMtuNetShrinking(1.0, Double.NaN));
        assertFalse(Tuner.pathMtuNetShrinking(7.0, 47.0));
        assertFalse(Tuner.pathMtuNetShrinking(5.0, 5.0));
        assertFalse(Tuner.pathMtuNetShrinking(0.0, 47.0));
        assertFalse(Tuner.pathMtuNetShrinking(Double.NaN, 47.0));
    }

    // ----- congestion growth -----

    @Test
    public void congestionGrowsWindow() {
        assertEquals(Math.min(MAX, BASE + STEP * 4),
                     Tuner.sendWindowTarget(BASE, MIN, MAX, STEP, IDLE_FLOOR,
                                            0.0, 0.0, 0.2,
                                            1.0, 0.0, 0.0,
                                            0.0, 0.0, 0.0));
    }

    @Test
    public void collapsedCwinDuringCongestionStillGrows() {
        // the old logic shrank on low usage even during collapse; that is a
        // death spiral — the window must grow to provide headroom.
        // The window fed to the collapse check has to actually be collapsed:
        // the anchor is the three-MTU window a congestion event leaves a peer
        // with, so 10,000 bytes (the value this fixture used to pass) is a
        // healthy window and the branch is not the one under test.
        assertEquals(Math.min(MAX, BASE + STEP * 4),
                     Tuner.sendWindowTarget(BASE, MIN, MAX, STEP, IDLE_FLOOR,
                                            10000.0, 0.0, 0.2,
                                            1.0, 0.0, 4000.0,
                                            0.0, 0.0, 0.0));
    }

    /**
     * <p>Ordinary loss on a healthy path neither grows the window nor blocks the
     * idle shrink. Measured live over 46 minutes: 8,260 retransmit events, 180 a
     * minute, so the bare "did the transport retransmit anything" test was true
     * on every pass; congestion events at an average window of 5,638-6,350
     * bytes, above the collapsed-window anchor; and a mean peer window of
     * 71-85 KB. The window grew 4x step every pass and was rewritten 42 times,
     * swinging between its 131,072-byte default and 2,228,224 bytes, 17x,
     * against 85 KB of usage.
     */
    @Test
    public void ordinaryLossAtAHealthyWindowShrinksInsteadOfGrowing() {
        int current = 1439538; // the live value at the widest point of the swing
        double usage = 84522;  // udp.avgSendWindow, the mean peer window
        assertEquals(current - STEP,
                     Tuner.sendWindowTarget(current, MIN, MAX, STEP, IDLE_FLOOR,
                                            usage, 0.0, 0.2,
                                            180.0, 5638.0, usage,
                                            0.0, 0.0, 0.0));
    }

    /**
     * <p>A congestion event at a window of a few packets is a path shutting down,
     * and that is still headroom material even with the mean window healthy -
     * the pair of the test above, so the fix cannot simply ignore the stat.
     */
    @Test
    public void lossAtACollapsedPeerWindowStillGrows() {
        double usage = 84522.0;
        assertEquals(Math.min(MAX, 1439538 + STEP * 4),
                     Tuner.sendWindowTarget(1439538, MIN, MAX, STEP, IDLE_FLOOR,
                                            usage, 0.0, 0.2,
                                            180.0, 4000.0, usage,
                                            0.0, 0.0, 0.0));
    }

    /**
     * <p>A collapsed mean window with nothing being lost is peers with nothing to
     * send, not a shut-down path, so it must not buy the 4x-step grow. The
     * moderate usage in this fixture still earns the 3x-step clean-path climb,
     * which is the point: collapse alone changes the step, not the direction.
     */
    @Test
    public void collapseWithoutLossDoesNotBuyTheAggressiveGrow() {
        double usage = BASE * 0.5;
        assertEquals(BASE + STEP * 3,
                     Tuner.sendWindowTarget(BASE, MIN, MAX, STEP, IDLE_FLOOR,
                                            usage, 0.0, 0.2,
                                            0.0, 0.0, 4000.0,
                                            0.0, 0.0, 0.0));
    }

    /**
     * <p>The pre-ramp is the only branch that grows with no evidence of need, so
     * it waits for a path that is not already losing packets. Moderate usage with
     * loss running holds the window rather than climbing 3x step toward the
     * ceiling on top of the congestion branch.
     */
    @Test
    public void preRampHoldsWhileTheTransportRetransmits() {
        double usage = BASE * 0.5;
        assertEquals(BASE,
                     Tuner.sendWindowTarget(BASE, MIN, MAX, STEP, IDLE_FLOOR,
                                            usage, 0.0, 0.2,
                                            180.0, 0.0, usage,
                                            0.0, 0.0, 0.0));
    }

    // ----- high usage growth -----

    @Test
    public void highUsageGrowsWindow() {
        double observed = (int) (BASE * 0.8);
        assertEquals(Math.min(MAX, BASE + STEP * 4),
                     Tuner.sendWindowTarget(BASE, MIN, MAX, STEP, IDLE_FLOOR,
                                            observed, 0.0, 0.2,
                                            0.0, 0.0, observed,
                                            0.0, 0.0, 0.0));
    }

    // ----- anti-ratchet idle shrink -----

    @Test
    public void idleShrinkStopsAtDefaultFloor() {
        // even though low usage would shrink, the anti-ratchet floor holds the
        // window at the stable default rather than the 64KB min
        double observed = (int) (DEFAULT * 0.2);
        assertEquals(IDLE_FLOOR,
                     Tuner.sendWindowTarget(IDLE_FLOOR, MIN, MAX, STEP, IDLE_FLOOR,
                                            observed, 0.0, 0.2,
                                            0.0, 0.0, observed,
                                            0.0, 0.0, 0.0));
    }

    @Test
    public void idleShrinkBelowFloorOnlyByFullSteps() {
        double observed = (int) (IDLE_FLOOR * 2 * 0.1); // low but window above floor
        int current = IDLE_FLOOR * 2;
        assertEquals(IDLE_FLOOR + STEP,
                     Tuner.sendWindowTarget(current, MIN, MAX, STEP, IDLE_FLOOR,
                                            observed, 0.0, 0.2,
                                            0.0, 0.0, observed,
                                            0.0, 0.0, 0.0));
    }

    @Test
    public void collapsedCwinDoesNotIdleShrink() {
        double observed = 4000.0; // at the window a collapsed peer is left with
        assertEquals(BASE,
                     Tuner.sendWindowTarget(BASE, MIN, MAX, STEP, IDLE_FLOOR,
                                            (int) (BASE * 0.1), 0.0, 0.2,
                                            0.0, 0.0, observed,
                                            0.0, 0.0, 0.0));
    }

    // ----- clean-path pre-ramp -----

    @Test
    public void cleanPathClimbsOnModerateUsage() {
        // a healthy, non-idle window climbs at 3x step toward the ceiling so a
        // fast pipe is never capped by the transport window
        assertEquals(BASE + STEP * 3, target(BASE, BASE * 0.5));
    }

    @Test
    public void noDataPreRamps() {
        // NaN observed = no usage stats yet; not provably low usage, so the
        // window pre-ramps at 3x step toward the ceiling while quiet
        assertEquals(BASE + STEP * 3, target(BASE, Double.NaN));
    }

    @Test
    public void cleanPathClimbsClampsAtMax() {
        assertEquals(MAX, target(MAX - STEP, (MAX - STEP) * 0.5));
    }

    @Test
    public void lowUsageShrinksNotClimbs() {
        // low usage with live stats gates the clean-path pre-ramp; the shrink
        // branch governs instead (one step down, floored at idleFloor)
        assertEquals(Math.max(IDLE_FLOOR, BASE - STEP),
                     target(BASE, BASE * 0.1));
    }

    // ----- stale-ratchet recovery -----

    @Test
    public void belowFloorRecoversToIdleFloor() {
        // the frozen 64KB ratchet (or any persisted value below the floor)
        // climbs back up even while idle — it is not a legitimate steady state
        assertEquals(IDLE_FLOOR,
                     Tuner.sendWindowTarget(MIN, MIN, MAX, STEP, IDLE_FLOOR,
                                            MIN * 0.2, 0.0, 0.2,
                                            0.0, 0.0, MIN * 0.2,
                                            0.0, 0.0, 0.0));
    }

    @Test
    public void belowFloorRecoverySuppressedByMemPressure() {
        // recovery needs CPU and memory headroom; under memory pressure the
        // window stays put (the memory-critical shrink handles it)
        assertEquals(MIN,
                     Tuner.sendWindowTarget(MIN, MIN, MAX, STEP, IDLE_FLOOR,
                                            MIN * 0.2, 0.0, 0.8,
                                            0.0, 0.0, MIN * 0.2,
                                            0.0, 0.0, 0.0));
    }

    @Test
    public void belowFloorRecoverySuppressedByCpuPressure() {
        assertEquals(MIN,
                     Tuner.sendWindowTarget(MIN, MIN, MAX, STEP, IDLE_FLOOR,
                                            MIN * 0.2, 15.0, 0.2,
                                            0.0, 0.0, MIN * 0.2,
                                            0.0, 0.0, 0.0));
    }
}
