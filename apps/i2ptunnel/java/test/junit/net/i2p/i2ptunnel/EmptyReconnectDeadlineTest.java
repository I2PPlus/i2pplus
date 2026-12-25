package net.i2p.i2ptunnel;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import org.junit.Test;

/**
 * <p>Tests the wall-clock ceiling of one reconnect loop and the leg gate that stops it
 * before an attempt the walk would refuse to make.
 *
 * <p>The regression: the loop's ceiling was one constant for two different jobs. A retry
 * of an empty response is a browser waiting on a first response, and the fixed ceiling
 * fits it. A mid-body Range resume has already delivered bytes the browser is holding and
 * the server has already served, and it ran under the same ceiling: a 151.3 MB download
 * ended at 15.8 MB with the resume refused at attempt 3 of an 81-attempt budget, because
 * the ceiling had already paid for two handshakes at the 14-15s SYN give-up and two thirds
 * of the request's own connect deadline was still unspent. Attempts past that point sent
 * no SYN at all - the walk skips a leg below streaming's connect-window floor and throws
 * when no leg has run - so 19 rows in three log shards reported "Connect deadline expired
 * before first attempt" as if a connect had failed.
 *
 * @since 0.9.72+
 */
public class EmptyReconnectDeadlineTest {

    /**
     * <p>JUnit fixture object; every test drives a static helper, so the instance carries
     * no state.
     */
    public EmptyReconnectDeadlineTest() {
    }

    /** <p>One second in milliseconds. */
    private static final long SECOND = 1000L;

    /**
     * <p>A resume that has body bytes on the wire is given the connect budget the request
     * itself was given, not the empty-response ceiling. This is the fix: the two jobs were
     * sharing one number and the number was sized for the cheaper one.
     * <p>The budget is a floor, not the whole answer: the ceiling is the larger of the
     * request's connect budget and the walk windows the loop has to be able to make, so
     * widening the walk window cannot take handshakes away from the resume.
     */
    @Test
    public void aResumeWithBodyBytesGetsTheRequestConnectDeadline() {
        int tunnels = I2PTunnelClientBase.MIN_FAILOVER_LEGS_PER_ATTEMPT;
        long window = I2PTunnelClientBase.walkWindowMs(tunnels);
        assertTrue("the window floor is the binding term at these sizes",
                   I2PTunnelHTTPClient.MIN_RESUME_WALK_WINDOWS * window >=
                   I2PTunnelClientBase.REQUEST_CONNECT_DEADLINE_MS);
        assertEquals(I2PTunnelHTTPClient.MIN_RESUME_WALK_WINDOWS * window,
                     I2PTunnelHTTPClient.emptyReconnectDeadlineMs(1, tunnels));
        assertTrue("a resume must be able to spend more than an empty-response retry, got " +
                   I2PTunnelHTTPClient.emptyReconnectDeadlineMs(1, tunnels) + "ms against " +
                   I2PTunnelHTTPClient.emptyReconnectDeadlineMs(0, tunnels) + "ms",
                   I2PTunnelHTTPClient.emptyReconnectDeadlineMs(15_793_362L, tunnels) >
                   I2PTunnelHTTPClient.emptyReconnectDeadlineMs(0, tunnels));
    }

    /**
     * <p>No bytes delivered yet keeps the shorter ceiling - that is the case the shorter
     * number exists for, a browser that should not wait twice as long for a first byte.
     * A negative count is treated the same way as no count.
     */
    @Test
    public void anEmptyResponseRetryKeepsTheShortCeiling() {
        int tunnels = I2PTunnelClientBase.MIN_FAILOVER_LEGS_PER_ATTEMPT;
        long expected = I2PTunnelHTTPClient.EMPTY_RECONNECT_WALK_WINDOWS *
                        I2PTunnelClientBase.walkWindowMs(tunnels);
        assertEquals(expected, I2PTunnelHTTPClient.emptyReconnectDeadlineMs(0, tunnels));
        assertEquals(expected, I2PTunnelHTTPClient.emptyReconnectDeadlineMs(-1, tunnels));
    }

