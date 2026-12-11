package net.i2p.client.streaming.impl;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;
import static org.mockito.Mockito.mock;

import org.junit.Test;

/**
 * <p>What the streaming socket says when the application closes or resets it.
 *
 * <p>"Close called while connected" named the method that ran rather than the
 * event, and never said what the router did about the connection. It also ran at
 * info for the case where the connection was already gone and the router does
 * nothing - most of its 2,157 records in an 18-minute ring - so a reader could
 * not tell an aborted connection from ordinary cleanup.
 *
 * @since 0.9.72+
 */
public class I2PSocketFullCloseTest {

    /**
     * <p>Runs the cases. The helpers under test are static and hold nothing beyond
     * the connection they name.
     */
    public I2PSocketFullCloseTest() {
    }

    /** <p>A connection to name in the line. */
    private static Connection connection() {
        return mock(Connection.class);
    }

    /**
     * <p>Closing a live connection says the connection is being disconnected - the
     * outcome, not the method name.
     */
    @Test
    public void closingALiveConnectionNamesTheOutcome() {
        String line = I2PSocketFull.closeLine(connection(), true);
        assertTrue(line, line.startsWith("Closing the socket -> Disconnecting the connection"));
        assertFalse(line, line.contains("Close called"));
    }

    /**
     * <p>Closing a socket whose connection is already gone says so, instead of
     * reporting the bare state "disconnected".
     */
    @Test
    public void closingADeadConnectionSaysSo() {
        String line = I2PSocketFull.closeLine(connection(), false);
        assertTrue(line, line.startsWith("Closing the socket -> The connection was already closed"));
        assertFalse(line, line.contains("disconnected"));
    }

    /**
     * <p>A reset is not a close: it tells the peer the connection is over rather
     * than letting it drain, and the line says which.
     */
    @Test
    public void aResetReadsDifferentlyFromAClose() {
        Connection c = connection();
        String close = I2PSocketFull.closeLine(c, true);
        String reset = I2PSocketFull.resetLine(c, true);
        assertTrue(reset, reset.startsWith("Resetting the socket -> Telling the peer the connection is over"));
        assertFalse(close.equals(reset));
        assertFalse(reset, reset.contains("Reset called"));
    }

    /**
     * <p>Both lines name the connection they are about, on their own continuation
     * line, so a reader can tie the record to one peer.
     */
    @Test
    public void bothLinesNameTheConnection() {
        Connection c = connection();
        String close = I2PSocketFull.closeLine(c, true);
        String reset = I2PSocketFull.resetLine(c, false);
        assertTrue(close, close.endsWith("\n* " + c));
        assertTrue(reset, reset.endsWith("\n* " + c));
        assertEquals(2, close.split("\n").length);
    }

    /**
     * <p>The two states of one operation read apart - the old line differed only by
     * one word, "connected" versus "disconnected".
     */
    @Test
    public void theTwoStatesReadApart() {
        Connection c = connection();
        String live = I2PSocketFull.closeLine(c, true);
        String dead = I2PSocketFull.closeLine(c, false);
        assertFalse(live.equals(dead));
        assertTrue(dead, dead.contains("already closed"));
        assertFalse(live, live.contains("already closed"));
    }
}
