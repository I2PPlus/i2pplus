package net.i2p.i2ptunnel;

import java.io.InterruptedIOException;
import java.net.NoRouteToHostException;

import org.junit.Test;

import static org.junit.Assert.*;

/**
 * <p>Unit tests for the pure tunnel-failover decision helpers extracted from
 * I2PTunnelClientBase.createI2PSocketWithFailover: dead-pool fail-fast,
 * timeout-failure cap, and timeout classification.
 */
public class ConnectFailoverDecisionTest {

    /**
     * <p>Holds the tunnel-failover decision cases; carries no per-test state, so
     * the fresh instance JUnit builds per method costs nothing.
     */
    public ConnectFailoverDecisionTest() {}

    /**
     * <p>Streaming's wording for a handshake that ran out of SYN retransmits, used
     * here as the contrast case: a leg that reached the fabric and failed, as
     * opposed to one that was refused before it started.
     */
    private static final String SYN_TIMEOUT = "Connection timed out: SYN not acknowledged";

    /**
     * <p>A destination hash in the form the row prints. A documentation value, not a
     * live one: the tree's own destinations must not appear in a test fixture.
     */
    private static final String DEST = "abcdefgh";

    /**
     * <p>A refusal exactly as streaming writes one: the wording plus the window that
     * is still to run.
     */
    private static final String REFUSED = I2PTunnelClientBase.CONNECT_COOLDOWN_ERROR +
                                          " * Cooldown left: 40s";

    // ---------- shouldContinueFailover ----------

    /** <p>Legs remain worth trying while the pool is healthy and none is dead. */
    @Test
    public void testContinue_HealthyPoolWithinBudget() {
        assertTrue(I2PTunnelClientBase.shouldContinueFailover(4, 1, 0, false));
        assertTrue(I2PTunnelClientBase.shouldContinueFailover(4, 2, 0, false));
        assertTrue(I2PTunnelClientBase.shouldContinueFailover(4, 3, 1, false));
    }

    /** <p>The walk stops at the configured leg count, never past it. */
    @Test
    public void testContinue_StopsAtTunnelCount() {
        assertFalse(I2PTunnelClientBase.shouldContinueFailover(4, 4, 0, false));
        assertFalse(I2PTunnelClientBase.shouldContinueFailover(4, 5, 0, false));
        assertFalse(I2PTunnelClientBase.shouldContinueFailover(1, 1, 0, false));
    }

    /** <p>A pool with no usable tunnel and nothing building cannot be retried. */
    @Test
    public void testContinue_DeadPoolStopsImmediately() {
        assertFalse(I2PTunnelClientBase.shouldContinueFailover(4, 1, 0, true));
        assertFalse(I2PTunnelClientBase.shouldContinueFailover(4, 1, 1, true));
    }

    /** <p>A timeout on an early leg must not strand the legs still worth trying. */
    @Test
    public void testContinue_TimeoutStillWalksAllLegs() {
        // timeout on early legs must not stop the walk — remaining healthy
        // legs are worth trying (previously capped at MAX_TIMEOUT_FAILOVER)
        int max = I2PTunnelClientBase.MAX_TIMEOUT_FAILOVER;
        assertTrue(I2PTunnelClientBase.shouldContinueFailover(4, 1, max, false));
        assertTrue(I2PTunnelClientBase.shouldContinueFailover(4, 2, max + 5, false));
        assertTrue(I2PTunnelClientBase.shouldContinueFailover(8, 3, 10, false));
        // only stops at the configured tunnel count
        assertFalse(I2PTunnelClientBase.shouldContinueFailover(4, 4, max, false));
    }

    /** <p>A no-route failure walks the configured legs on the tunnel budget alone. */
    @Test
    public void testContinue_NonTimeoutFailuresUseTunnelBudget() {
        // NoRoute (not timeout) still walks configured failover legs
        assertEquals(2, I2PTunnelClientBase.MAX_TIMEOUT_FAILOVER);
        assertTrue(I2PTunnelClientBase.shouldContinueFailover(4, 2, 0, false));
        assertTrue(I2PTunnelClientBase.shouldContinueFailover(4, 3, 0, false));
    }

