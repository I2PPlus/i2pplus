package net.i2p.router.tunnel.pool;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertTrue;

import org.junit.Test;

/**
 * <p>Tests for the failure-scaled pre-build window
 * ({@link TunnelPool#computePreBuildWindowMs(double)},
 * {@link TunnelPool#timeoutRate(long, long)}, and
 * {@link TunnelPool#rotateWindowStart(long, long, long)}): replacement builds
 * start earlier when the pool's builds are timing out, capped so the pool is
 * not kept in perpetual build mode.
 * <p>The lease-floor widening and its lifetime bound
 * ({@link TunnelPool#preBuildWindowCapMs(long)} and
 * {@link TunnelPool#widenForLeaseFloorMs(long, long, long)}) are covered here
 * too. A hosted pool's window has to stay wide enough that it always holds
 * tunnels long enough to contribute a lease, and narrow enough that it is not
 * in build mode for most of each tunnel's life — measured on a live router, an
 * 8m window on an 11m lifetime left one 4-tunnel pool spending 55 build passes
 * and 105 failed builds per 75s to create 17 tunnels.
 *
 * @since 0.9.71+
 */
public class PreBuildWindowTest {

    /** <p>The unscaled proactive replacement window. */
    private static final long BASE = TunnelPool.PRE_BUILD_WINDOW_MS;
    /** <p>Cap on the failure-scaled window. */
    private static final long MAX = TunnelPool.MAX_PRE_BUILD_WINDOW_MS;
    /** <p>Least life a tunnel may have to contribute a lease. */
    private static final long FLOOR = TunnelPool.LEASE_MIN_REMAINING_MS;
    /** <p>The standard tunnel lifetime: 10m plus the 1m grace. */
    private static final long LIFETIME = 660 * 1000L;

    /**
     * <p>JUnit creates one instance per test method; every value under test is
     * static, so the instance carries no state.
     */
    public PreBuildWindowTest() {
    }

    /**
     * <p>A pool whose builds never time out keeps the base window — it needs no
     * extra lead time.
     */
    @Test
    public void testBaseWindowAtZeroRate() {
        assertEquals(BASE, TunnelPool.computePreBuildWindowMs(0.0));
    }

    /**
     * <p>The window grows linearly with the timeout rate, up to the cap: each
     * timed-out attempt burns a full reply budget before the next try starts.
     */
    @Test
    public void testScalesLinearlyWithRate() {
        assertEquals(BASE + BASE / 2, TunnelPool.computePreBuildWindowMs(0.5));
        assertEquals(2 * BASE, TunnelPool.computePreBuildWindowMs(1.0));
    }

    /**
     * <p>Rates above 1.0 cannot buy more lead time — the cap holds, so a pool is
     * never in build mode for its whole lifetime.
     */
    @Test
    public void testCapsAtMaxWindow() {
        assertEquals(MAX, TunnelPool.computePreBuildWindowMs(2.0));
        assertEquals(MAX, TunnelPool.computePreBuildWindowMs(Double.MAX_VALUE));
        // 3min * 2 = 6min exactly hits the cap
        assertTrue(TunnelPool.computePreBuildWindowMs(1.0) <= MAX);
    }

    /**
     * <p>Absent or nonsense statistics are not evidence of failure, so they keep
     * the base window rather than the widened one.
     */
    @Test
    public void testMissingDataKeepsBaseWindow() {
        assertEquals(BASE, TunnelPool.computePreBuildWindowMs(Double.NaN));
        assertEquals(BASE, TunnelPool.computePreBuildWindowMs(-1.0));
    }

    // --- preBuildWindowCapMs ---

    /**
     * <p>The ceiling is half the tunnel lifetime, so at most half the pool is
     * ever counted as needing a replacement.
     */
    @Test
    public void testCapIsHalfTheLifetime() {
        assertEquals(LIFETIME / 2, TunnelPool.preBuildWindowCapMs(LIFETIME));
        assertEquals(5 * 60 * 1000L, TunnelPool.preBuildWindowCapMs(10 * 60 * 1000L));
    }

    /**
     * <p>A tuned pool with a short lifetime still gets the base window — the
     * ceiling may not push a pool below the lead time a fresh build needs.
     */
    @Test
    public void testCapNeverBelowBaseWindow() {
        // a 2m tuned pool: half of it is 1m, below the 3m base window
        assertEquals(BASE, TunnelPool.preBuildWindowCapMs(2 * 60 * 1000L));
    }

    /**
     * <p>For a lifetime shorter than the base window the ceiling is the base
     * window, which already runs past the lifetime — the pre-existing state of a
     * heavily tuned pool, not something the ceiling introduces.
     */
    @Test
    public void testCapNeverBelowBaseWindowForATinyLifetime() {
        // a 1m tuned pool: half is 30s, and the base window is the floor
        assertEquals(BASE, TunnelPool.preBuildWindowCapMs(60 * 1000L));
    }

    /**
     * <p>Missing lifetime data (0 or negative) keeps the base window rather than
     * collapsing the window to nothing and stopping replacement builds.
     */
    @Test
    public void testCapWithNoLifetimeIsBaseWindow() {
        assertEquals(BASE, TunnelPool.preBuildWindowCapMs(0));
        assertEquals(BASE, TunnelPool.preBuildWindowCapMs(-1));
    }

