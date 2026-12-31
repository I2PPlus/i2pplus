package net.i2p.client.streaming.impl;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import org.junit.Test;

import net.i2p.data.Hash;

/**
 * <p>Pins the row a streaming ping writes before it sends.
 *
 * <p>Each of the four {@code ping()} overloads built this row with
 * {@code String.format} and printed the destination's whole 44-character base64
 * hash, unbracketed - the console's log viewer links only a bracketed 8-character
 * base32 or 6-character base64 form, so the peer was dead text, and 44 columns of
 * it on a row written once per ping. The timeout and the payload size were bare
 * numbers with no unit, and a non-blocking ping said nothing about not waiting.
 *
 * <p>The row is one static helper now, so these cases run it directly - no session,
 * no packet, no network.
 *
 * @since 0.9.72+
 */
public class ConnectionPingRowTest {

    /** <p>A destination hash with distinguishable bytes, so a truncation shows up.</p> */
    private static Hash peerHash() {
        byte[] data = new byte[Hash.HASH_LENGTH];
        for (int i = 0; i < data.length; i++) {
            data[i] = (byte) (i * 7 + 1);
        }
        Hash h = new Hash();
        h.setData(data);
        return h;
    }

    /** <p>The peer is named by the eight base32 characters the console links.</p> */
    @Test
    public void thePeerIsNamedByEightBracketedCharacters() {
        String row = ConnectionManager.pingRow(peerHash(), 80, 12345, 5000, true, -1, false);
        String short8 = peerHash().toShortBase32();
        assertEquals(8, short8.length());
        assertTrue(row, row.contains("[" + short8 + "]"));
    }

    /** <p>The whole base64 hash is gone - this is the regression.</p> */
    @Test
    public void theWholeHashIsNotWritten() {
        String row = ConnectionManager.pingRow(peerHash(), 80, 12345, 5000, true, -1, false);
        String full = peerHash().toBase64();
        assertEquals(44, full.length());
        assertFalse(row, row.contains(full));
        assertTrue("row spent " + row.length() + " cols", row.length() <= 100);
    }

    /** <p>Both ports are named as ports, not as bare numbers after the peer.</p> */
    @Test
    public void bothPortsAreNamed() {
        String row = ConnectionManager.pingRow(peerHash(), 80, 12345, 5000, true, -1, false);
        assertTrue(row, row.contains("To port: 80"));
        assertTrue(row, row.contains("From port: 12345"));
    }

    /** <p>The timeout carries its unit - {@code timeout: 5000} read as nothing.</p> */
    @Test
    public void theTimeoutCarriesItsUnit() {
        String row = ConnectionManager.pingRow(peerHash(), 80, 12345, 5000, true, -1, false);
        assertTrue(row, row.contains("Timeout: 5s"));
    }

    /** <p>A sub-second timeout is written in ms, not rounded to zero.</p> */
    @Test
    public void aShortTimeoutIsNotZero() {
        String row = ConnectionManager.pingRow(peerHash(), 80, 12345, 400, true, -1, false);
        assertTrue(row, row.contains("Timeout: 400ms"));
    }

    /** <p>A non-blocking ping says so; the old row said nothing at all.</p> */
    @Test
    public void aNonBlockingPingSaysItIsNotWaiting() {
        String row = ConnectionManager.pingRow(peerHash(), 80, 12345, 5000, false, -1, false);
        assertTrue(row, row.contains("Not waiting"));
        assertTrue(ConnectionManager.pingRow(peerHash(), 80, 12345, 5000, true, -1, false)
                                        .contains("Waiting for the pong"));
    }

    /** <p>A ping with no payload does not claim one.</p> */
    @Test
    public void noPayloadIsNotReportedAsOne() {
        String row = ConnectionManager.pingRow(peerHash(), 80, 12345, 5000, true, -1, false);
        assertFalse(row, row.contains("Payload"));
    }

    /** <p>A payload is reported with its unit.</p> */
    @Test
    public void thePayloadCarriesItsUnit() {
        String row = ConnectionManager.pingRow(peerHash(), 80, 12345, 5000, true, 32, false);
        assertTrue(row, row.contains("Payload: 32 bytes"));
    }

    /** <p>A ping without a payload or a subsession is one line.</p> */
    @Test
    public void theSimpleRowIsOneLine() {
        String row = ConnectionManager.pingRow(peerHash(), 80, 12345, 5000, true, -1, false);
        assertEquals(row, 1, row.split("\n").length);
    }

    /** <p>The payload and subsession breakdown goes on a continuation line.</p> */
    @Test
    public void thePayloadRowWrapsItsTail() {
        String row = ConnectionManager.pingRow(peerHash(), 80, 12345, 5000, true, 32, true);
        assertEquals(row, 2, row.split("\n").length);
        assertTrue(row, row.contains("Via subsession"));
    }

    /** <p>Every rendered line fits the log budget, worst-case fixture.</p> */
    @Test
    public void everyLineFitsTheBudget() {
        String row = ConnectionManager.pingRow(peerHash(), 65535, 65535, 12_000, true, 1024, true);
        String[] lines = row.split("\n");
        assertEquals(row, 2, lines.length);
        for (String line : lines) {
            assertTrue(line + " (" + line.length() + " cols)", line.length() <= 100);
        }
    }

    /** <p>The row never comes back empty or with a dangling bracket.</p> */
    @Test
    public void theRowIsWellFormed() {
        String row = ConnectionManager.pingRow(peerHash(), 0, 0, 0, false, 0, true);
        assertTrue(row, row.startsWith("Pinging ["));
        assertTrue(row, row.contains("] -> "));
        assertEquals(row, row, row.trim());
    }
}
