package net.i2p.router.tunnel.pool;

import static org.junit.Assert.*;
import static org.mockito.Mockito.*;

import java.lang.reflect.Field;
import java.util.concurrent.ConcurrentHashMap;

import org.junit.Assume;
import org.junit.BeforeClass;
import org.junit.Test;

import net.i2p.data.Hash;
import net.i2p.router.RouterContext;
import net.i2p.router.RouterTestHelper;
import net.i2p.router.peermanager.PeerProfile;

/**
 * <p>How many first-hop failures set a peer aside, scaled by what its build record
 * already says. The Tuner's threshold is one number for every peer, so the
 * router re-learns the same lesson about a peer on every pass while the lifetime
 * record that already says so sits unread in the profile.
 *
 * @since 0.9.72+
 */
public class BuildExecutorStrikeThresholdTest {

    /** <p>Shared context for the cases that drive the live gate. */
    private static RouterContext _ctx;

    /**
     * <p>Holds no state of its own; the executor is built inside each case so no
     * failure history carries between them.
     */
    public BuildExecutorStrikeThresholdTest() {
    }

    /**
     * <p>Build the shared context once for the class. It is null when the test
     * environment cannot create one, which those cases treat as a skip.
     */
    @BeforeClass
    public static void setUp() {
        _ctx = RouterTestHelper.newContext();
    }

    /**
     * <p>A distinct peer hash, made unique among this class's hops by its first byte.
     *
     * @param b the first byte of the hash
     * @return a 32-byte hash starting with {@code b}
     */
    private static Hash hop(byte b) {
        Hash rv = new Hash(new byte[32]);
        rv.getData()[0] = b;
        return rv;
    }

    /**
     * <p>The executor's private first-hop failure history.
     *
     * @param exec the executor whose private {@code _firstHopFailureHistory} is read
     * @return the live map, so a case can seed a peer or read what was recorded
     * @throws Exception on reflection failure if the field is gone or unreachable
     */
    @SuppressWarnings("unchecked")
    private static ConcurrentHashMap<Hash, long[]> failureHistory(BuildExecutor exec) throws Exception {
        Field f = BuildExecutor.class.getDeclaredField("_firstHopFailureHistory");
        f.setAccessible(true);
        return (ConcurrentHashMap<Hash, long[]>) f.get(exec);
    }

    // ---------- the decision ----------

    /** <p>A peer with no build record keeps the configured bar - the strikes are how it is learned. */
    @Test
    public void testUnknownPeerKeepsConfiguredThreshold() {
        assertEquals(7, BuildExecutor.firstHopStrikeThreshold(0.0, 0, 7));
        assertEquals(3, BuildExecutor.firstHopStrikeThreshold(0.0, 0, 3));
        // a score with no sample behind it is still no record
        assertEquals(7, BuildExecutor.firstHopStrikeThreshold(0.9, 0, 7));
    }

    /** <p>A record that says the peer does not answer needs two strikes, not seven. */
    @Test
    public void testPoorRecordIsSetAsideSooner() {
        int bar = BuildExecutor.POOR_RECORD_FIRST_HOP_STRIKES;
        assertEquals(bar, BuildExecutor.firstHopStrikeThreshold(0.0, 40, 7));
        assertEquals(bar, BuildExecutor.firstHopStrikeThreshold(0.29, 10, 7));
        assertTrue(bar < 7);
    }

    /** <p>A peer that answers most of its asks gets more rope - one bad minute is the network. */
    @Test
    public void testProvenRecordGetsExtraRope() {
        int configured = 7;
        int scaled = BuildExecutor.firstHopStrikeThreshold(0.64, 200, configured);
        assertEquals(configured + BuildExecutor.PROVEN_RECORD_EXTRA_STRIKES, scaled);
        assertTrue(scaled > configured);
    }