    // ---------- shouldContinueFailover (poolBuilding) ----------

    /** <p>Builds in flight neither extend nor shorten the walk. */
    @Test
    public void testContinue_PoolBuildingStillWalksAllLegs() {
        // poolBuilding no longer extends or shortens the walk — all legs tried
        int max = I2PTunnelClientBase.MAX_TIMEOUT_FAILOVER;
        assertTrue(I2PTunnelClientBase.shouldContinueFailover(8, 1, max, false, true));
        assertTrue(I2PTunnelClientBase.shouldContinueFailover(8, 7, max + 5, false, true));
        assertFalse(I2PTunnelClientBase.shouldContinueFailover(8, 8, max, false, true));
    }

    /** <p>The poolBuilding argument is compatibility only: same answer either way. */
    @Test
    public void testContinue_PoolNotBuildingSameAsBuilding() {
        // poolBuilding is retained for call-site compatibility only
        int max = I2PTunnelClientBase.MAX_TIMEOUT_FAILOVER;
        assertEquals(
            I2PTunnelClientBase.shouldContinueFailover(4, 1, max, false, false),
            I2PTunnelClientBase.shouldContinueFailover(4, 1, max, false, true));
        assertTrue(I2PTunnelClientBase.shouldContinueFailover(4, 3, max, false, false));
    }

    /** <p>A dead pool outranks builds in flight. */
    @Test
    public void testContinue_PoolBuildingStillStopsOnDeadPool() {
        assertFalse(I2PTunnelClientBase.shouldContinueFailover(8, 1, 0, true, true));
        assertFalse(I2PTunnelClientBase.shouldContinueFailover(8, 1, 1, true, true));
    }

    /** <p>Builds in flight do not buy a leg beyond the configured count. */
    @Test
    public void testContinue_PoolBuildingStillStopsAtTunnelCount() {
        assertFalse(I2PTunnelClientBase.shouldContinueFailover(4, 4, 0, false, true));
        assertFalse(I2PTunnelClientBase.shouldContinueFailover(4, 5, 1, false, true));
    }

    // ---------- shouldOuterRetryConnect ----------

    /** <p>One outer retry is always allowed, so in-flight leg replacements land. */
    @Test
    public void testOuterRetry_AlwaysAllowsOneTimeoutRetry() {
        // even a healthy pool gets one outer retry so in-flight leg
        // replacements can complete before the browser request fails
        assertTrue(I2PTunnelClientBase.shouldOuterRetryConnect(
                1, 1, false, false, false, false));
        // poolBuilding does not block a non-timeout retry
        assertTrue(I2PTunnelClientBase.shouldOuterRetryConnect(
                1, 1, false, false, true, false));
    }

    /** <p>The general connect-retry count bounds the outer loop. */
    @Test
    public void testOuterRetry_StopsAtMaxRetries() {
        assertFalse(I2PTunnelClientBase.shouldOuterRetryConnect(
                I2PTunnelHTTPClient.I2P_CONNECT_MAX_RETRIES, 1, true, false, false, false));
    }

    /** <p>A provably dead outbound pool ends the outer loop on the first failure. */
    @Test
    public void testOuterRetry_StopsWhenPoolDead() {
        assertFalse(I2PTunnelClientBase.shouldOuterRetryConnect(
                1, 1, true, true, false, false));
    }

    /** <p>A second timeout wait is bought only while the pool is still building. */
    @Test
    public void testOuterRetry_TimeoutBudgetDependsOnPoolBuilding() {
        // healthy pool: one timeout wait is enough, no second
        assertFalse(I2PTunnelClientBase.shouldOuterRetryConnect(
                1, 1, true, false, false, false));
        // mid-build: after the first timeout still allow one more wait
        assertTrue(I2PTunnelClientBase.shouldOuterRetryConnect(
                1, 1, true, false, true, false));
        // mid-build: stop after the second timeout wait
        assertFalse(I2PTunnelClientBase.shouldOuterRetryConnect(
                1, 2, true, false, true, false));
    }

