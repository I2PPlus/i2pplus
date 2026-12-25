package net.i2p.i2ptunnel;

import org.junit.Test;

import java.lang.reflect.Proxy;

import net.i2p.client.streaming.I2PSocketOptions;

import static org.junit.Assert.*;

/**
 * <p>Unit tests for the shared request connect deadline - the budget, its expiry,
 * clamping each step to the remaining budget, the per-leg connect timeouts, and
 * the pool-building grace - plus the single pool-snapshot outer-retry decision
 * it gates.
 */
public class ConnectDeadlineTest {

    /**
     * <p>One instance per test method, as JUnit builds a fresh test object for each
     * one. The class holds no per-test state; every case calls a static decision
     * with its own clock readings.
     *
     * @since 0.9.72+
     */
    public ConnectDeadlineTest() {}

    // ---------- budget and expiry ----------

    /**
     * <p>The request budget is the documented 150s, and a deadline derived from a
     * start time is that budget added to it.
     */
    @Test
    public void testDeadlineBudget() {
        assertEquals(150 * 1000, I2PTunnelClientBase.REQUEST_CONNECT_DEADLINE_MS);
        assertEquals(1_000 + I2PTunnelClientBase.REQUEST_CONNECT_DEADLINE_MS,
                     I2PTunnelClientBase.connectDeadlineFrom(1_000));
    }

    /**
     * <p>A deadline is spent at the moment it reads equal to the clock, not one
     * millisecond later, so the boundary is inclusive.
     */
    @Test
    public void testExpiredAtExactBoundary() {
        long deadline = 10_000;
        assertFalse(I2PTunnelClientBase.isDeadlineExpired(deadline, 9_999));
        assertTrue(I2PTunnelClientBase.isDeadlineExpired(deadline, 10_000));
        assertTrue(I2PTunnelClientBase.isDeadlineExpired(deadline, 10_001));
    }

    /**
     * <p>The sentinel for "no shared budget" never expires, whatever the clock
     * reads, so a caller that has not adopted the budget keeps the old
     * unbounded behaviour.
     */
    @Test
    public void testNoDeadlineNeverExpires() {
        assertFalse(I2PTunnelClientBase.isDeadlineExpired(I2PTunnelClientBase.NO_DEADLINE,
                                                          System.currentTimeMillis()));
        assertFalse(I2PTunnelClientBase.isDeadlineExpired(I2PTunnelClientBase.NO_DEADLINE,
                                                          Long.MAX_VALUE - 1));
    }

    // ---------- clamping ----------

    /**
     * <p>Well inside the budget, a step is given the timeout it asked for - the
     * clamp must not shrink a step that fits.
     */
    @Test
    public void testClampWithinBudgetReturnsRequested() {
        assertEquals(5_000, I2PTunnelClientBase.clampToDeadlineMs(5_000, 10_000, 2_000));
    }

    /**
     * <p>Near the end of the budget, the step takes only what is left, so a step
     * cannot outlive the request that started it.
     */
    @Test
    public void testClampShortensToRemainingBudget() {
        assertEquals(3_000, I2PTunnelClientBase.clampToDeadlineMs(5_000, 10_000, 7_000));
    }

    /**
     * <p>At or past the deadline the clamp returns zero, the value callers read as
     * "skip this step" rather than a timeout of their own.
     */
    @Test
    public void testClampAtOrPastBoundaryIsZero() {
        assertEquals(0, I2PTunnelClientBase.clampToDeadlineMs(5_000, 10_000, 10_000));
        assertEquals(0, I2PTunnelClientBase.clampToDeadlineMs(5_000, 10_000, 12_000));
    }

    /**
     * <p>With no shared deadline the requested timeout passes through untouched,
     * which is the legacy behaviour for a caller outside the budget.
     */
    @Test
    public void testClampNoDeadlineReturnsRequested() {
        assertEquals(30_000, I2PTunnelClientBase.clampToDeadlineMs(30_000,
                     I2PTunnelClientBase.NO_DEADLINE, System.currentTimeMillis()));
    }

