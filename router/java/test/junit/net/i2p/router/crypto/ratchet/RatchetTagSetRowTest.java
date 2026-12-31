package net.i2p.router.crypto.ratchet;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import org.junit.Test;

import net.i2p.crypto.EncType;
import net.i2p.crypto.SigType;
import net.i2p.data.Certificate;
import net.i2p.data.Destination;
import net.i2p.data.PublicKey;
import net.i2p.data.SigningPublicKey;

/**
 * <p>The rows the ratchet writes about its tag sets, and the one-line form of a tag set they name
 * it by.
 * <p>A tag set used to be dumped in full under the finding: six lines, and two more for every tag
 * in the set, on a path a peer triggers by sending a tag it should not send. The out-of-window row
 * alone cost between six and seventy lines per burst, and the teardown row for a drained set cost
 * six. The rows for a replaced set glued the peer's public key onto a tag count, so
 * {@code * Tags: 32[Ed25519DSAPublicKey] -> [aaaa]} ran two values into one and put a second arrow
 * in the middle of the row.
 *
 * @since 0.9.72+
 */
public class RatchetTagSetRowTest {

    /**
     * <p>A fixture group for the tag set rows; it holds no state.
     *
     * @since 0.9.72+
     */
    public RatchetTagSetRowTest() {}

    /**
     * <p>A destination with keys, so the row can name the peer by its address prefix.
     *
     * @return the Destination, non-null
     */
    private static Destination peer() {
        Destination dest = new Destination();
        EncType enc = EncType.ELGAMAL_2048;
        SigType sig = SigType.EdDSA_SHA512_Ed25519;
        dest.setCertificate(new Certificate(Certificate.CERTIFICATE_TYPE_NULL, null));
        dest.setPublicKey(new PublicKey(enc, new byte[enc.getPubkeyLen()]));
        dest.setSigningPublicKey(new SigningPublicKey(sig, new byte[sig.getPubkeyLen()]));
        return dest;
    }

    /**
     * <p>A next-session key as the ratchet holds one.
     *
     * @return the PublicKey, non-null
     */
    private static PublicKey nextKey() {
        EncType enc = EncType.ECIES_X25519;
        return new PublicKey(enc, new byte[enc.getPubkeyLen()]);
    }

    /**
     * <p>A set is named by which set it is and the tag numbers it will take - the window is the
     * whole point of a row about a tag that fell outside it.
     */
    @Test
    public void theSummaryNamesTheWindowItFailed() {
        assertEquals("Set: 3 * Window: 5-44", RatchetTagSet.summary(3, 5, 44));
        assertEquals("Set: 12 * Window: 0-65535", RatchetTagSet.summary(12, 0, 65535));
    }

    /**
     * <p>A set with no tags says so in words. A window of {@code -1--1} is not a measurement, and
     * a row that prints one asks the reader to work out what was empty.
     */
    @Test
    public void anEmptySetSaysSoInWords() {
        assertEquals("Set: 0 * Tags: none", RatchetTagSet.summary(0, -1, -1));
        assertFalse(RatchetTagSet.summary(0, -1, -1).contains("-1"));
    }

    /**
     * <p>The out-of-window row keeps the tag and the window on one line, even for the widest set
     * the ratchet can reach - the row is written once per stray tag and the peer chooses how many
     * it sends.
     */
    @Test
    public void theOutsideWindowRowHoldsOneLineAtTheWidestWindow() {
        String row = RatchetSKM.tagOutsideWindowRow("abcd1234", RatchetTagSet.summary(3, 5, 44));
        assertEquals("Consuming a tag -> Outside the tag set's window * Tag: abcd1234" +
                     " * Set: 3 * Window: 5-44", row);
        // Five digits of set id and a window at the top of the tag space: the longest the row can
        // ever be.
        String widest = RatchetSKM.tagOutsideWindowRow("abcd1234",
                                                       RatchetTagSet.summary(65535, 64535, 65535));
        for (String each : new String[] {row, widest}) {
            assertEquals(each, 1, each.split("\n").length);
            assertTrue(each + " is " + each.length() + " chars", each.length() <= 100);
        }
    }

