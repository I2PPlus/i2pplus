package net.i2p.router.transport.ntcp;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import org.junit.Test;

/**
 * <p>The rows for an inbound NTCP2 message 1 that failed its own AEAD check.
 *
 * <p>Both rows used to read "Bad handshake #1 from &lt;address&gt;", which puts the
 * specification's message numbering where the stage belongs, and then either spent a
 * second line on "All bytes received but the handshake failed" - a sentence restating the
 * subject, naming no value - or joined the address and its clause with a comma. The
 * failure reason carried by {@code getFailReason()} went the same way, as
 * "Bad handshake message #1: X = ... remaining = N". 27 of the two rows landed in a
 * 21-minute window on a live router.
 *
 * @since 0.9.72+
 */
public class InboundMsg1FailRowTest {

    /** <p>The longest a rendered log line may run. */
    private static final int MAX_LINE = 100;

    /** <p>An address as {@link InboundEstablishState#remoteIPString()} renders it. */
    private static final String PEER = "46.172.130.175";

    /** <p>Runs the cases; the rows and the reason are statics taking their parts. */
    public InboundMsg1FailRowTest() {
    }

    /**
     * <p>The stage is named in words. "#1" is how the NTCP2 specification numbers the
     * messages, and a reader skimming the log at 3am has no spec open to resolve it
     * against.
     */
    @Test
    public void noRowPrintsAMessageNumber() {
        String failNow = InboundEstablishState.msg1FailRow("Invalid encryption", PEER, 1264, 0);
        String probe = InboundEstablishState.msg1FailRow("Probable probe", PEER, 640, 82);
        String debug = InboundEstablishState.msg1ProbeRow("wEVSe7kA", 640, 82);
        String reason = InboundEstablishState.msg1FailReason("wEVSe7kA", 640);
        for (String row : new String[] {failNow, probe, debug, reason}) {
            assertFalse("no bare message number: " + row, row.contains("#"));
            assertTrue("the stage in words: " + row,
                       row.toLowerCase().contains("first handshake message"));
        }
    }

    /**
     * <p>The two outcomes are one event read two ways, so they share the subject and the
     * arrow carries what the router did with it - the finding is not in the subject twice.
     */
    @Test
    public void theTwoOutcomesShareTheSubjectAndDivergeAtTheArrow() {
        String failNow = InboundEstablishState.msg1FailRow("Invalid encryption", PEER, 1264, 0);
        String probe = InboundEstablishState.msg1FailRow("Probable probe", PEER, 640, 82);
        String head = "[NTCP] First handshake message failed its check -> ";
        assertTrue(failNow, failNow.startsWith(head + "Invalid encryption"));
        assertTrue(probe, probe.startsWith(head + "Probable probe"));
        assertFalse("the subject does not pre-announce the outcome: " + head,
                    head.toLowerCase().contains("invalid") ||
                    head.toLowerCase().contains("probe"));
    }

    /**
     * <p>The fail-now row names the peer and the bytes in hand. The old second line -
     * "All bytes received but the handshake failed" - said neither, so a reader could not
     * tell which address did it or how much of the message arrived.
     */
    @Test
    public void theFailNowRowNamesThePeerAndTheBytes() {
        String row = InboundEstablishState.msg1FailRow("Invalid encryption", PEER, 1264, 0);
        String[] lines = row.split("\n");
        assertEquals("two rendered lines: " + row, 2, lines.length);
        assertTrue(lines[1], lines[1].startsWith("* Peer: " + PEER + " *"));
        assertTrue(lines[1], lines[1].contains("Received: 1264 bytes"));
        assertFalse("nothing is still wanted: " + row, lines[1].contains("Still needed"));
    }

    /**
     * <p>The delayed row says how many bytes are still wanted, which is the wait itself -
     * the old row buried it in a clause glued to the address with a comma.
     */
    @Test
    public void theDelayedRowSaysWhatIsStillWanted() {
        String row = InboundEstablishState.msg1FailRow("Probable probe", PEER, 640, 82);
        assertTrue(row, row.contains(" * Still needed: 82 bytes"));
        assertFalse("no comma-joined clause: " + row, row.contains(", waiting"));
    }

    /**
     * <p>The debug row carries the truncated X, so two rows from one address can be seen
     * to be the same probe, and both counts.
     */
    @Test
    public void theDebugRowCarriesTheProbeBytesAndBothCounts() {
        String row = InboundEstablishState.msg1ProbeRow("wEVSe7kA", 640, 82);
        assertTrue(row, row.contains("\n* X: wEVSe7kA * "));
        assertTrue(row, row.contains("Received: 640 bytes"));
        assertTrue(row, row.contains("Still needed: 82 bytes"));
    }

    /**
     * <p>The reason a failed handshake carries is a row's arrow's right side, so it has
     * to be shaped like one: labelled segments, not "X = ... remaining = N".
     */
    @Test
    public void theReasonUsesHouseSegmentsNotKeyEqualsValue() {
        String reason = InboundEstablishState.msg1FailReason("wEVSe7kA", 640);
        assertFalse("no key=value: " + reason, reason.contains("="));
        assertTrue(reason, reason.contains(" * X: wEVSe7kA"));
        assertTrue(reason, reason.contains(" * Remaining: 640 bytes"));
    }

    /**
     * <p>No rendered line runs past the log page, and no value is broken across one.
     */
    @Test
    public void everyRowFitsTheColumn() {
        String[] rows = {InboundEstablishState.msg1FailRow("Invalid encryption", PEER, 1264, 0),
                         InboundEstablishState.msg1FailRow("Probable probe", PEER, 640, 82),
                         InboundEstablishState.msg1ProbeRow("wEVSe7kA", 640, 82),
                         InboundEstablishState.msg1FailRow("Probable probe",
                                                           "2001:db8::1", 1264, 222)};
        for (String row : rows) {
            for (String line : row.split("\n")) {
                assertTrue("line runs " + line.length() + " chars: " + line,
                           line.length() <= MAX_LINE);
            }
        }
    }

    /**
     * <p>A v6 address is one indivisible value: it stays whole on the peer line, and the
     * counts stay beside it rather than spilling to a third line.
     */
    @Test
    public void aV6AddressStaysWholeOnThePeerLine() {
        String row = InboundEstablishState.msg1FailRow("Probable probe", "2001:db8::1", 1264, 222);
        String[] lines = row.split("\n");
        assertEquals("still two lines: " + row, 2, lines.length);
        assertEquals("the peer leads its line, unbroken: " + lines[1],
                     "* Peer: 2001:db8::1", lines[1].substring(0, "* Peer: 2001:db8::1".length()));
    }
}
