package net.i2p.client.streaming.impl;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotEquals;
import static org.junit.Assert.assertTrue;

import org.junit.Test;

/**
 * <p>Tests the row that says who is opening inbound streams.
 *
 * <p>This router accepted 1,479 inbound streams a minute and could not say who
 * sent them: {@code stream.connectionReceived} is one global counter, and the only
 * per-destination rows in the accept path are for the streams it refused. The row
 * under test is throttled per destination, so the peer that opens forty streams a
 * minute writes one line and the throttle's tally carries the rate.
 *
 * <p>The helpers are static and stateless: testable without a running router.
 *
 * @since 0.9.72+
 */
public class ConnectionManagerAcceptRowTest {

    /** <p>Runs the accept-row cases; it holds no state. */
    public ConnectionManagerAcceptRowTest() {}

    /**
     * <p>The peer is bracketed in the 8-character base32 form the console
     * linkifier parses as a destination, and the port - which service the peer is
     * reaching - is the outcome the arrow points at.
     */
    @Test
    public void rowNamesThePeerAndThePort() {
        assertEquals("Accepted an inbound stream from [ipxxwwss] -> Port: 8888",
                     ConnectionManager.acceptLine("ipxxwwss", 8888));
    }

    /**
     * <p>Exactly one bracket pair, and it holds the 8-character destination form.
     * A second pair would either be a second identifier the row does not need or
     * this router's own hash, which no log line may carry.
     */
    @Test
    public void oneBracketPairOfTheDestinationForm() {
        String row = ConnectionManager.acceptLine("ipxxwwss", 7);
        int open = row.indexOf('[');
        int close = row.indexOf(']');
        assertTrue(open >= 0);
        assertEquals("unbalanced brackets: " + row, close - open, 9);
        assertEquals("a second bracket pair: " + row, row.indexOf('[', open + 1), -1);
        assertFalse("no closing bracket after the second opener",
                    row.indexOf(']', close + 1) >= 0);
    }

    /**
     * <p>The arrow points at words on the same line - the port the stream opened
     * on - and never dangles at the end of the row.
     */
    @Test
    public void arrowPointsAtWords() {
        String row = ConnectionManager.acceptLine("by7luzwh", 0);
        int arrow = row.indexOf("->");
        assertTrue(arrow > 0);
        assertTrue("the arrow must be followed by words: " + row,
                   row.length() > arrow + 2 + " Port: ".length());
        assertTrue(row.endsWith("Port: 0"));
    }

    /**
     * <p>One throttle key per destination: two peers write two rows, and repeats
     * from one peer collapse into one row carrying the tally.
     */
    @Test
    public void throttleKeyIsPerDestination() {
        assertEquals("streaming-accept-ipxxwwss",
                     ConnectionManager.acceptThrottleKey("ipxxwwss"));
        assertNotEquals(ConnectionManager.acceptThrottleKey("ipxxwwss"),
                        ConnectionManager.acceptThrottleKey("by7luzwh"));
        assertEquals(ConnectionManager.acceptThrottleKey("ipxxwwss"),
                     ConnectionManager.acceptThrottleKey("ipxxwwss"));
    }
}
