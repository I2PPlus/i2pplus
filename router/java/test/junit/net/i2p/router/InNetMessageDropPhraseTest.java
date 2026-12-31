package net.i2p.router;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import java.security.GeneralSecurityException;
import java.util.Arrays;

import net.i2p.crypto.KeyGenerator;
import net.i2p.data.Certificate;
import net.i2p.data.Hash;
import net.i2p.data.PublicKey;
import net.i2p.data.SigningPublicKey;
import net.i2p.data.router.RouterIdentity;

import org.junit.Test;

/**
 * <p>Pins how {@link InNetMessagePool} words a dropped message.
 *
 * <p>The reason the validator returns used to be pasted after an arrow, so the entry said the
 * same thing twice - "Dropping DbLookupMessage [XOR MsgID 123] -&gt; Duplicate message" then a
 * continuation line naming the real class and the expiry - and for the future-dated case the
 * reason carried its own {@code * Expires in:} segment beside the pool's, two numbers under one
 * label. The reason is now folded into the subject, the class is named on the first line, and
 * each duration is printed once.
 *
 * <p>The sender is on the head with them. A live router wrote 122 duplicate drops in 3h19m and
 * not one of them named the peer that sent the copy, so the row answered "what happened" and
 * never "who did it" - the only half a reader can act on.
 *
 * @since 0.9.72+
 */
public class InNetMessageDropPhraseTest {

    /** <p>A realistic class name, so the length assertions measure real text. */
    private static final String NAME = "DatabaseLookupMessage";

    /** <p>The class from the live row that started this change. */
    private static final String STORE = "DatabaseStoreMessage";

    /** <p>A sender tag, as {@link InNetMessagePool#fromTag} renders one. */
    private static final String FROM = " from [qtEBN9]";

    /**
     * <p>One instance per test method, as JUnit builds a fresh test object for each
     * one; the phrase builder is pure, so nothing is set up.
     */
    public InNetMessageDropPhraseTest() {}

    /**
     * <p>A duplicate is named in the subject instead of repeated after an arrow - "dropping" and
     * "duplicate message" said the same thing in two places - and the sender rides the same head.
     */
    @Test
    public void testDuplicateIsFoldedIntoTheSubjectWithTheSender() {
        assertEquals("Duplicate " + NAME + FROM + " -> Dropped",
                     InNetMessagePool.dropPhrase(NAME, "Duplicate message", FROM));
    }

    /**
     * <p>An expired message is named the same way, and the phrase carries no duration: the
     * validator's reason holds "Expired 5m ago", and the pool prints that number once, from its
     * own expiry segment.
     */
    @Test
    public void testExpiredIsFoldedAndCarriesNoDuration() {
        String phrase = InNetMessagePool.dropPhrase(NAME, "Expired 5m ago", FROM);
        assertEquals("Expired " + NAME + FROM + " -> Dropped", phrase);
        assertFalse("the duration belongs to the expiry segment: " + phrase,
                    phrase.contains("5m"));
    }

    /**
     * <p>The future-dated reason arrives with its own {@code * Expires in:} segment, which is the
     * same number the pool's expiry segment prints, so the phrase keeps the finding and leaves
     * the number to the segment.
     */
    @Test
    public void testFutureExpiryDoesNotPrintTheExpiryTwice() {
        String reason = "Expires too far in the future * Expires in: 5m";
        String phrase = InNetMessagePool.dropPhrase(NAME, reason, FROM);
        assertEquals(NAME + FROM + " dated far ahead -> Dropped", phrase);
        String line = phrase + " * XOR MsgID: 1931116182" +
                      InNetMessagePool.expiryClause(System.currentTimeMillis() + 300_000L,
                                                    System.currentTimeMillis());
        assertEquals("one expiry segment in: " + line, 1, count(line, "Expires in:"));
    }

    /**
     * <p>A reason this class does not recognise is still reported in full, after the arrow, and
     * still with the sender - condensing must not swallow a new cause.
     */
    @Test
    public void testUnknownReasonKeepsTheArrowForm() {
        assertEquals("Dropping " + NAME + FROM + " -> Something new",
                     InNetMessagePool.dropPhrase(NAME, "Something new", FROM));
    }

