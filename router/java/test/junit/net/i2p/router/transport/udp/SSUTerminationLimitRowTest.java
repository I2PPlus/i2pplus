package net.i2p.router.transport.udp;

import org.junit.Test;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import net.i2p.data.Hash;

/**
 * <p>The row for a peer that has been sent the termination limit and will not be sent
 * another.
 * <p>The peer used to be spliced into the middle of the sentence by concatenating its id, so
 * the outcome and the send count trailed after an address that says nothing about itself, and
 * on one live router 137 of these rows ran past the page that way. The peer is a labelled
 * segment now, and the finding is on the line before it.
 *
 * @since 0.9.72+
 */
public class SSUTerminationLimitRowTest {

    /** <p>The column an emitted log line may not pass. */
    private static final int MAX_LINE = 100;

    /** <p>An IPv6 endpoint - 39 characters of address and port on its own. */
    private static final byte[] V6 = {
        (byte) 0x20, (byte) 0x01, (byte) 0x0d, (byte) 0xb8, (byte) 0x85, (byte) 0xa3, 0, 0,
        0, 0, (byte) 0x8a, (byte) 0x2e, (byte) 0x37, (byte) 0x73, (byte) 0x34, (byte) 0x00,
    };

    /** <p>Runs the cases. The row is a static, so no transport, peer or router is needed. */
    public SSUTerminationLimitRowTest() {
    }

    /**
     * <p>The limit, the outcome and the sends each carry their own label, and the outcome is
     * after the arrow. The old row joined three facts about one peer with commas - "3
     * termination packets in 3m to &lt;addr&gt;, limit 2" - which reads as a sentence and
     * searches as nothing.
     */
    @Test
    public void theRowLabelsEachFactAndPutsTheOutcomeOnTheArrow() {
        String row = EstablishmentManager.terminationLimitRow(
                         2, EstablishmentManager.terminationPeerSegment(
                                 new RemoteHostId(V6, 19290)), 3, "3m");
        assertTrue(row, row.contains("[SSU] Termination limit of 2 reached -> "
                                     + "Not sending any more terminations"));
        assertTrue("the endpoint says what it is: " + row, row.contains("Address: "));
        assertTrue(row, row.contains("Sent: 3 in 3m"));
    }

    /**
     * <p>No emitted line runs past the page. The live rows reached 102 characters with a
     * 21-character IPv4 endpoint, and an IPv6 endpoint is longer still.
     */
    @Test
    public void noLineRunsPastThePage() {
        String row = EstablishmentManager.terminationLimitRow(
                         2, EstablishmentManager.terminationPeerSegment(
                                 new RemoteHostId(V6, 19290)), 3, "3m");
        for (String line : row.split("\n")) {
            assertTrue("line runs " + line.length() + " chars: " + line,
                       line.length() <= MAX_LINE);
        }
    }

    /**
     * <p>The finding does not wait for the address - the head line carries the limit and the
     * decision, with no peer in it.
     */
    @Test
    public void theFindingComesBeforeThePeer() {
        String row = EstablishmentManager.terminationLimitRow(
                         2, EstablishmentManager.terminationPeerSegment(
                                 new RemoteHostId(V6, 19290)), 3, "3m");
        String head = row.substring(0, row.indexOf('\n'));
        assertTrue(head, head.endsWith("Not sending any more terminations"));
        assertFalse("no address in the sentence: " + head, head.contains("2001:db8"));
    }

    /**
     * <p>A hash-only id names the router in the bracketed six-character form the console
     * linkifier parses - a bare base64 hash is dead text in the log viewer, and it is 55
     * characters of it.
     */
    @Test
    public void aHashOnlyPeerIsABracketedSixCharacterHash() {
        Hash hash = new Hash(new byte[] { 1, 2, 3, 4, 5, 6, 7, 8, 9, 10, 11, 12, 13, 14, 15,
                                          16, 17, 18, 19, 20, 21, 22, 23, 24, 25, 26, 27, 28,
                                          29, 30, 31, 32 });
        String seg = EstablishmentManager.terminationPeerSegment(new RemoteHostId(hash));
        assertTrue(seg, seg.startsWith("Router: ["));
        assertTrue(seg, seg.endsWith("]"));
        assertEquals("the house router tag is six characters: " + seg, 6,
                     seg.substring("Router: [".length(), seg.length() - 1).length());
    }

    /**
     * <p>A sub-minute window keeps its unit - the duration arrives already formatted, and an
     * integer divide would print a bare 0.
     */
    @Test
    public void aSubMinuteWindowKeepsItsUnit() {
        String row = EstablishmentManager.terminationLimitRow(
                         2, EstablishmentManager.terminationPeerSegment(
                                 new RemoteHostId(new byte[] { 10, 0, 0, 1 }, 5000)), 3, "45s");
        assertTrue(row, row.contains("Sent: 3 in 45s"));
        assertFalse(row, row.contains("Sent: 3 in 0"));
    }
}
