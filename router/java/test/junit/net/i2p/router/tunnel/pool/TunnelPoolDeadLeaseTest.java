package net.i2p.router.tunnel.pool;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;
import static org.mockito.Mockito.mock;

import java.lang.reflect.Field;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.EnumMap;
import java.util.List;
import java.util.Map;

import org.junit.Assume;
import org.junit.BeforeClass;
import org.junit.Test;

import net.i2p.data.Hash;
import net.i2p.data.Lease;
import net.i2p.data.LeaseSet;
import net.i2p.data.TunnelId;
import net.i2p.router.RouterContext;
import net.i2p.router.RouterTestHelper;
import net.i2p.router.TunnelInfo;
import net.i2p.router.TunnelPoolSettings;

/**
 * <p>Tests how a LeaseSet treats a tunnel whose local transport session has died.
 *
 * <p>An advertised lease is an instruction to the rest of the network: send bytes
 * to this gateway and tunnel id. When the local hop's session dies, those bytes
 * stop arriving while the destination still looks reachable, because the LeaseSet
 * naming the dead lease is the one everyone is holding. The pool already excludes
 * such a tunnel from its health counts; these tests pin that the same tunnel is
 * not advertised, and that a LeaseSet already advertising one is counted as dead
 * so it gets republished.
 *
 * <p>The live shape, over one 172-minute window of a router's log: one client
 * pool advertised a lease with no session to its local hop for 59 of those
 * minutes across 22 episodes, and its IRC connection went silent for 39 gaps of a
 * minute or more (longest 20m) while its outbound direction kept working.
 *
 * @since 0.9.72+
 */
public class TunnelPoolDeadLeaseTest {

    /**
     * <p>JUnit fixture object; every test builds its own pool, so the instance
     * itself carries no state.
     */
    public TunnelPoolDeadLeaseTest() {
    }

    /** <p>Shared router context for the pools, tunnels and leases built below. */
    private static RouterContext _ctx;

    /** <p>One minute in milliseconds, for the tunnel lifetimes below. */
    private static final long MINUTE = 60 * 1000L;

    /** <p>Propagation deadline used by the top-up tests. */
    private static final long EXPIRE_AFTER = 5 * MINUTE;

    /**
     * <p>Builds the router context every test in this class reads.
     */
    @BeforeClass
    public static void setUp() {
        _ctx = RouterTestHelper.newContext();
    }

