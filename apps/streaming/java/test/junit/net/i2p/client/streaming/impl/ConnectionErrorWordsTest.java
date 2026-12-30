package net.i2p.client.streaming.impl;

import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import java.lang.reflect.Field;
import java.lang.reflect.Modifier;
import java.util.ArrayList;
import java.util.List;

import org.junit.Test;

/**
 * <p>Conformance tests for the connection-error strings the streaming layer reports
 * through {@link Connection#getConnectionError()}.
 * <p>These strings are not internal codes - they become the message of the
 * {@code IOException} a client is handed, and from there the reason on a fetch-failure
 * row. One of them used to be the literal {@code "InterruptedException"}, so a tracker
 * announce that gave up read {@code [Eepget] Fetch failed -> InterruptedException}: the
 * reader is told the name of a Java class and has to work out from it that nothing
 * reached the peer and the wait was cut short inside their own router.
 */
public class ConnectionErrorWordsTest {

    /**
     * <p>Runs the cases; the constants are read off the class, so no connection,
     * manager or router is needed.
     */
    public ConnectionErrorWordsTest() {
    }

    /**
     * <p>Collects every {@code ERR_*} string the streaming layer reports as a connect
     * error.
     *
     * @return the constants and their values, never null
     */
    private static List<String[]> errorConstants() {
        List<String[]> rv = new ArrayList<>(8);
        for (Field f : Connection.class.getDeclaredFields()) {
            if (!f.getName().startsWith("ERR_") ||
                !Modifier.isStatic(f.getModifiers()) ||
                f.getType() != String.class)
                continue;
            try {
                rv.add(new String[] {f.getName(), (String) f.get(null)});
            } catch (IllegalAccessException iae) {
                // package-private constants in the same package as this test
                throw new AssertionError("cannot read " + f.getName(), iae);
            }
        }
        return rv;
    }

    /**
     * <p>Every connect error says what happened in words. A class name is not a
     * finding: it is a name the reader has to look up, and it is the one form the
     * house logging rules retire for that reason.
     */
    @Test
    public void everyConnectErrorIsProseNotAClassName() {
        List<String[]> constants = errorConstants();
        assertTrue("no ERR_ constants found - the test stopped checking", !constants.isEmpty());
        for (String[] entry : constants) {
            String name = entry[0];
            String value = entry[1];
            assertTrue(name + " is not empty", value != null && !value.isEmpty());
            for (String word : value.split("[ :/,()]")) {
                boolean looksLikeAClass = word.endsWith("Exception") || word.endsWith("Throwable");
                assertFalse(name + " names a class: " + value, looksLikeAClass);
            }
        }
    }

    /**
     * <p>The interrupted-connect error specifically: it used to be the exception's own
     * class name, and it still has to say that the wait ended and that this router
     * ended it, not the peer.
     */
    @Test
    public void anInterruptedConnectNamesTheWaitItEnded() {
        String value = Connection.ERR_CONNECT_INTERRUPTED;
        assertTrue(value, value.contains("Interrupted"));
        assertTrue(value, value.contains("waiting"));
        assertFalse(value, value.contains("InterruptedException"));
    }

    /**
     * <p>The error stays in the house form for these strings, "Connection failed:
     * reason", so a client that branches on the prefix and a reader scanning the row
     * both get the same shape.
     */
    @Test
    public void theErrorKeepsTheHousePrefix() {
        for (String[] entry : errorConstants()) {
            if (entry[1].startsWith("Connection failed: ")) {
                String reason = entry[1].substring("Connection failed: ".length());
                assertTrue(entry[0] + " names a reason: " + entry[1], !reason.isEmpty());
                assertTrue(entry[0] + " opens capitalized: " + entry[1],
                           Character.isUpperCase(reason.charAt(0)));
            }
        }
    }
}
