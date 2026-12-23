package net.i2p.router.tunnel.pool;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;
import static org.mockito.Mockito.mock;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.EnumMap;
import java.util.List;
import java.util.Map;

import org.junit.Assume;
import org.junit.BeforeClass;
import org.junit.Test;

import net.i2p.data.Hash;
import net.i2p.router.RouterContext;
import net.i2p.router.RouterTestHelper;
import net.i2p.router.TunnelInfo;
import net.i2p.router.TunnelPoolSettings;
import net.i2p.router.TunnelTestStatus;

/**
 * <p>Tests the last tier of the LeaseSet top-up: the tunnels a short pool is holding
 * mid-test.
 *
 * <p>A pool whose LeaseSet came out short fills it from tunnels it holds but did not
 * offer - tunnels that provably carried inbound traffic first, whatever their test
 * status, then never-tested ones, and since this change, tunnels whose test round
 * was started and then excused without an answer.
 * The last tier closes a state a short pool cannot leave on its own: {@code TestJob}
 * flips a tunnel to TESTING before it looks for the partner leg, and when that leg is
 * missing it defers the round without resetting the status. The collection pass
 * withholds TESTING whenever the pool holds one GOOD tunnel, and unless the tunnel is
 * carrying verified data at that moment, both earlier tiers refuse the status too.
 * So the tunnel is never tested, never advertised, and the set stays short behind
 * tunnels that exist. Over 7 minutes of a live
 * router's log, 10 test rounds deferred on an unusable partner leg and 5 first tests
 * were denied by the pool budget, while pools reported short sets carrying
 * {@code Not GOOD} tunnels they never offered.
 *
 * <p>TESTING is admitted because it is not a result against the tunnel. FAILING,
 * TOO_SLOW, OVER_BUDGET and a hard failure stay withheld, and so does a tunnel whose
 * lease gateway we hold no session to or that expires inside the propagation
 * deadline.
 *
 * @since 0.9.72+
 */
public class TunnelPoolTestingLeaseTest {

    /**
     * <p>JUnit fixture object; every test drives a pool built per call, so the
     * instance itself carries no state.
     */
    public TunnelPoolTestingLeaseTest() {
    }

    /** <p>Shared router context for the pools and tunnels this test builds. */
    private static RouterContext _ctx;

    /** <p>One minute in milliseconds, for the tunnel lifetimes below. */
    private static final long MINUTE = 60 * 1000L;

    /** <p>Propagation deadline used throughout - a tunnel must outlive this to be advertised. */
    private static final long EXPIRE_AFTER = 5 * MINUTE;

    /**
     * <p>Builds the router context every test in this class reads.
     */
    @BeforeClass
    public static void setUp() {
        _ctx = RouterTestHelper.newContext();
    }

    /**
     * <p>A client inbound pool wanting the given number of LeaseSet leases.
     *
     * @param quantity the LeaseSet target, i.e. the pool's configured quantity
     * @return a pool over the shared context, or null when no context is available
     */
    private static TunnelPool pool(int quantity) {
        Assume.assumeTrue("No RouterContext available", _ctx != null);
        TunnelPoolSettings settings = new TunnelPoolSettings(true);
        settings.setQuantity(quantity);
        return new TunnelPool(_ctx, mock(TunnelPoolManager.class), settings,
                              mock(TunnelPeerSelector.class));
    }

    /**
     * <p>An inbound tunnel with a distinct lease identity and a comfortable lifetime.
     *
     * @param receiveTunnelId the receive tunnel id of the single hop, the value a
     *                        lease carries and the top-up dedupes on
     * @param gatewayOrdinal the ordinal its gateway hash is built from
     * @param expiresInMs how far ahead the tunnel expires, from the current clock
     * @return a one-hop inbound config, UNTESTED until the caller says otherwise
     */
    private static PooledTunnelCreatorConfig tunnel(long receiveTunnelId, int gatewayOrdinal,
                                                    long expiresInMs) {
        PooledTunnelCreatorConfig cfg =
            new PooledTunnelCreatorConfig(_ctx, 1, true, null, pool(3));
        cfg.getConfig(0).setReceiveTunnelId(receiveTunnelId);
        cfg.setPeer(0, hash(gatewayOrdinal));
        cfg.setExpiration(_ctx.clock().now() + expiresInMs);
        return cfg;
    }

    /**
     * <p>A gateway hash built from an ordinal, so each fixture tunnel is distinct.
     *
     * @param ordinal written into the hash's first four bytes, big-endian
     * @return a hash whose first four bytes are the ordinal and the rest zero
     */
    private static Hash hash(int ordinal) {
        byte[] data = new byte[Hash.HASH_LENGTH];
        data[0] = (byte) (ordinal >>> 24);
        data[1] = (byte) (ordinal >>> 16);
        data[2] = (byte) (ordinal >>> 8);
        data[3] = (byte) ordinal;
        return Hash.create(data);
    }

