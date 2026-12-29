package net.i2p.router.transport.ntcp;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import org.junit.Test;

/**
 * <p>The row for an inbound NTCP2 handshake whose first bytes arrived in pieces.
 *
 * <p>A read shorter than the message is how TCP delivers a handshake split across
 * segments: the bytes are buffered, the state stays put, and the decode runs when the
 * rest arrives. The row used to be a warning reading "Insufficient data for handshake ->
 * Received 1 bytes, need 64 * Inbound: 83.69.14.148:49489, waiting for the initiator's
 * key" - a failure's words for a routine read, 145 characters on one line, and "1 bytes"
 * for a single byte. The rest of the same message arriving in pieces has always been a
 * debug line.
 *
 * @since 0.9.72+
 */
public class PartialHandshakeReadRowTest {

    /** <p>The longest a rendered log line may run. */
    private static final int MAX_LINE = 100;

    /** <p>A peer as {@link EstablishBase#toString()} renders it. */
    private static final String PEER =
            "Inbound: 83.69.14.148:49489 (waiting for the initiator's key)";

    /** <p>Runs the cases; the row is a static that takes its parts as arguments. */
    public PartialHandshakeReadRowTest() {
    }

    /**
     * <p>A partial read is buffered, not rejected, and the row says so - "insufficient
     * data" is a failure's wording for the normal path, and it was written at WARN.
     */
    @Test
    public void aPartialReadIsNamedAsBufferingNotFailure() {
        String row = InboundEstablishState.partialMsg1Row(1, 64, PEER);
        assertTrue("the router's action is the outcome: " + row,
                   row.startsWith("[NTCP] First handshake message incomplete -> Buffering it"));
        String head = row.substring(0, row.indexOf('\n'));
        assertFalse("no failure wording: " + head,
                    head.toLowerCase().contains("insufficient") ||
                    head.toLowerCase().contains("fail"));
    }

    /**
     * <p>One byte is one byte, not one bytes. The count is the finding here, so its
     * agreement is not decoration.
     */
    @Test
    public void oneByteIsSingularAndManyArePlural() {
        assertTrue(InboundEstablishState.partialMsg1Row(1, 64, PEER).contains("Received: 1 byte *"));
        assertTrue(InboundEstablishState.partialMsg1Row(31, 64, PEER).contains("Received: 31 bytes *"));
    }

    /**
     * <p>Both counts are labelled segments, not a sentence - "Received 1 bytes, need 64"
     * put a comma between two measurements and left the second unlabelled.
     */
    @Test
    public void bothCountsAreLabelledSegments() {
        String row = InboundEstablishState.partialMsg1Row(1, 64, PEER);
        String head = row.substring(0, row.indexOf('\n'));
        assertTrue(head, head.contains(" * Received: 1 byte"));
        assertTrue(head, head.contains(" * Needed: 64 bytes"));
        assertFalse("no comma-joined measurements: " + head, head.contains(", need"));
    }

    /**
     * <p>The peer keeps a line of its own - it carries the address and the handshake
     * stage, and with both counts on the head line there is no room left for it - and no
     * rendered line runs past the column.
     */
    @Test
    public void theRowFitsTheColumnOnTwoLines() {
        String row = InboundEstablishState.partialMsg1Row(1, 64, PEER);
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
