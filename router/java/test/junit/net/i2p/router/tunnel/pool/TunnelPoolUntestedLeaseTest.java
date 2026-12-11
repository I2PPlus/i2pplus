package net.i2p.router.tunnel.pool;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;
import static org.mockito.Mockito.mock;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.EnumMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;

import org.junit.Assume;
import org.junit.BeforeClass;
import org.junit.Test;

import net.i2p.data.Hash;
import net.i2p.data.TunnelId;
import net.i2p.router.RouterContext;
import net.i2p.router.RouterTestHelper;
import net.i2p.router.TunnelInfo;
import net.i2p.router.TunnelPoolSettings;

/**
 * <p>Tests how a short LeaseSet is filled from the tunnels a client pool is holding.
 *
 * <p>The pool offers GOOD tunnels, tops the set up with UNTESTED tunnels that have
 * provably carried inbound traffic, and - since this change - tops it up a second
 * time with tunnels that are fully built and never tested at all, never past the
 * configured LeaseSet target.
 *
 * <p>The regression: the second tier cannot fire on a tunnel that has only just
 * been built, because inbound traffic arrives through a published lease and the
 * tunnel is not advertised until it has carried traffic. A pool holding one GOOD
 * tunnel and two fresh replacements therefore advertised one lease, and a
 * destination reachable through one tunnel is unreachable the moment that lease
 * rotates or expires. Over one 216-minute window of a live router's log, 143
 * LeaseSet shortfalls left 368 pool tunnels idle behind the leases published, 296
 * withheld as {@code Not GOOD}, and 109 sets went out with a single lease. The
 * same window shows an IRC client tunnel's inbound direction silent for 4 to 20
 * minutes over and over while its outbound direction kept working - the peer
 * sending into a lease nobody was behind.
 *
 * @since 0.9.72+
 */
public class TunnelPoolUntestedLeaseTest {