    /**
     * <p>The ceiling has to buy handshakes at the window the walk actually holds, not at
     * the four-leg minimum. That was the bug: the walk tries every tunnel in the pool, so
     * on an eight-tunnel client pool one attempt spent 121s of its 132s window, and a
     * ceiling of three four-leg windows (204s) bought 1.55 handshakes - three body resumes
     * of 158.6 MB, 131.2 MB and 84.5 MB each ended at attempt 3 of an 81-attempt budget
     * with 4-10s left. The attempt count was never the limit.
     */
    @Test
    public void theCeilingPaysForMoreHandshakesThanTheLoopSpent() {
        int tunnels = 8;
        long window = I2PTunnelClientBase.walkWindowMs(tunnels);
        long resume = I2PTunnelHTTPClient.emptyReconnectDeadlineMs(1, tunnels);
        long empty = I2PTunnelHTTPClient.emptyReconnectDeadlineMs(0, tunnels);
        assertTrue("a resume on an " + tunnels + "-tunnel pool fits " + (resume / window) +
                   " walks of " + window + "ms, need at least " +
                   I2PTunnelHTTPClient.MIN_RESUME_WALK_WINDOWS,
                   resume / window >= I2PTunnelHTTPClient.MIN_RESUME_WALK_WINDOWS);
        assertTrue("an empty retry fits " + (empty / window) + " walks, need at least " +
                   I2PTunnelHTTPClient.EMPTY_RECONNECT_WALK_WINDOWS,
                   empty / window >= I2PTunnelHTTPClient.EMPTY_RECONNECT_WALK_WINDOWS);
    }

    /**
     * <p>The ceilings are written in walk windows, not seconds, so widening the pool -
     * more failover legs, a wider window - cannot silently take handshakes away from the
     * loop that is resuming a half-finished transfer. Swept across the pool sizes a client
     * tunnel is configured with, at both window counts, so a ceiling that multiplies the
     * four-leg constant instead of the real window fails here.
     */
    @Test
    public void theCeilingsAreWrittenInWalkWindows() {
        for (int tunnels = 1; tunnels <= 16; tunnels++) {
            long window = I2PTunnelClientBase.walkWindowMs(tunnels);
            long resume = I2PTunnelHTTPClient.emptyReconnectDeadlineMs(1, tunnels);
            long empty = I2PTunnelHTTPClient.emptyReconnectDeadlineMs(0, tunnels);
            assertEquals("tunnels " + tunnels,
                         Math.max(I2PTunnelClientBase.REQUEST_CONNECT_DEADLINE_MS,
                                  I2PTunnelHTTPClient.MIN_RESUME_WALK_WINDOWS * window),
                         resume);
            assertEquals("tunnels " + tunnels,
                         I2PTunnelHTTPClient.EMPTY_RECONNECT_WALK_WINDOWS * window, empty);
            assertEquals("a wider window still buys " + tunnels + " handshakes",
                         I2PTunnelHTTPClient.MIN_RESUME_WALK_WINDOWS, resume / window);
            assertEquals("a wider window still buys the empty retry its windows",
                         I2PTunnelHTTPClient.EMPTY_RECONNECT_WALK_WINDOWS, empty / window);
        }
    }

    /**
     * <p>The gate that stops the loop is the walk's own leg floor, not a number picked to
     * be near it: below it the walk runs no leg, and with no leg run it throws rather than
     * reporting how far it got. Swept across the range so a one-millisecond drift between
     * the two fails the test.
     */
    @Test
    public void theGateMatchesTheWalksOwnLegFloor() {
        long now = 1_700_000_000_000L;
        for (long remaining = 0; remaining <= 40 * SECOND; remaining += 500) {
            long walk = I2PTunnelClientBase.legConnectTimeoutMs(-1, now + remaining, now, 8);
            assertEquals("remaining " + remaining + "ms", walk >= 0,
                         I2PTunnelHTTPClient.canPayForConnectLeg(remaining));
        }
    }

    /**
     * <p>The boundary itself, stated directly: exactly one leg's worth of time is enough,
     * one millisecond less is not, and a spent or negative budget is not.
     */
    @Test
    public void oneLegOfTimeIsTheBoundary() {
        assertTrue(I2PTunnelHTTPClient.canPayForConnectLeg(I2PTunnelClientBase.MIN_CONNECT_LEG_MS));
        assertFalse(I2PTunnelHTTPClient.canPayForConnectLeg(
                        I2PTunnelClientBase.MIN_CONNECT_LEG_MS - 1));
        assertFalse(I2PTunnelHTTPClient.canPayForConnectLeg(0));
        assertFalse(I2PTunnelHTTPClient.canPayForConnectLeg(-1));
    }

    /**
     * <p>The gate is worth having only because the walk really does refuse a leg at that
     * point - pinned here so the two cannot drift apart silently if the floor is retuned.
     */
    @Test
    public void theWalkRefusesALegBelowTheFloor() {
        long now = 1_700_000_000_000L;
        long floor = I2PTunnelClientBase.MIN_CONNECT_LEG_MS;
        assertEquals("a leg exactly at the floor is attempted", floor,
                     I2PTunnelClientBase.legConnectTimeoutMs(-1, now + floor, now, 1));
        assertTrue("a leg below the floor is refused",
                   I2PTunnelClientBase.legConnectTimeoutMs(-1, now + floor - 1, now, 1) < 0);
    }
}