    /**
     * <p>A tunnel that has just passed a test.
     *
     * @param cfg the fixture tunnel to promote, modified in place
     * @return the same config, now GOOD
     */
    private static PooledTunnelCreatorConfig good(PooledTunnelCreatorConfig cfg) {
        cfg.testSuccessful(120);
        return cfg;
    }

    /**
     * <p>A tunnel whose test round started and never answered - the state a deferred
     * round leaves behind, and the only one this tier admits.
     *
     * @param cfg the fixture tunnel to mark, modified in place
     * @return the same config, now TESTING
     */
    private static PooledTunnelCreatorConfig midTest(PooledTunnelCreatorConfig cfg) {
        cfg.setTestStarted();
        return cfg;
    }

    /**
     * <p>A tunnel with verified inbound delivery inside the proof window - the
     * evidence that puts a mid-test tunnel in the first tier, ahead of one that
     * has never carried a byte.
     *
     * @param cfg the fixture tunnel to mark, modified in place
     * @return the same config, carrying fresh verified traffic
     */
    private static PooledTunnelCreatorConfig trafficProven(PooledTunnelCreatorConfig cfg) {
        cfg.recordRealTraffic();
        cfg.incrementVerifiedBytesTransferred(1024);
        return cfg;
    }

    /**
     * <p>The rejection tally a collection pass would hold for the tunnels it withheld.
     *
     * @param notGood how many tunnels were turned away for a non-GOOD test status
     * @return a fresh tally, never null
     */
    private static Map<TunnelPool.LeaseRejection, Integer> tally(int notGood) {
        Map<TunnelPool.LeaseRejection, Integer> rv = new EnumMap<>(TunnelPool.LeaseRejection.class);
        if (notGood > 0) {rv.put(TunnelPool.LeaseRejection.NOT_GOOD, Integer.valueOf(notGood));}
        return rv;
    }

    /**
     * <p>The receive tunnel ids of a list, for membership assertions.
     *
     * @param tunnels the tunnels to read ids from
     * @return one id per tunnel, in the same order, never null
     */
    private static List<Long> idsOf(List<TunnelInfo> tunnels) {
        List<Long> rv = new ArrayList<>(tunnels.size());
        for (TunnelInfo t : tunnels) {
            rv.add(Long.valueOf(t.getReceiveTunnelId(0).getTunnelId()));
        }
        return rv;
    }

    // ---- the third tier ----

    /**
     * <p>A pool with one GOOD tunnel and one mid-test replacement must advertise both,
     * not the one lease it offered.
     *
     * <p>This is the live shape: a target of 3, one GOOD tunnel, a replacement held
     * TESTING because its test round keeps deferring for want of a partner leg, and a
     * destination advertised through a single lease.
     */
    @Test
    public void aShortSetIsCompletedWithMidTestTunnels() {
        PooledTunnelCreatorConfig good = good(tunnel(1000, 1, 60 * MINUTE));
        PooledTunnelCreatorConfig testing = midTest(tunnel(1001, 2, 60 * MINUTE));
        List<TunnelInfo> held = new ArrayList<>();
        held.add(good);
        held.add(testing);
        List<TunnelInfo> rv = pool(3).topUpLeaseTunnels(Arrays.asList(good), held,
                                                        _ctx.clock().now() + EXPIRE_AFTER, 3,
                                                        true, tally(1));
        assertEquals("a mid-test tunnel was withheld from a short set", 2, rv.size());
        assertTrue(idsOf(rv).contains(Long.valueOf(1001)));
    }

    /**
     * <p>A never-tested tunnel is a build with nothing recorded against it, so it goes
     * in before a mid-test one when only one lease is left to fill.
     */
    @Test
    public void untestedTunnelsAreOfferedBeforeMidTestOnes() {
        PooledTunnelCreatorConfig good = good(tunnel(1000, 1, 60 * MINUTE));
        PooledTunnelCreatorConfig untested = tunnel(1001, 2, 60 * MINUTE);
        PooledTunnelCreatorConfig testing = midTest(tunnel(1002, 3, 60 * MINUTE));
        List<TunnelInfo> held = new ArrayList<>();
        held.add(testing);
        held.add(untested);
        List<TunnelInfo> rv = pool(2).topUpLeaseTunnels(Arrays.asList(good), held,
                                                        _ctx.clock().now() + EXPIRE_AFTER, 2,
                                                        true, tally(2));
        assertEquals(2, rv.size());
        assertTrue("the mid-test tunnel took the last lease ahead of an untested one",
                   idsOf(rv).contains(Long.valueOf(1001)));
        assertFalse(idsOf(rv).contains(Long.valueOf(1002)));
    }

