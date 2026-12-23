package net.i2p.router.tunnel.pool;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;

import static org.junit.Assert.assertArrayEquals;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotEquals;
import static org.junit.Assert.assertSame;
import static org.junit.Assert.assertTrue;
import static org.mockito.Mockito.mock;

import org.junit.Test;

/**
 * <p>The reconfigure throttle that decides whether a dispatch pass may reconfigure
 * a pool, and whether a pass is allowed to charge itself for a pool it was never
 * going to reconfigure.
 * <p>The throttle is a rule about a pool, but the wanted list is a list of
 * builds: {@link BuildExecutor#calculatePairedBuilds} adds a pool once per build
 * it wants, so a pool six builds short in both directions is twelve entries and
 * eleven of them are decided by this predicate before the pass reaches them.
 * Measured live on 2026-12-09 over 38 passes, the pass had 16 slots, spent 14.6
 * of them on entries that were deferred on arrival, and started 1.4 builds. The
 * pins below are what the fix and the counter are judged against.
 *
 * @since 0.9.72+
 */
public class BuildExecutorConfigureThrottleTest {

    /** <p>The window a pool is held off for, as the executor applies it. */
    private static final long WINDOW = BuildExecutor.CONFIGURE_THROTTLE_MS;

    /** <p>The instant the throttle is asked about. */
    private static final long NOW = 10_000_000L;

    /** <p>Runs the predicate; it holds no state. */
    public BuildExecutorConfigureThrottleTest() {}

    /**
     * <p>Asks the predicate about a pool configured <code>agoMs</code> before
     * {@link #NOW}.
     *
     * @param agoMs how long ago the pool was last configured
     * @param inProgress builds that pool has in flight
     * @return true when a reconfigure of that pool would be skipped
     */
    private static boolean throttledAgo(long agoMs, int inProgress) {
        return BuildExecutor.configureThrottled(Long.valueOf(NOW - agoMs), NOW, WINDOW, inProgress);
    }

    /** <p>A pool the executor has never configured is never throttled. */
    @Test
    public void aPoolNeverConfiguredIsNotThrottled() {
        assertFalse(BuildExecutor.configureThrottled(null, NOW, WINDOW, 9));
    }

    /**
     * <p>A pool configured inside the window with builds already in flight is
     * throttled. This is the case the throttle exists for: the hot path is
     * {@link net.i2p.router.tunnel.pool.ClientPeerSelector#selectPeers}, and a
     * pool with work outstanding does not need another selection.
     */
    @Test
    public void aRecentConfigureWithBuildsInFlightIsThrottled() {
        assertTrue(throttledAgo(WINDOW - 1, 2));
    }

    /**
     * <p>The window is exclusive at its own length: a configure exactly one window
     * ago is old enough, or a pool would be held off forever by a clock that
     * only ever lands on the boundary.
     */
    @Test
    public void theWindowEndsAtItsOwnLength() {
        assertFalse(throttledAgo(WINDOW, 5));
        assertTrue(throttledAgo(WINDOW - 1, 5));
    }

    /**
     * <p>One build in flight does not hold the pool off. A pool whose LeaseSet is
     * incomplete must be able to ask again; the throttle only applies once it
     * already has two builds outstanding.
     */
    @Test
    public void oneBuildInFlightDoesNotThrottle() {
        assertFalse(throttledAgo(1, 1));
        assertFalse(throttledAgo(1, 0));
    }

    /** <p>Two builds in flight is where the throttle starts. */
    @Test
    public void twoBuildsInFlightStartsTheThrottle() {
        assertTrue(throttledAgo(1, 2));
    }

    /**
     * <p>The window spans several dispatch passes, which is what makes the queued
     * entries of a throttled pool dead weight rather than a second chance: a
     * pool held off at 10s is held off for five passes at the 2s cadence, and
     * each pass re-queues the same entries.
     */
    @Test
    public void theWindowSpansSeveralPasses() {
        long passesHeld = WINDOW / BuildExecutor.MIN_BUILD_SPACING_MS;
        assertTrue("the throttle must outlast a pass to be worth filtering on", passesHeld > 1);
        assertEquals("five passes at the current cadence", 5, passesHeld);
    }

    /**
     * <p>A clock that runs backwards (an NTP correction) must not hold a pool off
     * for the whole window plus the skew: a negative age is older than the
     * window, not younger.
     */
    @Test
    public void aClockCorrectionDoesNotExtendTheWindow() {
        assertFalse(throttledAgo(-5_000L, 4));
    }

    // ---------- what a pass reports when it sets entries aside ----------

    /**
     * <p>A pool that wants four builds is one pool and four entries, and the pass has
     * to report both. On a live router on 2026-12-23 the same throttle read 51.8 a
     * pass and 14.7 a minute later, and the single counter - named "Pools" while it
     * counted entries - could not say whether fifty pools were held off or four pools
     * holding twelve builds each. Those two need opposite changes to the window.
     */
    @Test
    public void entriesAndPoolsAreCountedApart() {
        TunnelPool a = mock(TunnelPool.class);
        TunnelPool b = mock(TunnelPool.class);
        List<TunnelPool> wanted = new ArrayList<>(Arrays.asList(a, a, a, a, b));
        int[] counts = BuildExecutor.setAsideThrottled(wanted, p -> true);
        assertArrayEquals(new int[] {5, 2}, counts);
        assertTrue(wanted.isEmpty());
    }

    /** <p>An entry that is not set aside stays in the list and is counted nowhere. */
    @Test
    public void onlyTheSetAsideEntriesAreCounted() {
        TunnelPool a = mock(TunnelPool.class);
        TunnelPool b = mock(TunnelPool.class);
        List<TunnelPool> wanted = new ArrayList<>(Arrays.asList(a, a, b, a));
        int[] counts = BuildExecutor.setAsideThrottled(wanted, p -> p == b);
        assertArrayEquals(new int[] {1, 1}, counts);
        assertEquals(3, wanted.size());
        assertSame(a, wanted.get(0));
    }

    /** <p>A pass that sets nothing aside reports zeros and leaves the list alone. */
    @Test
    public void nothingSetAsideCountsZero() {
        TunnelPool a = mock(TunnelPool.class);
        List<TunnelPool> wanted = new ArrayList<>(Arrays.asList(a, a));
        assertArrayEquals(new int[] {0, 0}, BuildExecutor.setAsideThrottled(wanted, p -> false));
        assertEquals(2, wanted.size());
    }

    /**
     * <p>The two counters are named for what each one counts. The entries counter kept
     * the value it has always carried; the pool count is new, and it is the number the
     * throttle's own window has to be judged against.
     */
    @Test
    public void theTwoThrottleCountersAreNamedForWhatTheyCount() {
        assertTrue(BuildExecutor.STAT_PASS_THROTTLED_BUILDS.endsWith("ThrottledBuilds"));
        assertTrue(BuildExecutor.STAT_PASS_THROTTLED_POOLS.endsWith("ThrottledPools"));
        assertNotEquals(BuildExecutor.STAT_PASS_THROTTLED_BUILDS,
                        BuildExecutor.STAT_PASS_THROTTLED_POOLS);
    }
}
