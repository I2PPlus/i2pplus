package net.i2p.router.transport.udp;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import org.junit.Test;

/**
 * <p>The two records that name the header type of a packet they rejected.
 *
 * <p>Both used the payload-type labeler, whose table stops at type 8, or printed
 * the raw byte. Types 9, 10 and 11 - Retry, Token Request and Hole Punch - are
 * SSU2 handshake packets this router sends itself, so a Token Request answered
 * with a Retry read as {@code Unknown Payload Type: 10} 528 times in 11h28m on a
 * live router, and a rejected non-data packet read as {@code Type: 57} 210 times.
 * A reader at 3am has no spec open, and "unknown" was the wrong finding: the
 * type is defined, this router just never learned its name.
 *
 * @since 0.9.72+
 */
public class SSU2TypeLabelRowTest {

    /** <p>An example peer address, documentation space. */
    private static final String PEER = "203.0.113.7:51000";

    /** <p>An example IPv6 peer address in brackets, the longest form this renders. */
    private static final String V6_PEER = "[2001:db8::1]:51000";

    /** <p>Runs the cases; they need no transport, peer or router. */
    public SSU2TypeLabelRowTest() {
    }

    /**
     * <p>Terminations are throttled per reason and packet type, not per packet: 138
     * rows in 21 minutes came from about a hundred different addresses, all of them the
     * same routine event. Two keys keep findings apart that must stay apart.
     */
    @Test
    public void terminationRowsThrottlePerFindingNotPerPacket() {
        String token = EstablishmentManager.terminationThrottleKey("Handshake request failed", 10);
        String holePunch = EstablishmentManager.terminationThrottleKey("Handshake request failed", 11);
        String other = EstablishmentManager.terminationThrottleKey("Session destroyed", 10);
        assertFalse("a hole punch is not a token request: " + token, token.equals(holePunch));
        assertFalse("a different reason is a different finding: " + token, token.equals(other));
        assertTrue(token, token.startsWith("ssu2-termination-"));
    }

    /**
     * <p>A Token Request - a packet this router sends itself - is named, not
     * reported as unknown.
     */
    @Test
    public void terminationRowNamesATokenRequest() {
        String row = EstablishmentManager.terminationRow("Handshake request failed", 10, PEER);
        assertTrue(row, row.contains("* Packet: Token Request (10) * Peer: " + PEER));
        assertFalse(row, row.contains("Unknown Payload Type"));
    }

    /**
     * <p>The other two SSU2-only handshake types are named as well, and the
     * shared payload types keep the names they always had.
     */
    @Test
    public void terminationRowNamesEveryDefinedType() {
        assertTrue(EstablishmentManager.terminationRow("r", 9, PEER).contains("Retry (9)"));
        assertTrue(EstablishmentManager.terminationRow("r", 11, PEER).contains("Hole Punch (11)"));
        assertTrue(EstablishmentManager.terminationRow("r", 0, PEER).contains("Session Request (0)"));
    }

    /**
     * <p>A byte this router does not define is reported as undefined, with the
     * byte kept beside it for grepping.
     */
    @Test
    public void terminationRowNamesAnUndefinedByteAsUndefined() {
        String row = EstablishmentManager.terminationRow("Handshake request failed", 57, PEER);
        assertTrue(row, row.contains("Not a defined type (57)"));
        assertFalse(row, row.contains("Unknown Payload Type"));
    }

    /**
     * <p>The reason stays on the first line and the values follow on the second,
     * so the finding is readable without the continuation.
     */
    @Test
    public void terminationRowKeepsTheReasonOnTheFirstLine() {
        String row = EstablishmentManager.terminationRow("Handshake request failed", 10, PEER);
        String[] lines = row.split("\n");
        assertEquals(2, lines.length);
        assertTrue(lines[0], lines[0].startsWith("[SSU] Sending termination -> "));
        assertTrue(lines[0], lines[0].endsWith("Handshake request failed"));
        assertTrue(lines[1], lines[1].startsWith("* Packet: "));
    }

    /**
     * <p>A rejected non-data packet names its type in words instead of a bare
     * byte, and keeps the byte beside the words.
     */
    @Test
    public void nonDataRowNamesTheTypeInWords() {
        String row = PeerState2.nonDataRow(PEER, 57, 112);
        assertTrue(row, row.contains("Type: Not a defined type (57)"));
        assertTrue(row, row.contains("Size: 112 bytes"));
        assertFalse(row, row.contains("* Type: 57"));
    }

    /**
     * <p>A defined type is named in the non-data row too - the packet this site
     * rejects is most often a handshake packet that arrived on an established
     * session, not garbage.
     */
    @Test
    public void nonDataRowNamesAHandshakeType() {
        String row = PeerState2.nonDataRow(PEER, 10, 112);
        assertTrue(row, row.contains("Type: Token Request (10)"));
    }

    /**
     * <p>Both rows fit the line limit even with the longest address they can
     * carry, so the type name does not push the record over the wrap.
     */
    @Test
    public void bothRowsFitTheLineLimit() {
        String[] lines = EstablishmentManager.terminationRow("Handshake request failed",
                                                              57, V6_PEER).split("\n");
        for (String line : lines) {
            assertTrue(line, line.length() <= 100);
        }
        lines = PeerState2.nonDataRow(V6_PEER, 57, 1452).split("\n");
        assertEquals(2, lines.length);
        for (String line : lines) {
            assertTrue(line, line.length() <= 100);
        }
    }
}
