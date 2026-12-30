package org.klomp.snark;

import org.junit.Test;

import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

/**
 * <p>What I2P+ says when a peer's BitTorrent handshake starts with the wrong byte.
 * <p>The old message ran {@code Handshake failure, expected 19, got 72 on Connection
 * [bwtgh5n3]: zAjXDg/2wWQeg to [by7luzwh]}. Two numbers carried no label and no unit, so the
 * reader had to know that 19 is the length of the protocol identifier and 72 is a byte off
 * the wire; then 45 characters of connection and stream identifiers repeated the peer the row
 * already named. On one live router 4 of these rows reached 101 characters, and the byte that
 * says what the peer sent was the only new fact in the message.
 *
 * @since 0.9.72+
 */
public class PeerHandshakeRowTest {

    /** <p>The column an emitted log line may not pass. */
    private static final int MAX_LINE = 100;

    /** <p>The byte the live rows reported - the peer sent an ASCII {@code H}. */
    private static final int LIVE_BYTE = 72;

    /**
     * <p>Runs the cases. The message is a static of {@link Peer}, so no socket, torrent or
     * connection is needed.
     */
    public PeerHandshakeRowTest() {
    }

    /**
     * <p>The byte the peer sent is named as a byte, and the expected value is named as the
     * protocol identifier's length - the two numbers read as measurements rather than as
     * {@code expected 19, got 72}.
     */
    @Test
    public void bothNumbersSayWhatTheyMeasure() {
        String msg = Peer.handshakeLengthMessage(LIVE_BYTE);
        assertTrue(msg, msg.contains("the byte 72"));
        assertTrue(msg, msg.contains("not 19"));
        assertTrue(msg, msg.startsWith("Handshake failure -> "));
        assertFalse("an unlabelled pair: " + msg, msg.matches("(?s).*expected \\d+, got \\d+.*"));
    }

    /**
     * <p>The connection and its stream ids are not repeated here - the row that logs this
     * already names the peer, and the identifiers are what pushed the row past the page.
     */
    @Test
    public void theMessageDoesNotCarryTheConnection() {
        String msg = Peer.handshakeLengthMessage(LIVE_BYTE);
        assertFalse("a connection block: " + msg, msg.contains("Connection"));
        assertFalse("a bracketed identifier: " + msg, msg.contains("[") || msg.contains("]"));
    }

    /**
     * <p>The message rides on the drop row as an {@code Error:} segment, so it has to fit
     * inside the page with that label on it.
     */
    @Test
    public void theMessageFitsThePageAsAnErrorSegment() {
        String segment = "* Error: " + Peer.handshakeLengthMessage(LIVE_BYTE);
        assertTrue("line runs " + segment.length() + " chars: " + segment,
                   segment.length() <= MAX_LINE);
    }

    /**
     * <p>A byte with the high bit set is printed unsigned - the handshake is read into a
     * signed {@code byte} and a peer sending 0xFF must not be reported as -1, which reads as
     * an error code rather than as a byte value.
     */
    @Test
    public void aHighByteIsPrintedUnsigned() {
        String msg = Peer.handshakeLengthMessage(-1);
        assertTrue(msg, msg.contains("the byte 255"));
        assertFalse("a signed byte: " + msg, msg.contains("-1"));
    }
}