    /**
     * <p>A client inbound pool - a server pool, so it advertises a LeaseSet.
     *
     * @param quantity the LeaseSet target, i.e. the pool's configured quantity
     * @return a pool over the shared context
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
     * @param pool the pool the fixture belongs to, carried by the config
     * @param receiveTunnelId the receive tunnel id of the single hop, the value a
     *                        lease carries
     * @param gatewayOrdinal the ordinal its gateway hash is built from
     * @return a one-hop inbound config with its session stamp untouched
     */
    private static PooledTunnelCreatorConfig tunnel(TunnelPool pool, long receiveTunnelId,
                                                    int gatewayOrdinal) {
        PooledTunnelCreatorConfig cfg =
            new PooledTunnelCreatorConfig(_ctx, 1, true, null, pool);
        cfg.getConfig(0).setReceiveTunnelId(receiveTunnelId);
        cfg.setPeer(0, hash(gatewayOrdinal));
        cfg.setExpiration(_ctx.clock().now() + 60 * MINUTE);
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
     * <p>A tunnel whose local transport session was seen gone at the given time.
     *
     * @param cfg the fixture tunnel to stamp, modified in place
     * @param missingSince wall-clock time the session was first seen missing, in ms
     * @return the same config, stamped
     */
    private static PooledTunnelCreatorConfig sessionGoneSince(PooledTunnelCreatorConfig cfg,
                                                              long missingSince) {
        cfg.setLocalHopMissingSince(missingSince);
        return cfg;
    }

    /**
     * <p>A published LeaseSet holding one lease per tunnel, in the order given.
     *
     * @param tunnels the tunnels the leases name, best first
     * @return a LeaseSet carrying exactly those leases, never null
     */
    private static LeaseSet leaseSetOf(List<TunnelInfo> tunnels) {
        LeaseSet ls = new LeaseSet();
        for (TunnelInfo tunnel : tunnels) {
            Lease lease = new Lease();
            lease.setGateway(tunnel.getPeer(0));
            lease.setTunnelId(tunnel.getReceiveTunnelId(0));
            lease.setEndDate(tunnel.getExpiration());
            ls.addLease(lease);
        }
        return ls;
    }

    /**
     * <p>A tunnel promoted by a successful test.
     *
     * @param cfg the fixture tunnel to promote, modified in place
     * @return the same config, now GOOD
     */
    private static PooledTunnelCreatorConfig good(PooledTunnelCreatorConfig cfg) {
        cfg.testSuccessful(120);
        return cfg;
    }

    /**
     * <p>A tunnel with verified inbound arrival inside the proof window.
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
     * <p>An empty shortfall tally, for the top-up calls that report one.
     *
     * @return a fresh tally, never null
     */
    private static Map<TunnelPool.LeaseRejection, Integer> noTally() {
        return new EnumMap<>(TunnelPool.LeaseRejection.class);
    }

    // ---- counting a published LeaseSet ----

    /**
     * <p>A lease whose tunnel has no session to its local hop is counted as dead, so
     * the pool republishes instead of leaving the network sending into it.
     */
    @Test
    public void anAdvertisedLeaseWithNoSessionIsCountedAsDead() {
        TunnelPool pool = pool(3);
        long now = _ctx.clock().now();
        PooledTunnelCreatorConfig live = tunnel(pool, 1000, 1);
        PooledTunnelCreatorConfig dead = sessionGoneSince(tunnel(pool, 1001, 2),
                                                         now - 60 * 1000L);
        PooledTunnelCreatorConfig other = tunnel(pool, 1002, 3);
        List<TunnelInfo> tunnels = Arrays.asList(live, dead, other);
        for (TunnelInfo tunnel : tunnels) {
            pool.addTunnel(tunnel);
        }
        assertEquals("the dead lease was not counted", 1,
                     pool.advertisedDeadLeases(leaseSetOf(tunnels), now));
    }

    /**
     * <p>A session that flapped and came back inside the grace the health counts use
     * is not a dead lease - the tunnel is still carrying traffic.
     */
    @Test
    public void aSessionFlapInsideTheGraceIsNotADeadLease() {
        TunnelPool pool = pool(3);
        long now = _ctx.clock().now();
        PooledTunnelCreatorConfig flap = sessionGoneSince(tunnel(pool, 1000, 1),
                                                         now - TunnelPool.LOST_SESSION_GRACE_MS / 2);
        List<TunnelInfo> tunnels = Arrays.asList((TunnelInfo) flap);
        for (TunnelInfo tunnel : tunnels) {
            pool.addTunnel(tunnel);
        }
        assertEquals("a flapped session was called a dead lease", 0,
                     pool.advertisedDeadLeases(leaseSetOf(tunnels), now));
    }

    /**
     * <p>A lease whose tunnel is no longer in the pool is not counted here - the
     * removal path already republished the LeaseSet when that tunnel left.
     */
    @Test
    public void aLeaseForATunnelThatLeftThePoolIsNotCounted() {
        TunnelPool pool = pool(3);
        long now = _ctx.clock().now();
        PooledTunnelCreatorConfig gone = sessionGoneSince(tunnel(pool, 1000, 1),
                                                          now - 60 * 1000L);
        assertEquals("a lease outside the pool was counted as dead", 0,
                     pool.advertisedDeadLeases(leaseSetOf(Arrays.asList((TunnelInfo) gone)), now));
    }

    // ---- the session predicate ----

    /**
     * <p>The grace boundary is exact: a session seen gone one ms short of the window
     * is tolerated, one ms past it is not, and an unstamped tunnel is never dead.
     */
    @Test
    public void theSessionGraceBoundaryIsExact() {
        long now = _ctx.clock().now();
        long grace = TunnelPool.LOST_SESSION_GRACE_MS;
        PooledTunnelCreatorConfig unstamped = tunnel(pool(3), 1000, 1);
        PooledTunnelCreatorConfig inside = sessionGoneSince(tunnel(pool(3), 1001, 2),
                                                            now - grace + 1);
        PooledTunnelCreatorConfig past = sessionGoneSince(tunnel(pool(3), 1002, 3),
                                                          now - grace - 1);
        assertFalse("an unstamped tunnel cannot be a lost session",
                    TunnelPool.leaseSessionLost(unstamped, now, grace));
        assertFalse(TunnelPool.leaseSessionLost(inside, now, grace));
        assertTrue(TunnelPool.leaseSessionLost(past, now, grace));
    }

    // ---- the hold-back decision ----

    /**
     * <p>A dead lease is withheld as soon as the set has one live lease. A peer
     * chooses a lease at random, so padding a one-lease set out to four with
     * dead leases turns three quarters of inbound connects into sends that die
     * at our own gateway, while the unpadded set answers every one of them.
     */
    @Test
    public void aDeadLeaseIsWithheldOnceAnyLiveLeaseIsAdvertised() {
        assertFalse("a set with no live lease was thinned further",
                    TunnelPool.withholdDeadLease(0));
        assertTrue("a set with one live lease still advertised a dead lease",
                   TunnelPool.withholdDeadLease(1));
        assertTrue(TunnelPool.withholdDeadLease(2));
        assertTrue(TunnelPool.withholdDeadLease(4));
    }

    /**
     * <p>The publish decision and the drop-from-pool decision are deliberately
     * asymmetric: advertising a dead lease is a coin flip on every inbound
     * connect, while holding a dead tunnel in the pool is cheap insurance for
     * capacity. The publish bar is one live lease, the drop bar the usable
     * minimum, so the publish rule is strictly the stricter of the two.
     */
    @Test
    public void publishingIsStricterThanDropping() {
        for (int wanted = 2; wanted <= 8; wanted++) {
            int floor = TunnelPool.usableLeaseMinimum(wanted);
            for (int live = 1; live < floor; live++) {
                assertTrue("the publish rule let a dead lease through where the drop rule did not",
                           TunnelPool.withholdDeadLease(live));
                assertFalse(TunnelPool.canDropLostSessionTunnel(live, wanted));
            }
            assertTrue(TunnelPool.withholdDeadLease(floor));
            assertTrue(TunnelPool.canDropLostSessionTunnel(floor, wanted));
        }
    }

    // ---- the drop-from-pool decision ----

    /**
     * <p>A lost-session tunnel is dropped from the pool once the live tunnels alone
     * carry a usable LeaseSet - the usable minimum. Below it the pool is in a
     * transport outage, and dropping everything into a rebuild that fails the
     * same way achieves nothing. This is looser than the publish bar above on
     * purpose, and {@link #publishingIsStricterThanDropping()} pins the gap.
     */
    @Test
    public void aLostSessionTunnelIsDroppedOnceLiveTunnelsCarryTheSet() {
        assertFalse("a pool with no live tunnel dropped its last lease",
                    TunnelPool.canDropLostSessionTunnel(0, 4));
        assertFalse("a pool below the usable minimum dropped a tunnel",
                    TunnelPool.canDropLostSessionTunnel(1, 4));
        assertTrue(TunnelPool.canDropLostSessionTunnel(2, 4));
        assertTrue(TunnelPool.canDropLostSessionTunnel(4, 4));
        // the drop floor is the usable minimum, not a threshold of its own
        for (int wanted = 1; wanted <= 8; wanted++) {
            int floor = TunnelPool.usableLeaseMinimum(wanted);
            assertTrue("the drop floor moved above the usable minimum for " + wanted,
                       TunnelPool.canDropLostSessionTunnel(floor, wanted));
            assertFalse("the drop floor moved below the usable minimum for " + wanted,
                        floor > 0 && TunnelPool.canDropLostSessionTunnel(floor - 1, wanted));
        }
    }

    /**
     * <p>The drop is not only decided, it happens: a GOOD tunnel whose session has
     * been gone past the hysteresis leaves the pool, freeing the slot
     * {@link TunnelPool#addTunnel} counts against the target. This is the path that
     * never ran on a live router - 236 health-count exclusions over 219 minutes
     * produced 0 drops, because the test status the tunnel earned while its session
     * was up protected it.
     */
    @Test
    public void aGoodTunnelWithALostSessionIsDroppedFromThePool() {
        TunnelPool pool = pool(4);
        long now = _ctx.clock().now();
        for (int i = 0; i < 4; i++) {
            pool.addTunnel(good(tunnel(pool, 1000 + i, i + 1)));
        }
        pool.addTunnel(good(sessionGoneSince(tunnel(pool, 1100, 9),
                                             now - TunnelPool.LOST_SESSION_DROP_HYSTERESIS_MS -
                                             1000L)));
        assertEquals("the pool did not take all five tunnels", 5, pool.size());
        assertEquals("the lost-session tunnel was not dropped", 1, pool.dropLostSessionTunnels());
        assertEquals("the lost-session tunnel is still in the pool", 4, pool.size());
    }

    /**
     * <p>Below the floor the pool keeps the tunnel: with one live tunnel against a
     * target of four, dropping the second leaves a destination nobody can reach,
     * and its own expiry clears it.
     */
    @Test
    public void aGoodTunnelIsKeptWhileThePoolCannotAffordToLoseIt() {
        TunnelPool pool = pool(4);
        long now = _ctx.clock().now();
        pool.addTunnel(good(tunnel(pool, 1000, 1)));
        pool.addTunnel(good(sessionGoneSince(tunnel(pool, 1100, 9),
                                             now - TunnelPool.LOST_SESSION_DROP_HYSTERESIS_MS -
                                             1000L)));
        assertEquals("the pool dropped a tunnel it could not spare", 0,
                     pool.dropLostSessionTunnels());
        assertEquals(2, pool.size());
    }

    /**
     * <p>A session lost only a moment ago is not dropped, however healthy the rest of
     * the pool is - the hysteresis is what lets a reconnect keep its tunnel.
     */
    @Test
    public void aSessionLostInsideTheHysteresisKeepsItsTunnel() {
        TunnelPool pool = pool(4);
        long now = _ctx.clock().now();
        for (int i = 0; i < 4; i++) {
            pool.addTunnel(good(tunnel(pool, 1000 + i, i + 1)));
        }
        pool.addTunnel(good(sessionGoneSince(tunnel(pool, 1100, 9),
                                             now - TunnelPool.LOST_SESSION_DROP_HYSTERESIS_MS +
                                             1000L)));
        assertEquals("a freshly lost session was dropped", 0, pool.dropLostSessionTunnels());
        assertEquals(5, pool.size());
    }

    // ---- the top-up tiers ----

    /**
     * <p>The tier that advertises untested tunnels must not put a dead tunnel back
     * into the set it exists to fill, or the hold-back above is undone.
     */
    @Test
    public void theUntestedTierSkipsATunnelWithNoSession() {
        TunnelPool pool = pool(3);
        long now = _ctx.clock().now();
        PooledTunnelCreatorConfig live = good(tunnel(pool, 1000, 1));
        PooledTunnelCreatorConfig dead = sessionGoneSince(tunnel(pool, 1001, 2),
                                                         now - 60 * 1000L);
        List<TunnelInfo> held = new ArrayList<>();
        held.add(live);
        held.add(dead);
        List<TunnelInfo> rv = pool.topUpLeaseTunnels(Arrays.asList((TunnelInfo) live), held,
                                                     now + EXPIRE_AFTER, 3, true, noTally());
        assertEquals("a tunnel with no session was advertised as a top-up", 1, rv.size());
    }

    /**
     * <p>Fresh inbound traffic is not evidence for a tunnel whose session is gone:
     * the bytes arrived before the session died.
     */
    @Test
    public void theTrafficProvenTierSkipsATunnelWithNoSession() {
        long now = _ctx.clock().now();
        PooledTunnelCreatorConfig proven = trafficProven(tunnel(pool(3), 1000, 1));
        assertTrue(TunnelPool.isTrafficProvenUntestedLeaseCandidate(proven, now + EXPIRE_AFTER,
                                                                    now));
        sessionGoneSince(proven, now - 60 * 1000L);
        assertFalse(TunnelPool.isTrafficProvenUntestedLeaseCandidate(proven, now + EXPIRE_AFTER,
                                                                     now));
    }

    // ---- a LeaseSet that cannot deliver anything ----

    /**
     * <p>Install the LeaseSet this pool last published, so the drop decision can be
     * exercised without running a publish.
     *
     * @param pool the pool to stamp
     * @param ls the LeaseSet to install as published
     * @throws Exception if the pool's private published-set field is gone or
     *                   reflection is not allowed to open it
     */
    private static void published(TunnelPool pool, LeaseSet ls) throws Exception {
        Field field = TunnelPool.class.getDeclaredField("_cachedLeaseSet");
        field.setAccessible(true);
        field.set(pool, ls);
    }

    /**
     * <p>A published LeaseSet is undeliverable only when it advertises something and
     * every advertised lease is dead. A pool that advertises nothing has no dead
     * reply path to fix, and a set with one live lease in it is still reachable.
     */
    @Test
    public void anUndeliverableLeaseSetIsRecognised() {
        assertFalse("nothing advertised, nothing broken",
                    TunnelPool.leaseSetUndeliverable(0, 0));
        assertTrue("the only lease is dead", TunnelPool.leaseSetUndeliverable(1, 1));
        assertTrue("every lease is dead", TunnelPool.leaseSetUndeliverable(4, 4));
        assertFalse("one live lease still answers", TunnelPool.leaseSetUndeliverable(4, 3));
        assertFalse("all leases live", TunnelPool.leaseSetUndeliverable(3, 0));
    }

    /**
     * <p>The measured failure: a client pool in a full transport outage holds every
     * dead tunnel because the live-session floor is not met, and advertises a
     * LeaseSet that cannot deliver for as long as the tunnels take to expire. The
     * floor is void in exactly that case, so the slots free up for builds that
     * complete in a few hundred ms.
     *
     * @throws Exception if the published LeaseSet cannot be installed
     */
    @Test
    public void aFullOutageDropsTunnelsTheFloorWouldProtect() throws Exception {
        TunnelPool pool = pool(4);
        long now = _ctx.clock().now();
        PooledTunnelCreatorConfig first = good(tunnel(pool, 1000, 1));
        PooledTunnelCreatorConfig second = good(tunnel(pool, 1001, 2));
        sessionGoneSince(first, now - 130 * 1000L);
        sessionGoneSince(second, now - 130 * 1000L);
        pool.addTunnel(first);
        pool.addTunnel(second);
        published(pool, leaseSetOf(Arrays.asList((TunnelInfo) first, (TunnelInfo) second)));
        // Both tunnels are GOOD, so the ordinary prune protects them, and with 0
        // live tunnels the floor protects them too - only the undeliverable
        // LeaseSet makes them droppable.
        assertEquals("a dead tunnel survived a LeaseSet that cannot deliver", 2,
                     pool.dropLostSessionTunnels());
        assertEquals(0, pool.size());
    }

    /**
     * <p>One live lease in the published set and the floor is back in force: the
     * destination is reachable, so a lost-session tunnel is still worth holding
     * below the floor rather than rebuilding into a dead transport.
     *
     * @throws Exception if the published LeaseSet cannot be installed
     */
    @Test
    public void aPartialOutageKeepsTheFloor() throws Exception {
        TunnelPool pool = pool(4);
        long now = _ctx.clock().now();
        PooledTunnelCreatorConfig live = good(tunnel(pool, 1000, 1));
        PooledTunnelCreatorConfig dead = good(tunnel(pool, 1001, 2));
        sessionGoneSince(dead, now - 130 * 1000L);
        pool.addTunnel(live);
        pool.addTunnel(dead);
        published(pool, leaseSetOf(Arrays.asList((TunnelInfo) live, (TunnelInfo) dead)));
        assertEquals("a tunnel was dropped while the LeaseSet could still deliver", 0,
                     pool.dropLostSessionTunnels());
        assertEquals(2, pool.size());
    }

    /**
     * <p>A pool that has published nothing yet has no dead reply path to repair, so
     * the undeliverable path cannot lower the bar for it.
     *
     * @throws Exception if the published LeaseSet cannot be inspected
     */
    @Test
    public void anUnpublishedPoolKeepsTheFloor() throws Exception {
        TunnelPool pool = pool(4);
        long now = _ctx.clock().now();
        PooledTunnelCreatorConfig first = good(tunnel(pool, 1000, 1));
        PooledTunnelCreatorConfig second = good(tunnel(pool, 1001, 2));
        sessionGoneSince(first, now - 130 * 1000L);
        sessionGoneSince(second, now - 130 * 1000L);
        pool.addTunnel(first);
        pool.addTunnel(second);
        published(pool, null);
        assertEquals("a tunnel was dropped with no LeaseSet published", 0,
                     pool.dropLostSessionTunnels());
        assertEquals(2, pool.size());
    }

    /* ---- countUndeliverableLeases: the count the republish gate reads ---- */

    /**
     * <p>A published lease whose tunnel the pool still holds, with the local
     * session gone past the grace, is undeliverable even though the tunnel is
     * there. The pool's own staleness test matched tunnels only, so the republish
     * job called the correction a no-op and held it off while the network kept
     * routing into a gateway that could not answer.
     *
     * @throws Exception if the published LeaseSet cannot be installed
     */
    @Test
    public void aHeldTunnelWithNoSessionIsUndeliverable() throws Exception {
        TunnelPool pool = pool(4);
        long now = _ctx.clock().now();
        PooledTunnelCreatorConfig live = good(tunnel(pool, 1000, 1));
        PooledTunnelCreatorConfig dead = good(tunnel(pool, 1001, 2));
        sessionGoneSince(dead, now - 130 * 1000L);
        pool.addTunnel(live);
        pool.addTunnel(dead);
        LeaseSet published = leaseSetOf(Arrays.asList((TunnelInfo) live, (TunnelInfo) dead));
        assertEquals("the session-dead lease is counted", 1,
                     pool.countUndeliverableLeases(published, now));
    }

    /**
     * <p>A published lease whose tunnel has left the pool is counted by the same
     * call, so the caller does not have to ask the two questions separately.
     *
     * @throws Exception if the published LeaseSet cannot be installed
     */
    @Test
    public void aGoneTunnelIsUndeliverable() throws Exception {
        TunnelPool pool = pool(4);
        long now = _ctx.clock().now();
        PooledTunnelCreatorConfig live = good(tunnel(pool, 1000, 1));
        PooledTunnelCreatorConfig gone = good(tunnel(pool, 1001, 2));
        pool.addTunnel(live);
        LeaseSet published = leaseSetOf(Arrays.asList((TunnelInfo) live, (TunnelInfo) gone));
        assertEquals("the lease with no tunnel behind it is counted", 1,
                     pool.countUndeliverableLeases(published, now));
    }

    /**
     * <p>The two failure modes add: a set naming one gone tunnel and one
     * session-dead tunnel reports both, so a republish asked for by either path
     * is never held off as a no-op.
     *
     * @throws Exception if the published LeaseSet cannot be installed
     */
    @Test
    public void bothFailureModesAreCountedTogether() throws Exception {
        TunnelPool pool = pool(4);
        long now = _ctx.clock().now();
        PooledTunnelCreatorConfig live = good(tunnel(pool, 1000, 1));
        PooledTunnelCreatorConfig dead = good(tunnel(pool, 1001, 2));
        PooledTunnelCreatorConfig gone = good(tunnel(pool, 1002, 3));
        sessionGoneSince(dead, now - 130 * 1000L);
        pool.addTunnel(live);
        pool.addTunnel(dead);
        LeaseSet published = leaseSetOf(Arrays.asList((TunnelInfo) live, (TunnelInfo) dead,
                                                      (TunnelInfo) gone));
        assertEquals(2, pool.countUndeliverableLeases(published, now));
    }

    /**
     * <p>A session that has only just been seen gone is a reconnect, not a lost
     * hop, and inside that grace the lease still delivers - the same 15s the
     * pool's health counts use, so the mint and the count agree.
     *
     * @throws Exception if the published LeaseSet cannot be installed
     */
    @Test
    public void aSessionInsideTheGraceIsDeliverable() throws Exception {
        TunnelPool pool = pool(4);
        long now = _ctx.clock().now();
        PooledTunnelCreatorConfig reconnecting = good(tunnel(pool, 1000, 1));
        sessionGoneSince(reconnecting, now - 5 * 1000L);
        pool.addTunnel(reconnecting);
        LeaseSet published = leaseSetOf(Arrays.asList((TunnelInfo) reconnecting));
        assertEquals("a reconnecting session is not a dead lease", 0,
                     pool.countUndeliverableLeases(published, now));
    }

    /**
     * <p>Nothing published, or a published set with no leases, has nothing to
     * repair.
     *
     * @throws Exception if the published LeaseSet cannot be installed
     */
    @Test
    public void nothingPublishedIsNothingUndeliverable() throws Exception {
        TunnelPool pool = pool(4);
        long now = _ctx.clock().now();
        assertEquals(0, pool.countUndeliverableLeases(null, now));
        assertEquals(0, pool.countUndeliverableLeases(new LeaseSet(), now));
    }

    /**
     * <p>The count published on every dead-lease check is the live half of the dead
     * count, so the two must split the advertised set exactly. A pool advertising four
     * leases with two deliverable reads 2, not 2 out of an unknown total, and the
     * zombie counter beside it reads 2 - the two numbers only say something about a
     * hosted site if they agree about which leases they looked at.
     *
     * @throws Exception if the published LeaseSet cannot be installed
     */
    @Test
    public void liveAndDeadSplitTheAdvertisedSet() throws Exception {
        TunnelPool pool = pool(4);
        long now = _ctx.clock().now();
        PooledTunnelCreatorConfig one = good(tunnel(pool, 1000, 1));
        PooledTunnelCreatorConfig two = good(tunnel(pool, 1001, 2));
        PooledTunnelCreatorConfig gone = sessionGoneSince(good(tunnel(pool, 1002, 3)),
                                                          now - 3 * MINUTE);
        pool.addTunnel(one);
        pool.addTunnel(two);
        pool.addTunnel(gone);
        LeaseSet published = leaseSetOf(Arrays.asList((TunnelInfo) one, two, gone));
        assertEquals(3, published.getLeaseCount());
        int live = pool.advertisedLiveLeases(published, now);
        int dead = pool.advertisedDeadLeases(published, now);
        assertEquals(2, live);
        assertEquals(1, dead);
        assertEquals(published.getLeaseCount(), live + dead);
    }

    // ---- whether the pool still holds the tunnel a lease names ----

    /**
     * <p>A live tunnel answers for the lease its own gateway and receive id describe.
     */
    @Test
    public void aLiveTunnelAnswersForTheLeaseItPublished() {
        TunnelPool pool = pool(3);
        long now = _ctx.clock().now();
        pool.addTunnel(tunnel(pool, 1000, 1));
        assertTrue(pool.holdsLeaseTunnel(hash(1), new TunnelId(1000), now));
    }

    /**
     * <p>A lease from a stale copy of the LeaseSet names a tunnel the pool replaced:
     * same gateway with a different id, or the same id behind a different gateway, is
     * not the tunnel this pool holds, and bytes sent to it die at the gateway.
     */
    @Test
    public void aLeaseNamingATunnelWeReplacedDoesNotMatch() {
        TunnelPool pool = pool(3);
        long now = _ctx.clock().now();
        pool.addTunnel(tunnel(pool, 1000, 1));
        assertFalse("another id at the same gateway matched",
                    pool.holdsLeaseTunnel(hash(1), new TunnelId(1001), now));
        assertFalse("the same id at another gateway matched",
                    pool.holdsLeaseTunnel(hash(2), new TunnelId(1000), now));
    }

    /**
     * <p>A tunnel past its end is not held, even if the pool has not pruned it yet -
     * the gateway stops delivering at the expiration, so a lease that names it cannot
     * carry a reply.
     */
    @Test
    public void anExpiredTunnelDoesNotAnswerForItsLease() {
        TunnelPool pool = pool(3);
        long now = _ctx.clock().now();
        PooledTunnelCreatorConfig runOut = tunnel(pool, 1000, 1);
        pool.addTunnel(runOut);
        assertTrue("a live tunnel did not match its own lease",
                   pool.holdsLeaseTunnel(hash(1), new TunnelId(1000), now));
        // The gateway stops delivering at the expiration, so the same tunnel answers
        // for the lease one ms before it and not at all after it.
        long end = runOut.getExpiration();
        assertFalse(pool.holdsLeaseTunnel(hash(1), new TunnelId(1000), end));
        assertTrue(pool.holdsLeaseTunnel(hash(1), new TunnelId(1000), end - 1));
    }

    /**
     * <p>An incomplete lease is never a match: no gateway or no tunnel id means the
     * caller has no evidence, and holding a tunnel as proof of an unnamed lease would
     * be guessing.
     */
    @Test
    public void anIncompleteLeaseNeverMatches() {
        TunnelPool pool = pool(3);
        long now = _ctx.clock().now();
        pool.addTunnel(tunnel(pool, 1000, 1));
        assertFalse(pool.holdsLeaseTunnel(null, new TunnelId(1000), now));
        assertFalse(pool.holdsLeaseTunnel(hash(1), null, now));
    }
}