    /**
     * <p>The teardown row for a drained set says what happened and names the set, on the line the
     * finding is already on.
     */
    @Test
    public void theTeardownRowSaysWhatWasConsumed() {
        String row = RatchetSKM.emptyTagSetRow(RatchetTagSet.summary(3, -1, -1));
        assertEquals("Removing an empty tag set -> All tags consumed * Set: 3 * Tags: none", row);
        assertEquals(row, 1, row.split("\n").length);
        assertTrue(row, row.length() <= 100);
    }

    /**
     * <p>The replacement row names both ids, the peer and the key, each under its own key, and
     * the key is a prefix rather than the whole 44 characters of base64 that would push the row
     * off the page.
     */
    @Test
    public void theReplacementRowNamesBothIdsThePeerAndTheKey() {
        String row = RatchetSKM.ratchetedRow("outbound", 3, 4, peer(), nextKey());
        assertTrue(row, row.contains("-> Replaced ID 3 with ID 4"));
        assertTrue(row, row.contains(" * Next key: " + nextKey().toBase64().substring(0, 8)));
        int open = row.indexOf("[");
        assertTrue(row, row.contains(" * From ["));
        assertEquals(row, 8, row.indexOf(']') - open - 1);
        assertEquals(row, 1, row.split("\n").length);
        assertTrue(row + " is " + row.length() + " chars", row.length() <= 100);
    }

    /**
     * <p>One arrow per row. The peer's public key used to be appended as its own
     * {@code toString()}, which opens with {@code [Type] -> } and so wrote a second arrow into a
     * row that already had one - the reader cannot tell which of the two is the outcome.
     */
    @Test
    public void theReplacementRowHasOneArrowAndNoKeyDump() {
        String row = RatchetSKM.ratchetedRow("inbound", 3, 4, peer(), nextKey());
        assertEquals(row, 1, row.split("->").length - 1);
        assertFalse(row, row.contains("PublicKey]"));
        assertFalse(row, row.contains("Tags: 32"));
        String noPeer = RatchetSKM.ratchetedRow("inbound", 3, 4, null, nextKey());
        assertFalse(noPeer, noPeer.contains("From"));
        assertEquals(noPeer, 1, noPeer.split("\n").length);
        assertTrue(noPeer, noPeer.length() <= 100);
    }

    /**
     * <p>Neither row puts a non-hash in brackets or leaves a value unlabelled: the tag prefix and
     * the key prefix are unbracketed because eight base64 characters are the shape the log page
     * parses as a destination, and the one bracketed value is the peer's address.
     */
    @Test
    public void noRowBracketsAValueThatIsNotAHash() {
        String row = RatchetSKM.tagOutsideWindowRow("abcd1234", RatchetTagSet.summary(3, 5, 44));
        assertFalse(row, row.contains("["));
        assertFalse(row, row.contains("("));
        assertTrue(row, row.contains("Tag: abcd1234"));
        assertTrue(row, row.contains("Window: 5-44"));
    }

    /**
     * <p>One expiry pass reports four counts, and all four belong on the line the finding is
     * already on - the row used to spend a second line on the last two.
     */
    @Test
    public void theExpiryRowKeepsFourCountsOnOneLine() {
        String row = RatchetSKM.expiredSessionsRow(2, 1, 3, 4);
        assertEquals("Expired sessions -> Inbound: 2 * Outbound: 1 * Pending sessions: 3" +
                     " * Callbacks: 4", row);
        assertEquals(row, 1, row.split("\n").length);
        assertTrue(row, row.length() <= 100);
    }

    /**
     * <p>A big expiry sweep - the shape after the router has been offline for a while - still
     * fits the page, and a zero count still reads as a count.
     */
    @Test
    public void theExpiryRowReadsAtBothEndsOfTheRange() {
        String big = RatchetSKM.expiredSessionsRow(9999, 9999, 9999, 9999);
        assertEquals(big, 1, big.split("\n").length);
        assertTrue(big + " is " + big.length() + " chars", big.length() <= 100);
        String none = RatchetSKM.expiredSessionsRow(0, 0, 0, 0);
        assertTrue(none, none.contains("Inbound: 0"));
        assertTrue(none, none.contains("Callbacks: 0"));
    }
}
