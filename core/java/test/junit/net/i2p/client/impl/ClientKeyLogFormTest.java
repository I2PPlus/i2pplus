package net.i2p.client.impl;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import org.junit.Test;

/**
 * <p>Pins how a client key that this router could not parse is named in the log.
 *
 * <p>Under PSK auth the option carrying that key holds the client's pre-shared
 * key, and the row for a key that failed to parse wrote it whole - a secret in a
 * log readable by anyone with console access, and one the file's own helper was
 * already written to prevent.
 *
 * @since 0.9.72+
 */
public class ClientKeyLogFormTest {

    /** <p>Runs the client-key log-form cases; it holds no state. */
    public ClientKeyLogFormTest() {}

    /** <p>Why a fixture key was rejected. */
    private static final IllegalArgumentException WHY =
            new IllegalArgumentException("Bad length: 43");

    /** <p>A base64 key string of the given length, the shape a client sends. */
    private static String key(int len) {
        StringBuilder buf = new StringBuilder(len);
        for (int i = 0; i < len; i++) {
            buf.append("ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz0123456789+"
                        .charAt(i % 63));
        }
        return buf.toString();
    }

    /** <p>An X25519 key is 44 base64 characters; only its prefix is written.</p> */
    @Test
    public void aFullKeyIsNotWritten() {
        String psk = key(44);
        String row = RequestLeaseSetMessageHandler.badClientKeyRow(psk, WHY);
        assertFalse(row, row.contains(psk));
        assertTrue(row, row.contains(psk.substring(0, 6)));
    }

    /** <p>Everything past the prefix is absent, not just the whole string.</p> */
    @Test
    public void theTailOfTheKeyIsAbsent() {
        String psk = key(44);
        String row = RequestLeaseSetMessageHandler.badClientKeyRow(psk, WHY);
        assertFalse(row, row.contains(psk.substring(6)));
        assertFalse(row, row.contains(psk.substring(psk.length() - 6)));
    }

    /** <p>A key shorter than the prefix is written as sent - nothing to hide.</p> */
    @Test
    public void aShortKeyIsUnchanged() {
        String row = RequestLeaseSetMessageHandler.badClientKeyRow("abc", WHY);
        assertTrue(row, row.startsWith("BAD client key -> Not used * Key: abc"));
        row = RequestLeaseSetMessageHandler.badClientKeyRow("abcdef", WHY);
        assertTrue(row, row.startsWith("BAD client key -> Not used * Key: abcdef"));
    }

    /**
     * <p>The reason the parse failed is in the row, not only in a stack trace -
     * the row is throttled, so the trace it used to carry is not written with
     * every occurrence.
     */
    @Test
    public void theReasonIsInTheRow() {
        String row = RequestLeaseSetMessageHandler.badClientKeyRow(key(44), WHY);
        assertTrue(row, row.contains("Error: Bad length: 43"));
    }

    /** <p>The row is one line even at the longest key a client can send.</p> */
    @Test
    public void theRowIsOneLine() {
        String row = RequestLeaseSetMessageHandler.badClientKeyRow(key(4096), WHY);
        assertEquals(row, 1, row.split("\n").length);
        assertEquals(row, row, row.trim());
    }
}
