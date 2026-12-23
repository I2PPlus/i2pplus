package net.i2p.router.tunnel.pool;

import static org.junit.Assert.*;
import static org.mockito.Mockito.*;

import java.lang.reflect.Field;
import java.util.List;
import java.util.concurrent.ConcurrentHashMap;

import org.junit.Assume;
import org.junit.BeforeClass;
import org.junit.Test;

import net.i2p.data.TunnelId;
import net.i2p.router.RouterContext;
import net.i2p.router.RouterTestHelper;
import net.i2p.router.TunnelInfo;
import net.i2p.router.TunnelPoolSettings;
import net.i2p.router.TunnelTestStatus;
import net.i2p.router.tunnel.TunnelCreatorConfig;

/**
 * <p>Tests that a tunnel provably carrying real traffic is not held down by
 * stale test bookkeeping: the pool clears FAILING and FAILED on either
 * direction once the real-traffic marker is fresh. Inbound stamps only
 * after verified decrypt, outbound only after the remote reply — and
 * promotes traffic-proven UNTESTED tunnels so LeaseSet building can see
 * them.  A stale marker never revives a marked tunnel: proof has a window.
 *
 * @since 0.9.71+
 */
public class TrafficProofTest {

    /**
     * <p>JUnit fixture object; each test builds its own pool and configs, so the
     * instance itself carries no state.
     */
    public TrafficProofTest() {
    }

    /** <p>Shared router context for the pools and tunnels this test builds. */
    private static RouterContext _ctx;

    /**
     * <p>Builds the router context every test in this class reads.
     */
    @BeforeClass
    public static void setUp() {
        _ctx = RouterTestHelper.newContext();
    }

    /**
     * <p>Real pool over a real context; manager and peer selector are mocks.
     *
     * @param isInbound true to build a client inbound pool, false for an
     *                  outbound one
     * @return a live {@link TunnelPool} sharing the class's context, with its
     *         tunnel list empty until something is injected into it
     */
    private static TunnelPool createPool(boolean isInbound) {
        TunnelPoolManager mgr = mock(TunnelPoolManager.class);
        TunnelPeerSelector sel = mock(TunnelPeerSelector.class);
        return new TunnelPool(_ctx, mgr, new TunnelPoolSettings(isInbound), sel);
    }

    /**
     * <p>Inject a tunnel into the pool's private list, bypassing build side effects.
     *
     * @param pool the pool from {@link #createPool(boolean)} to seed
     * @param cfg the config appended to the pool's tunnel list as if it had
     *            just been built
     * @throws Exception if the pool's private {@code _tunnels} field is gone or
     *                   reflection is not allowed to open it
     */
    private static void injectTunnel(TunnelPool pool, TunnelCreatorConfig cfg) throws Exception {
        Field field = TunnelPool.class.getDeclaredField("_tunnels");
        field.setAccessible(true);
        @SuppressWarnings("unchecked")
        List<TunnelInfo> tunnels = (List<TunnelInfo>) field.get(pool);
        tunnels.add(cfg);
    }

    /**
     * <p>A pooled config in the given state, with or without a fresh traffic marker.
     *
     * @param failures number of test failures to record before the test runs;
     *                 0 leaves the config untested, 1-2 mark it FAILING, 3 or
     *                 more mark it FAILED
     * @param isInbound true for a client inbound tunnel, false for an outbound one
     * @param freshTraffic true to stamp the real-traffic marker with the current
     *                     time, false to leave it at 0 (never used)
     * @param pool the owning pool, used for the parent-tunnel lookups the config
     *             does when the sweep visits it
     * @return a config carrying the requested failure count, direction and
     *         traffic marker
     * @throws Exception not expected; the constructor and the state setters used
     *                   here throw nothing checked
     */
    private static PooledTunnelCreatorConfig config(int failures, boolean isInbound, boolean freshTraffic,
                                                    TunnelPool pool) throws Exception {
        PooledTunnelCreatorConfig cfg = new PooledTunnelCreatorConfig(_ctx, 3, isInbound, null, pool);
        for (int i = 0; i < failures; i++) {
            cfg.incrementTestFailures();
        }
        if (failures > 0) {
            cfg.setTestFailed();
        }
        if (freshTraffic) {
            cfg.recordRealTraffic();
        }
        return cfg;
    }

