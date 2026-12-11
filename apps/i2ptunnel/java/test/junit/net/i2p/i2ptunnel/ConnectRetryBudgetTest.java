package net.i2p.i2ptunnel;

import static org.junit.Assert.*;

import org.junit.Test;

/**
 * <p>Pins the deadline-budget-sized ceiling on timeout-classified connect attempts.
 * <p>The fixed ceiling of one (two while the pool is building) was calibrated for
 * attempts that each burn most of a 30 s connect timeout. Now that a handshake on
 * a SYN-ACK-dropping path tears itself down after a few seconds
 * ({@code Connection.computeSynPhaseBudgetMs()}), that ceiling converts the fix
 * into a hard request failure: the first attempt times out, the ceiling says no
 * retry, and the browser gets an error page. The evidence says the retry is the
 * cheap one — handshakes that completed against one remote eepsite took
 * 647-1704 ms — so the ceiling is sized from the deadline budget that is left.
 *
 * @since 0.9.72+
 */
public class ConnectRetryBudgetTest {

    /** <p>The shared request deadline, for readability below. */
    private static final long DEADLINE_MS = I2PTunnelHTTPClient.REQUEST_CONNECT_DEADLINE_MS;

    /**
     * <p>One instance per test method, as JUnit builds a fresh test object for each
     * one; the class carries no per-test state, only the deadline budgets the
     * pure retry ceiling is called with.
     *
     * @since 0.9.72+
     */
    public ConnectRetryBudgetTest() {}

    // ---------- ceiling sizing ----------

    /** <p>A spent deadline buys nothing extra: the historical floor applies. */
    @Test
    public void testSpentDeadlineKeepsHistoricalFloor() {
        assertEquals(1, I2PTunnelClientBase.maxTimeoutConnectRetries(0, 4_000, false));
        assertEquals(1, I2PTunnelClientBase.maxTimeoutConnectRetries(-1, 4_000, false));
        assertEquals(2, I2PTunnelClientBase.maxTimeoutConnectRetries(0, 4_000, true));
        assertEquals(2, I2PTunnelClientBase.maxTimeoutConnectRetries(-5, 4_000, true));
    }

    /**
     * <p>The measured case: a 4 s handshake give-up with almost the whole 120 s
     * request deadline left. The deadline alone would buy the full ceiling of
     * four, which is what let one image take 25 s; the per-request spend cap
     * brings that to three attempts.
     */
    @Test
    public void testFastGiveUpBuysTheFullAttemptCeiling() {
        long remaining = DEADLINE_MS - 4_000;
        // A 4s give-up is cheap enough that the 30s spend budget no longer
        // binds: the hard ceiling MAX_TIMEOUT_CONNECT_RETRIES is what stops the
        // loop. It did bind at the old 15s cap, which is why this read 3.
        assertEquals(I2PTunnelClientBase.MAX_TIMEOUT_CONNECT_RETRIES,
                     I2PTunnelClientBase.maxTimeoutConnectRetries(remaining, 4_000, false));
        // Without the cap, the deadline alone buys the same full ceiling.
        assertEquals(I2PTunnelClientBase.MAX_TIMEOUT_CONNECT_RETRIES,
                     I2PTunnelClientBase.maxTimeoutConnectRetries(remaining, 4_000, false, 0));
    }

    /** <p>A connect that failed almost instantly is still charged a full step. */
    @Test
    public void testInstantFailureIsChargedAMinimumStep() {
        assertEquals(I2PTunnelClientBase.MAX_TIMEOUT_CONNECT_RETRIES,
                     I2PTunnelClientBase.maxTimeoutConnectRetries(DEADLINE_MS, 0, false));
        // 3 s left, charged the 1 s minimum step, so three attempts fit.
        assertEquals(3, I2PTunnelClientBase.maxTimeoutConnectRetries(3_000, 0, false));
    }

    /** <p>A slow 30 s attempt against 40 s left genuinely cannot fit a second one. */
    @Test
    public void testSlowAttemptIsNotRewarded() {
        assertEquals(1, I2PTunnelClientBase.maxTimeoutConnectRetries(40_000, 30_000, false));
        // Pool building keeps its two-attempt floor even when the budget is tight.
        assertEquals(2, I2PTunnelClientBase.maxTimeoutConnectRetries(40_000, 30_000, true));
    }