    /**
     * <p>The proven floor is the seam: a record just under it is treated as poor,
     * just over it as proven.
     */
    @Test
    public void testThresholdFollowsTheProvenFloor() {
        double floor = TunnelPeerSelector.PROVEN_ANSWER_SCORE_FLOOR;
        assertEquals(BuildExecutor.POOR_RECORD_FIRST_HOP_STRIKES,
                     BuildExecutor.firstHopStrikeThreshold(floor - 0.001, 30, 7));
        assertEquals(7 + BuildExecutor.PROVEN_RECORD_EXTRA_STRIKES,
                     BuildExecutor.firstHopStrikeThreshold(floor, 30, 7));
    }

    /**
     * <p>Scaling never raises the bar an operator set: a Tuner threshold of 1 stays
     * 1 for a poor record, and never falls below 1 for an unknown peer.
     */
    @Test
    public void testNeverBelowTheConfiguredBarForPoorPeers() {
        assertEquals(1, BuildExecutor.firstHopStrikeThreshold(0.0, 9, 1));
        assertEquals(1, BuildExecutor.firstHopStrikeThreshold(0.0, 9, 0));
        assertEquals(1, BuildExecutor.firstHopStrikeThreshold(0.0, 0, 0));
    }

    // ---------- the live gate ----------

    /**
     * <p>A peer whose record says it does not answer builds is held out of the
     * candidate set after two failures instead of seven - the lesson stops being
     * re-learned every pass.
     *
     * @throws Exception on reflection failure seeding the failure history
     */
    @Test
    public void testPoorRecordPeerHeldAfterTwoFailures() throws Exception {
        Assume.assumeTrue("No RouterContext available", _ctx != null);
        Hash peer = hop((byte) 61);
        BuildExecutor exec = executorWithRecord(peer, 0.0, 40);
        long now = _ctx.clock().now();
        failureHistory(exec).put(peer, new long[] {BuildExecutor.POOR_RECORD_FIRST_HOP_STRIKES, now});
        assertTrue("two failures are enough for a peer the record already distrusts",
                   exec.hasRecentlyFailedAsFirstHop(peer));
    }

    /**
     * <p>The same failures do not set aside a peer whose record proves it answers
     * builds - a bad minute against a hundred good asks is the network's fault -
     * and it is held once it passes the scaled bar.
     *
     * @throws Exception on reflection failure seeding the failure history
     */
    @Test
    public void testProvenRecordPeerSurvivesTheSameFailures() throws Exception {
        Assume.assumeTrue("No RouterContext available", _ctx != null);
        Hash peer = hop((byte) 62);
        BuildExecutor exec = executorWithRecord(peer, 0.64, 200);
        long now = _ctx.clock().now();
        int configured = BuildExecutor.getFirstHopFailureThreshold();
        failureHistory(exec).put(peer, new long[] {configured, now});
        assertFalse("the configured bar alone must not cut off a peer with a good record",
                    exec.hasRecentlyFailedAsFirstHop(peer));
        failureHistory(exec).put(peer, new long[] {
                configured + BuildExecutor.PROVEN_RECORD_EXTRA_STRIKES, now});
        assertTrue("and it is held once it passes the scaled bar",
                   exec.hasRecentlyFailedAsFirstHop(peer));
    }

    /**
     * <p>An executor whose context reports the given build record for one peer.
     * The profile is a mock because a bare test context creates none: the profile
     * organizer will not open a record for a peer with no RouterInfo.
     *
     * @param peer the peer the record belongs to
     * @param score confidence-adjusted share of build requests answered
     * @param samples build outcomes on record
     * @return an executor over the shared context, with the profile in place
     */
    private static BuildExecutor executorWithRecord(Hash peer, double score, int samples) {
        RouterContext ctx = org.mockito.Mockito.spy(_ctx);
        net.i2p.router.peermanager.ProfileOrganizer po =
            mock(net.i2p.router.peermanager.ProfileOrganizer.class);
        PeerProfile prof = mock(PeerProfile.class);
        when(prof.getBuildAnswerScore()).thenReturn(score);
        when(prof.getBuildSampleCount()).thenReturn(samples);
        when(po.getProfile(peer)).thenReturn(prof);
        doReturn(po).when(ctx).profileOrganizer();
        return new BuildExecutor(ctx, mock(TunnelPoolManager.class), mock(GhostPeerManager.class));
    }
}