    /**
     * <p>The marker starts at zero and advances when real traffic is recorded.
     *
     * @throws Exception not expected; the body only builds the config and asserts
     */
    @Test
    public void testRealTrafficMarker() throws Exception {
        Assume.assumeTrue("No RouterContext available", _ctx != null);
        PooledTunnelCreatorConfig cfg = config(0, true, false, createPool(true));
        assertEquals(0, cfg.getLastRealTraffic());
        long before = System.currentTimeMillis();
        cfg.recordRealTraffic();
        assertTrue("Marker should advance", cfg.getLastRealTraffic() >= before);
    }

    /**
     * <p>Real traffic restores the recent-traffic test exemption budget.  It
     * used to be refilled only by a passing test, so a tunnel that carried
     * data but whose reply path could never answer a test got exactly one
     * free pass for its whole lifetime and was then condemned by failures
     * it had no way to clear.
     *
     * @throws Exception not expected; the body only builds the config and asserts
     */
    @Test
    public void testRealTrafficRefillsExemptionBudget() throws Exception {
        Assume.assumeTrue("No RouterContext available", _ctx != null);
        PooledTunnelCreatorConfig cfg = config(0, true, false, createPool(true));
        cfg.incrementRecentTestExemptions();
        cfg.incrementRecentTestExemptions();
        assertEquals(2, cfg.getRecentTestExemptions());

        cfg.recordRealTraffic();

        assertEquals(0, cfg.getRecentTestExemptions());
    }

    /**
     * <p>recordRealTraffic() owns the budget and the marker; promotion back to
     * GOOD stays the sweep's job, so a traffic-carrying tunnel that is still
     * marked keeps its status until clearFailingOnTraffic() runs.
     *
     * @throws Exception not expected; the body only builds the config and asserts
     */
    @Test
    public void testRecordRealTrafficLeavesStatusAlone() throws Exception {
        Assume.assumeTrue("No RouterContext available", _ctx != null);
        TunnelPool pool = createPool(true);
        PooledTunnelCreatorConfig cfg = config(1, true, false, pool);
        assertEquals(TunnelTestStatus.FAILING, cfg.getTestStatus());

        cfg.recordRealTraffic();

        assertEquals(TunnelTestStatus.FAILING, cfg.getTestStatus());
        assertEquals(1, cfg.getConsecutiveFailures());
        assertEquals(0, cfg.getRecentTestExemptions());
    }

    /**
     * <p>Promotion back to GOOD also restores the budget: a revived tunnel must
     * not inherit the spend that produced the mark.
     *
     * @throws Exception not expected; the body only builds the config and asserts
     */
    @Test
    public void testClearTestFailuresRestoresExemptionBudget() throws Exception {
        Assume.assumeTrue("No RouterContext available", _ctx != null);
        PooledTunnelCreatorConfig cfg = config(3, true, false, createPool(true));
        assertEquals(TunnelTestStatus.FAILED, cfg.getTestStatus());
        cfg.incrementRecentTestExemptions();
        assertEquals(1, cfg.getRecentTestExemptions());

        cfg.clearTestFailures();

        assertEquals(TunnelTestStatus.GOOD, cfg.getTestStatus());
        assertEquals(0, cfg.getRecentTestExemptions());
    }

    /**
     * <p>An inbound FAILING tunnel with fresh real traffic is cleared to GOOD.
     *
     * @throws Exception on reflection failure reading the pool's private tunnel list
     */
    @Test
    public void testInboundFailingClearedOnFreshTraffic() throws Exception {
        Assume.assumeTrue("No RouterContext available", _ctx != null);
        TunnelPool pool = createPool(true);
        PooledTunnelCreatorConfig cfg = config(1, true, true, pool);
        assertEquals(TunnelTestStatus.FAILING, cfg.getTestStatus());
        injectTunnel(pool, cfg);

        pool.clearFailingOnTraffic();

        assertEquals(TunnelTestStatus.GOOD, cfg.getTestStatus());
        assertEquals(0, cfg.getConsecutiveFailures());
    }

    /**
     * <p>A tunnel promoted on traffic proof still owes a real test. The promotion
     * is an inference from data that arrived, and once the tunnel reads GOOD the
     * cadence treats it as healthy - so without the request the inference stays
     * unconfirmed for the rest of the tunnel's life.
     *
     * @throws Exception on reflection failure reading the pool's private tunnel list
     */
    @Test
    public void testPromotionOnTrafficAsksForAConfirmingTest() throws Exception {
        Assume.assumeTrue("No RouterContext available", _ctx != null);
        TunnelPool pool = createPool(true);
        PooledTunnelCreatorConfig cfg = config(1, true, true, pool);
        assertEquals(TunnelTestStatus.FAILING, cfg.getTestStatus());
        assertFalse(cfg.needsExpeditedTest());
        injectTunnel(pool, cfg);

        pool.clearFailingOnTraffic();

        assertEquals(TunnelTestStatus.GOOD, cfg.getTestStatus());
        assertTrue("the promotion must be confirmed by a test", cfg.needsExpeditedTest());
    }