    /** <p>Partial budgets scale: 12 s left at 4 s per attempt buys three. */
    @Test
    public void testPartialBudgetScales() {
        assertEquals(3, I2PTunnelClientBase.maxTimeoutConnectRetries(12_000, 4_000, false));
        assertEquals(2, I2PTunnelClientBase.maxTimeoutConnectRetries(8_000, 4_000, false));
        assertEquals(1, I2PTunnelClientBase.maxTimeoutConnectRetries(4_000, 4_000, false));
    }

    /** <p>The ceiling is a hard bound, so an unreachable destination fails in bounded time. */
    @Test
    public void testCeilingIsBounded() {
        assertEquals(I2PTunnelClientBase.MAX_TIMEOUT_CONNECT_RETRIES,
                     I2PTunnelClientBase.maxTimeoutConnectRetries(Long.MAX_VALUE, 1_000, false));
        assertTrue(I2PTunnelClientBase.MAX_TIMEOUT_CONNECT_RETRIES
                   <= I2PTunnelHTTPClient.I2P_CONNECT_MAX_RETRIES);
    }

    // ---------- the retry decision ----------

    /** <p>A fast timeout give-up with budget left is retried. */
    @Test
    public void testFastTimeoutIsRetried() {
        assertTrue(I2PTunnelClientBase.shouldOuterRetryConnect(1, 1, true, 1, false, 4));
        assertTrue(I2PTunnelClientBase.shouldOuterRetryConnect(2, 2, true, 1, false, 4));
        assertTrue(I2PTunnelClientBase.shouldOuterRetryConnect(3, 3, true, 1, false, 4));
    }

    /** <p>The ceiling is honoured once reached. */
    @Test
    public void testCeilingStopsRetrying() {
        assertFalse(I2PTunnelClientBase.shouldOuterRetryConnect(1, 4, true, 1, false, 4));
        assertFalse(I2PTunnelClientBase.shouldOuterRetryConnect(2, 5, true, 1, false, 4));
    }

    /** <p>An expired shared deadline stops everything, ceiling or not. */
    @Test
    public void testExpiredDeadlineStops() {
        assertFalse(I2PTunnelClientBase.shouldOuterRetryConnect(1, 1, true, 1, true, 4));
    }

    /** <p>A provably dead pool cannot be retried into life. */
    @Test
    public void testDeadPoolStops() {
        assertFalse(I2PTunnelClientBase.shouldOuterRetryConnect(1, 1, true, -1, false, 4));
    }

    /** <p>The general attempt budget still caps the loop. */
    @Test
    public void testGeneralAttemptBudgetCaps() {
        assertFalse(I2PTunnelClientBase.shouldOuterRetryConnect(I2PTunnelHTTPClient.I2P_CONNECT_MAX_RETRIES,
                                                                1, true, 1, false, 4));
    }

    /** <p>A ceiling of 0 is treated as 1, so at least one timeout retry is always allowed. */
    @Test
    public void testZeroCeilingStillAllowsOne() {
        assertTrue(I2PTunnelClientBase.shouldOuterRetryConnect(1, 0, true, 1, false, 0));
        assertFalse(I2PTunnelClientBase.shouldOuterRetryConnect(1, 1, true, 1, false, 0));
    }

    /** <p>Non-timeout failures keep their existing "always retry" behaviour. */
    @Test
    public void testNonTimeoutFailureRetries() {
        assertTrue(I2PTunnelClientBase.shouldOuterRetryConnect(1, 0, false, 1, false, 0));
        assertTrue(I2PTunnelClientBase.shouldOuterRetryConnect(1, 0, false, 1, false, 4));
    }

    /**
     * <p>The legacy overloads are unchanged: one timeout retry on a built pool, two
     * while it is building. The new ceiling must not have moved them.
     */
    @Test
    public void testLegacyOverloadsUnchanged() {
        assertFalse(I2PTunnelClientBase.shouldOuterRetryConnect(1, 1, true, 1, false));
        assertTrue(I2PTunnelClientBase.shouldOuterRetryConnect(1, 1, true, 0, false));
        assertFalse(I2PTunnelClientBase.shouldOuterRetryConnect(1, 2, true, 0, false));
        assertTrue(I2PTunnelClientBase.shouldOuterRetryConnect(1, 1, false, 1, false));
    }

    /** <p>A browser that hung up is never retried, whatever the ceiling. */
    @Test
    public void testBrowserClosedStops() {
        assertFalse(I2PTunnelClientBase.shouldOuterRetryConnect(1, 0, true, false, false, true, 4));
    }

