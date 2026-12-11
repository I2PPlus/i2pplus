package net.i2p.router.transport.udp;

import static org.junit.Assert.*;

import org.junit.Test;

/**
 * <p>Tests for how an SSU2 send volley reports itself - the line is the only
 * record of what a pusher pass put on the wire, and it names three counts that
 * move independently of one another.
 */
public class OutboundVolleyPhraseTest {

    /**
     * <p>Runs the phrase cases - the helper under test is static and holds nothing.
     */
    public OutboundVolleyPhraseTest() {
    }

    /** <p>The peer form the summary is handed, exactly as PeerState writes it. */
    private static final String PEER = "[WsXSqy] outbound v2 50.104.72.254:19746";

    /** <p>One fragment of one message in one packet agrees with all three nouns. */
    @Test
    public void testAllSingular() {
        assertEquals("Sent 1 fragment of 1 message in 1 packet (882 bytes) to " + PEER,
                     OutboundMessageFragments.volleySummary(1, 1, 1, 882L, PEER));
    }

    /**
     * <p>Several fragments of several messages still go out in one packet, and only
     * the two counts that grew take the plural.
     */
    @Test
    public void testFragmentsAndMessagesPluralPacketSingular() {
        assertEquals("Sent 3 fragments of 2 messages in 1 packet (882 bytes) to " + PEER,
                     OutboundMessageFragments.volleySummary(3, 2, 1, 882L, PEER));
    }

    /**
     * <p>The packet plural follows the packet count, not the byte count: two packets
     * of one byte each still reads as packets. The agreement used to be taken
     * from the bytes, which agree with nothing.
     */
    @Test
    public void testPacketAgreementFollowsThePacketCount() {
        assertEquals("Sent 1 fragment of 1 message in 2 packets (1 bytes) to " + PEER,
                     OutboundMessageFragments.volleySummary(1, 1, 2, 1L, PEER));
        assertEquals("Sent 2 fragments of 1 message in 1 packet (882 bytes) to " + PEER,
                     OutboundMessageFragments.volleySummary(2, 1, 1, 882L, PEER));
    }

    /**
     * <p>The fragment and message agreements are taken from their own counts too, so
     * no count can borrow another's plural.
     */
    @Test
    public void testEachAgreementIsTakenFromItsOwnCount() {
        assertEquals("Sent 1 fragment of 4 messages in 3 packets (1 bytes) to " + PEER,
                     OutboundMessageFragments.volleySummary(1, 4, 3, 1L, PEER));
        assertEquals("Sent 4 fragments of 1 message in 3 packets (1 bytes) to " + PEER,
                     OutboundMessageFragments.volleySummary(4, 1, 3, 1L, PEER));
    }

    /**
     * <p>The line carries its byte count with its unit and never a doubled space,
     * which is what a plural branch that pads its own text leaves behind.
     */
    @Test
    public void testUnitsAndSpacing() {
        String line = OutboundMessageFragments.volleySummary(3, 2, 1, 882L, PEER);
        assertTrue(line, line.contains("(882 bytes)"));
        assertFalse(line, line.contains("  "));
        assertFalse(line, line.contains("s ("));
    }
}
