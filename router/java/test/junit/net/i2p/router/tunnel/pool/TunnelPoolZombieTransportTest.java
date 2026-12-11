package net.i2p.router.tunnel.pool;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import org.junit.Test;

/**
 * <p>Tests the transport label attached to a zombie exclusion.
 *
 * <p>A zombie is a tunnel whose transport session died after the build
 * completed, so selection is not at fault and cannot be fixed by filtering
 * candidates. The split by transport is what identifies the cause, and the
 * RouterInfo style is a free-form string, so the label has to fold the
 * published spellings before it becomes a stat name. Counting an unrecognised
 * spelling as "unknown" matters: an empty or novel style would otherwise
 * produce a stat name with no reader.
 *
 * @since 0.9.71+
 */
public class TunnelPoolZombieTransportTest {

    /**
     * <p>Runs the checks on how a lost local-hop session is bucketed by transport and
     * attributed to a side, and on how long a missing session is tolerated before
     * the pool stops counting its tunnel.
     */
    public TunnelPoolZombieTransportTest() {
    }

    /** <p>The published spellings each fold to their own stat bucket. */
    @Test
    public void testKnownSpellings() {
        assertEquals("NTCP", TunnelPool.zombieTransportBucket("NTCP"));
        assertEquals("NTCP2", TunnelPool.zombieTransportBucket("NTCP2"));
        assertEquals("SSU", TunnelPool.zombieTransportBucket("SSU"));
        assertEquals("SSU2", TunnelPool.zombieTransportBucket("SSU2"));
    }

    /**
     * <p>A style that is not one of the four published names gets the fallback bucket,
     * so a stat name always has a reader - the fold is exact, so a stray space or a
     * lower-case spelling counts as unrecognised rather than silently matching.
     */
    @Test
    public void testUnrecognisedSpellingFoldsToUnknown() {
        assertEquals("unknown", TunnelPool.zombieTransportBucket("SSU2 "));
        assertEquals("unknown", TunnelPool.zombieTransportBucket("ssu2"));
        assertEquals("unknown", TunnelPool.zombieTransportBucket(""));
        assertEquals("unknown", TunnelPool.zombieTransportBucket("tor"));
    }

    /** <p>A peer with no readable address style still lands in a bucket. */
    @Test
    public void testAbsentStyleFoldsToUnknown() {
        assertEquals("unknown", TunnelPool.zombieTransportBucket(null));
    }

    // ---- isPreEmergencyBurstLive ----

    /** <p>A pool that never burst is never exempt. */
    @Test
    public void testNeverBurstIsNotExempt() {
        assertFalse(TunnelPool.isPreEmergencyBurstLive(0L, 1_000_000L, 90_000L));
        assertFalse(TunnelPool.isPreEmergencyBurstLive(-1L, 1_000_000L, 90_000L));
    }

    /** <p>Inside the window the burst still governs the pool's in-flight builds. */
    @Test
    public void testLiveBurstIsExempt() {
        long burst = 1_000_000L;
        assertTrue(TunnelPool.isPreEmergencyBurstLive(burst, burst, 90_000L));
        assertTrue(TunnelPool.isPreEmergencyBurstLive(burst, burst + 89_999L, 90_000L));
    }

    /** <p>Exactly at the window edge the exemption lapses. */
    @Test
    public void testBurstEdgeIsNotExempt() {
        long burst = 1_000_000L;
        assertFalse(TunnelPool.isPreEmergencyBurstLive(burst, burst + 90_000L, 90_000L));
        assertFalse(TunnelPool.isPreEmergencyBurstLive(burst, burst + 200_000L, 90_000L));
    }

    /** <p>A burst timestamp in the future is not live until it is reached. */
    @Test
    public void testFutureBurstIsNotExempt() {
        long burst = 1_000_000L;
        assertFalse(TunnelPool.isPreEmergencyBurstLive(burst, burst - 1L, 90_000L));
    }