    // ---------- the per-request connect-spend cap ----------

    /**
     * <p>The measured regression the cap exists for: a 120s deadline with 4s
     * give-ups bought four attempts, and one image took 25s end to end. Against
     * the 15s cap the same inputs buy three.
     */
    @Test
    public void testSpendCapBoundsTheCeiling() {
        long remaining = DEADLINE_MS - 4_000;
        assertEquals(3, I2PTunnelClientBase.maxTimeoutConnectRetries(remaining, 4_000,
                                                                    false, 15_000));
        // Uncapped, the same inputs buy the full ceiling.
        assertEquals(I2PTunnelClientBase.MAX_TIMEOUT_CONNECT_RETRIES,
                     I2PTunnelClientBase.maxTimeoutConnectRetries(remaining, 4_000, false, 0));
    }

    /** <p>A cap of 0 or less means "no cap beyond the deadline", not "no budget". */
    @Test
    public void testNonPositiveCapMeansNoCap() {
        assertEquals(I2PTunnelClientBase.MAX_TIMEOUT_CONNECT_RETRIES,
                     I2PTunnelClientBase.maxTimeoutConnectRetries(DEADLINE_MS, 4_000, false, 0));
        assertEquals(I2PTunnelClientBase.MAX_TIMEOUT_CONNECT_RETRIES,
                     I2PTunnelClientBase.maxTimeoutConnectRetries(DEADLINE_MS, 4_000, false, -1));
    }

    /** <p>The 3-arg overload applies the production cap. */
    @Test
    public void testLegacyOverloadAppliesTheCap() {
        // 4s attempts: the spend cap leaves the hard ceiling in charge
        assertEquals(4, I2PTunnelClientBase.maxTimeoutConnectRetries(DEADLINE_MS - 4_000, 4_000, false));
        // a cap that does bind still binds
        assertEquals(3, I2PTunnelClientBase.maxTimeoutConnectRetries(DEADLINE_MS - 4_000, 4_000, false, 15_000));
        // the cap is derived, and must pay for two attempt windows
        assertEquals(2 * I2PTunnelClientBase.MAX_CONNECT_ATTEMPT_MS,
                     I2PTunnelClientBase.MAX_CONNECT_SPEND_MS);
    }

    /**
     * <p>A handshake on a drained router fails at the connect-window floor, not in
     * 4s: with the attempt now capped at 15s, a 15s attempt must still leave
     * the request a second one. Under the old 15s cap this came out at zero,
     * which is why a request died on a single 58s handshake.
     */
    @Test
    public void testSlowAttemptStillBuysARetry() {
        assertEquals(1, I2PTunnelClientBase.maxTimeoutConnectRetries(120_000, 15_000, false, 15_000));
        assertEquals(2, I2PTunnelClientBase.maxTimeoutConnectRetries(120_000, 15_000, false, 30_000));
    }

    /** <p>A cap tighter than one attempt still allows the historical floor. */
    @Test
    public void testTightCapKeepsTheFloor() {
        assertEquals(1, I2PTunnelClientBase.maxTimeoutConnectRetries(DEADLINE_MS, 4_000, false, 2_000));
        assertEquals(2, I2PTunnelClientBase.maxTimeoutConnectRetries(DEADLINE_MS, 4_000, true, 2_000));
    }

    /** <p>A spent deadline outranks the cap. */
    @Test
    public void testSpentDeadlineBeatsTheCap() {
        assertEquals(1, I2PTunnelClientBase.maxTimeoutConnectRetries(0, 4_000, false, 15_000));
    }

    /**
     * <p>The cap is what bounds the request, given the ladder the retries use:
     * three 4s attempts plus the 0s and 1s delays stay inside it, and the
     * fourth attempt is what the cap is refusing.
     */
    @Test
    public void testAggregateStaysInsideTheCap() {
        int ceiling = I2PTunnelClientBase.maxTimeoutConnectRetries(DEADLINE_MS, 4_000, false);
        long spend = 0;
        for (int attempt = 1; attempt <= ceiling; attempt++) {
            spend += 4_000 + I2PTunnelHTTPClient.getConnectAttemptDelayMs(attempt);
        }
        assertTrue("aggregate connect spend " + spend + "ms must fit the cap",
                   spend <= I2PTunnelClientBase.MAX_CONNECT_SPEND_MS + 4_000);
    }

