package net.i2p.router.crypto.ratchet;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import java.security.GeneralSecurityException;

import javax.crypto.AEADBadTagException;

import net.i2p.util.Log;

import org.junit.Test;

/**
 * <p>The row for an existing-session message that would not decrypt.
 *
 * <p>One failed message used to cost two WARN rows: the cipher helper wrote the crypto
 * failure and the caller then wrote "Decryption of ExistingSession failed", which repeated
 * the first row and added nothing. Neither named anyone, so a burst of 24 failures in under
 * a second produced 48 rows and no way to tell which peer or which session broke. These
 * cases pin the one row, the peer and tag it names, and the reason words that make it a
 * finding.
 *
 * <p>The reason mapping has its own bug on trial here: {@link AEADBadTagException} carries no
 * message, and the old mapping read only the message, so the single most common AEAD failure
 * - the MAC did not verify - was reported as "AEAD unknown error". All 24 rows of that burst
 * read that way.
 *
 * @since 0.9.72+
 */
public class ECIESExistingSessionRowTest {

    /**
     * <p>Runs the row cases; every value under test is passed in, so the instance holds no
     * state.
     */
    public ECIESExistingSessionRowTest() {
    }

    /** <p>The longest a rendered log line may run, as the house rules set it. */
    private static final int MAX_LINE = 100;

    /** <p>An eight-byte tag, the size a live ExistingSession message carries. */
    private static final byte[] TAG = {
        (byte) 0xa1, (byte) 0xb2, (byte) 0xc3, (byte) 0xd4,
        (byte) 0xe5, (byte) 0xf6, (byte) 0x07, (byte) 0x18
    };

    /**
     * <p>A bad tag is a MAC failure, and the row has to say so. The exception carries no
     * message at all, so a mapping that reads only the message calls the most common AEAD
     * failure an unknown one - which is what 24 of 24 rows in the measured burst did.
     */
    @Test
    public void aBadTagIsNamedAsAMACFailure() {
        assertEquals("MAC check failed", ECIESAEADEngine.aeadFailureWords(new AEADBadTagException()));
        // a bad tag with a message is still the same finding
        assertEquals("MAC check failed",
                     ECIESAEADEngine.aeadFailureWords(new AEADBadTagException("tag mismatch")));
    }

    /**
     * <p>A cipher failure with nothing to say names what it was rather than claiming the
     * error is unknown - a reader at 3am cannot act on "unknown error", and the exception
     * type is right there.
     */
    @Test
    public void aFailureWithNoMessageSaysWhatItWas() {
        String words = ECIESAEADEngine.aeadFailureWords(new GeneralSecurityException());
        assertTrue("the type is named: " + words, words.contains("GeneralSecurityException"));
        assertFalse("never an unknown error: " + words, words.contains("unknown"));
    }

    /**
     * <p>Where the message does carry the reason, it is mapped to words, and only a message
     * that maps to nothing is passed through under a label.
     */
    @Test
    public void theMessageSeparatesTheOtherCases() {
        assertEquals("MAC check failed",
                     ECIESAEADEngine.aeadFailureWords(new GeneralSecurityException("MAC mismatch")));
        assertEquals("MAC check failed",
                     ECIESAEADEngine.aeadFailureWords(new GeneralSecurityException("bad mac")));
        assertEquals("Payload did not decrypt",
                     ECIESAEADEngine.aeadFailureWords(new GeneralSecurityException("Decrypt failed")));
        assertEquals("Nonce error",
                     ECIESAEADEngine.aeadFailureWords(new GeneralSecurityException("invalid nonce")));
        assertEquals("Cipher error: exotic detail",
                     ECIESAEADEngine.aeadFailureWords(new GeneralSecurityException("exotic detail")));
    }

    /**
     * <p>One row, and it names the two things a reader can act on: which session, and whose
     * it was. The old pair named neither, so the row could not be followed up at all.
     */
    @Test
    public void theRowNamesTheSessionAndThePeer() {
        String row = ECIESAEADEngine.existingSessionFailureRow(TAG, "abcdefgh", "MAC check failed");
        assertEquals("ExistingSession did not decrypt -> MAC check failed" +
                     " * Tag: " + ECIESAEADEngine.tagFingerprint(TAG) + " * Peer key: abcdefgh",
                     row);
        assertTrue("the peer is named: " + row, row.contains(" * Peer key: abcdefgh"));
        assertTrue("the session is named: " + row, row.contains(" * Tag: "));
    }

    /**
     * <p>The tag is eight characters of Base 64, enough to match one broken session across
     * rows, and it is left unbracketed: eight characters of I2P Base 64 is exactly the shape
     * the console log viewer parses as a lease-set hash, and the link it builds points at a
     * destination that does not exist.
     */
    @Test
    public void theTagIsEightCharactersAndUnbracketed() {
        String fp = ECIESAEADEngine.tagFingerprint(TAG);
        assertEquals("six bytes encode to eight characters", 8, fp.length());
        String row = ECIESAEADEngine.existingSessionFailureRow(TAG, "abcdefgh", "MAC check failed");
        assertFalse("no brackets for the linkifier: " + row, row.contains("["));
        assertFalse("the whole tag is not printed: " + fp, fp.contains("="));
    }

    /**
     * <p>A tag too short to fingerprint says so instead of printing a fragment of one, and
     * a null tag cannot throw the row away.
     */
    @Test
    public void aTagTooShortSaysUnknown() {
        assertEquals("unknown", ECIESAEADEngine.tagFingerprint(null));
        assertEquals("unknown", ECIESAEADEngine.tagFingerprint(new byte[5]));
        assertEquals(8, ECIESAEADEngine.tagFingerprint(new byte[6]).length());
    }

    /**
     * <p>The row with a collapsed-repeat tally on it stays inside the page. The row is 88
     * characters with a tag and a peer key, and the measured burst counts 23 repeats onto the
     * next row, which is 12 more - over the column if the tally is simply appended.
     */
    @Test
    public void theRowWithItsTallyStaysInsideThePage() {
        String row = ECIESAEADEngine.existingSessionFailureRow(TAG, "abcdefgh", "MAC check failed");
        String withTally = Log.placeTally(row, " (1/23 shown)");
        for (String line : withTally.split("\n")) {
            assertTrue("line runs " + line.length() + " chars: " + line, line.length() <= MAX_LINE);
        }
        assertTrue("the tally is still there: " + withTally, withTally.contains("(1/23 shown)"));
        assertTrue("the peer is still there: " + withTally, withTally.contains("Peer key: abcdefgh"));
    }
}