    /** <p>A non-timeout failure is bounded by the retry count, not the clock. */
    @Test
    public void testOuterRetry_NonTimeoutUsesGeneralBudget() {
        assertTrue(I2PTunnelClientBase.shouldOuterRetryConnect(
                1, 1, false, false, false, false));
        assertFalse(I2PTunnelClientBase.shouldOuterRetryConnect(
                I2PTunnelHTTPClient.I2P_CONNECT_MAX_RETRIES, 1, false, false, false, false));
    }

    // ---------- isConnectTimeout ----------

    /** <p>Streaming's SYN give-up arrives wrapped, and must read as a timeout. */
    @Test
    public void testTimeout_NoRouteConnectionTimedOut() {
        // the live regression: NoRouteToHostException wrapping streaming SYN give-up
        assertTrue(I2PTunnelClientBase.isConnectTimeout(
                new NoRouteToHostException("Connection timed out")));
    }

    /** <p>Both timeout wordings of an interrupted IO failure classify alike. */
    @Test
    public void testTimeout_InterruptedIOException() {
        assertTrue(I2PTunnelClientBase.isConnectTimeout(
                new InterruptedIOException("connect timed out")));
        assertTrue(I2PTunnelClientBase.isConnectTimeout(
                new InterruptedIOException("Read timed out")));
    }

    /** <p>The timeout wording may sit in the cause rather than the exception. */
    @Test
    public void testTimeout_CauseChain() {
        NoRouteToHostException wrapped = new NoRouteToHostException("unreachable");
        wrapped.initCause(new InterruptedIOException("Connection timed out"));
        assertTrue(I2PTunnelClientBase.isConnectTimeout(wrapped));
    }

    /** <p>A refusal, or a failure the classifier does not know, is not a timeout. */
    @Test
    public void testTimeout_NotATimeout() {
        assertFalse(I2PTunnelClientBase.isConnectTimeout(null));
        assertFalse(I2PTunnelClientBase.isConnectTimeout(
                new NoRouteToHostException("No route to host")));
        assertFalse(I2PTunnelClientBase.isConnectTimeout(
                new java.io.IOException("Connection refused")));
    }

    /** <p>The 30s the per-leg connect windows are sized from by default. */
    @Test
    public void testDefaultConnectTimeoutIsThirtySeconds() {
        assertEquals(30_000L, I2PTunnelClientBase.DEFAULT_CONNECT_TIMEOUT);
    }

    // ---------- cooldown refusals ----------

    /**
     * <p>The regression: streaming refuses a connect on the destination's cooldown,
     * so every remaining leg of the same walk is refused the same instant. A walk
     * of four configured legs reported "4/4 tunnel legs" having used no outbound
     * tunnel and sent no SYN; 308 legs were refused this way against 49 that ran.
     */
    @Test
    public void testWalkStopsOnACooldownRefusal() {
        assertFalse(I2PTunnelClientBase.shouldContinueFailover(4, 1, 0, false, false, true));
        assertFalse(I2PTunnelClientBase.shouldContinueFailover(4, 2, 1, false, true, true));
        // the same walk with a leg that actually ran keeps walking
        assertTrue(I2PTunnelClientBase.shouldContinueFailover(4, 1, 1, false, false, false));
    }

    /** <p>The refusal wording, pinned against streaming's, and its window suffix. */
    @Test
    public void testRefusalWordingMirrorsStreamings() {
        assertEquals("Connect deferred: destination in connect cooldown",
                     I2PTunnelClientBase.CONNECT_COOLDOWN_ERROR);
        assertEquals(" * Cooldown left: ", I2PTunnelClientBase.CONNECT_COOLDOWN_LEFT);
    }

    /**
     * <p>A refusal is not a path failure: it says nothing about the outbound
     * tunnels the pool holds, and it is not a timeout either, so it must not be
     * counted against the timeout budget.
     */
    @Test
    public void testRefusalIsNeitherATimeoutNorAPathFailure() {
        NoRouteToHostException err = new NoRouteToHostException(REFUSED);
        assertTrue(I2PTunnelClientBase.isConnectCooldown(err));
        assertFalse(I2PTunnelClientBase.isConnectTimeout(err));
        assertFalse(I2PTunnelClientBase.isConnectCooldown(
                new NoRouteToHostException(SYN_TIMEOUT)));
        assertFalse(I2PTunnelClientBase.isConnectCooldown(null));
        // wrapped, as streaming's refusal reaches the proxy
        NoRouteToHostException wrapped = new NoRouteToHostException("connect failed");
        wrapped.initCause(new NoRouteToHostException(REFUSED));
        assertTrue(I2PTunnelClientBase.isConnectCooldown(wrapped));
    }