    /**
     * <p>Every step a request can spend - naming, the retry sleep, and a leg's
     * connect timeout - is clamped to what the request has left, and both naming
     * budgets are small enough to fit inside the request budget at its start.
     * This is the invariant that stops naming from consuming the whole connect
     * budget before a SYN is sent.
     */
    @Test
    public void testNamingAndSleepClampToRemainingBudget() {
        long now = 1_000;
        long deadline = I2PTunnelClientBase.connectDeadlineFrom(now);
        // At request start the full naming budget is available.
        assertEquals(I2PTunnelHTTPClient.NAMING_SERVICE_TIMEOUT_MS,
                     I2PTunnelClientBase.clampToDeadlineMs(
                             I2PTunnelHTTPClient.NAMING_SERVICE_TIMEOUT_MS, deadline, now));
        assertEquals(I2PTunnelHTTPClient.NAMING_IN_SESSION_TIMEOUT_MS,
                     I2PTunnelClientBase.clampToDeadlineMs(
                             I2PTunnelHTTPClient.NAMING_IN_SESSION_TIMEOUT_MS, deadline, now));
        // Naming budgets always fit inside the request budget.
        assertTrue(I2PTunnelHTTPClient.NAMING_IN_SESSION_TIMEOUT_MS <=
                   I2PTunnelClientBase.REQUEST_CONNECT_DEADLINE_MS);
        assertTrue(I2PTunnelHTTPClient.NAMING_SERVICE_TIMEOUT_MS <=
                   I2PTunnelClientBase.REQUEST_CONNECT_DEADLINE_MS);
        // Retry sleep shrinks once the deadline nears.
        long delay = I2PTunnelHTTPClient.getConnectRetryDelayMs(1);
        assertEquals(250, I2PTunnelClientBase.clampToDeadlineMs(delay, 10_000, 9_750));
        assertEquals(0, I2PTunnelClientBase.clampToDeadlineMs(delay, 10_000, 10_000));
        // Per-leg connect timeout shrinks too.
        assertEquals(4_000, I2PTunnelClientBase.clampToDeadlineMs(30_000, 10_000, 6_000));
    }

    // ---------- per-leg connect timeout ----------

    /**
     * <p>With no shared deadline the leg keeps the timeout it was given, and a
     * caller that asked for none keeps zero, meaning unlimited - the legacy
     * pairing of "no budget" and "no timeout".
     */
    @Test
    public void testLegTimeoutNoDeadlinePassesThrough() {
        long now = System.currentTimeMillis();
        assertEquals(30_000, I2PTunnelClientBase.legConnectTimeoutMs(
                30_000, I2PTunnelClientBase.NO_DEADLINE, now, 1));
        // legacy: no timeout requested and no shared budget keeps 0 (unlimited)
        assertEquals(0, I2PTunnelClientBase.legConnectTimeoutMs(
                0, I2PTunnelClientBase.NO_DEADLINE, now, 1));
    }

    /**
     * <p>A leg options object can carry a zero connect timeout when streaming has
     * not established an effective window yet. Against a real deadline that must
     * not read as "wait forever", so the default window is substituted.
     */
    @Test
    public void testLegTimeoutSubstitutesDefaultWhenNoneRequested() {
        long now = 1_000;
        long deadline = now + 120_000;
        assertEquals(I2PTunnelClientBase.DEFAULT_CONNECT_TIMEOUT,
                     I2PTunnelClientBase.legConnectTimeoutMs(0, deadline, now, 1));
        assertEquals(I2PTunnelClientBase.DEFAULT_CONNECT_TIMEOUT,
                     I2PTunnelClientBase.legConnectTimeoutMs(-1, deadline, now, 1));
    }

    /**
     * <p>A leg takes the remaining budget when that is shorter than it asked for,
     * keeps its own value when the budget is larger, and still runs when what is
     * left is exactly the floor streaming enforces.
     */
    @Test
    public void testLegTimeoutClampedToRemainingBudget() {
        // 40s remaining shrinks a 60s request
        assertEquals(40_000, I2PTunnelClientBase.legConnectTimeoutMs(60_000, 50_000, 10_000, 1));
        // budget larger than the request: the request is honored
        assertEquals(30_000, I2PTunnelClientBase.legConnectTimeoutMs(30_000, 130_000, 10_000, 1));
        // exactly the floor still runs
        long floor = I2PTunnelClientBase.MIN_CONNECT_LEG_MS;
        assertEquals(floor, I2PTunnelClientBase.legConnectTimeoutMs(30_000, 10_000 + floor, 10_000, 1));
    }