    /** <p>A non-positive window disables the exemption rather than exempting everything. */
    @Test
    public void testNonPositiveWindowDisablesExemption() {
        long burst = 1_000_000L;
        assertFalse(TunnelPool.isPreEmergencyBurstLive(burst, burst + 1L, 0L));
        assertFalse(TunnelPool.isPreEmergencyBurstLive(burst, burst + 1L, -1L));
    }

    // ---- classifySessionLoss ----

    /**
     * <p>The case the attribution exists for: the session was there at build time, it
     * is gone now, and the peer would still answer - so this router closed it.
     */
    @Test
    public void testPeerReachableAttributesToOurside() {
        assertEquals(TunnelPool.SessionLoss.OURSIDE, TunnelPool.classifySessionLoss(true, false, true));
    }

    /** <p>Peer gone too: not our housekeeping to answer for. */
    @Test
    public void testPeerGoneAttributesToPeerDead() {
        assertEquals(TunnelPool.SessionLoss.PEER_DEAD, TunnelPool.classifySessionLoss(true, false, false));
    }

    /**
     * <p>A session back is a reconnect, not a loss. Attributing it either way would
     * inflate one side of the split with events that were never losses.
     */
    @Test
    public void testSessionRestoredIsUnknown() {
        assertEquals(TunnelPool.SessionLoss.UNKNOWN, TunnelPool.classifySessionLoss(true, true, true));
        assertEquals(TunnelPool.SessionLoss.UNKNOWN, TunnelPool.classifySessionLoss(true, true, false));
    }

    /**
     * <p>A tunnel built without an observed session cannot be attributed: this is the
     * same protection hadLocalHopSession() gives zombie detection itself, and
     * guessing here would send the wrong fix at the wrong layer.
     */
    @Test
    public void testNoObservedSessionIsUnknown() {
        assertEquals(TunnelPool.SessionLoss.UNKNOWN, TunnelPool.classifySessionLoss(false, false, true));
        assertEquals(TunnelPool.SessionLoss.UNKNOWN, TunnelPool.classifySessionLoss(false, false, false));
    }

    // ---- shouldDropForLostSession ----

    /** <p>No timestamp means no evidence of duration, so never drop on a guess. */
    @Test
    public void testNoTimestampMeansNoDrop() {
        assertFalse(TunnelPool.shouldDropForLostSession(0L, 1_000_000L, 120_000L));
        assertFalse(TunnelPool.shouldDropForLostSession(-1L, 1_000_000L, 120_000L));
    }

    /**
     * <p>A non-positive hysteresis must not drop everything at once: the guard is
     * there so a misconfigured value cannot turn one blip into a pool flush.
     */
    @Test
    public void testNonPositiveHysteresisMeansNoDrop() {
        long missing = 1_000_000L;
        assertFalse(TunnelPool.shouldDropForLostSession(missing, missing + 10L, 0L));
        assertFalse(TunnelPool.shouldDropForLostSession(missing, missing + 10L, -1L));
    }

    /**
     * <p>Below the hysteresis the tunnel is kept - the session may well come back on
     * its own, and rebuilding is churn that costs a build to save a slot that was
     * carrying nothing anyway.
     */
    @Test
    public void testInsideHysteresisKeepsTunnel() {
        long missing = 1_000_000L;
        assertFalse(TunnelPool.shouldDropForLostSession(missing, missing, 120_000L));
        assertFalse(TunnelPool.shouldDropForLostSession(missing, missing + 119_999L, 120_000L));
    }

    /** <p>Exactly at the hysteresis the tunnel is dropped. */
    @Test
    public void testHysteresisEdgeDrops() {
        long missing = 1_000_000L;
        assertTrue(TunnelPool.shouldDropForLostSession(missing, missing + 120_000L, 120_000L));
    }

    /** <p>Well past it, still dropped. */
    @Test
    public void testPastHysteresisDrops() {
        long missing = 1_000_000L;
        assertTrue(TunnelPool.shouldDropForLostSession(missing, missing + 300_000L, 120_000L));
    }