    /**
     * <p>JUnit fixture object; every test drives a pool built per call, so the
     * instance itself carries no state.
     */
    public TunnelPoolUntestedLeaseTest() {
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
     * <p>A tunnel with verified inbound delivery inside the proof window - the
     * evidence the first top-up tier requires and the second does not.
     *
     * @param cfg the fixture tunnel to mark, modified in place
     * @return the same config, UNTESTED and traffic-proven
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

    // ---- the second tier ----

    /**
     * <p>A pool with one GOOD tunnel and two idle replacements must advertise all three,
     * not the one lease it offered.
     *
     * <p>This is the live shape: target 3, one GOOD tunnel, two UNTESTED tunnels
     * withheld as {@code Not GOOD}, and a destination advertised through a single
     * lease that stops being reachable as soon as that lease rotates.
     */
    @Test
    public void aThinLeaseSetIsCompletedWithUntestedTunnels() {
        PooledTunnelCreatorConfig good = good(tunnel(1000, 1, 60 * MINUTE));
        PooledTunnelCreatorConfig a = tunnel(1001, 2, 60 * MINUTE);
        PooledTunnelCreatorConfig b = tunnel(1002, 3, 60 * MINUTE);
        List<TunnelInfo> held = new ArrayList<>();
        held.add(good);
        held.add(a);
        held.add(b);
        Map<TunnelPool.LeaseRejection, Integer> rejected = tally(2);
        List<TunnelInfo> rv = pool(3).topUpLeaseTunnels(Arrays.asList(good), held,
                                                        _ctx.clock().now() + EXPIRE_AFTER, 3,
                                                        true, rejected);
        assertEquals("the set was not filled to target", 3, rv.size());
        assertTrue(idsOf(rv).containsAll(Arrays.asList(1000L, 1001L, 1002L)));
    }

    /**
     * <p>The tier fills up to the configured target and no further: a pool with two
     * GOOD tunnels and two idle replacements against a target of four advertises
     * all four, because every lease in the set is another path a peer can reach
     * this destination through.
     */
    @Test
    public void untestedTunnelsFillTheSetUpToTheTarget() {
        int target = 4;
        PooledTunnelCreatorConfig a = good(tunnel(1000, 1, 60 * MINUTE));
        PooledTunnelCreatorConfig b = good(tunnel(1001, 2, 60 * MINUTE));
        PooledTunnelCreatorConfig c = tunnel(1002, 3, 60 * MINUTE);
        PooledTunnelCreatorConfig d = tunnel(1003, 4, 60 * MINUTE);
        PooledTunnelCreatorConfig e = tunnel(1004, 5, 60 * MINUTE);
        List<TunnelInfo> held = new ArrayList<>();
        held.add(a);
        held.add(b);
        held.add(c);
        held.add(d);
        held.add(e);
        List<TunnelInfo> offered = new ArrayList<>();
        offered.add(a);
        offered.add(b);
        List<TunnelInfo> rv = pool(target).topUpLeaseTunnels(offered, held,
                                                             _ctx.clock().now() + EXPIRE_AFTER,
                                                             target, true, tally(3));
        assertEquals("the set was not filled to target", target, rv.size());
        assertEquals("the set holds more leases than the target", target,
                     new HashSet<>(idsOf(rv)).size());
    }

    /**
     * <p>Evidence ranks: a tunnel with verified inbound arrival is offered before one
     * with nothing but a completed build.
     */
    @Test
    public void trafficProvenTunnelsAreOfferedBeforeUntestedOnes() {
        PooledTunnelCreatorConfig good = good(tunnel(1000, 1, 60 * MINUTE));
        PooledTunnelCreatorConfig plain = tunnel(1001, 2, 60 * MINUTE);
        PooledTunnelCreatorConfig proven = trafficProven(tunnel(1002, 3, 60 * MINUTE));
        List<TunnelInfo> held = new ArrayList<>();
        held.add(good);
        held.add(plain);
        held.add(proven);
        List<TunnelInfo> rv = pool(3).topUpLeaseTunnels(Arrays.asList(good), held,
                                                        _ctx.clock().now() + EXPIRE_AFTER, 3,
                                                        true, tally(2));
        assertEquals(3, rv.size());
        assertTrue("the traffic-proven tunnel must come first of the two top-ups",
                   idsOf(rv).indexOf(1002L) < idsOf(rv).indexOf(1001L));
    }

    /**
     * <p>The top-up never advertises more tunnels than the LeaseSet was built to carry.
     */
    @Test
    public void theTopUpNeverExceedsTheLeaseSetTarget() {
        PooledTunnelCreatorConfig good = good(tunnel(1000, 1, 60 * MINUTE));
        List<TunnelInfo> held = new ArrayList<>();
        held.add(good);
        for (int i = 1; i <= 5; i++) {
            held.add(tunnel(1000 + i, i + 1, 60 * MINUTE));
        }
        List<TunnelInfo> rv = pool(2).topUpLeaseTunnels(Arrays.asList(good), held,
                                                        _ctx.clock().now() + EXPIRE_AFTER, 2,
                                                        true, tally(5));
        assertEquals("the set grew past its target", 2, rv.size());
    }

    /**
     * <p>A tunnel the collection pass already offered is not counted a second time, so
     * the arithmetic stays in distinct tunnels - which is what the target means.
     */
    @Test
    public void aTunnelAlreadyOfferedIsNotCountedTwice() {
        PooledTunnelCreatorConfig a = tunnel(1000, 1, 60 * MINUTE);
        PooledTunnelCreatorConfig same = tunnel(1000, 1, 60 * MINUTE);
        PooledTunnelCreatorConfig b = tunnel(1001, 2, 60 * MINUTE);
        List<TunnelInfo> held = new ArrayList<>();
        held.add(a);
        held.add(same);
        held.add(b);
        List<TunnelInfo> rv = pool(3).topUpLeaseTunnels(Arrays.asList(a), held,
                                                        _ctx.clock().now() + EXPIRE_AFTER, 3,
                                                        false, tally(2));
        assertEquals("a duplicate lease identity filled the set without adding reachability",
                     2, rv.size());
        assertEquals("the same lease was advertised twice", 2, new HashSet<>(idsOf(rv)).size());
    }

    /**
     * <p>A negative test result is evidence against the tunnel, so the tier that
     * ignores test evidence must still refuse it: FAILING, TOO_SLOW, a hard
     * failure, and a lease that would lapse before the LeaseSet propagates.
     */
    @Test
    public void negativeResultsAreNeverPromotedByTheUntestedTier() {
        long now = _ctx.clock().now();
        long far = now + 60 * MINUTE;
        PooledTunnelCreatorConfig failing = tunnel(1001, 2, 60 * MINUTE);
        failing.setTestFailing();
        PooledTunnelCreatorConfig tooSlow = tunnel(1002, 3, 60 * MINUTE);
        tooSlow.setTestTooSlow();
        PooledTunnelCreatorConfig broken = tunnel(1003, 4, 60 * MINUTE);
        broken.tunnelFailedCompletely();
        PooledTunnelCreatorConfig lapsing = tunnel(1004, 5, EXPIRE_AFTER / 2);
        List<TunnelInfo> held = new ArrayList<>();
        held.add(failing);
        held.add(tooSlow);
        held.add(broken);
        held.add(lapsing);
        PooledTunnelCreatorConfig good = good(tunnel(1000, 1, 60 * MINUTE));
        List<TunnelInfo> rv = pool(3).topUpLeaseTunnels(Arrays.asList(good), held, now + EXPIRE_AFTER,
                                                        3, true, tally(4));
        assertEquals("a tunnel with a negative result was advertised", 1, rv.size());
    }

    /**
     * <p>Publishing a withheld tunnel has to take it back out of the shortfall tally,
     * or the shortfall line reports the same tunnel twice and its arithmetic stops
     * adding up for a reader checking the reasons against the count.
     */
    @Test
    public void theShortfallTallyIsCorrectedForPublishedTunnels() {
        PooledTunnelCreatorConfig good = good(tunnel(1000, 1, 60 * MINUTE));
        PooledTunnelCreatorConfig a = tunnel(1001, 2, 60 * MINUTE);
        PooledTunnelCreatorConfig b = tunnel(1002, 3, 60 * MINUTE);
        List<TunnelInfo> held = new ArrayList<>();
        held.add(good);
        held.add(a);
        held.add(b);
        Map<TunnelPool.LeaseRejection, Integer> rejected = tally(2);
        pool(3).topUpLeaseTunnels(Arrays.asList(good), held, _ctx.clock().now() + EXPIRE_AFTER, 3,
                                  true, rejected);
        Integer left = rejected.get(TunnelPool.LeaseRejection.NOT_GOOD);
        assertTrue("the tally still charges the set for tunnels it published: " + left,
                   left == null || left.intValue() == 0);
    }

    // ---- the eligibility predicate ----

    /**
     * <p>The boundary of the tier: an UNTESTED tunnel expiring exactly on the
     * propagation deadline cannot be advertised, one past it can.
     */
    @Test
    public void theDeadlineBoundaryIsExclusive() {
        long now = _ctx.clock().now();
        PooledTunnelCreatorConfig onDeadline = tunnel(1000, 1, EXPIRE_AFTER);
        onDeadline.setExpiration(now + EXPIRE_AFTER);
        PooledTunnelCreatorConfig pastDeadline = tunnel(1001, 2, EXPIRE_AFTER + 1);
        pastDeadline.setExpiration(now + EXPIRE_AFTER + 1);
        assertFalse(TunnelPool.isUntestedTopUpCandidate(onDeadline, now + EXPIRE_AFTER, now));
        assertTrue(TunnelPool.isUntestedTopUpCandidate(pastDeadline, now + EXPIRE_AFTER, now));
    }

    /**
     * <p>Only UNTESTED tunnels qualify: GOOD tunnels were never withheld, and every
     * other status is a result against the tunnel.
     */
    @Test
    public void onlyUntestedTunnelsQualify() {
        long now = _ctx.clock().now();
        long far = now + 60 * MINUTE;
        PooledTunnelCreatorConfig good = good(tunnel(1000, 1, 60 * MINUTE));
        PooledTunnelCreatorConfig failing = tunnel(1001, 2, 60 * MINUTE);
        failing.setTestFailing();
        PooledTunnelCreatorConfig testing = tunnel(1002, 3, 60 * MINUTE);
        testing.setTestStarted();
        PooledTunnelCreatorConfig untested = tunnel(1003, 4, 60 * MINUTE);
        // Pinned to the same clock reading as the deadline: the fixture helper
        // reads the clock a moment later, and a tunnel landing exactly on the
        // deadline is not a candidate.
        for (PooledTunnelCreatorConfig cfg : Arrays.asList(failing, testing, untested)) {
            cfg.setExpiration(far + 1);
        }
        assertFalse(TunnelPool.isUntestedTopUpCandidate(good, far, now));
        assertFalse(TunnelPool.isUntestedTopUpCandidate(failing, far, now));
        assertFalse(TunnelPool.isUntestedTopUpCandidate(testing, far, now));
        assertTrue(TunnelPool.isUntestedTopUpCandidate(untested, far, now));
    }
}