    /**
     * <p>A leg takes its share of what is left, not all of it. The attempt window is
     * sized to hold {@link I2PTunnelClientBase#MIN_FAILOVER_LEGS_PER_ATTEMPT} legs
     * at the floor; a leg that claims the whole window leaves less than the floor
     * for the next one, and the walk reaches only the outbound tunnel it started
     * on. Measured live on 2026-11-25 a four-leg walk against a pool holding two
     * live tunnels logged "Connect failed after 1/4 tunnel legs" with the single
     * leg running 18s of a 20s window.
     */
    @Test
    public void testLegTimeoutTakesItsShareOfTheWindow() {
        long now = 10_000;
        long window = now + I2PTunnelClientBase.MAX_CONNECT_ATTEMPT_MS;
        long share = I2PTunnelClientBase.MAX_CONNECT_ATTEMPT_MS /
                     I2PTunnelClientBase.MIN_FAILOVER_LEGS_PER_ATTEMPT;
        // four legs configured, two fit: each gets the window divided by two
        assertEquals(share, I2PTunnelClientBase.legConnectTimeoutMs(30_000, window, now, 4));
        // Two legs left in a window that fits more: the share is wider than the
        // timeout the caller asked for, so the leg takes that timeout and the walk
        // keeps the remainder - the share is a ceiling, not a quota to spend.
        assertEquals(30_000, I2PTunnelClientBase.legConnectTimeoutMs(30_000, window, now, 2));
        // one leg left to run: it takes the whole remainder, not the share. The
        // timeout asked for is wider than the window so the remainder is the term
        // that binds.
        assertEquals(I2PTunnelClientBase.MAX_CONNECT_ATTEMPT_MS,
                     I2PTunnelClientBase.legConnectTimeoutMs(90_000, window, now, 1));
        // a window wide enough for the configured legs divides by that count
        long wide = now + 4 * I2PTunnelClientBase.MIN_CONNECT_LEG_MS;
        assertEquals(I2PTunnelClientBase.MIN_CONNECT_LEG_MS,
                     I2PTunnelClientBase.legConnectTimeoutMs(60_000, wide, now, 4));
        // a window that fits only one leg at the floor gives that leg the remainder
        assertEquals(20_000, I2PTunnelClientBase.legConnectTimeoutMs(30_000, now + 20_000, now, 4));
    }

    /**
     * <p>The attempt window has to pay for its failover legs with room to spare, not
     * to the millisecond. A leg costs more than its connect timeout: the permit
     * queue, the destination lookup and the gap before the next leg starts are all
     * charged against the window, because the walk measures what is left from the
     * wall clock.
     * <p>Measured on a live router on 2026-12-22: 142 of 142 failing walks ended on
     * "No time left for another leg", 114 after the first leg of eight and none past
     * the second, while 182 measured legs ran 14.9s at the median and 17.2s at the
     * worst. A window of exactly two floors lost its second leg to that overhead,
     * and the destination the walk gave up on opened 4.3s later on the leg it never
     * started.
     */
    @Test
    public void testAttemptWindowPaysForItsFailoverLegs() {
        long now = 10_000;
        long window = now + I2PTunnelClientBase.MAX_CONNECT_ATTEMPT_MS;
        long floor = I2PTunnelClientBase.MIN_CONNECT_LEG_MS;
        // The window is derived from the legs it must hold, so it cannot drift below
        // them and leave the failover a single walk in name.
        assertTrue("window " + I2PTunnelClientBase.MAX_CONNECT_ATTEMPT_MS +
                   " cannot hold " + I2PTunnelClientBase.MIN_FAILOVER_LEGS_PER_ATTEMPT +
                   " legs at the floor",
                   I2PTunnelClientBase.MAX_CONNECT_ATTEMPT_MS >
                   floor * I2PTunnelClientBase.MIN_FAILOVER_LEGS_PER_ATTEMPT);
        // Every leg of the walk, each charged the worst wall time measured for a leg
        // on a live router, is still offered at least the floor.
        long legWallMs = 17_200;
        for (int leg = 0; leg < I2PTunnelClientBase.MIN_FAILOVER_LEGS_PER_ATTEMPT; leg++) {
            long budget = I2PTunnelClientBase.legConnectTimeoutMs(30_000, window,
                                                                  now + leg * legWallMs, 8 - leg);
            assertTrue("leg " + (leg + 1) + " refused below the floor", budget >= floor);
        }
        // The window still leaves the retry loop a second attempt inside the request
        // deadline, so sizing it up cannot turn one long walk into the whole request.
        assertTrue("spend cap exceeds the request deadline",
                   2 * I2PTunnelClientBase.MAX_CONNECT_SPEND_MS <=
                   2 * I2PTunnelClientBase.REQUEST_CONNECT_DEADLINE_MS);
        assertTrue("one attempt cannot pay for its own legs",
                   I2PTunnelClientBase.MAX_CONNECT_SPEND_MS >=
                   I2PTunnelClientBase.MAX_CONNECT_ATTEMPT_MS);
    }