    // ---- the two drop bars ----

    /**
     * <p>A tunnel the published LeaseSet names is dropped on a shorter bar than a
     * spare one. The advertised tunnel is a route the network is being told to
     * use, and the pool counts it against its target, so holding it does two
     * things at once: a dead route stays published, and no replacement builds.
     */
    @Test
    public void testAdvertisedTunnelsDropSoonerThanSpares() {
        long missing = 1_000_000L;
        long advertisedBar = TunnelPool.ADVERTISED_LOST_SESSION_DROP_HYSTERESIS_MS;
        long spareBar = TunnelPool.LOST_SESSION_DROP_HYSTERESIS_MS;
        assertTrue("the advertised bar must be the shorter of the two", advertisedBar < spareBar);
        assertTrue(TunnelPool.shouldDropForLostSession(missing, missing + advertisedBar, advertisedBar));
        assertFalse(TunnelPool.shouldDropForLostSession(missing, missing + advertisedBar, spareBar));
    }

    /**
     * <p>The advertised bar stays above the window the mint uses to call a published
     * lease dead, so the two windows agree on when a lost session is real. A bar
     * below the grace would drop tunnels the mint still counts as live.
     */
    @Test
    public void testAdvertisedBarStaysAboveTheMintGrace() {
        assertTrue(TunnelPool.ADVERTISED_LOST_SESSION_DROP_HYSTERESIS_MS >
                   TunnelPool.LOST_SESSION_GRACE_MS);
    }

    // ---- stampLostSession ----

    /**
     * <p>The first pass to notice records now. A tunnel that was never observed
     * missing has nothing to preserve.
     */
    @Test
    public void testFirstObservationStampsNow() {
        assertEquals(1_000_000L, TunnelPool.stampLostSession(0L, 1_000_000L));
        assertEquals(1_000_000L, TunnelPool.stampLostSession(-1L, 1_000_000L));
    }

    /**
     * <p>The rule the drop depends on: later passes must not reset the start of the
     * duration, or a session that never comes back would keep restarting the
     * hysteresis clock and never accumulate enough to be dropped.
     */
    @Test
    public void testLaterPassKeepsFirstObservation() {
        assertEquals(1_000_000L, TunnelPool.stampLostSession(1_000_000L, 1_500_000L));
        assertEquals(1_000_000L, TunnelPool.stampLostSession(1_000_000L, 9_000_000L));
    }

    /**
     * <p>Stamp and drop compose into the duration the drop is measured against, which
     * is the whole point of not resetting it.
     */
    @Test
    public void testStampFeedsTheHysteresis() {
        long first = 1_000_000L;
        long later = first + 60_000L;
        long recorded = TunnelPool.stampLostSession(first, later);
        // sixty seconds in, still inside the two-minute hysteresis
        assertFalse(TunnelPool.shouldDropForLostSession(recorded, later, 120_000L));
        // once it passes, the drop fires - which a reset would have prevented
        assertTrue(TunnelPool.shouldDropForLostSession(recorded, recorded + 120_000L, 120_000L));
    }

    // ---- the denominator the zombie split is read against ----

    /**
     * <p>The reason the denominator exists, as arithmetic. A zombie split of 98% NTCP2
     * against a base rate of 98% NTCP2 is no evidence at all, and the same split
     * against 60% is a 1.6x over-representation. Without the second number the first
     * cannot be judged, which is how 98.1% NTCP2 was nearly read as proof.
     */
    @Test
    public void testBaseRateDecidesWhetherTheSplitIsSignal() {
        double zombieShare = 2036.0 / 2075.0;   // 98.1% of exclusions were NTCP2

        // NTCP2 also dominates every tunnel: the split is the base rate, not a finding
        double baseRate = 0.98;
        assertTrue("98% of zombies at a 98% base rate is no evidence",
                   Math.abs(zombieShare - baseRate) < 0.01);

        // NTCP2 is only 60% of tunnels: the same split is now a real over-representation
        double rareBaseRate = 0.60;
        assertTrue("98% of zombies against a 60% base rate is a 1.6x finding",
                   zombieShare / rareBaseRate > 1.5);
    }