    /**
     * <p>The window is what makes a refusal actionable: the caller can wait it out
     * against its own deadline instead of sleeping on a ladder that has no
     * relation to it. Anything without a window reads as -1, not as a guess.
     */
    @Test
    public void testRefusalWindowIsReadNotGuessed() {
        assertEquals(40_000L, I2PTunnelClientBase.connectCooldownMs(
                new NoRouteToHostException(REFUSED)));
        assertEquals(-1, I2PTunnelClientBase.connectCooldownMs(
                new NoRouteToHostException(I2PTunnelClientBase.CONNECT_COOLDOWN_ERROR)));
        assertEquals(-1, I2PTunnelClientBase.connectCooldownMs(
                new NoRouteToHostException(REFUSED.replace("40s", "40m"))));
        assertEquals(-1, I2PTunnelClientBase.connectCooldownMs(
                new NoRouteToHostException(SYN_TIMEOUT)));
        assertEquals(-1, I2PTunnelClientBase.connectCooldownMs(null));
    }

    /**
     * <p>The walk's summary line has to distinguish legs that ran from legs that
     * were refused: "4/4 tunnel legs (4 timed out)" described a walk that tried
     * no tunnel at all, and named the refusals as timeouts.
     */
    @Test
    public void testWalkLineSeparatesRefusalsFromLegsThatRan() {
        String allRefused = I2PTunnelClientBase.walkFailureLine(
                DEST, 0, 4, 0, 4, REFUSED, "Destination in connect cooldown", -1, -1);
        assertEquals("Connect to [" + DEST + "] refused before any SYN was sent -> "
                     + "Destination in connect cooldown\n* Refused: 4", allRefused);
        String oneRan = I2PTunnelClientBase.walkFailureLine(DEST, 1, 0, 1, 4, SYN_TIMEOUT,
                                                            "Outbound pool down", -1, -1);
        assertEquals("Connect to [" + DEST + "] failed after 1/4 tunnel legs -> " +
                     SYN_TIMEOUT + "\n* Stopped: Outbound pool down * Timed out: 1", oneRan);
        // a long reason puts the segments on their own line rather than overrunning it
        String mixed = I2PTunnelClientBase.walkFailureLine(
                DEST, 4, 3, 4, 7, SYN_TIMEOUT, "All configured legs tried", -1, -1);
        assertEquals("Connect to [" + DEST + "] failed after 4/7 tunnel legs -> " +
                     SYN_TIMEOUT +
                     "\n* Stopped: All configured legs tried" +
                     " * Timed out: 4 * Refused: 3", mixed);
        for (String entry : new String[] {allRefused, oneRan, mixed}) {
            for (String emitted : entry.split("\n")) {
                assertTrue("over 100: " + emitted, emitted.length() <= 100);
            }
        }
    }