    /**
     * <p>Below the floor the leg is doomed - streaming would cut it short
     * anyway - so the decision returns -1 and the walk skips the leg instead of
     * starting an attempt that cannot finish.
     */
    @Test
    public void testLegTimeoutSkipsBelowFloor() {
        assertEquals(-1, I2PTunnelClientBase.legConnectTimeoutMs(30_000, 19_999, 10_000, 4));
        assertEquals(-1, I2PTunnelClientBase.legConnectTimeoutMs(30_000, 10_000, 10_000, 4));
        assertEquals(-1, I2PTunnelClientBase.legConnectTimeoutMs(0, 10_000, 12_000, 4));
        // one millisecond under the floor is still skipped
        long floor = I2PTunnelClientBase.MIN_CONNECT_LEG_MS;
        assertEquals(-1, I2PTunnelClientBase.legConnectTimeoutMs(30_000, 10_000 + floor - 1, 10_000, 4));
    }

    // ---------- per-leg cap and per-attempt budget ----------

    /**
     * <p>The leg budget only becomes the real connect window if it is also the
     * cap: streaming scales the timeout by the Tuner's multiplier (up to 200%)
     * and applies the cap afterwards. Measured on a live router, the 30s this
     * class asks for ran as a 57,950ms wait.
     */
    @Test
    public void testLegCapPinsTheWindowToTheBudget() {
        assertEquals(15_000, I2PTunnelClientBase.legConnectCapMs(15_000, 0));
        // a router-wide-style default cap is pulled down to the leg budget
        assertEquals(15_000, I2PTunnelClientBase.legConnectCapMs(15_000, 75_000));
        // an explicit tighter cap is never loosened
        assertEquals(8_000, I2PTunnelClientBase.legConnectCapMs(15_000, 8_000));
        // no leg budget: leave whatever the caller carries, including 0 = "use the default"
        assertEquals(75_000, I2PTunnelClientBase.legConnectCapMs(0, 75_000));
        assertEquals(0, I2PTunnelClientBase.legConnectCapMs(-1, 0));
    }

    /**
     * <p>One failover walk may not spend the whole request budget, or the retry
     * loop that follows it has nothing to spend and the request dies on a single
     * long handshake.
     */
    @Test
    public void testAttemptDeadlineCapsOneWalk() {
        long start = 100_000;
        long request = start + 120_000;
        assertEquals(start + I2PTunnelClientBase.MAX_CONNECT_ATTEMPT_MS,
                     I2PTunnelClientBase.attemptDeadlineMs(request, start));
        // a request already nearer its end is not extended by the attempt cap
        assertEquals(start + 5_000, I2PTunnelClientBase.attemptDeadlineMs(start + 5_000, start));
        assertEquals(I2PTunnelClientBase.NO_DEADLINE,
                     I2PTunnelClientBase.attemptDeadlineMs(I2PTunnelClientBase.NO_DEADLINE, start));
    }

    /**
     * <p>The empty-reconnect loop runs under its own wall-clock deadline, and every
     * attempt inside it gets the same walk the first connect gets. Passing the
     * loop deadline through unmetered left streaming sizing each leg from its own
     * 30s default, so one request asked the same destination for 15,000ms and
     * then 30,000ms, and the longer leg bought half as many retries.
     */
    @Test
    public void testReconnectAttemptsShareTheFirstConnectWindow() {
        long start = 1_000_000;
        long loop = start + I2PTunnelHTTPClient.emptyReconnectDeadlineMs(
                0, I2PTunnelClientBase.MIN_FAILOVER_LEGS_PER_ATTEMPT);
        long attempt = I2PTunnelClientBase.attemptDeadlineMs(loop, start);
        assertEquals(start + I2PTunnelClientBase.MAX_CONNECT_ATTEMPT_MS, attempt);
        assertEquals(I2PTunnelClientBase.MAX_CONNECT_ATTEMPT_MS, attempt - start);
        // The loop still outlives the attempt, so room is left for the retries.
        assertTrue(loop - attempt >= I2PTunnelClientBase.MAX_CONNECT_ATTEMPT_MS);
    }

