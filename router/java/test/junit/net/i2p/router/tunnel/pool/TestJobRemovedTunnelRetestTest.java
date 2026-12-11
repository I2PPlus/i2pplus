package net.i2p.router.tunnel.pool;

import static org.junit.Assert.*;
import static org.mockito.Mockito.*;

import net.i2p.data.TunnelId;
import net.i2p.router.Job;
import net.i2p.router.JobQueue;
import net.i2p.router.RouterContext;
import net.i2p.router.RouterTestHelper;
import net.i2p.router.TunnelInfo;
import net.i2p.router.TunnelPoolSettings;

import org.junit.After;
import org.junit.Assume;
import org.junit.Before;
import org.junit.Test;

/**
 * <p>Pins that a tunnel taken out of its pool stops being tested.
 *
 * <p>{@code TunnelPool.removeTunnel()} drops the tunnel from the pool's list
 * and leaves its config — gateway ID and expiration included — untouched, and
 * the retest chain only asked the config whether the tunnel still had
 * lifetime left.  A tunnel rotated out early therefore kept re-arming a round
 * every retest period until its config expired, each parked round holding a
 * TestJob instance slot, a running-test registration and a per-pool claim.
 * Measured over 18 minutes on a live router: 49 tunnels appeared in the test
 * log while the instance gauge climbed monotonically from 94 to 477, about 21
 * a minute — one per tunnel built, none released — against a bound of 512.
 *
 * @since 0.9.72+
 */
public class TestJobRemovedTunnelRetestTest {

    /** <p>Far future for the config expiration, so the lifetime gate passes. */
    private static final long FAR_FUTURE_MS = 10 * 60 * 1000L;

    /** <p>Gateway tunnel ID of the tunnel under test. */
    private static final long GATEWAY_ID = 42L;

    private RouterContext _ctx;
    private JobQueue _queue;

    /**
     * <p>Builds a context with a real job queue, so the scheduling decision
     * writes to the queue the router would use.  Without a context every
     * case here is skipped rather than passed.
     */
    @Before
    public void setUp() {
        _ctx = RouterTestHelper.newContext();
        Assume.assumeTrue("No RouterContext available", _ctx != null);
        _queue = _ctx.jobQueue();
    }

    /**
     * <p>Stops the queue and releases the instance slots the test claimed, so a
     * later test in the same JVM starts from an empty batch state.
     */
    @After
    public void tearDown() {
        if (_queue != null) {
            // shutdown() also reclaims the batch-test state, so the instance
            // slots and registrations these tests claim do not leak into the
            // next test in the same JVM.  It is package-private, hence the
            // reflection.
            try {
                java.lang.reflect.Method m = JobQueue.class.getDeclaredMethod("shutdown");
                m.setAccessible(true);
                m.invoke(_queue);
            } catch (ReflectiveOperationException e) {
                fail("could not shut the job queue down: " + e);
            }
        }
    }

    /**
     * <p>A pool that is alive but no longer holds the tunnel must not re-arm the
     * round: the instance, its registration and its pool claim are released
     * instead of being held until the config expires.
     */
    @Test
    public void testRemovedTunnelIsNotRetestScheduled() {
        TunnelPool pool = alivePool();
        when(pool.getTunnel(any(TunnelId.class))).thenReturn(null);
        TestJob job = new TestJob(_ctx, cfgWithGatewayId(), pool);

        assertFalse("a removed tunnel needs no further tests",
                    job.scheduleRetest(false, false));
        // The pump job the constructor queued is not a round; only a TestJob
        // in the timed set means the removed tunnel was re-armed.
        for (Job queued : timedJobs()) {
            assertFalse("a round was re-armed for a removed tunnel",
                        queued instanceof TestJob);
        }
    }

    /**
     * <p>The same job, with the tunnel still in the pool, does get re-armed —
     * the membership gate rejects removals, not live tunnels.
     */
    @Test
    public void testTunnelStillInPoolIsRetestScheduled() {
        TunnelPool pool = alivePool();
        when(pool.getTunnel(any(TunnelId.class))).thenReturn(mock(TunnelInfo.class));
        TestJob job = new TestJob(_ctx, cfgWithGatewayId(), pool);

        assertTrue("a pooled tunnel keeps its retest chain",
                   job.scheduleRetest(false, false));
        // Identity, not contains(): the timed set is ordered on the start time
        // setStartAfter() mutates in place, so a key-based lookup is unreliable.
        boolean rearmed = false;
        for (Job queued : timedJobs()) {
            if (queued == job) {
                rearmed = true;
            }
        }
        assertTrue("the same instance is back in the timed queue", rearmed);
    }

    /**
     * <p>The queue's timed set — where a re-armed round lands, since its start
     * is in the future.
     *
     * @return the contents of {@code JobQueue._timedJobs}
     */
    @SuppressWarnings("unchecked")
    private java.util.Collection<Job> timedJobs() {
        try {
            java.lang.reflect.Field f = JobQueue.class.getDeclaredField("_timedJobs");
            f.setAccessible(true);
            return (java.util.Collection<Job>) f.get(_queue);
        } catch (ReflectiveOperationException e) {
            throw new AssertionError("could not read the timed queue", e);
        }
    }

    /**
     * <p>A pool that is alive, non-exploratory, and inbound — the shape a client
     * inbound pool presents to the test.
     *
     * @return the mock pool
     */
    private static TunnelPool alivePool() {
        TunnelPool pool = mock(TunnelPool.class);
        TunnelPoolSettings settings = mock(TunnelPoolSettings.class);
        when(settings.isInbound()).thenReturn(true);
        when(pool.getSettings()).thenReturn(settings);
        when(pool.isAlive()).thenReturn(true);
        return pool;
    }

    /**
     * <p>A fully built, long-lived inbound tunnel config: gateway ID set,
     * expiration far in the future, nothing failed.
     *
     * @return the mock config
     */
    private static PooledTunnelCreatorConfig cfgWithGatewayId() {
        PooledTunnelCreatorConfig cfg = mock(PooledTunnelCreatorConfig.class);
        when(cfg.isInbound()).thenReturn(true);
        TunnelId id = mock(TunnelId.class);
        when(id.getTunnelId()).thenReturn(GATEWAY_ID);
        when(cfg.getReceiveTunnelId(0)).thenReturn(id);
        when(cfg.getExpiration()).thenReturn(System.currentTimeMillis() + FAR_FUTURE_MS);
        return cfg;
    }
}