    /**
     * <p>The branch that ended the walks now prints the two numbers that decided it.
     * <p>On a live router on 2026-12-22, 142 of 142 failing walks reported "No time
     * left for another leg" with neither figure printed anywhere, so the branch had
     * to be reconstructed after the fact by pairing 182 log lines to time a single
     * leg. What the request's deadline still held, and the floor a leg has to clear
     * before the walk will start it, are what the decision reads.
     */
    @Test
    public void testWalkLinePrintsTheBudgetThatStoppedIt() {
        String row = I2PTunnelClientBase.walkFailureLine(
                DEST, 1, 0, 1, 8, SYN_TIMEOUT, "No time left for another leg",
                11_400, 36_000);
        assertTrue(row, row.contains("Left: 11.4s"));
        assertTrue(row, row.contains("Leg floor: 16s"));
        // the pair belongs with the stop reason it explains, not after the tallies
        assertTrue(row, row.indexOf("Leg floor") < row.indexOf("Timed out"));
        for (String emitted : row.split("\n")) {
            assertTrue("over 100 (" + emitted.length() + "): " + emitted,
                       emitted.length() <= 100);
        }
        // no deadline on the request: the pair is left off, not invented as zero
        String noDeadline = I2PTunnelClientBase.walkFailureLine(
                DEST, 1, 0, 1, 8, SYN_TIMEOUT, "No time left for another leg", -1, -1);
        assertFalse(noDeadline, noDeadline.contains("Left:"));
        assertFalse(noDeadline, noDeadline.contains("Leg floor"));
        // a walk that ran out of legs rather than time still reports what was left
        String ranOut = I2PTunnelClientBase.walkFailureLine(
                DEST, 4, 0, 4, 4, SYN_TIMEOUT, "All configured legs tried", 40_000, 40_000);
        assertTrue(ranOut, ranOut.contains("Left: 40s"));
    }

    /**
     * <p>The stop reason is the finding the leg tallies never carried: 143 walks
     * stopped at leg 1 of 4 on a live router on 2026-12-06 with nothing in the
     * log saying whether the pool was down, the window ran out, or the walk had
     * simply run out of legs. Ordered by what the router can act on.
     */
    @Test
    public void testWalkStopReasonNamesWhyTheWalkStopped() {
        assertEquals("Outbound pool down",
                     I2PTunnelClientBase.walkStopReason(true, false, false, false, 1, 4));
        // a dead pool outranks every other bound - no later leg could change it
        assertEquals("Outbound pool down",
                     I2PTunnelClientBase.walkStopReason(true, true, true, true, 1, 4));
        assertEquals("Destination in connect cooldown",
                     I2PTunnelClientBase.walkStopReason(false, true, false, false, 1, 4));
        assertEquals("Connect deadline expired",
                     I2PTunnelClientBase.walkStopReason(false, false, true, false, 1, 4));
        assertEquals("No time left for another leg",
                     I2PTunnelClientBase.walkStopReason(false, false, false, true, 1, 4));
        // no bound fired: the walk ran the legs it was configured for
        assertEquals("All configured legs tried",
                     I2PTunnelClientBase.walkStopReason(false, false, false, false, 4, 4));
        assertEquals("Walk ended early",
                     I2PTunnelClientBase.walkStopReason(false, false, false, false, 2, 4));
    }

    /**
     * <p>A walk whose legs all ran out of window reports that, not a bare count:
     * "1/4 tunnel legs" alone reads as three legs tried and lost.
     */
    @Test
    public void testWalkLineCarriesTheStopReasonBesideTheTallies() {
        String oneLine = I2PTunnelClientBase.walkFailureLine(
                DEST, 1, 0, 0, 4, "Connection refused", "Outbound pool down", -1, -1);
        assertEquals("Connect to [" + DEST + "] failed after 1/4 tunnel legs -> " +
                     "Connection refused\n* Stopped: Outbound pool down", oneLine);
        // no reason given: the segment is left off rather than invented
        assertEquals("Connect to [" + DEST + "] failed after 1/4 tunnel legs -> " +
                     "Connection refused",
                     I2PTunnelClientBase.walkFailureLine(
                             DEST, 1, 0, 0, 4, "Connection refused", null, 30_000, 30_000));
        // the all-refused form already names the cooldown in its subject, and the
        // budget pair explains a stop the walk never reached
        String refused = I2PTunnelClientBase.walkFailureLine(
                DEST, 0, 2, 0, 4, REFUSED, "Destination in connect cooldown",
                30_000, 30_000);
        assertFalse(refused, refused.contains("Stopped:"));
        assertFalse(refused, refused.contains("Left:"));
    }