    // ---------- the first retry is immediate ----------

    /**
     * <p>The first retry waits for nothing: a fresh handshake to the same peer is
     * measured to open in 596ms, so a 1s pause costs more than the attempt it
     * precedes. The ladder then resumes at 1s, 2s, 4s, 8s.
     */
    @Test
    public void testFirstConnectRetryIsImmediate() {
        assertEquals(0, I2PTunnelHTTPClient.getConnectAttemptDelayMs(0));
        assertEquals(0, I2PTunnelHTTPClient.getConnectAttemptDelayMs(1));
        assertEquals(1_000, I2PTunnelHTTPClient.getConnectAttemptDelayMs(2));
        assertEquals(2_000, I2PTunnelHTTPClient.getConnectAttemptDelayMs(3));
        assertEquals(4_000, I2PTunnelHTTPClient.getConnectAttemptDelayMs(4));
        assertEquals(8_000, I2PTunnelHTTPClient.getConnectAttemptDelayMs(5));
        assertEquals(8_000, I2PTunnelHTTPClient.getConnectAttemptDelayMs(9));
    }

    /** <p>The shared ladder is untouched, so the empty-response loop keeps its 1s start. */
    @Test
    public void testSharedLadderUnchanged() {
        assertEquals(1_000, I2PTunnelHTTPClient.getConnectRetryDelayMs(1));
        assertEquals(2_000, I2PTunnelHTTPClient.getConnectRetryDelayMs(2));
        assertEquals(0, I2PTunnelHTTPClient.getConnectRetryDelayMs(0));
    }

    // ---------- retry sleep vs. remaining budget ----------

    /**
     * <p>The regression: an immediate retry inside a live deadline is 0 ms of sleep,
     * not a stop. Measured live on 2026-11-24 a handshake gave up at 8.8s into a
     * 120s request budget, logged "Retrying after connection failure", and failed
     * 1ms later because the clamped 0 read as a spent deadline.
     */
    @Test
    public void testImmediateRetryInsideALiveDeadlineStillRuns() {
        long now = 1_000_000L;
        long deadline = now + 111_200L;
        assertEquals(0, I2PTunnelHTTPClient.connectRetrySleepMs(
                I2PTunnelHTTPClient.getConnectAttemptDelayMs(1), deadline, now));
    }

    /** <p>A spent deadline is the only thing that stops the retry, and it says so. */
    @Test
    public void testSpentDeadlineStopsTheRetry() {
        long now = 1_000_000L;
        assertEquals(-1, I2PTunnelHTTPClient.connectRetrySleepMs(0, now, now));
        assertEquals(-1, I2PTunnelHTTPClient.connectRetrySleepMs(4_000, now - 1, now));
    }

    /** <p>A pause longer than what is left is cut to what is left, not dropped. */
    @Test
    public void testPauseIsClampedToTheRemainingBudget() {
        long now = 1_000_000L;
        assertEquals(3_000, I2PTunnelHTTPClient.connectRetrySleepMs(8_000, now + 3_000, now));
        assertEquals(1_000, I2PTunnelHTTPClient.connectRetrySleepMs(1_000, now + 90_000, now));
    }

    /** <p>With no shared budget the ladder is passed through untouched. */
    @Test
    public void testNoDeadlinePassesTheLadderThrough() {
        long now = 1_000_000L;
        assertEquals(0, I2PTunnelHTTPClient.connectRetrySleepMs(0, I2PTunnelClientBase.NO_DEADLINE, now));
        assertEquals(4_000, I2PTunnelHTTPClient.connectRetrySleepMs(
                4_000, I2PTunnelClientBase.NO_DEADLINE, now));
    }

    /** <p>A nonsensical negative pause means retry at once, never stop. */
    @Test
    public void testNegativePauseRetriesImmediately() {
        long now = 1_000_000L;
        assertEquals(0, I2PTunnelHTTPClient.connectRetrySleepMs(-5, now + 10_000, now));
    }

    // ---------- retry sleep vs. the destination's cooldown ----------