    // --- widenForLeaseFloorMs ---

    /**
     * <p>The regression: the lease-floor widening used to be added after the
     * failure cap with no further bound, so a pool already scaled to 4m ran on
     * 7m of an 11m lifetime. The lifetime ceiling now clips it.
     */
    @Test
    public void testWideningIsBoundedByTheLifetimeCap() {
        // 3m base + 3m floor = 6m, over the 5.5m cap for an 11m lifetime
        long widened = TunnelPool.widenForLeaseFloorMs(BASE, FLOOR, LIFETIME);
        assertEquals(LIFETIME / 2, widened);
    }

    /**
     * <p>The ceiling must not undo the lead time the pool earned from its own
     * build-timeout rate — a pool at the 6m failure cap keeps 6m even though the
     * lifetime ceiling for a standard pool is 5.5m.
     */
    @Test
    public void testWideningNeverLowersTheFailureScaledWindow() {
        assertEquals(MAX, TunnelPool.widenForLeaseFloorMs(MAX, FLOOR, LIFETIME));
    }

    /**
     * <p>When the widened window fits under the ceiling it applies in full, so a
     * pool with a longer lifetime still starts replacements a lease-floor early.
     */
    @Test
    public void testWideningAppliesInFullWhenItFitsTheCap() {
        // a 14m lifetime caps at 7m, so 3m + 3m is not clipped
        assertEquals(BASE + FLOOR,
                     TunnelPool.widenForLeaseFloorMs(BASE, FLOOR, 14 * 60 * 1000L));
    }

    /**
     * <p>Even clipped, the window must stay clear of the lease floor by a useful
     * margin: a replacement started at the floor alone would arrive after the
     * oldest tunnel stopped being advertisable.
     */
    @Test
    public void testWideningStaysAboveTheLeaseFloor() {
        long widened = TunnelPool.widenForLeaseFloorMs(BASE, FLOOR, LIFETIME);
        assertTrue(widened > FLOOR + BASE / 2);
    }

    // --- timeoutRate ---

    /**
     * <p>No attempts, or nonsense inputs, are no evidence of failure: the rate is
     * zero.
     */
    @Test
    public void testRateWithNoAttemptsIsZero() {
        assertEquals(0.0, TunnelPool.timeoutRate(0, 0), 0.0001);
        assertEquals(0.0, TunnelPool.timeoutRate(0, 5), 0.0001);
        assertEquals(0.0, TunnelPool.timeoutRate(-1, -1), 0.0001);
    }

    /**
     * <p>A window with attempts and no timeouts is a healthy pool.
     */
    @Test
    public void testRateWithNoTimeoutsIsZero() {
        assertEquals(0.0, TunnelPool.timeoutRate(10, 0), 0.0001);
    }

    /**
     * <p>The rate is the timeout share of the attempts in the window, and every
     * attempt timing out is exactly 1.0.
     */
    @Test
    public void testRateIsFractionOfAttempts() {
        assertEquals(0.25, TunnelPool.timeoutRate(8, 2), 0.0001);
        assertEquals(1.0, TunnelPool.timeoutRate(4, 4), 0.0001);
    }

    /**
     * <p>Counters that disagree (more timeouts than attempts) cannot produce a
     * rate above 1.0, and negative timeouts count as none.
     */
    @Test
    public void testRateClampedWhenTimeoutsExceedAttempts() {
        assertEquals(1.0, TunnelPool.timeoutRate(3, 7), 0.0001);
        // Nonsense inputs (negative timeouts) count as no timeouts
        assertEquals(0.0, TunnelPool.timeoutRate(1, -2), 0.0001);
    }

    // --- rotateWindowStart ---

    /**
     * <p>The first observation opens the statistics window at its own timestamp.
     */
    @Test
    public void testFirstObservationStartsWindow() {
        assertEquals(1_000L, TunnelPool.rotateWindowStart(0, 1_000L, 60_000L));
        assertEquals(1_000L, TunnelPool.rotateWindowStart(-5, 1_000L, 60_000L));
    }

    /**
     * <p>Inside the window the start is kept, so the rate is measured over a
     * full period rather than a partial one.
     */
    @Test
    public void testWindowKeepsStartWhileFresh() {
        assertEquals(1_000L, TunnelPool.rotateWindowStart(1_000L, 60_999L, 60_000L));
    }

    /**
     * <p>Past the period the window starts at the current time, so a stale
     * window cannot keep reporting an old failure rate forever.
     */
    @Test
    public void testWindowRotatesWhenExpired() {
        assertEquals(61_000L, TunnelPool.rotateWindowStart(1_000L, 61_000L, 60_000L));
        assertEquals(120_000L, TunnelPool.rotateWindowStart(1_000L, 120_000L, 60_000L));
    }

    // --- end-to-end: a full-timeout pool gets the maximum lead time ---

    /**
     * <p>The two halves compose: a window of nothing but timeouts scales the
     * base window to its doubled value.
     */
    @Test
    public void testFullTimeoutPoolGetsDoubleWindow() {
        double rate = TunnelPool.timeoutRate(4, 4);
        assertEquals(2 * BASE, TunnelPool.computePreBuildWindowMs(rate));
    }
}
