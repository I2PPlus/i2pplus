package net.i2p.router.transport.udp;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import java.util.Arrays;
import java.util.List;

import org.junit.Test;

/**
 * <p>The rows written when an SSU2 path response comes from somewhere other than the address
 * this router challenged.
 *
 * <p>Both were joined by hand, and the peer was written behind a second label:
 * {@code * Peer: Router: [~nOm4T] * Address: 172.56.24.207:35114 * Transport: SSU2 *
 * Direction: Inbound * Expected: 172.58.50.218:31563 * Received from:
 * 172.56.24.207:35114} - one continuation line of 163 columns on a live router, four times
 * the page, with a label nested inside another label's value. The packer breaks between
 * segments and never inside an address, and the peer is named once, by its own labels.
 *
 * @since 0.9.72+
 */
public class PeerState2PathRowTest {

    /**
     * <p>Runs the row cases; every value under test is passed in, so the instance holds no
     * state.
     */
    public PeerState2PathRowTest() {
    }

    /** <p>The longest a rendered log line may run, as the house rules set it. */
    private static final int MAX_LINE = 100;

    /** <p>The peer and the two addresses exactly as the live router wrote them. */
    private static final List<String> MEASURED = Arrays.asList(
        "Router: [~nOm4T]",
        "Address: 172.56.24.207:35114",
        "Direction: Inbound",
        "Expected: 172.58.50.218:31563",
        "Received from: 172.56.24.207:35114");

    /**
     * <p>The measured row. Hand-joined, those five segments came out 163 columns wide on one
     * line; packed, every line is inside the page and nothing is cut.
     */
    @Test
    public void theChangedIpRowStaysInsideThePage() {
        String row = PeerState2.pathChangedIpRow(MEASURED);
        String joined = row.replace("\n* ", " * ");
        assertTrue("the content cannot fit one line: " + joined.length(), joined.length() > 150);
        assertTrue("the packer had to break it: " + row, row.contains("\n"));
        for (String line : row.split("\n")) {
            assertTrue("line runs " + line.length() + " chars: " + line, line.length() <= MAX_LINE);
        }
    }

    /**
     * <p>The peer is named once, by its own labels. A labelled run written behind another
     * label reads as a stray value, and the linkifier takes the bracketed hash in the middle
     * of it as the row's only link.
     */
    @Test
    public void noSegmentNestsAnotherLabel() {
        String row = PeerState2.pathChangedIpRow(MEASURED);
        assertFalse("no label nested in another's value: " + row, row.contains("Peer: Router:"));
        assertTrue("the peer is still named: " + row, row.contains("Router: [~nOm4T]"));
        assertTrue("the direction is still labelled: " + row, row.contains("Direction: Inbound"));
    }

    /**
     * <p>An address is never split across the break - a wrapped IPv6 address is a different
     * address to a reader copying it out of the log.
     */
    @Test
    public void theAddressesAreNeverSplit() {
        String row = PeerState2.pathNoChallengeRow(MEASURED);
        for (String line : row.split("\n")) {
            for (String addr : Arrays.asList("172.56.24.207:35114", "172.58.50.218:31563")) {
                int at = line.indexOf(addr);
                if (at >= 0) {
                    assertTrue("an address runs off the end of its line: " + line,
                               at + addr.length() == line.length() ||
                               line.charAt(at + addr.length()) == ' ');
                }
            }
        }
        assertTrue("both addresses are on the row: " + row,
                   row.contains("Expected: 172.58.50.218:31563") &&
                   row.contains("Received from: 172.56.24.207:35114"));
    }

    /**
     * <p>The finding leads and the values follow it. The row is the arrow spine: the event,
     * then what was done about it, then the measurements.
     */
    @Test
    public void theFindingLeadsAndTheValuesFollow() {
        String row = PeerState2.pathNoChallengeRow(MEASURED);
        String head = row.substring(0, row.indexOf('\n'));
        assertTrue("the finding is in the head: " + head,
                   head.startsWith("[SSU] Path response rejected -> It answers no challenge we sent"));
        assertFalse("the head carries no values: " + head, head.contains("172."));
    }

    /**
     * <p>A segment that fits rides the head's line - packing is not wrapping, so fixing the
     * 163-column case must not spend a second line on every short path row.
     */
    @Test
    public void segmentsRideTheHeadLineWhenTheyFit() {
        String row = PeerState2.pathChangedIpRow(Arrays.asList("Router: [~nOm4T]"));
        assertEquals("one line: " + row, 1, row.split("\n").length);
        assertEquals("[SSU] Path response from a changed IP -> Updating the peer address" +
                     " * Router: [~nOm4T]", row);
    }
}
