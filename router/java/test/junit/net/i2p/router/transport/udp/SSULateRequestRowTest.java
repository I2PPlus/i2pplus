package net.i2p.router.transport.udp;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import org.junit.Test;

/**
 * <p>The row for an SSU2 handshake packet that arrived when the handshake was nowhere
 * near the stage that accepts one.
 *
 * <p>The row used to read "Received a request -> Ignoring it" and put the packet type on
 * the second line: a bare gerund for the outcome, a subject that named no packet, and the
 * one fact that separates the findings buried where the reader had to go looking. 14 of
 * these rows landed in a 21-minute window on a live router.
 *
 * @since 0.9.72+
 */
public class SSULateRequestRowTest {

    /** <p>The longest a rendered log line may run. */
    private static final int MAX_LINE = 100;

    /** <p>A peer and stage as {@link InboundEstablishState2#toShortString()} renders them. */
    private static final String PEER =
            "Peer: 69.200.3.175:63548 * State: request received, sending the creation";

    /** <p>Runs the cases; the row is a static taking its parts as arguments. */
    public SSULateRequestRowTest() {
    }

    /**
     * <p>The packet is the finding, so it leads. The old subject was "Received a request",
     * and the reader had to reach the second line to learn which request was meant.
     */
    @Test
    public void thePacketNamesTheSubjectNotTheSecondLine() {
        String row = InboundEstablishState2.lateRequestRow("Session Request (0)", PEER);
        String head = row.substring(0, row.indexOf('\n'));
        assertTrue("the packet leads: " + row, head.startsWith("[SSU] Ignoring a Session Request"));
        assertFalse("the packet is not deferred to the tail: " + head,
                    row.substring(row.indexOf('\n')).contains("Session Request"));
    }

    /**
     * <p>The arrow carries why the packet was dropped. "Ignoring it" is a bare gerund -
     * it says the router did something, never what was wrong with the timing.
     */
    @Test
    public void theArrowCarriesAReasonNotABareGerund() {
        String row = InboundEstablishState2.lateRequestRow("Token Request (10)", PEER);
        String after = row.substring(row.indexOf(" -> ") + 4);
        assertTrue("a reason follows the arrow: " + row,
                   after.startsWith("Received at the wrong handshake stage"));
        assertFalse("no bare gerund: " + row, row.contains("-> Ignoring it"));
    }

    /**
     * <p>The peer and the stage keep a line of their own, whole - the stage is what tells
     * the reader whether the packet came too early or too late, and an address is one
     * indivisible value.
     */
    @Test
    public void thePeerAndStageStayWholeOnTheirLine() {
        String row = InboundEstablishState2.lateRequestRow("Session Request (0)", PEER);
        String[] lines = row.split("\n");
        assertEquals("two rendered lines: " + row, 2, lines.length);
        assertEquals("the peer block is unbroken: " + lines[1], "* " + PEER, lines[1]);
    }

    /**
     * <p>No rendered line runs past the log page, for any packet label and either address
     * family.
     */
    @Test
    public void everyRowFitsTheColumn() {
        String[] rows = {InboundEstablishState2.lateRequestRow("Session Request (0)", PEER),
                         InboundEstablishState2.lateRequestRow("Token Request (10)", PEER),
                         InboundEstablishState2.lateRequestRow(
                                 "Unknown Payload Type: 255",
                                 "Peer: [2001:db8::1]:24182 * State: already failing the session")};
        for (String row : rows) {
            for (String line : row.split("\n")) {
                assertTrue("line runs " + line.length() + " chars: " + line,
                           line.length() <= MAX_LINE);
            }
        }
    }
}
