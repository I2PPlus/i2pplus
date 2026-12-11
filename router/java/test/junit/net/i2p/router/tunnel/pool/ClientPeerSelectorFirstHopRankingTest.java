package net.i2p.router.tunnel.pool;

import static org.junit.Assert.*;
import static org.mockito.Mockito.*;

import java.util.Arrays;
import java.util.HashMap;
import java.util.Map;

import org.junit.Test;

import net.i2p.I2PAppContext;
import net.i2p.data.Hash;
import net.i2p.router.RouterContext;
import net.i2p.router.peermanager.TunnelHistory;
import net.i2p.stat.RateConstants;
import net.i2p.stat.RateStat;
import net.i2p.stat.StatManager;

/**
 * <p>Ordering the first-hop candidate batch by what the peer's build record says,
 * and the budget that keeps probing peers with no record at all.
 *
 * @since 0.9.72+
 */
public class ClientPeerSelectorFirstHopRankingTest {

    /** <p>A Hash must be exactly 32 bytes. */
    private static final int HASH_BYTES = 32;

    private static final Hash UNKNOWN = hash("peer-unknown");
    private static final Hash PROVEN = hash("peer-proven");
    private static final Hash LUCKY = hash("peer-lucky");
    private static final Hash POOR = hash("peer-poor");

    /**
     * <p>A distinct peer identity for the batch.
     *
     * @param name label, padded into the 32 bytes a Hash requires
     * @return a distinct peer identity carrying the label's bytes
     */
    private static Hash hash(String name) {
        byte[] data = new byte[HASH_BYTES];
        byte[] label = name.getBytes();
        System.arraycopy(label, 0, data, 0, Math.min(label.length, data.length));
        return new Hash(data);
    }

    /**
     * <p>A build record with the given score and sample size.
     *
     * @param score confidence-adjusted share of build requests answered
     * @param samples build outcomes recorded for the peer, 0 for no record
     * @return a mock history answering only what the ranking reads
     */
    private static TunnelHistory history(double score, int samples) {
        TunnelHistory th = mock(TunnelHistory.class);
        when(th.getAnswerScore()).thenReturn(score);
        when(th.getBuildSampleCount()).thenReturn(samples);
        return th;
    }

    /**
     * <p>The build records behind a candidate batch. A peer left out has no profile
     * at all, which must rank the same as a peer with no build record.
     *
     * @param pairs alternating peer and build record; a null record leaves the
     *              peer out of the map
     * @return peer to build record, never null
     */
    private static Map<Hash, TunnelHistory> records(Object... pairs) {
        Map<Hash, TunnelHistory> m = new HashMap<>(8);
        for (int i = 0; i < pairs.length; i += 2) {
            TunnelHistory th = (TunnelHistory) pairs[i + 1];
            if (th != null) {m.put((Hash) pairs[i], th);}
        }
        return m;
    }

    /**
     * <p>The defect: the loop took the head of the batch, so a peer with a strong
     * record behind it lost to whatever the tier happened to return first.
     */
    @Test
    public void testBestRecordWinsOverBatchOrder() {
        Map<Hash, TunnelHistory> m = records(UNKNOWN, history(0.0, 0), PROVEN, history(0.53, 3),
                                             LUCKY, history(0.27, 1), POOR, history(0.05, 20));
        Hash pick = ClientPeerSelector.nextFirstHopCandidate(
                Arrays.asList(UNKNOWN, LUCKY, POOR, PROVEN), m, false);
        assertEquals(PROVEN, pick);
    }

    /** <p>A peer we have never asked is not preferred on a normal pass - it is a guess. */
    @Test
    public void testUnknownDoesNotBeatARecord() {
        Map<Hash, TunnelHistory> m = records(UNKNOWN, history(0.0, 0), PROVEN, history(0.42, 2));
        Hash pick = ClientPeerSelector.nextFirstHopCandidate(
                Arrays.asList(UNKNOWN, PROVEN), m, false);
        assertEquals(PROVEN, pick);
    }