    /**
     * <p>An inbound FAILING tunnel without recent traffic stays FAILING.
     *
     * @throws Exception on reflection failure reading the pool's private tunnel list
     */
    @Test
    public void testInboundFailingNotClearedWithoutTraffic() throws Exception {
        Assume.assumeTrue("No RouterContext available", _ctx != null);
        TunnelPool pool = createPool(true);
        PooledTunnelCreatorConfig cfg = config(1, true, false, pool);
        assertEquals(TunnelTestStatus.FAILING, cfg.getTestStatus());
        injectTunnel(pool, cfg);

        pool.clearFailingOnTraffic();

        assertEquals(TunnelTestStatus.FAILING, cfg.getTestStatus());
        assertEquals(1, cfg.getConsecutiveFailures());
    }

    /**
     * <p>A FAILED tunnel is NOT cleared by a single traffic proof — FAILED
     * means 3+ consecutive test failures, which is conclusively dead.  A
     * single packet may be a fluke (partial delivery, stale path).  Only
     * FAILING (1-2 failures) clears on one proof.
     *
     * @throws Exception on reflection failure reading the pool's private tunnel list
     */
    @Test
    public void testFailedNotClearedOnSingleTraffic() throws Exception {
        Assume.assumeTrue("No RouterContext available", _ctx != null);
        TunnelPool pool = createPool(true);
        PooledTunnelCreatorConfig cfg = config(3, true, true, pool);
        assertEquals(TunnelTestStatus.FAILED, cfg.getTestStatus());
        injectTunnel(pool, cfg);

        pool.clearFailingOnTraffic();

        assertEquals(TunnelTestStatus.FAILED, cfg.getTestStatus());
    }

    /**
     * <p>A FAILED tunnel whose traffic marker has aged out stays FAILED —
     * stale proof must not keep a dead tunnel selectable.
     *
     * @throws Exception on reflection failure reading the pool's private tunnel list
     */
    @Test
    public void testFailedNotClearedWithoutFreshTraffic() throws Exception {
        Assume.assumeTrue("No RouterContext available", _ctx != null);
        TunnelPool pool = createPool(true);
        PooledTunnelCreatorConfig cfg = config(3, true, false, pool);
        assertEquals(TunnelTestStatus.FAILED, cfg.getTestStatus());
        injectTunnel(pool, cfg);

        pool.clearFailingOnTraffic();

        assertEquals(TunnelTestStatus.FAILED, cfg.getTestStatus());
        assertEquals(3, cfg.getConsecutiveFailures());
    }

    /**
     * <p>Outbound tunnels are cleared on fresh traffic too: the marker is
     * stamped by SendSuccessJob on the remote reply, not on dispatch.
     *
     * @throws Exception on reflection failure reading the pool's private tunnel list
     */
    @Test
    public void testOutboundClearedOnFreshTraffic() throws Exception {
        Assume.assumeTrue("No RouterContext available", _ctx != null);
        TunnelPool pool = createPool(false);
        PooledTunnelCreatorConfig cfg = config(1, false, true, pool);
        assertEquals(TunnelTestStatus.FAILING, cfg.getTestStatus());
        injectTunnel(pool, cfg);

        pool.clearFailingOnTraffic();

        assertEquals(TunnelTestStatus.GOOD, cfg.getTestStatus());
        assertEquals(0, cfg.getConsecutiveFailures());
    }

    /**
     * <p>An outbound FAILING tunnel with no traffic at all stays FAILING.
     *
     * @throws Exception on reflection failure reading the pool's private tunnel list
     */
    @Test
    public void testOutboundNotClearedWithoutTraffic() throws Exception {
        Assume.assumeTrue("No RouterContext available", _ctx != null);
        TunnelPool pool = createPool(false);
        PooledTunnelCreatorConfig cfg = config(1, false, false, pool);
        assertEquals(TunnelTestStatus.FAILING, cfg.getTestStatus());
        injectTunnel(pool, cfg);

        pool.clearFailingOnTraffic();

        assertEquals(TunnelTestStatus.FAILING, cfg.getTestStatus());
        assertEquals(1, cfg.getConsecutiveFailures());
    }