    /**
     * <p>The walk row names the destination it walked to.
     * <p>Three shards of a live router's log held 244 of these rows and not one
     * named a destination, so the failures of a connect to a destination this router
     * hosts could not be separated from failures to external ones - the split the
     * whole reliability question turns on, since the external connects were
     * succeeding while the hosted ones returned 504. The hash is the same 8-character
     * bracketed base32 form streaming prints, so the two rows join on it.
     */
    @Test
    public void testWalkRowNamesTheDestinationItWalkedTo() {
        String row = I2PTunnelClientBase.walkFailureLine(
                DEST, 1, 0, 1, 8, SYN_TIMEOUT, "No time left for another leg",
                4_000, 36_000);
        assertTrue(row, row.startsWith("Connect to [" + DEST + "] failed after 1/8"));
        // a refusal names it too - the refusal row is the only one that says how
        // many legs were skipped
        String refused = I2PTunnelClientBase.walkFailureLine(
                DEST, 0, 3, 0, 8, REFUSED, "Destination in connect cooldown", 4_000, 36_000);
        assertTrue(refused, refused.startsWith("Connect to [" + DEST + "] refused"));
        // no hash to print: the row is written without the destination rather than
        // with a placeholder a reader would chase
        String bare = I2PTunnelClientBase.walkFailureLine(
                null, 1, 0, 1, 8, SYN_TIMEOUT, null, 4_000, 36_000);
        assertTrue(bare, bare.startsWith("Connect failed after 1/8"));
        assertFalse(bare, bare.contains("[]"));
        // the destination is in the subject, not a segment, so the row stays inside
        // the house limit with the longest reason the fabric produces
        for (String entry : new String[] {row, refused, bare}) {
            for (String emitted : entry.split("\n")) {
                assertTrue("over 100 (" + emitted.length() + "): " + emitted,
                           emitted.length() <= 100);
            }
        }
    }

    /**
     * <p>The row names the window the walk was given, not only what was left of it.
     * <p>On a live router on 2026-12-22, 41 of 45 one-leg walks printed "Left: 10s"
     * and nothing said what the walk had been given to spend. That row reads the
     * same whether the attempt cap was the bound or the request's own deadline had
     * already clamped the walk below the cap, and those two need opposite fixes: the
     * first is the cap being too small, the second is the request running out of
     * time. Printing the window separates them - a 26s window with 10s left is a
     * clamped request, a 36s window with 10s left is legs costing more than the
     * window allowed.
     */
    @Test
    public void testWalkLinePrintsTheWindowItWasGiven() {
        String clamped = I2PTunnelClientBase.walkFailureLine(
                DEST, 1, 0, 1, 8, SYN_TIMEOUT, "No time left for another leg",
                10_000, 26_500);
        assertTrue(clamped, clamped.contains("Window: 26.5s"));
        // the window leads the time left it is the budget for
        assertTrue(clamped, clamped.indexOf("Window:") < clamped.indexOf("Left:"));
        // no deadline: nothing to print, and no invented window either
        String open = I2PTunnelClientBase.walkFailureLine(
                DEST, 1, 0, 1, 8, SYN_TIMEOUT, "No time left for another leg", -1, -1);
        assertFalse(open, open.contains("Window:"));
        // a walk that ran out of legs rather than time still shows its window
        String ranOut = I2PTunnelClientBase.walkFailureLine(
                DEST, 8, 0, 8, 8, SYN_TIMEOUT, "All configured legs tried", 40_000, 36_000);
        assertTrue(ranOut, ranOut.contains("Window: 36s"));
        for (String entry : new String[] {clamped, ranOut}) {
            for (String emitted : entry.split("\n")) {
                assertTrue("over 100 (" + emitted.length() + "): " + emitted,
                           emitted.length() <= 100);
            }
        }
    }

    // ---------- attempt window vs. leg floor ----------

    /**
     * <p>The regression: legs that die on streaming's SYN phase must still leave a
     * second leg startable. Measured live on 2026-11-24 a leg gave up at 8.8s
     * inside a 15s attempt window, 6.2s was left — under the leg floor at the
     * time — and legs 2-4 were skipped for a pool that was holding four outbound
     * tunnels.
     */
    @Test
    public void testWalkReachesASecondLegWhenLegsDieFast() {
        long start = 1_000_000L;
        long request = start + I2PTunnelHTTPClient.REQUEST_CONNECT_DEADLINE_MS;
        long attempt = I2PTunnelClientBase.attemptDeadlineMs(request, start);
        // Legs that die early leave room for more than the window is sized for: the
        // window divides by the legs that fit, and a leg that ends in 8.8s hands its
        // unused share back to the walk. The window now pays for every leg the pool is
        // configured with, so all four run.
        assertEquals(I2PTunnelClientBase.MIN_FAILOVER_LEGS_PER_ATTEMPT,
                     walkLegs(start, attempt, 8_800L, 4));
        // one leg plus a remainder under the floor, kept as the contrast
        assertEquals(1, walkLegs(start, start + 20_000L, 8_800L, 4));
    }