    /**
     * <p>A mid-test tunnel that is delivering verified data goes in ahead of a
     * never-tested one, because delivery is evidence and an untested tunnel is the
     * absence of it. Without this the proven tunnel is ranked by its status alone
     * and lands in the last tier, behind tunnels that have never carried a byte.
     */
    @Test
    public void aProvenMidTestTunnelOutranksAnUntestedOne() {
        PooledTunnelCreatorConfig good = good(tunnel(1000, 1, 60 * MINUTE));
        PooledTunnelCreatorConfig untested = tunnel(1001, 2, 60 * MINUTE);
        PooledTunnelCreatorConfig proven = trafficProven(midTest(tunnel(1002, 3, 60 * MINUTE)));
        List<TunnelInfo> held = new ArrayList<>();
        held.add(untested);
        held.add(proven);
        List<TunnelInfo> rv = pool(2).topUpLeaseTunnels(Arrays.asList(good), held,
                                                        _ctx.clock().now() + EXPIRE_AFTER, 2,
                                                        true, tally(2));
        assertEquals(2, rv.size());
        assertTrue("the never-tested tunnel took the last lease ahead of a tunnel " +
                   "carrying verified data", idsOf(rv).contains(Long.valueOf(1002)));
        assertFalse(idsOf(rv).contains(Long.valueOf(1001)));
    }

    /**
     * <p>The tier fills the set to its target and no further, whatever it is holding.
     */
    @Test
    public void theTopUpNeverExceedsTheLeaseSetTarget() {
        PooledTunnelCreatorConfig good = good(tunnel(1000, 1, 60 * MINUTE));
        List<TunnelInfo> held = new ArrayList<>();
        held.add(midTest(tunnel(1001, 2, 60 * MINUTE)));
        held.add(midTest(tunnel(1002, 3, 60 * MINUTE)));
        held.add(midTest(tunnel(1003, 4, 60 * MINUTE)));
        List<TunnelInfo> rv = pool(2).topUpLeaseTunnels(Arrays.asList(good), held,
                                                        _ctx.clock().now() + EXPIRE_AFTER, 2,
                                                        true, tally(3));
        assertEquals("the set was topped up past its target", 2, rv.size());
    }

    /**
     * <p>A result against the tunnel keeps it out of this tier: TESTING says a round
     * is in flight or was excused, FAILING, TOO_SLOW and OVER_BUDGET say what the
     * round found, and a hard failure is its own status. A lease that lapses before
     * the set propagates is refused whatever its status.
     */
    @Test
    public void aRecordedResultIsNeverPromotedByTheMidTestTier() {
        PooledTunnelCreatorConfig failing = midTest(tunnel(1001, 2, 60 * MINUTE));
        failing.setTestFailing();
        PooledTunnelCreatorConfig tooSlow = midTest(tunnel(1002, 3, 60 * MINUTE));
        tooSlow.setTestTooSlow();
        PooledTunnelCreatorConfig overBudget = midTest(tunnel(1003, 4, 60 * MINUTE));
        overBudget.setTestOverBudget();
        PooledTunnelCreatorConfig broken = midTest(tunnel(1004, 5, 60 * MINUTE));
        broken.tunnelFailedCompletely();
        PooledTunnelCreatorConfig lapsing = midTest(tunnel(1005, 6, EXPIRE_AFTER / 2));
        List<TunnelInfo> held = new ArrayList<>();
        held.addAll(Arrays.asList(failing, tooSlow, overBudget, broken, lapsing));
        PooledTunnelCreatorConfig good = good(tunnel(1000, 1, 60 * MINUTE));
        List<TunnelInfo> rv = pool(3).topUpLeaseTunnels(Arrays.asList(good), held,
                                                        _ctx.clock().now() + EXPIRE_AFTER,
                                                        3, true, tally(5));
        assertEquals("a tunnel with a recorded result was advertised", 1, rv.size());
    }

    /**
     * <p>A tunnel with no transport session to its local hop carries a lease nothing
     * can arrive through, so the mid-test tier refuses it - the same rule the
     * untested tier applies.
     */
    @Test
    public void aTunnelWithNoSessionToItsGatewayIsNotPromoted() {
        PooledTunnelCreatorConfig good = good(tunnel(1000, 1, 60 * MINUTE));
        PooledTunnelCreatorConfig orphan = midTest(tunnel(1001, 2, 60 * MINUTE));
        orphan.setLocalHopMissingSince(_ctx.clock().now() - 5 * MINUTE);
        List<TunnelInfo> held = new ArrayList<>();
        held.add(orphan);
        List<TunnelInfo> rv = pool(3).topUpLeaseTunnels(Arrays.asList(good), held,
                                                        _ctx.clock().now() + EXPIRE_AFTER, 3,
                                                        true, tally(1));
        assertEquals("a lease with no session behind it was advertised", 1, rv.size());
    }