    /**
     * <p>GOOD tunnels are untouched by the sweep.
     *
     * @throws Exception on reflection failure reading the pool's private tunnel list
     */
    @Test
    public void testGoodUnaffected() throws Exception {
        Assume.assumeTrue("No RouterContext available", _ctx != null);
        TunnelPool pool = createPool(true);
        PooledTunnelCreatorConfig cfg = config(0, true, true, pool);
        cfg.testSuccessful(100);
        assertEquals(TunnelTestStatus.GOOD, cfg.getTestStatus());
        injectTunnel(pool, cfg);

        pool.clearFailingOnTraffic();

        assertEquals(TunnelTestStatus.GOOD, cfg.getTestStatus());
        assertEquals(0, cfg.getConsecutiveFailures());
    }

    /**
     * <p>An inbound UNTESTED tunnel with verified inbound bytes + fresh traffic is
     * promoted to GOOD so LeaseSet building can publish it without waiting on a
     * TestJob that may never be scheduled.
     *
     * @throws Exception on reflection failure reading the pool's private tunnel list
     */
    @Test
    public void testInboundUntestedPromotedOnVerifiedTraffic() throws Exception {
        Assume.assumeTrue("No RouterContext available", _ctx != null);
        TunnelPool pool = createPool(true);
        PooledTunnelCreatorConfig cfg = config(0, true, true, pool);
        cfg.incrementVerifiedBytesTransferred(1024);
        assertEquals(TunnelTestStatus.UNTESTED, cfg.getTestStatus());
        injectTunnel(pool, cfg);

        pool.clearFailingOnTraffic();

        assertEquals(TunnelTestStatus.GOOD, cfg.getTestStatus());
    }

    /**
     * <p>An inbound mid-test tunnel with verified inbound bytes + fresh traffic is
     * promoted like its UNTESTED sibling. The round that left it TESTING may never
     * answer — it deferred for want of a partner leg, and a short pool cannot supply
     * one — while the delivery has already proven the tunnel works.
     *
     * @throws Exception on reflection failure reading the pool's private tunnel list
     */
    @Test
    public void testInboundMidTestPromotedOnVerifiedTraffic() throws Exception {
        Assume.assumeTrue("No RouterContext available", _ctx != null);
        TunnelPool pool = createPool(true);
        PooledTunnelCreatorConfig cfg = config(0, true, true, pool);
        cfg.incrementVerifiedBytesTransferred(1024);
        cfg.setTestStarted();
        assertEquals(TunnelTestStatus.TESTING, cfg.getTestStatus());
        injectTunnel(pool, cfg);

        pool.clearFailingOnTraffic();

        assertEquals("a tunnel delivering verified data stayed mid-test",
                     TunnelTestStatus.GOOD, cfg.getTestStatus());
    }

    /**
     * <p>A mid-test tunnel with fresh traffic but no verified bytes is not promoted —
     * a stamp says a packet was sent, and the round in flight is the thing that would
     * say it arrived.
     *
     * @throws Exception on reflection failure reading the pool's private tunnel list
     */
    @Test
    public void testInboundMidTestNotPromotedWithoutVerifiedBytes() throws Exception {
        Assume.assumeTrue("No RouterContext available", _ctx != null);
        TunnelPool pool = createPool(true);
        PooledTunnelCreatorConfig cfg = config(0, true, true, pool);
        cfg.setTestStarted();
        injectTunnel(pool, cfg);

        pool.clearFailingOnTraffic();

        assertEquals(TunnelTestStatus.TESTING, cfg.getTestStatus());
    }