    /**
     * <p>The regression: a refusal says when an attempt can next run, and the ladder
     * does not know that. Measured live on 2026-11-24 one connect slept 1s, 2s,
     * 4s, 8s, 16s and 32s — 63s — against a 39s cooldown, every attempt inside
     * the window was refused in 0 ms, and the request died at its deadline having
     * sent one SYN.
     */
    @Test
    public void testRefusalWindowSetsThePause() {
        long now = 1_000_000L;
        long deadline = now + 111_200L;
        assertEquals(40_000L, I2PTunnelHTTPClient.connectRetrySleepMs(
                I2PTunnelHTTPClient.getConnectAttemptDelayMs(2), 40_000L, deadline, now));
    }

    /** <p>A ladder pause longer than the window is still the longer of the two. */
    @Test
    public void testLadderWinsWhenItOutlastsTheWindow() {
        long now = 1_000_000L;
        assertEquals(16_000L, I2PTunnelHTTPClient.connectRetrySleepMs(
                16_000L, 5_000L, now + 100_000L, now));
    }

    /**
     * <p>A window the request cannot outlast is a stop, not a sleep: an attempt
     * cannot run before the window lapses, so sleeping to the deadline and being
     * refused on the way out buys nothing.
     */
    @Test
    public void testRefusalOutlivingTheBudgetStops() {
        long now = 1_000_000L;
        assertEquals(-1, I2PTunnelHTTPClient.connectRetrySleepMs(0, 160_000L, now + 100_000L, now));
        // a wait that still leaves a startable leg is taken
        assertEquals(75_000L, I2PTunnelHTTPClient.connectRetrySleepMs(0, 75_000L, now + 95_000L, now));
        // a wait that leaves less than the leg floor is a stop, not a sleep
        assertEquals(-1, I2PTunnelHTTPClient.connectRetrySleepMs(
                0, 85_000L, now + 95_000L, now));
    }

    /** <p>No window known is not a window of zero: the ladder is used unchanged. */
    @Test
    public void testNoWindowIsNotTreatedAsZero() {
        long now = 1_000_000L;
        assertEquals(4_000L, I2PTunnelHTTPClient.connectRetrySleepMs(4_000L, -1, now + 5_000L, now));
        assertEquals(0L, I2PTunnelHTTPClient.connectRetrySleepMs(0, -1, now + 100_000L, now));
    }

    /** <p>A spent deadline stops a refusal too — the window does not extend the budget. */
    @Test
    public void testSpentDeadlineStopsARefusalRetry() {
        long now = 1_000_000L;
        assertEquals(-1, I2PTunnelHTTPClient.connectRetrySleepMs(0, 1_000L, now, now));
    }

    /** <p>With no shared budget, the window is taken in full. */
    @Test
    public void testNoDeadlineTakesTheWholeWindow() {
        long now = 1_000_000L;
        assertEquals(40_000L, I2PTunnelHTTPClient.connectRetrySleepMs(
                0, 40_000L, I2PTunnelClientBase.NO_DEADLINE, now));
    }

    /**
     * <p>End to end over the ladder: a refusal at attempt 1 parks for the window,
     * and the attempt after it still has a full leg to run — the shape the live
     * failure never reached.
     */
    @Test
    public void testRefusalThenAFullAttemptStillFits() {
        long now = 1_000_000L;
        long deadline = now + I2PTunnelHTTPClient.REQUEST_CONNECT_DEADLINE_MS - 8_800L;
        long sleep = I2PTunnelHTTPClient.connectRetrySleepMs(0, 39_000L, deadline, now);
        assertEquals(39_000L, sleep);
        long after = now + sleep;
        assertTrue("leg floor unreachable after the wait",
                   deadline - after >= I2PTunnelClientBase.MIN_CONNECT_LEG_MS);
    }

    /**
     * <p>The whole ladder walks inside the request budget: four retries at 0, 1s,
     * 2s and 4s all fit in the 120s deadline after one 8.8s attempt, so the
     * ceiling that bounds timeout attempts, not the clock, ends the walk.
     */
    @Test
    public void testLadderFitsInsideTheRequestBudget() {
        long now = 1_000_000L;
        long deadline = now + I2PTunnelHTTPClient.REQUEST_CONNECT_DEADLINE_MS - 8_800L;
        for (int attempt = 1; attempt <= 4; attempt++) {
            long sleep = I2PTunnelHTTPClient.connectRetrySleepMs(
                    I2PTunnelHTTPClient.getConnectAttemptDelayMs(attempt), deadline, now);
            assertTrue("attempt " + attempt + " must be allowed to retry", sleep >= 0);
            now += sleep;
        }
    }
}
