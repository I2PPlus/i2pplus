package net.i2p.i2ptunnel;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import org.junit.Test;

/**
 * <p>What a finished ping run reports, and what it exits with.
 *
 * <p>Measured on a live router: three pings of a destination this router hosted,
 * every attempt answered "{@code ------}" with no reason, and the process exited
 * 0. A caller cannot tell "no lease set" from "no pong" from "nothing resolved"
 * from the output, and a script cannot tell a failed ping from a successful one
 * from the status.
 *
 * <p>Pins {@link I2Ping#failureReason(boolean, boolean, long, long)} and
 * {@link I2Ping#exitStatus(int, int, int)}, the two pure parts of the ping
 * reporting.
 *
 * @since 0.9.72+
 */
public class I2PingReportingTest {

    /** <p>The per-ping limit used by the measured run, in ms. */
    private static final long TIMEOUT = 15_000;

    /**
     * <p>Builds nothing - the decisions under test are static.
     */
    public I2PingReportingTest() {
    }

    /** <p>A session that is gone is named as the cause, before anything else. */
    @Test
    public void testNoSessionIsNamed() {
        String why = I2Ping.failureReason(false, true, TIMEOUT, TIMEOUT);
        assertTrue(why, why.contains("session"));
    }

    /**
     * <p>A destination this router has no LeaseSet for never saw the packet leave,
     * which is a different finding from a destination that did not answer.
     */
    @Test
    public void testMissingLeaseSetIsNamed() {
        String why = I2Ping.failureReason(true, false, TIMEOUT, TIMEOUT);
        assertTrue(why, why.contains("LeaseSet"));
    }

    /** <p>A wait that ran to its limit says so, with the limit and its unit. */
    @Test
    public void testATimeoutCarriesItsLimit() {
        String why = I2Ping.failureReason(true, true, TIMEOUT, TIMEOUT);
        assertTrue(why, why.contains("15m") || why.contains("15s"));
        assertTrue(why, why.contains("pong"));
    }

    /**
     * <p>A wait that came back early is not a timeout, and saying "timed out" would
     * send the reader looking at the wrong clock.
     */
    @Test
    public void testAnEarlyReturnIsNotCalledATimeout() {
        String why = I2Ping.failureReason(true, true, 3_000, TIMEOUT);
        assertTrue(why, why.contains("3000ms"));
        assertTrue(why, why.contains("15s"));
    }

    /** <p>Any pong at all is a success - one reply proves the path exists. */
    @Test
    public void testOnePongIsASuccess() {
        assertEquals(0, I2Ping.exitStatus(1, 0, 1));
        assertEquals(0, I2Ping.exitStatus(1, 3, 3));
    }

    /** <p>Nothing resolved at all is a different failure from no reply. */
    @Test
    public void testNothingResolvedIsTwo() {
        assertEquals(2, I2Ping.exitStatus(0, 1, 1));
        assertEquals(2, I2Ping.exitStatus(0, 3, 3));
    }

    /** <p>Resolved but unanswered is the ping(8) "no reply" status. */
    @Test
    public void testNoReplyIsOne() {
        assertEquals(1, I2Ping.exitStatus(0, 0, 1));
        assertEquals("partly resolved stays 1", 1, I2Ping.exitStatus(0, 1, 3));
    }

    /** <p>A run that never started a session is not "nothing resolved". */
    @Test
    public void testNoSessionsIsNotTwo() {
        assertEquals(1, I2Ping.exitStatus(0, 0, 0));
    }

    /**
     * <p>An address written on the command line is used as-is, so this client cannot
     * know whether the router can route to it; a name was looked up by the router,
     * so it can. Only the second may be blamed on a missing LeaseSet.
     */
    @Test
    public void testLiteralAddressesAreNotBlamedOnTheNetDb() {
        StringBuilder b64 = new StringBuilder(516);
        for (int i = 0; i < 516; i++) {b64.append('A');}
        assertTrue(I2Ping.isLiteralAddress(b64.toString()));
        assertTrue(I2Ping.isLiteralAddress("abcdefghijklmnopqrstuvwxyz234567abcdefghijklmnopqrstuvwx.b32.i2p"));
        assertTrue(I2Ping.isLiteralAddress("  ABCDEFGHIJKLMNOPQRSTUVWXYZ234567ABCDEFGHIJKLMNOPQRSTUVWX.B32.I2P  "));
        assertFalse(I2Ping.isLiteralAddress("identicon.i2p"));
        assertFalse(I2Ping.isLiteralAddress("skank.i2p"));
        assertFalse(I2Ping.isLiteralAddress(null));
        assertFalse(I2Ping.isLiteralAddress(""));
    }
}