    /**
     * <p>The standing the promotion reads, stated once: a transient FAILING is
     * outweighed by one proof, UNTESTED and TESTING need verified bytes, and a hard
     * failure or a GOOD tunnel is not this sweep's business. None of it applies
     * while a round holds the tunnel: that round is what settles the standing, and
     * promoting first zeroes the failure count the round is about to write to.
     */
    @Test
    public void testPromotionStanding() {
        assertTrue(TunnelPool.promotesOnTraffic(TunnelTestStatus.FAILING, 0, false));
        assertTrue(TunnelPool.promotesOnTraffic(TunnelTestStatus.UNTESTED, 1024, false));
        assertTrue(TunnelPool.promotesOnTraffic(TunnelTestStatus.TESTING, 1024, false));
        assertFalse(TunnelPool.promotesOnTraffic(TunnelTestStatus.UNTESTED, 0, false));
        assertFalse(TunnelPool.promotesOnTraffic(TunnelTestStatus.TESTING, 0, false));
        assertFalse(TunnelPool.promotesOnTraffic(TunnelTestStatus.FAILED, 1024, false));
        assertFalse(TunnelPool.promotesOnTraffic(TunnelTestStatus.GOOD, 1024, false));
        assertFalse(TunnelPool.promotesOnTraffic(TunnelTestStatus.TOO_SLOW, 1024, false));
        assertFalse(TunnelPool.promotesOnTraffic(TunnelTestStatus.OVER_BUDGET, 1024, false));
        // An outstanding round outranks every standing, the proof included.
        assertFalse(TunnelPool.promotesOnTraffic(TunnelTestStatus.FAILING, 0, true));
        assertFalse(TunnelPool.promotesOnTraffic(TunnelTestStatus.UNTESTED, 1024, true));
        assertFalse(TunnelPool.promotesOnTraffic(TunnelTestStatus.TESTING, 1024, true));
    }

    /**
     * <p>The sweep leaves a tunnel alone while a round holds it, and promotes it
     * once that round is gone. Without the gate the promotion zeroes the
     * consecutive-failure count and the data-trust budget, the round's own verdict
     * lands on a reset counter, and the sweep and the round trade the standing for
     * the tunnel's whole life - measured as 76 promotions of one pool's outbound
     * tunnels in ten minutes, every one of them still unverified.
     *
     * @throws Exception on reflection failure reading the pool's private tunnel list
     */
    @Test
    public void testMidTestNotPromotedWhileRoundOutstanding() throws Exception {
        Assume.assumeTrue("No RouterContext available", _ctx != null);
        TunnelPool pool = createPool(true);
        PooledTunnelCreatorConfig cfg = config(0, true, true, pool);
        cfg.incrementVerifiedBytesTransferred(1024);
        cfg.setTestStarted();
        TunnelId hopZero = new TunnelId(778899L);
        cfg.getConfig(0).setReceiveTunnelId(hopZero);
        injectTunnel(pool, cfg);
        ConcurrentHashMap<Long, TestJob> rounds = TestJob.batchState(_ctx).runningTests;
        rounds.put(Long.valueOf(hopZero.getTunnelId()), mock(TestJob.class));
        try {
            assertTrue(TestJob.hasRoundOutstanding(_ctx, cfg));
            pool.clearFailingOnTraffic();
            assertEquals(TunnelTestStatus.TESTING, cfg.getTestStatus());

            rounds.remove(Long.valueOf(hopZero.getTunnelId()));
            assertFalse(TestJob.hasRoundOutstanding(_ctx, cfg));
            pool.clearFailingOnTraffic();
            assertEquals(TunnelTestStatus.GOOD, cfg.getTestStatus());
        } finally {
            rounds.remove(Long.valueOf(hopZero.getTunnelId()));
        }
    }

    /**
     * <p>An inbound UNTESTED tunnel with fresh traffic but no verified bytes is NOT
     * promoted — without proof of arrival it must wait for a real test.
     *
     * @throws Exception on reflection failure reading the pool's private tunnel list
     */
    @Test
    public void testInboundUntestedNotPromotedWithoutVerifiedBytes() throws Exception {
        Assume.assumeTrue("No RouterContext available", _ctx != null);
        TunnelPool pool = createPool(true);
        PooledTunnelCreatorConfig cfg = config(0, true, true, pool);
        assertEquals(0, cfg.getVerifiedBytesTransferred());
        assertEquals(TunnelTestStatus.UNTESTED, cfg.getTestStatus());
        injectTunnel(pool, cfg);

        pool.clearFailingOnTraffic();

        assertEquals(TunnelTestStatus.UNTESTED, cfg.getTestStatus());
    }

    /**
     * <p>A traffic-proven UNTESTED inbound tunnel is a LeaseSet top-up candidate.
     *
     * @throws Exception not expected; the body only builds the config and asserts
     */
    @Test
    public void testTrafficProvenUntestedIsLeaseCandidate() throws Exception {
        Assume.assumeTrue("No RouterContext available", _ctx != null);
        TunnelPool pool = createPool(true);
        PooledTunnelCreatorConfig cfg = config(0, true, true, pool);
        cfg.incrementVerifiedBytesTransferred(1024);
        long now = System.currentTimeMillis();
        cfg.setExpiration(now + 600_000L);
        long expireAfter = now - TestJob.TRAFFIC_PROOF_MS - 1; // far future expiry
        assertTrue(TunnelPool.isTrafficProvenTopUpCandidate(cfg, expireAfter, now));
    }