    /**
     * <p>Every phrase keeps its arrow. A subject followed by {@code * key: value} segments and no
     * arrow never says what happened to the message.
     */
    @Test
    public void testEveryPhraseCarriesAnArrow() {
        String[] reasons = {"Duplicate message", "Expired 5m ago",
                            "Expires too far in the future * Expires in: 5m", "Something new"};
        for (String reason : reasons) {
            String phrase = InNetMessagePool.dropPhrase(NAME, reason, FROM);
            assertTrue("no arrow: " + phrase, phrase.contains(" -> "));
            assertTrue("nothing after the arrow: " + phrase,
                       phrase.indexOf(" -> ") + 4 < phrase.length());
        }
    }

    /**
     * <p>The measured live row, with the sender added. It used to run 116 characters and put
     * {@code * Duplicates: 3} on a second line; the head lost "Dropping" and the "Already seen"
     * that restated it, the segment lost the lifetime tally, and the sender that was missing
     * entirely fits in the space both freed.
     */
    @Test
    public void testTheMeasuredRowFitsOneLineWithTheSender() {
        long now = 1_760_000_000_000L;
        String row = InNetMessagePool.dropRow(
                     InNetMessagePool.dropPhrase(STORE, "Duplicate message", FROM),
                     " * XOR MsgID: 3082393394",
                     InNetMessagePool.expiryClause(now - 21_200L, now),
                     InNetMessagePool.duplicateClause(3, 0));
        assertEquals("one line: " + row, 1, row.split("\n").length);
        assertEquals("Duplicate " + STORE + FROM + " -> Dropped * XOR MsgID: 3082393394" +
                     " * Past expiry: 21.2s", row);
        assertTrue("line runs " + row.length() + " chars: " + row, row.length() <= 100);
    }

    /**
     * <p>The longest class name this path drops, with a sender and a false-positive rate, still
     * breaks between segments and never inside one.
     */
    @Test
    public void testTheLongestNameStillBreaksBetweenSegments() {
        long now = 1_760_000_000_000L;
        String row = InNetMessagePool.dropRow(
                     InNetMessagePool.dropPhrase("DatabaseSearchReplyMessage", "Duplicate message",
                                                 FROM),
                     " * XOR MsgID: 2053387030",
                     InNetMessagePool.expiryClause(now + 240_000L, now),
                     InNetMessagePool.duplicateClause(42, 0.001));
        String[] parts = row.split("\n");
        assertTrue("the row wraps at all: " + row, parts.length >= 2);
        for (String part : parts) {
            assertTrue("[" + part.length() + " " + part + "]", part.length() <= 100);
        }
        assertTrue("the id is whole on its line: " + parts[parts.length - 1],
                   row.contains("* XOR MsgID: 2053387030"));
    }

    /**
     * <p>No sender, no "from" - and no empty bracket where the hash belongs. The garlic path
     * hands the pool a null identity, and {@code from []} reads as a broken link.
     */
    @Test
    public void testNoSenderWritesNoFrom() {
        String phrase = InNetMessagePool.dropPhrase(NAME, "Duplicate message",
                                                    InNetMessagePool.fromTag(null, null));
        assertEquals("Duplicate " + NAME + " -> Dropped", phrase);
        assertFalse("no empty bracket: " + phrase, phrase.contains("[]"));
        assertFalse("no dangling from: " + phrase, phrase.contains(" from "));
    }

    /**
     * <p>The sender is named by six characters of base64 in brackets, the only form the console
     * linkifier turns into a router link - an eight-character base32 string is parsed as a lease
     * set and links to an entry that does not exist.
     *
     * @throws GeneralSecurityException if the key factory is unavailable
     */
    @Test
    public void testTheSenderTagIsSixBase64CharactersInBrackets() throws GeneralSecurityException {
        RouterIdentity ident = identity();
        String tag = InNetMessagePool.fromTag(ident, null);
        assertEquals(" from [" + ident.getHash().toShortBase64() + "]", tag);
        assertTrue("the tag is base64: " + tag, tag.matches(" from \\[[A-Za-z0-9]{6}\\]"));
    }

    /**
     * <p>Either half may be missing, and the hash the caller already holds is preferred to the
     * identity so the row costs no SHA-256 on a hot path.
     *
     * @throws GeneralSecurityException if the key factory is unavailable
     */
    @Test
    public void testAHeldHashIsPreferredToTheIdentity() throws GeneralSecurityException {
        byte[] bits = new byte[Hash.HASH_LENGTH];
        Arrays.fill(bits, (byte) 7);
        Hash hash = Hash.create(bits);
        assertEquals(" from [" + hash.toShortBase64() + "]",
                     InNetMessagePool.fromTag(identity(), hash));
        assertEquals(" from [" + hash.toShortBase64() + "]",
                     InNetMessagePool.fromTag(null, hash));
    }