    /**
     * <p>A mid-test tunnel already in the offered list is not counted twice, so the
     * arithmetic of the top-up counts distinct tunnels, which is what the target means.
     */
    @Test
    public void aTunnelAlreadyOfferedIsNotCountedTwice() {
        PooledTunnelCreatorConfig testing = midTest(tunnel(1001, 2, 60 * MINUTE));
        List<TunnelInfo> held = new ArrayList<>();
        held.add(testing);
        List<TunnelInfo> rv = pool(3).topUpLeaseTunnels(Arrays.asList(testing), held,
                                                        _ctx.clock().now() + EXPIRE_AFTER, 3,
                                                        false, tally(1));
        assertEquals("the same tunnel was offered twice", 1, rv.size());
    }

    /**
     * <p>Publishing a withheld tunnel has to take it back out of the shortfall tally,
     * or the shortfall line reports the same tunnel twice - once inside "Have N" and
     * once under the reason that turned it away.
     */
    @Test
    public void theShortfallTallyIsCorrectedForMidTestTunnels() {
        PooledTunnelCreatorConfig good = good(tunnel(1000, 1, 60 * MINUTE));
        PooledTunnelCreatorConfig testing = midTest(tunnel(1001, 2, 60 * MINUTE));
        List<TunnelInfo> held = new ArrayList<>();
        held.add(good);
        held.add(testing);
        Map<TunnelPool.LeaseRejection, Integer> rejected = tally(1);
        pool(2).topUpLeaseTunnels(Arrays.asList(good), held, _ctx.clock().now() + EXPIRE_AFTER,
                                  2, true, rejected);
        Integer left = rejected.get(TunnelPool.LeaseRejection.NOT_GOOD);
        assertTrue("the tally still charges the set for a tunnel it published: " + left,
                   left == null || left.intValue() == 0);
    }

    // ---- the eligibility predicate ----

    /**
     * <p>Only TESTING qualifies: GOOD tunnels were never withheld, UNTESTED tunnels
     * belong to the tier above this one, and every recorded result stays out.
     */
    @Test
    public void onlyMidTestTunnelsQualify() {
        long now = _ctx.clock().now();
        long far = now + 60 * MINUTE + 1;
        long deadline = now + EXPIRE_AFTER;
        PooledTunnelCreatorConfig good = good(tunnel(1000, 1, 60 * MINUTE));
        PooledTunnelCreatorConfig untested = tunnel(1001, 2, 60 * MINUTE);
        PooledTunnelCreatorConfig testing = midTest(tunnel(1002, 3, 60 * MINUTE));
        PooledTunnelCreatorConfig failing = midTest(tunnel(1003, 4, 60 * MINUTE));
        failing.setTestFailing();
        for (PooledTunnelCreatorConfig cfg : Arrays.asList(good, untested, testing, failing)) {
            cfg.setExpiration(far);
        }
        assertFalse(TunnelPool.isTestingTopUpCandidate(good, deadline, now));
        assertFalse(TunnelPool.isTestingTopUpCandidate(untested, deadline, now));
        assertTrue(TunnelPool.isTestingTopUpCandidate(testing, deadline, now));
        assertFalse(TunnelPool.isTestingTopUpCandidate(failing, deadline, now));
        assertEquals(TunnelTestStatus.TESTING, testing.getTestStatus());
    }

    /**
     * <p>The boundary of the tier: a mid-test tunnel expiring exactly on the
     * propagation deadline cannot be advertised, one past it can.
     */
    @Test
    public void theDeadlineBoundaryIsExclusive() {
        long now = _ctx.clock().now();
        PooledTunnelCreatorConfig onDeadline = midTest(tunnel(1000, 1, EXPIRE_AFTER));
        onDeadline.setExpiration(now + EXPIRE_AFTER);
        PooledTunnelCreatorConfig pastDeadline = midTest(tunnel(1001, 2, EXPIRE_AFTER + 1));
        pastDeadline.setExpiration(now + EXPIRE_AFTER + 1);
        assertFalse(TunnelPool.isTestingTopUpCandidate(onDeadline, now + EXPIRE_AFTER, now));
        assertTrue(TunnelPool.isTestingTopUpCandidate(pastDeadline, now + EXPIRE_AFTER, now));
    }
}