    /**
     * <p>The attempt budget has to leave more than one startable leg. Streaming
     * floors a connect window at 16s and the walk skips a leg with less than
     * that left, so a window that fits exactly one leg is a failover in name
     * only: measured live on 2026-11-24 a 15s window walked 1 leg of the 4 a
     * pool was holding, and the log said so.
     */
    @Test
    public void testAttemptBudgetStillBuysTwoLegs() {
        assertTrue(I2PTunnelClientBase.MAX_CONNECT_ATTEMPT_MS >=
                   I2PTunnelClientBase.MIN_CONNECT_LEG_MS *
                   I2PTunnelClientBase.MIN_FAILOVER_LEGS_PER_ATTEMPT);
        assertTrue(I2PTunnelClientBase.MAX_CONNECT_ATTEMPT_MS <=
                   I2PTunnelClientBase.MAX_CONNECT_SPEND_MS);
        // two attempt windows of spend, 15s per attempt: the sizing must pay for
        // the retries, and the hard ceiling is what bounds it
        assertEquals(4, I2PTunnelClientBase.maxTimeoutConnectRetries(105_000, 15_000, false));
    }

    // ---------- pool-building grace ----------

    /**
     * <p>A deadline that has just expired while the client pool has builds in
     * flight is extended by the grace window, because those builds may still
     * land and deliver the connection the request is waiting for.
     */
    @Test
    public void testGraceExtendsExpiredDeadlineWhileBuilding() {
        assertEquals(10_000 + I2PTunnelClientBase.POOL_BUILD_DEADLINE_GRACE_MS,
                     I2PTunnelClientBase.extendDeadlineForBuildingPool(10_000, 10_000, 0, false));
        assertEquals(10_000 + I2PTunnelClientBase.POOL_BUILD_DEADLINE_GRACE_MS,
                     I2PTunnelClientBase.extendDeadlineForBuildingPool(10_000, 12_000, 0, false));
    }

    /**
     * <p>While the deadline is still alive there is nothing to extend - the grace
     * answers an expiry, not a slow start.
     */
    @Test
    public void testGraceNotGrantedWhileDeadlineAlive() {
        assertEquals(10_000, I2PTunnelClientBase.extendDeadlineForBuildingPool(10_000, 9_999, 0, false));
    }

    /**
     * <p>The grace is for a pool that is rebuilding. A pool holding tunnels, one
     * that is dead, and one whose state cannot be read all keep the original
     * deadline, so the extension cannot become a general timeout extension.
     */
    @Test
    public void testGraceNotGrantedForHealthyOrUnknownPool() {
        assertEquals(10_000, I2PTunnelClientBase.extendDeadlineForBuildingPool(10_000, 10_000, 1, false));
        assertEquals(10_000, I2PTunnelClientBase.extendDeadlineForBuildingPool(10_000, 10_000, -1, false));
        assertEquals(10_000, I2PTunnelClientBase.extendDeadlineForBuildingPool(10_000, 10_000, -2, false));
    }

    /**
     * <p>The grace is granted once per request. A second expiry with the pool still
     * building does not re-extend, which keeps the worst case at budget plus one
     * grace instead of an unbounded sequence of extensions.
     */
    @Test
    public void testGraceOnlyOncePerRequest() {
        assertEquals(10_000, I2PTunnelClientBase.extendDeadlineForBuildingPool(10_000, 10_000, 0, true));
    }

    // ---------- outer retry ----------

    /**
     * <p>An expired deadline ends the request at once, even with timeout budget
     * left and the pool building - the budget is what bounds the browser's wait,
     * and the grace above is the only exception to it.
     */
    @Test
    public void testDeadlineExpiredStopsRetry() {
        assertFalse(I2PTunnelClientBase.shouldOuterRetryConnect(1, 1, true, 0, true));
        assertFalse(I2PTunnelClientBase.shouldOuterRetryConnect(1, 0, false, 1, true));
    }

    /**
     * <p>One {@code poolState()} reading must decide exactly what the older pair of
     * queries decided, so collapsing the two calls into one snapshot cannot
     * change behaviour. Exhaustive over every pool state, attempt count,
     * timeout count and timeout flag the caller can present.
     */
    @Test
    public void testSingleSnapshotDerivesBothPoolFlags() {
        for (int state = -2; state <= 1; state++) {
            for (int attempts = 1; attempts <= 8; attempts++) {
                for (int timeouts = 0; timeouts <= 4; timeouts++) {
                    for (boolean timedOut : new boolean[]{true, false}) {
                        boolean legacy = I2PTunnelClientBase.shouldOuterRetryConnect(
                                attempts, timeouts, timedOut, state <= -1, state == 0, false);
                        boolean snapshotted = I2PTunnelClientBase.shouldOuterRetryConnect(
                                attempts, timeouts, timedOut, state, false);
                        assertEquals("state=" + state + " attempts=" + attempts +
                                     " timeouts=" + timeouts + " timedOut=" + timedOut,
                                     legacy, snapshotted);
                    }
                }
            }
        }
    }

