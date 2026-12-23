package net.i2p.router.tunnel.pool;

import static org.junit.Assert.*;
import static org.mockito.Mockito.*;

import java.lang.reflect.Field;
import java.util.List;
import java.util.concurrent.ConcurrentHashMap;

import org.junit.Assume;
import org.junit.BeforeClass;
import org.junit.Test;

import net.i2p.data.DataHelper;
import net.i2p.data.TunnelId;
import net.i2p.router.RouterContext;
import net.i2p.router.RouterTestHelper;
import net.i2p.router.TunnelInfo;
import net.i2p.router.TunnelPoolSettings;
import net.i2p.router.TunnelTestStatus;
import net.i2p.router.tunnel.TunnelCreatorConfig;

/**
 * <p>A TESTING standing is a promise that a verdict is on its way, and the pool
 * keeps its end of that bargain: it protects the tunnel from replacement, ranks it
 * as mid-test when topping up a LeaseSet, and leaves it alone in the traffic sweep.
 * A standing that outlives its round keeps the protection with no verdict coming,
 * so the pool has to notice. These tests pin the bound it notices at, that a round
 * still claimed is never touched however old its stamp, and that the recovery
 * returns the tunnel to the standing that asks for a test rather than inventing a
 * verdict.
 *
 * @since 0.9.72+
 */
public class TunnelPoolStaleTestingTest {