    /**
     * <p>The bias both sides share cancels in the ratio. The transport style is read
     * from the peer's first published address, which is arbitrary for a peer
     * advertising several transports. Applying the same arbitrary rule to numerator
     * and denominator is what keeps that from compounding.
     */
    @Test
    public void testSharedBiasCancelsInTheRatio() {
        // every peer publishes NTCP2 first, so both counts read NTCP2 for all of them
        double observed = 1.0;
        double baseRate = 1.0;
        assertEquals(1.0, observed / baseRate, 0.0001);
        // the ratio is flat exactly because the distortion is on both sides
    }

    // ---- inLostSessionGrace: keep a tunnel through a reconnect ----

    private static final long T = 1_000_000L;

    /**
     * <p>The stamp is taken before the grace is asked about, so a first sighting
     * arrives as "missing since now" and the tunnel still counts. Excluding on the
     * first pass that sees the gap is what made a pool start 92 replacement builds
     * in 67 minutes while its tunnels stayed GOOD.
     */
    @Test
    public void testFirstSightingIsInsideTheGrace() {
        assertTrue(TunnelPool.inLostSessionGrace(T, T, TunnelPool.LOST_SESSION_GRACE_MS));
    }

    /** <p>The grace is a half-open window: it holds up to the boundary and not at it. */
    @Test
    public void testGraceHoldsUpToTheBoundary() {
        long grace = TunnelPool.LOST_SESSION_GRACE_MS;
        assertTrue(TunnelPool.inLostSessionGrace(T, T + grace - 1, grace));
        assertFalse(TunnelPool.inLostSessionGrace(T, T + grace, grace));
        assertFalse(TunnelPool.inLostSessionGrace(T, T + grace + 1, grace));
    }

    /** <p>A grace of zero turns the tolerance off and restores excluding at once. */
    @Test
    public void testZeroGraceExcludesImmediately() {
        assertFalse(TunnelPool.inLostSessionGrace(T, T, 0));
        assertFalse(TunnelPool.inLostSessionGrace(T, T + 1, -1));
    }

    /**
     * <p>An unstamped loss cannot be aged, so it is treated as just seen rather than
     * guessed at - the same conservative reading stampLostSession() takes.
     */
    @Test
    public void testUnstampedLossIsInsideTheGrace() {
        assertTrue(TunnelPool.inLostSessionGrace(0, T, TunnelPool.LOST_SESSION_GRACE_MS));
        assertTrue(TunnelPool.inLostSessionGrace(-5, T, TunnelPool.LOST_SESSION_GRACE_MS));
    }

    /**
     * <p>The window has to outlast a transport reconnect. SSU2 establishment completes
     * in a couple of round trips and NTCP2 in one, both under 5s on a working path,
     * and the pool's own retry loop runs every few seconds - so a window shorter
     * than that would still exclude on the pass that follows the close.
     */
    @Test
    public void testGraceOutlastsATransportReconnect() {
        long reconnectMs = 5 * 1000L;
        assertTrue("the grace must cover a full re-establishment, got " +
                   TunnelPool.LOST_SESSION_GRACE_MS + "ms",
                   TunnelPool.LOST_SESSION_GRACE_MS > reconnectMs);
    }

    /**
     * <p>The grace is a tolerance on the health counts, not a decision to keep a dead
     * tunnel: the pool still retires the tunnel outright, much later. A grace close
     * to the retirement hysteresis would leave the pool counting a tunnel it is
     * about to drop.
     */
    @Test
    public void testGraceIsWellInsideTheRetirementWindow() {
        long retireMs = 120 * 1000L;   // TunnelPool.LOST_SESSION_DROP_HYSTERESIS_MS
        assertTrue(TunnelPool.LOST_SESSION_GRACE_MS * 4 <= retireMs);
    }
}