    /**
     * <p>A mid-test tunnel that is delivering data is a top-up candidate too: the
     * proof is the delivery, and a round that started and then deferred for want of
     * a partner leg leaves the tunnel TESTING while it carries verified bytes.
     *
     * @throws Exception not expected; the body only builds the config and asserts
     */
    @Test
    public void testTrafficProvenMidTestIsLeaseCandidate() throws Exception {
        Assume.assumeTrue("No RouterContext available", _ctx != null);
        TunnelPool pool = createPool(true);
        PooledTunnelCreatorConfig cfg = config(0, true, true, pool);
        cfg.incrementVerifiedBytesTransferred(1024);
        cfg.setTestStarted();
        long now = System.currentTimeMillis();
        cfg.setExpiration(now + 600_000L);
        long expireAfter = now - TestJob.TRAFFIC_PROOF_MS - 1;
        assertTrue(TunnelPool.isTrafficProvenTopUpCandidate(cfg, expireAfter, now));
    }

    /**
     * <p>A recorded result against the tunnel outranks the delivery evidence and
     * keeps it out of the first tier, whatever it carried.
     *
     * @throws Exception not expected; the body only builds the config and asserts
     */
    @Test
    public void testTrafficProvenFailingIsNotLeaseCandidate() throws Exception {
        Assume.assumeTrue("No RouterContext available", _ctx != null);
        TunnelPool pool = createPool(true);
        PooledTunnelCreatorConfig cfg = config(0, true, true, pool);
        cfg.incrementVerifiedBytesTransferred(1024);
        cfg.setTestFailing();
        long now = System.currentTimeMillis();
        cfg.setExpiration(now + 600_000L);
        long expireAfter = now - TestJob.TRAFFIC_PROOF_MS - 1;
        assertFalse(TunnelPool.isTrafficProvenTopUpCandidate(cfg, expireAfter, now));
    }

    /**
     * <p>No verified bytes → not a lease candidate even with recent traffic.
     *
     * @throws Exception not expected; the body only builds the config and asserts
     */
    @Test
    public void testTrafficProvenUntestedNeedsVerifiedBytes() throws Exception {
        Assume.assumeTrue("No RouterContext available", _ctx != null);
        TunnelPool pool = createPool(true);
        PooledTunnelCreatorConfig cfg = config(0, true, true, pool);
        long now = System.currentTimeMillis();
        cfg.setExpiration(now + 600_000L);
        long expireAfter = now - TestJob.TRAFFIC_PROOF_MS - 1;
        assertFalse(TunnelPool.isTrafficProvenTopUpCandidate(cfg, expireAfter, now));
    }

    /**
     * <p>A GOOD tunnel is not an UNTESTED top-up candidate (already counted separately).
     *
     * @throws Exception not expected; the body only builds the config and asserts
     */
    @Test
    public void testGoodNotUntestedLeaseCandidate() throws Exception {
        Assume.assumeTrue("No RouterContext available", _ctx != null);
        TunnelPool pool = createPool(true);
        PooledTunnelCreatorConfig cfg = config(0, true, true, pool);
        cfg.incrementVerifiedBytesTransferred(1024);
        cfg.testSuccessful(100);
        long now = System.currentTimeMillis();
        cfg.setExpiration(now + 600_000L);
        long expireAfter = now - TestJob.TRAFFIC_PROOF_MS - 1;
        assertFalse(TunnelPool.isTrafficProvenTopUpCandidate(cfg, expireAfter, now));
    }

    /**
     * <p>Expiring within the propagation window is not eligible.
     *
     * @throws Exception not expected; the body only builds the config and asserts
     */
    @Test
    public void testExpiringUntestedNotLeaseCandidate() throws Exception {
        Assume.assumeTrue("No RouterContext available", _ctx != null);
        TunnelPool pool = createPool(true);
        PooledTunnelCreatorConfig cfg = config(0, true, true, pool);
        cfg.incrementVerifiedBytesTransferred(1024);
        long now = System.currentTimeMillis();
        cfg.setExpiration(now); // tunnel expires now, before the propagation deadline
        long expireAfter = now;
        assertFalse(TunnelPool.isTrafficProvenTopUpCandidate(cfg, expireAfter, now));
    }
}