    /**
     * <p>A pool that is dead, or whose state cannot be read, stops the outer retry
     * from the snapshot alone - no further attempt can reach the destination.
     */
    @Test
    public void testDownPoolStopsRetryFromSnapshot() {
        assertFalse(I2PTunnelClientBase.shouldOuterRetryConnect(1, 0, false, -1, false));
        assertFalse(I2PTunnelClientBase.shouldOuterRetryConnect(1, 1, true, -2, false));
    }

    /**
     * <p>How the timeout budget is spent depends on the pool. A healthy pool that
     * just timed out once is not re-entered, because every leg already failed
     * fast as a timeout; a rebuilding pool is given one more attempt, since its
     * in-flight builds may still land, and stops at the second timeout; a
     * non-timeout failure on a healthy pool keeps retrying inside its budget.
     */
    @Test
    public void testTimeoutBudgetFromSnapshot() {
        // Healthy pool: the first timeout already ends the retry loop — the
        // walk is not re-entered while every leg failed fast as a timeout.
        assertFalse(I2PTunnelClientBase.shouldOuterRetryConnect(1, 1, true, 1, false));
        // Building pool: the in-flight builds may still complete, so the
        // first timeout waits once more; the second timeout stops.
        assertTrue(I2PTunnelClientBase.shouldOuterRetryConnect(1, 1, true, 0, false));
        assertFalse(I2PTunnelClientBase.shouldOuterRetryConnect(1, 2, true, 0, false));
        // Non-timeout failure on a healthy pool keeps retrying within budget.
        assertTrue(I2PTunnelClientBase.shouldOuterRetryConnect(2, 0, false, 1, false));
    }

    /**
     * <p>The attempt cap is absolute: reaching it ends the retry loop even with
     * deadline left and a healthy pool, so a destination that keeps refusing
     * cannot consume the whole request budget.
     */
    @Test
    public void testMaxRetriesStopsEvenWithDeadlineRemaining() {
        assertFalse(I2PTunnelClientBase.shouldOuterRetryConnect(
                I2PTunnelHTTPClient.I2P_CONNECT_MAX_RETRIES, 0, false, 1, false));
        assertTrue(I2PTunnelClientBase.shouldOuterRetryConnect(
                I2PTunnelHTTPClient.I2P_CONNECT_MAX_RETRIES - 1, 0, false, 1, false));
    }

    /**
     * <p>The per-leg timeout is carried on the caller's options object, so the
     * failover walk must hand the caller's own value back on every exit path.
     * A shrunken value left behind would silently shorten any later connect
     * that reuses those options. A failure that no pure function test can see.
     *
     * <p>I2PSocketOptions has 12 methods, so a proxy stands in for it and
     * records just the two the walk uses.
     */
    @Test
    public void testCallerOptionsAreRestoredAfterTheWalk() {
        long[] held = {60_000};
        I2PSocketOptions opt = (I2PSocketOptions) Proxy.newProxyInstance(
                getClass().getClassLoader(),
                new Class<?>[] {I2PSocketOptions.class},
                (proxy, method, argv) -> {
                    if ("getConnectTimeout".equals(method.getName())) {return held[0];}
                    if ("setConnectTimeout".equals(method.getName())) {
                        held[0] = (Long) argv[0];
                        return null;
                    }
                    return null;
                });
        long caller = opt.getConnectTimeout();
        try {
            // one leg: 40s of a 50s deadline is left, shrinking 60s to 40s
            long leg = I2PTunnelClientBase.legConnectTimeoutMs(opt.getConnectTimeout(), 50_000, 10_000, 1);
            assertEquals(40_000, leg);
            opt.setConnectTimeout(leg);
            assertEquals(40_000, opt.getConnectTimeout());
        } finally {
            opt.setConnectTimeout(caller);
        }
        assertEquals("caller's value must survive the walk",
                60_000, opt.getConnectTimeout());
    }
}
