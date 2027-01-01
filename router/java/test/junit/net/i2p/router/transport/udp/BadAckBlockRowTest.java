package net.i2p.router.transport.udp;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertTrue;

import java.util.Arrays;
import java.util.List;

import org.junit.Test;

/**
 * <p>The row for an SSU2 ACK block the router could not read.
 * <p>Hand-joined, the row measured 122 columns on a live router and its second line 110: the peer
 * is three segments of its own, so labelling that run nested one segment inside another's label
 * and pushed the reason - the only part naming what the peer did wrong - off the page. The packer
 * names the peer by its own labels and lays the numbers out where they fit.
 *
 * @since 0.9.72+
 */
public class BadAckBlockRowTest {

    /**
     * <p>A fixture group for the bad-ACK rows; it holds no state.
     *
     * @since 0.9.72+
     */
    public BadAckBlockRowTest() {}

    /**
     * <p>The peer segments of the live row, as {@code peerSegments()} writes them.
     *
     * @return the three labelled segments, never null
     */
    private static List<String> peer() {
        return Arrays.asList("Router: [~AovS7]", "Address: 204.197.171.15:31004",
                             "Direction: Outbound");
    }

    /**
     * <p>The live fixture: a 10-digit ack-through, 249 ranges and a 55-character reason. Every
     * line sits inside the page and the reason is on the row at all.
     */
    @Test
    public void theMeasuredRowStaysInsideThePage() {
        String row = PeerState2.badAckRow(2289983883L, 0, 249,
                                         "java.lang.IndexOutOfBoundsException: Shift too big: 2289983372",
                                         peer());
        for (String line : row.split("\n")) {
            assertTrue(line + " is " + line.length() + " cols", line.length() <= 100);
        }
        assertTrue(row, row.contains("Reason: java.lang.IndexOutOfBoundsException"));
        assertTrue(row, row.contains("Router: [~AovS7]"));
        assertTrue(row, row.contains("Ranges: 249"));
    }

    /**
     * <p>The peer is named by its own labels: a {@code Peer:} label in front of a run that
     * already carries three labels reads as a nested segment, and the linkifier loses the hash.
     */
    @Test
    public void thePeerIsNotNestedInsideAnotherLabel() {
        String row = PeerState2.badAckRow(17L, 3, -1, "Shift too big: 12", peer());
        assertTrue(row, row.startsWith("[SSU] Received Bad ACK block -> Dropping it * Router: [~AovS7]"));
        assertTrue(row, !row.contains("Peer: Router:"));
        assertTrue(row, !row.contains("Ranges:"));
        assertEquals(row, 2, row.split("\n").length);
    }
}
