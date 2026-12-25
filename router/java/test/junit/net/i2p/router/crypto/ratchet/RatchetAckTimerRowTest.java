package net.i2p.router.crypto.ratchet;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertTrue;

import org.junit.Test;

/**
 * <p>The row written when a ratchet ACK timer finds no outbound session to attach to.
 *
 * <p>The row used to be the public key's own {@code toString()} concatenated onto a
 * sentence: {@code "Cannot register timer, no session found for " + target}. That form
 * carries an arrow and brackets of its own, so the emitted line read
 * {@code Cannot register timer, no session found for [ECIES_X25519] -> [uK8RTNRR...]} -
 * a second arrow with no finding behind it, and a 52-character public key in the one
 * bracket form the console log viewer parses as a link, so the key rendered as a link to
 * a lease set that does not exist. 1,110 of these rows in 73 minutes on a live router
 * named no peer, which is the only thing a reader could act on.
 *
 * @since 0.9.72+
 */
public class RatchetAckTimerRowTest {

    /** <p>The longest an emitted line may run, per the house logging rules. */
    private static final int MAX_LINE = 100;

    /** <p>A key tag in the form {@code PublicKey.fingerprint()} produces. */
    private static final String KEY = "uK8RTNRR";

    /** <p>A destination in the bracketed eight-character base32 form. */
    private static final String PEER = "[nro2cwb7]";

    /**
     * <p>Builds nothing - the row is a static that takes its inputs as arguments.
     */
    public RatchetAckTimerRowTest() {
    }

    /**
     * <p>One arrow, and it points at words: the key's own formatting used to supply a
     * second one mid-row, which is the arrow-spine defect the checker cannot see because
     * the line still has an arrow.
     */
    @Test
    public void theRowCarriesExactlyOneArrow() {
        String row = RatchetSKM.ackTimerMissRow("ECIES_X25519", KEY, PEER);
        assertEquals("one arrow on the row: " + row, row.indexOf("->"), row.lastIndexOf("->"));
        assertTrue("the arrow points at the finding: " + row,
                   row.startsWith("Cannot register the ratchet ACK timer -> No outbound session, " +
                                  "the delayed reply is not sent"));
    }

    /**
     * <p>The key is not a hash, so it stays unbracketed - a bracketed value is the one
     * form the console linkifier parses, and it would link the key at a lease set. The
     * destination is a hash, so it stays bracketed.
     */
    @Test
    public void theKeyStaysUnbracketedAndThePeerDoesNot() {
        String row = RatchetSKM.ackTimerMissRow("ECIES_X25519", KEY, PEER);
        assertTrue("the key tag rides unbracketed: " + row, row.contains("* Key: " + KEY));
        assertTrue("no bracket around the key: " + row, !row.contains("[" + KEY));
        assertTrue("the peer is a bracketed hash: " + row, row.contains("* Peer: " + PEER));
    }

    /**
     * <p>No destination is the common case - the caller holds only the key - and the row
     * says nothing about a peer rather than printing an empty value for one.
     */
    @Test
    public void anUnknownPeerWritesNoSegment() {
        String row = RatchetSKM.ackTimerMissRow("ECIES_X25519", KEY, null);
        assertTrue(row, !row.contains("Peer:"));
        assertEquals(2, row.split("\n").length);
    }

    /**
     * <p>The type is what distinguishes the two ratchet key families in the log, and an
     * unrecognised type code is printed as the code rather than as a bare null.
     */
    @Test
    public void theKeyTypeIsOnTheRow() {
        assertTrue(RatchetSKM.ackTimerMissRow("MLKEM768_X25519", KEY, PEER)
                   .contains("* Key type: MLKEM768_X25519"));
        assertTrue(RatchetSKM.ackTimerMissRow("unknown type 42", KEY, null)
                   .contains("* Key type: unknown type 42"));
    }

    /**
     * <p>Two rendered lines, both inside the log page, with the worst-case values this
     * site can produce.
     */
    @Test
    public void theRowFitsTheLogPage() {
        String row = RatchetSKM.ackTimerMissRow("MLKEM768_X25519_XLARGE_TYPE_NAME", KEY,
                                                PEER);
        String[] lines = row.split("\n");
        assertEquals(row, 2, lines.length);
        for (String line : lines) {
            assertTrue("line runs " + line.length() + " chars: " + line,
                       line.length() <= MAX_LINE);
        }
    }
}
