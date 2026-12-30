package net.i2p.router.transport.udp;

import org.junit.Test;

import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import net.i2p.router.util.PeerLogFormatter;

/**
 * <p>The rows for a HolePunch the transport refused.
 *
 * <p>The refusal names the sender under a {@code Peer:} label whose value was the word
 * "None" on every one of them: a hole punch arrives from a relay we hold no session with,
 * so the peer lookup cannot answer, and 42 rows in one 78-minute window spent a label and
 * a sentinel saying that nothing was found while the address being checked already sat on
 * the line. The rows are also built by the shared packer now, so a claimed address of
 * either address family cannot push the reason off the log page.
 *
 * @since 0.9.72+
 */
public class SSUHolePunchRowTest {

    /** <p>The longest a rendered log line may run. */
    private static final int MAX_LINE = 100;

    /** <p>Runs the cases; the rows are statics that take their parts as arguments. */
    public SSUHolePunchRowTest() {}

    /**
     * <p>No peer state, no {@code Peer:} segment. A sentinel under a label reads as a
     * value the reader has to decode, and here it decoded to nothing at all.
     */
    @Test
    public void anUnknownSenderNamesNoPeer() {
        String row = EstablishmentManager.holePunchRow(
                         "Bad introduction data",
                         "Claimed: 79.116.167.148:15476",
                         EstablishmentManager.peerSegment(PeerLogFormatter.NONE));
        assertTrue(row, row.startsWith("[SSU] HolePunch rejected -> Bad introduction data"));
        assertTrue(row, row.contains("Claimed: 79.116.167.148:15476"));
        assertFalse("a label whose value is that nothing was found: " + row,
                    row.contains("Peer:"));
        assertFalse("no bare sentinel: " + row, row.contains("None"));
    }

    /**
     * <p>A sender we do hold a session with is still named, in the bracketed six-character
     * form the console linkifier parses.
     */
    @Test
    public void aKnownSenderIsStillNamed() {
        String row = EstablishmentManager.holePunchRow(
                         "Bad relay address length",
                         "Length: 7 bytes",
                         EstablishmentManager.peerSegment("[tfpG1X]"));
        assertTrue(row, row.contains("Length: 7 bytes"));
        assertTrue("the peer is on the row: " + row, row.contains("Peer: [tfpG1X]"));
    }

    /**
     * <p>Our own router as the sender keeps its own word - it is a fact, not a
     * placeholder, and the row is about a punch that came back to us.
     */
    @Test
    public void ourOwnSenderKeepsItsWord() {
        String row = EstablishmentManager.holePunchRow(
                         "Bad introduction data",
                         "Claimed: 192.0.2.1:17894",
                         EstablishmentManager.peerSegment(PeerLogFormatter.US));
        assertTrue("our own sender is named as us: " + row,
                   row.contains("Peer: " + PeerLogFormatter.US));
    }

    /**
     * <p>The live worst case: an IPv6 address claimed by the relay, which is 39 characters
     * of address on top of the label. The hand-joined row put the reason and both segments
     * on one line and ran past the page; the packer breaks between segments and never
     * inside a value.
     */
    @Test
    public void aLongClaimedAddressStaysInsideTheColumn() {
        String row = EstablishmentManager.holePunchRow(
                         "Bad introduction data",
                         "Claimed: 2001:db8:1a2b:3c4d:5e6f:7a8b:9c0d:1e2f:15476",
                         EstablishmentManager.peerSegment("[tfpG1X]"));
        for (String line : row.split("\n")) {
            assertTrue("line runs " + line.length() + " chars: " + line,
                       line.length() <= MAX_LINE);
        }
        assertTrue("the address is not cut: " + row,
                   row.contains("2001:db8:1a2b:3c4d:5e6f:7a8b:9c0d:1e2f:15476"));
    }
}