    /**
     * <p>Equal evidence, equal say: ties keep the batch's own order so the choice
     * still varies across passes instead of pinning to one peer.
     */
    @Test
    public void testTiesKeepBatchOrder() {
        Map<Hash, TunnelHistory> m = records(LUCKY, history(0.30, 4), POOR, history(0.30, 4));
        Hash pick = ClientPeerSelector.nextFirstHopCandidate(Arrays.asList(LUCKY, POOR), m, false);
        assertEquals(LUCKY, pick);
        Hash other = ClientPeerSelector.nextFirstHopCandidate(Arrays.asList(POOR, LUCKY), m, false);
        assertEquals(POOR, other);
    }

    /** <p>A candidate with no profile at all ranks as unknown, not as an error. */
    @Test
    public void testMissingProfileRanksAsUnknown() {
        Map<Hash, TunnelHistory> m = records(PROVEN, history(0.42, 2));
        Hash pick = ClientPeerSelector.nextFirstHopCandidate(Arrays.asList(UNKNOWN, PROVEN), m, false);
        assertEquals(PROVEN, pick);
    }

    /** <p>On a probe pass the peer with no record goes first - that ask buys information. */
    @Test
    public void testProbePicksAnUnknown() {
        Map<Hash, TunnelHistory> m = records(UNKNOWN, history(0.0, 0), PROVEN, history(0.53, 3),
                                             LUCKY, history(0.44, 10));
        Hash pick = ClientPeerSelector.nextFirstHopCandidate(
                Arrays.asList(PROVEN, LUCKY, UNKNOWN), m, true);
        assertEquals(UNKNOWN, pick);
    }

    /** <p>A record of zero outcomes is unknown even when a history object exists. */
    @Test
    public void testProbeTreatsEmptyRecordAsUnknown() {
        Map<Hash, TunnelHistory> m = records(UNKNOWN, history(0.0, 0), PROVEN, history(0.53, 3));
        Hash pick = ClientPeerSelector.nextFirstHopCandidate(Arrays.asList(UNKNOWN, PROVEN), m, true);
        assertEquals(UNKNOWN, pick);
    }

    /**
     * <p>A probe is not a lottery: when every candidate already has a record, the
     * probe pass falls back to the best record rather than the worst.
     */
    @Test
    public void testProbeFallsBackToBestRecord() {
        Map<Hash, TunnelHistory> m = records(PROVEN, history(0.53, 3), LUCKY, history(0.27, 1),
                                             POOR, history(0.05, 20));
        Hash pick = ClientPeerSelector.nextFirstHopCandidate(Arrays.asList(POOR, LUCKY, PROVEN), m, true);
        assertEquals(PROVEN, pick);
    }

    /** <p>An empty batch yields no candidate rather than a null-pointer surprise. */
    @Test
    public void testEmptyBatch() {
        assertNull(ClientPeerSelector.nextFirstHopCandidate(Arrays.<Hash>asList(),
                                                           new HashMap<Hash, TunnelHistory>(), false));
    }

    // ---------- probe budget ----------

    /** <p>One selection in {@code FIRST_HOP_PROBE_EVERY} probes, and only when healthy. */
    @Test
    public void testProbeCadence() {
        int every = ClientPeerSelector.FIRST_HOP_PROBE_EVERY;
        assertTrue(ClientPeerSelector.shouldProbeFirstHop(every, 0.7, 4));
        assertTrue(ClientPeerSelector.shouldProbeFirstHop(2 * every, 0.7, 4));
        assertFalse(ClientPeerSelector.shouldProbeFirstHop(every - 1, 0.7, 4));
        assertFalse(ClientPeerSelector.shouldProbeFirstHop(every + 1, 0.7, 4));
    }

