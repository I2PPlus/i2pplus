package net.i2p.router.tunnel.pool;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;
import static org.mockito.Mockito.mock;

import java.util.Collections;
import java.util.TreeSet;

import org.junit.Assume;
import org.junit.BeforeClass;
import org.junit.Test;

import net.i2p.data.Hash;
import net.i2p.data.Lease;
import net.i2p.data.LeaseSet;
import net.i2p.data.TunnelId;
import net.i2p.router.RouterContext;
import net.i2p.router.RouterTestHelper;
import net.i2p.router.TunnelPoolSettings;

/**
 * <p>The pool's own verdict on whether its destination can still be reached.
 *
 * <p>A stream that stops making progress is sick either on the way out or on the way
 * back, and the outbound rotation only fixes the way out. When the LeaseSet we publish
 * carries fewer than half the leases it wanted, a peer picking one lease at random has
 * a coin-flip or worse chance of a route back to us, so the rotation is held back - and
 * it asks this flag, not the log line, so the two cannot disagree. Measured on a live
 * router: 304 egress marks a minute from unacknowledged SYNs while the sending pools
 * reported {@code Have 3 of 8, need 4}.
 *
 * <p>The flag must follow {@link TunnelPool#isMateriallyShort(int, int)} exactly: a 7 of
 * 8 set is incomplete and must not suppress anything, or a pool that is merely one
 * tunnel short would disable rotation forever.
 *
 * @since 0.9.72+
 */
public class TunnelPoolReplyPathTest {

    /**
     * <p>JUnit fixture object; each test builds its own pool, so the instance
     * carries no state.
     */
    public TunnelPoolReplyPathTest() {
    }

    /** <p>Shared router context for the pools this test builds. */
    private static RouterContext _ctx;
    /** <p>One minute in milliseconds, for the lease lifetimes below. */
    private static final long MINUTE = 60 * 1000L;

    /**
     * <p>Builds the router context every test in this class reads.
     */
    @BeforeClass
    public static void setUp() {
        _ctx = RouterTestHelper.newContext();
    }

    /**
     * <p>A pool configured for the given LeaseSet target.
     *
     * @param quantity inbound tunnel count the pool wants, its LeaseSet target
     * @return a pool over the shared context, never null
     */
    private static TunnelPool pool(int quantity) {
        Assume.assumeTrue("No RouterContext available", _ctx != null);
        return new TunnelPool(_ctx, mock(TunnelPoolManager.class), settings(quantity),
                              mock(TunnelPeerSelector.class));
    }

    /**
     * <p>Pool settings carrying only the tunnel target - the flag under test is set
     * from the assembled set, not from the rest of the configuration.
     *
     * @param quantity inbound tunnel count the pool wants
     * @return settings for an inbound pool with that target
     */
    private static TunnelPoolSettings settings(int quantity) {
        TunnelPoolSettings settings = new TunnelPoolSettings(false);
        settings.setQuantity(quantity);
        return settings;
    }

    /**
     * <p>A set of {@code count} distinct leases, each with its own tunnel id and
     * gateway, so the set's ordering cannot collapse them the way the
     * {@code TreeSet} bug in the assembly test did.
     *
     * @param count leases to build
     * @return leases ending a minute apart, never null
     */
    private static TreeSet<Lease> leases(int count) {
        TreeSet<Lease> set = new TreeSet<Lease>(new TunnelPool.LeaseComparator());
        long end = 10 * MINUTE;
        for (int i = 0; i < count; i++) {
            Lease lease = new Lease();
            lease.setEndDate(end + i * MINUTE);
            lease.setTunnelId(new TunnelId(1000 + i));
            lease.setGateway(hash(i + 1));
            set.add(lease);
        }
        return set;
    }

    /**
     * <p>A distinct gateway hash for a lease.
     *
     * @param b32 the byte repeated through the hash, so every gateway differs
     * @return a 32-byte hash, never null
     */
    private static Hash hash(int b32) {
        byte[] data = new byte[32];
        data[0] = (byte) b32;
        return new Hash(data);
    }

    /**
     * <p>Assemble a LeaseSet from {@code have} leases against a target of
     * {@code wanted} and return the flag the pool was left holding.
     *
     * @param have leases the pool could offer
     * @param wanted leases the LeaseSet was built for
     * @return the pool's reply-path verdict after the assembly
     */
    private static boolean assembled(int have, int wanted) {
        TunnelPool pool = pool(wanted);
        long now = _ctx.clock().now();
        LeaseSet ls = pool.finalizeLeaseSet(leases(have), wanted, now,
                                           Collections.<TunnelPool.LeaseRejection, Integer>emptyMap(),
                                           have);
        // An empty set publishes nothing at all, which is the worst case, not a
        // reason to forget the shortfall.
        if (have > 0) {
            assertEquals("the set carries the leases it has", have, ls.getLeaseCount());
        } else {
            assertNull("no leases, no lease set", ls);
        }
        return pool.isReplyPathShort();
    }

    /**
     * <p>The measured shape: 3 of 8 advertised leases. The reply path is a coin
     * flip at best, so rotation must not blame the outbound tunnel.
     */
    @Test
    public void materiallyShortSetHoldsRotation() {
        assertTrue(assembled(3, 8));
        assertTrue(assembled(1, 8));
        assertTrue(assembled(0, 8));
    }

    /**
     * <p>An incomplete set is not automatically a broken reply path. 7 of 8 and 6 of 8
     * still give a peer several routes, and suppressing rotation there would disable it
     * on every pool that is merely one tunnel short.
     */
    @Test
    public void nearCompleteSetLeavesRotationAlone() {
        assertFalse(assembled(7, 8));
        assertFalse(assembled(6, 8));
        assertFalse(assembled(4, 8));
    }

    /**
     * <p>A full set clears the flag - including after a shortfall, so a pool that
     * refills stops holding the rotation back.
     */
    @Test
    public void fullSetClearsTheFlag() {
        TunnelPool pool = pool(8);
        long now = _ctx.clock().now();
        pool.finalizeLeaseSet(leases(3), 8, now,
                              Collections.<TunnelPool.LeaseRejection, Integer>emptyMap(), 3);
        assertTrue(pool.isReplyPathShort());
        pool.finalizeLeaseSet(leases(8), 8, now,
                              Collections.<TunnelPool.LeaseRejection, Integer>emptyMap(), 8);
        assertFalse(pool.isReplyPathShort());
    }

    /**
     * <p>The flag and the warning row are the same verdict: both are
     * {@link TunnelPool#isMateriallyShort(int, int)} on the assembled set, so a log
     * saying "Have 3 of 8, need 4" and a held rotation cannot appear in different
     * cycles.
     */
    @Test
    public void flagMatchesTheReportedLine() {
        for (int wanted = 1; wanted <= 16; wanted++) {
            for (int have = 0; have <= wanted; have++) {
                assertEquals("have=" + have + " wanted=" + wanted,
                             TunnelPool.isMateriallyShort(have, wanted), assembled(have, wanted));
            }
        }
    }

    /**
     * <p>A pool that has never assembled a LeaseSet has no shortfall to report, so it
     * must not hold the rotation back on a flag it never set.
     */
    @Test
    public void freshPoolIsNotShort() {
        assertFalse(pool(8).isReplyPathShort());
    }
}