    /** <p>A walk never starts a leg streaming would cut short. */
    @Test
    public void testWalkSkipsALegWithLessThanTheFloorLeft() {
        long start = 1_000_000L;
        assertEquals(-1, I2PTunnelClientBase.legConnectTimeoutMs(
                I2PTunnelClientBase.DEFAULT_CONNECT_TIMEOUT, start + 9_999L, start, 4));
        assertEquals(I2PTunnelClientBase.MIN_CONNECT_LEG_MS,
                     I2PTunnelClientBase.legConnectTimeoutMs(
                             I2PTunnelClientBase.DEFAULT_CONNECT_TIMEOUT,
                             start + I2PTunnelClientBase.MIN_CONNECT_LEG_MS, start, 4));
    }

    /**
     * <p>Legs that run their whole budget are still bounded by the attempt cap - and
     * the cap now delivers the two legs it is sized for. Before the share was
     * divided, the first leg took the entire window, ran to streaming's SYN
     * give-up inside it, and this walk came out at one leg of four.
     */
    @Test
    public void testWalkStopsAtTheAttemptCap() {
        long start = 1_000_000L;
        long attempt = start + I2PTunnelClientBase.MAX_CONNECT_ATTEMPT_MS;
        assertEquals(I2PTunnelClientBase.MIN_FAILOVER_LEGS_PER_ATTEMPT,
                     walkLegs(start, attempt, 20_000L, 4));
    }

    /**
     * <p>Only the first leg is subject to the per-destination connect cooldown. A
     * refusal ends the walk, and the strike that would refuse leg 2 was earned
     * by leg 1, on a different outbound tunnel: measured on a live router on
     * 2026-12-06, 138 walks stopped at leg 1 of 4 and only 15 reached leg 2.
     */
    @Test
    public void testLaterLegsAreExemptFromTheCooldown() {
        assertFalse(I2PTunnelClientBase.legSkipsConnectCooldown(0));
        assertTrue(I2PTunnelClientBase.legSkipsConnectCooldown(1));
        assertTrue(I2PTunnelClientBase.legSkipsConnectCooldown(3));
    }

    /**
     * <p>A refusal on the first leg still ends the walk. Exempting the later legs
     * must not switch the cooldown off for a caller dialing a destination it
     * failed to reach moments ago over the same paths.
     */
    @Test
    public void testFirstLegRefusalStillEndsTheWalk() {
        assertFalse(I2PTunnelClientBase.shouldContinueFailover(4, 1, 0, false, false, true));
    }

    /**
     * <p>How many legs one walk starts when each one dies after legDeathMs. Mirrors
     * the loop in createI2PSocketWithFailover: size the leg from the share of the
     * budget left, stop when the walk says the leg is not startable, and charge
     * the leg's real cost against the clock.
     *
     * @param startMs when the walk begins, on an arbitrary clock
     * @param deadlineMs when the whole connect attempt ends, same clock
     * @param legDeathMs how long a leg survives before the walk gives it up
     * @param tunnelCount how many tunnels the client may try, the walk's cap
     * @return the number of legs the walk starts before the deadline
     */
    private static int walkLegs(long startMs, long deadlineMs, long legDeathMs,
                                int tunnelCount) {
        int legs = 0;
        long now = startMs;
        while (legs < tunnelCount) {
            long legMs = I2PTunnelClientBase.legConnectTimeoutMs(
                    I2PTunnelClientBase.DEFAULT_CONNECT_TIMEOUT, deadlineMs, now,
                    tunnelCount - legs);
            if (legMs < 0) {break;}
            legs++;
            now += Math.min(legMs, legDeathMs);
        }
        return legs;
    }
}