    /** <p>Under stress the marginal build is worth more to the pool than to the records. */
    @Test
    public void testNoProbeUnderStress() {
        int every = ClientPeerSelector.FIRST_HOP_PROBE_EVERY;
        double attack = TunnelPeerSelector.ATTACK_THRESHOLD;
        assertFalse(ClientPeerSelector.shouldProbeFirstHop(every, attack, 4));
        assertFalse(ClientPeerSelector.shouldProbeFirstHop(every, attack - 0.1, 4));
        // no data yet is startup, and every peer is unknown anyway
        assertFalse(ClientPeerSelector.shouldProbeFirstHop(every, Double.NaN, 4));
    }

    /** <p>With one candidate there is nothing to reorder. */
    @Test
    public void testNoProbeWithoutChoices() {
        int every = ClientPeerSelector.FIRST_HOP_PROBE_EVERY;
        assertFalse(ClientPeerSelector.shouldProbeFirstHop(every, 0.9, 1));
        assertFalse(ClientPeerSelector.shouldProbeFirstHop(every, 0.9, 0));
    }

    // ---------- evidence stats ----------

    /**
     * <p>Both stats are registered. {@code addRateData} drops a sample whose name was
     * never created, so an unregistered stat records nothing and reads exactly
     * like a condition that never happened.
     */
    @Test
    public void testStatsAreRegistered() {
        StatManager sm = new StatManager(I2PAppContext.getGlobalContext());
        ClientPeerSelector.registerFirstHopStats(sm);
        for (String name : new String[] {ClientPeerSelector.STAT_FIRST_HOP_SCORE,
                                         ClientPeerSelector.STAT_FIRST_HOP_PROBE}) {
            RateStat rs = sm.getRate(name);
            assertNotNull("stat must be registered: " + name, rs);
            for (long period : new long[] {RateConstants.ONE_MINUTE, RateConstants.TEN_MINUTES,
                                           RateConstants.ONE_HOUR}) {
                assertNotNull("no rate at period " + period + " for " + name, rs.getRate(period));
            }
        }
    }

    /**
     * <p>What the selector writes: the chosen peer's score scaled to 0-100, a peer
     * with no record written as 0, and the probe counter only on a probe pass.
     * The stat is a mock so the assertion is on the name and value handed over -
     * whether an unregistered name is dropped is pinned by
     * {@link #testUnregisteredStatRecordsNothing()}.
     */
    @Test
    public void testEvidenceRecorded() {
        RouterContext ctx = mock(RouterContext.class);
        StatManager sm = mock(StatManager.class);
        when(ctx.statManager()).thenReturn(sm);
        ClientPeerSelector.recordFirstHopEvidence(ctx, history(0.53, 3), false);
        ClientPeerSelector.recordFirstHopEvidence(ctx, null, true);
        verify(sm).addRateData(ClientPeerSelector.STAT_FIRST_HOP_SCORE, 53L);
        verify(sm).addRateData(ClientPeerSelector.STAT_FIRST_HOP_SCORE, 0L);
        verify(sm, times(2)).addRateData(eq(ClientPeerSelector.STAT_FIRST_HOP_SCORE), anyLong());
        verify(sm, times(1)).addRateData(eq(ClientPeerSelector.STAT_FIRST_HOP_PROBE), anyLong());
    }

    /**
     * <p>The negative control: written before registration, the samples are dropped
     * and the stat reads empty forever.
     */
    @Test
    public void testUnregisteredStatRecordsNothing() {
        RouterContext ctx = mock(RouterContext.class);
        StatManager sm = new StatManager(I2PAppContext.getGlobalContext());
        when(ctx.statManager()).thenReturn(sm);
        ClientPeerSelector.recordFirstHopEvidence(ctx, history(0.53, 3), true);
        assertNull(sm.getRate(ClientPeerSelector.STAT_FIRST_HOP_SCORE));
        // registering afterwards cannot recover what was already dropped
        ClientPeerSelector.registerFirstHopStats(sm);
        RateStat late = sm.getRate(ClientPeerSelector.STAT_FIRST_HOP_SCORE);
        late.coalesceStats();
        assertEquals(0, late.getRate(RateConstants.ONE_MINUTE).getLastEventCount());
    }
}
