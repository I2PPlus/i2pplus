package net.i2p.router.transport.ntcp;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import org.junit.Test;

/**
 * <p>The row for an inbound NTCP2 handshake refused while its third message was read,
 * and the key that collapses its repeats.
 *
 * <p>The row used to read "Handshake failure -> Handshake confirmation failed" - the two
 * halves of the arrow were the same statement, since the reason string already names the
 * stage that failed - and every reason shared one suppression key, so the row a window
 * printed named whichever reason arrived first and its collapsed count claimed the others
 * were the same finding. 21 of these rows landed in a 21-minute window on a live router.
 *
 * @since 0.9.72+
 */
public class InboundHandshakeFailRowTest {

    /** <p>The longest a rendered log line may run. */
    private static final int MAX_LINE = 100;

    /** <p>A peer as {@link EstablishBase#toString()} renders it, v6 and with a hash. */
    private static final String PEER =
            "Inbound: [2001:db8::1]:46450 [wEVSe7] (third message received)";

    /** <p>Runs the cases; the row and the key are statics of their parts. */
    public InboundHandshakeFailRowTest() {
    }

    /**
     * <p>The subject is what the router did with the peer, and the reason is the cause
     * after the arrow. "Handshake failure -> Handshake confirmation failed" spent the
     * arrow restating itself and left the reader no way to tell a refusal from a report.
     */
    @Test
    public void theArrowDoesNotRestateItsOwnSubject() {
        String row = InboundEstablishState.handshakeFailRow("Handshake confirmation failed",
                                                            PEER);
        assertTrue("the outcome leads: " + row,
                   row.startsWith("[NTCP] Rejecting an inbound connection -> "));
        String head = row.substring(0, row.indexOf(" -> "));
        assertFalse("the subject does not pre-announce the reason: " + head,
                    head.toLowerCase().contains("fail"));
    }

    /**
     * <p>The reason words from the code table survive untouched - they are what an
     * operator greps for, and they are the only part of the row that says which check
     * rejected the peer.
     */
    @Test
    public void theReasonIsCarriedVerbatim() {
        for (String reason : new String[] {"Signature error", "Excessive clock skew",
                                           "Router is banned", "Handshake confirmation failed"}) {
            String row = InboundEstablishState.handshakeFailRow(reason, PEER);
            assertTrue(reason, row.contains(" -> " + reason + "\n"));
        }
    }

    /**
     * <p>Two reasons are two findings. Under one shared key the window prints the first
     * reason it saw and folds the rest into a count, so a signature error is reported as
     * if it were the clock skew that arrived a second earlier.
     */
    @Test
    public void everyReasonGetsItsOwnKey() {
        String sig = InboundEstablishState.handshakeFailKey("Signature error");
        String skew = InboundEstablishState.handshakeFailKey("Excessive clock skew");
        assertFalse("a second reason is a second row: " + sig, sig.equals(skew));
        assertTrue("the key names the reason it keys on: " + sig, sig.contains("Signature"));
        assertEquals("stable across occurrences", sig,
                     InboundEstablishState.handshakeFailKey("Signature error"));
    }

    /**
     * <p>The peer keeps a line of its own - an address is one indivisible value and a
     * v6 address with a peer hash will not share the head line with the reason - and no
     * rendered line runs past the column.
     */
    @Test
    public void thePeerStaysOnItsOwnLineInsideTheColumn() {
        String row = InboundEstablishState.handshakeFailRow("Handshake confirmation failed",
                                                            PEER);
        String[] lines = row.split("\n");
        assertEquals("two rendered lines: " + row, 2, lines.length);
        assertTrue("the peer line opens on the segment marker: " + lines[1],
                   lines[1].startsWith("* " + PEER));
        for (String line : lines) {
            assertTrue("line runs " + line.length() + " chars: " + line,
                       line.length() <= MAX_LINE);
        }
    }
}