    /**
     * <p>A zero hash is what the callers pass when they have nobody to name, and naming router
     * [AAAAAA] would be a link to a router that does not exist.
     */
    @Test
    public void testAZeroHashNamesNoSender() {
        assertEquals("", InNetMessagePool.fromTag(null, Hash.FAKE_HASH));
    }

    /**
     * <p>An identity read without its keys or certificate has no hash at all, and
     * {@link RouterIdentity#getHash()} throws on one. A log path must not trade a dropped message
     * for an exception, so the sender is simply left unnamed.
     */
    @Test
    public void testAnUnreadIdentityNamesNoSender() {
        assertEquals("", InNetMessagePool.fromTag(new RouterIdentity(), null));
    }

    /**
     * <p>The collision rate is what qualifies a duplicate claim, and it is the only thing the
     * clause prints. The validator's running count is a total since boot, not a property of the
     * message being dropped, and the live rows read as though it were - {@code Duplicates: 6} on
     * a row about one message told the reader the peer had repeated that message six times.
     */
    @Test
    public void testDuplicateClausePrintsTheRateNotTheLifetimeCount() {
        assertEquals(" * False positive rate: 0.001", InNetMessagePool.duplicateClause(42, 0.001));
        assertEquals("a filter that has never lied is not mentioned",
                     "", InNetMessagePool.duplicateClause(42, 0));
        assertEquals("", InNetMessagePool.duplicateClause(0, -1));
    }

    /**
     * <p>The defect, stated as the comparison. The pre-fix drop was two entries running to three
     * rendered lines: the validator named the duplicate and its id, the pool named the duplicate
     * again, asserted every drop was a DbLookupMessage, and put the real class on a continuation
     * line.
     */
    @Test
    public void testOldFormSaidItTwiceOverThreeLines() {
        String old = "Duplicate message -> MsgID: 1234567890123 * Duplicates: 42" +
                     "\nDropping DbLookupMessage [XOR MsgID 9876543210] -> Duplicate message" +
                     "\n* DatabaseLookupMessage * Expires in: 4m";
        assertEquals("three rendered lines: " + old, 3, old.split("\n").length);
        assertEquals("the cause named twice: " + old, 2, count(old, "Duplicate message"));
        assertFalse("the first line named a class the message was not: " + old,
                    old.split("\n")[1].contains(NAME));
        String now = InNetMessagePool.dropPhrase(NAME, "Duplicate message", FROM) +
                     "\n* XOR MsgID: 9876543210" +
                     InNetMessagePool.expiryClause(1_760_000_240_000L, 1_760_000_000_000L);
        assertEquals("one entry, two lines: " + now, 2, now.split("\n").length);
        assertEquals("the cause named once: " + now, 1, count(now.toLowerCase(), "duplicate"));
        assertTrue("the class is named on the first line: " + now,
                   now.split("\n")[0].contains(NAME));
        assertTrue("the sender is named on the first line: " + now,
                   now.split("\n")[0].contains(FROM));
    }

    /**
     * <p>Counts a repeated fragment, so a duplicated segment shows up as a failure rather than as
     * prose a reader has to compare by eye.
     *
     * @param haystack the rendered text
     * @param needle the fragment to count
     * @return how many times the fragment appears
     */
    private static int count(String haystack, String needle) {
        int n = 0;
        for (int i = haystack.indexOf(needle); i >= 0; i = haystack.indexOf(needle, i + 1)) {
            n++;
        }
        return n;
    }

    /**
     * <p>A RouterIdentity with an encryption key, a signing key and an empty certificate - the
     * minimum {@link RouterIdentity#getHash()} will serialize.
     *
     * @return the identity
     * @throws GeneralSecurityException if the key factory is unavailable
     */
    private static RouterIdentity identity() throws GeneralSecurityException {
        Object[] enc = KeyGenerator.getInstance().generatePKIKeypair();
        Object[] sig = KeyGenerator.getInstance().generateSigningKeypair();
        RouterIdentity ident = new RouterIdentity();
        ident.setPublicKey((PublicKey) enc[0]);
        ident.setSigningPublicKey((SigningPublicKey) sig[0]);
        ident.setCertificate(new Certificate());
        return ident;
    }
}