    /**
     * <p>JUnit fixture object; each test builds its own pool and configs, so the
     * instance itself carries no state.
     */
    public TunnelPoolStaleTestingTest() {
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
     * @param isInbound true to build a client inbound pool, false for an outbound
     *                  one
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
     * @param cfg the config appended to the pool's tunnel list as if it had just
     *            been built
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
     * <p>Move a config's round claim back in time, the way an abandoned round
     * leaves it. The claim is stamped by {@code setTestStarted()} and has no
     * setter, so the test reaches for the field rather than widening the API for
     * itself.
     *
     * @param cfg the config whose claim to age
     * @param ageMs how long ago the round claimed the tunnel
     * @throws Exception if the claim field is gone or reflection is not allowed
     *                   to open it
     */
    private static void ageRoundClaim(TunnelCreatorConfig cfg, long ageMs) throws Exception {
        Field field = TunnelCreatorConfig.class.getDeclaredField("_testStartedAt");
        field.setAccessible(true);
        field.setLong(cfg, System.currentTimeMillis() - ageMs);
    }

    /**
     * <p>A mid-test config whose round claimed it the given age ago.
     *
     * @param owner pool that will hold the config, used for the parent-tunnel
     *              lookups the config does
     * @param isInbound true for an inbound tunnel, false for an outbound one - the
     *                  direction decides which hop-0 id a round claim is keyed on
     * @param ageMs how long ago the round claimed the tunnel; -1 leaves the claim
     *              unstamped, as a tunnel that was never tested has it
     * @return a config in TESTING standing with that claim age
     * @throws Exception if the claim could not be aged
     */
    private static PooledTunnelCreatorConfig midTestConfig(TunnelPool owner, boolean isInbound,
                                                           long ageMs) throws Exception {
        PooledTunnelCreatorConfig cfg = new PooledTunnelCreatorConfig(_ctx, 3, isInbound, null, owner);
        cfg.setTestStarted();
        if (ageMs >= 0) {ageRoundClaim(cfg, ageMs);}
        return cfg;
    }

    /** <p>A claim of 0 means the tunnel was never tested, which is not a stale
     * mid-test standing and earns no recovery. */
    @Test
    public void neverClaimedIsNotStale() {
        assertFalse(TunnelPool.isStaleTestStanding(0, 12345L));
    }

    /** <p>A claim inside the window is a round that may still be running. */
    @Test
    public void recentClaimIsNotStale() {
        long now = 6 * 60 * 60 * 1000L;
        assertFalse(TunnelPool.isStaleTestStanding(now - 1000, now));
        assertFalse(TunnelPool.isStaleTestStanding(now - TunnelPool.TESTING_STALE_MS + 1000, now));
    }

    /** <p>The window is inclusive at its bound, and anything past it is stale: a
     * dispatched round is over inside the test period, twice over by this bound. */
    @Test
    public void claimPastTheWindowIsStale() {
        long now = 6 * 60 * 60 * 1000L;
        assertTrue(TunnelPool.isStaleTestStanding(now - TunnelPool.TESTING_STALE_MS, now));
        assertTrue(TunnelPool.isStaleTestStanding(now - 5 * 60 * 60 * 1000L, now));
    }

    /**
     * <p>A tunnel whose round claim has aged out and which no round holds goes back
     * to UNTESTED, the standing that queues it for a test again.
     *
     * @throws Exception on reflection failure reading the pool's private tunnel list
     */
    @Test
    public void staleMidTestTunnelGoesBackToUntested() throws Exception {
        Assume.assumeTrue("No RouterContext available", _ctx != null);
        TunnelPool pool = createPool(false);
        PooledTunnelCreatorConfig cfg = midTestConfig(pool, false, TunnelPool.TESTING_STALE_MS + 60 * 1000L);
        injectTunnel(pool, cfg);

        assertEquals(1, pool.resetStaleTestStanding());
        assertEquals(TunnelTestStatus.UNTESTED, cfg.getTestStatus());
    }

    /**
     * <p>A recent claim is left alone: the round is still owed its chance to answer.
     *
     * @throws Exception on reflection failure reading the pool's private tunnel list
     */
    @Test
    public void liveMidTestTunnelIsLeftAlone() throws Exception {
        Assume.assumeTrue("No RouterContext available", _ctx != null);
        TunnelPool pool = createPool(false);
        PooledTunnelCreatorConfig cfg = midTestConfig(pool, false, 5000);
        injectTunnel(pool, cfg);

        assertEquals(0, pool.resetStaleTestStanding());
        assertEquals(TunnelTestStatus.TESTING, cfg.getTestStatus());
    }

    /**
     * <p>The claim, not the clock, decides what is running: a tunnel a round still
     * holds is never reset, however old its stamp.
     *
     * @throws Exception on reflection failure reading the pool's private tunnel list
     */
    @Test
    public void claimedRoundIsNeverReset() throws Exception {
        Assume.assumeTrue("No RouterContext available", _ctx != null);
        TunnelPool pool = createPool(true);
        PooledTunnelCreatorConfig cfg = midTestConfig(pool, true, 60 * 60 * 1000L);
        TunnelId hopZero = new TunnelId(445566L);
        cfg.getConfig(0).setReceiveTunnelId(hopZero);
        injectTunnel(pool, cfg);
        ConcurrentHashMap<Long, TestJob> rounds = TestJob.batchState(_ctx).runningTests;
        rounds.put(Long.valueOf(hopZero.getTunnelId()), mock(TestJob.class));
        try {
            assertEquals(0, pool.resetStaleTestStanding());
            assertEquals(TunnelTestStatus.TESTING, cfg.getTestStatus());
        } finally {
            rounds.remove(Long.valueOf(hopZero.getTunnelId()));
        }
    }

    /**
     * <p>A pool with nothing stale reports nothing, so the sweep stays silent in
     * the normal case.
     *
     * @throws Exception on reflection failure reading the pool's private tunnel list
     */
    @Test
    public void cleanPoolReportsNothing() throws Exception {
        Assume.assumeTrue("No RouterContext available", _ctx != null);
        TunnelPool pool = createPool(true);
        PooledTunnelCreatorConfig good = new PooledTunnelCreatorConfig(_ctx, 3, true, null, pool);
        good.clearTestFailures();
        injectTunnel(pool, good);

        assertEquals(0, pool.resetStaleTestStanding());
        assertEquals(TunnelTestStatus.GOOD, good.getTestStatus());
    }

    /**
     * <p>The row names the pool, because the count alone cannot be acted on, and
     * carries the bound the tunnel was judged against with its unit.
     */
    @Test
    public void rowNamesThePoolAndTheBound() {
        String row = TunnelPoolManager.staleTestStandingRow(3, "Client pool skank.i2p");
        assertTrue(row, row.startsWith("Resetting stale test standings -> Returned 3 tunnels"));
        assertTrue(row, row.contains("Client pool skank.i2p"));
        // the bound comes from the house duration formatter, so the test asks it
        // what it says rather than pinning a form it may change
        assertTrue(row, row.contains("Claim older than: " +
                                     DataHelper.formatDuration(TunnelPool.TESTING_STALE_MS)));
    }
}
