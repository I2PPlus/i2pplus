package net.i2p.router.networkdb;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import org.junit.Test;

import net.i2p.data.Hash;
import net.i2p.data.SessionTag;
import net.i2p.router.crypto.ratchet.RatchetSessionTag;

/**
 * <p>What the router says about a lookup reply it encrypted on the way back through
 * the reply tunnel.
 *
 * <p>Both reply paths built the same line by hand, and the record ran at info:
 * 728 AEAD and 31 AES records in the four ring files covering 87 seconds, beside
 * the accepted-lookup line the lookup handler already logs for the same lookup.
 * The record is debug material now, so what is left of it has to be worth
 * reading when someone turns debug on: the peer as a link the log viewer can
 * resolve, the tag by its fingerprint rather than its whole Base 64, and the
 * reply key never at all.
 *
 * @since 0.9.72+
 */
public class EncryptedReplyLineTest {

    /**
     * <p>Runs the cases. The line helper is static and takes the peer, the id and
     * the tag fingerprint directly, so no lookup, tunnel or job is needed.
     */
    public EncryptedReplyLineTest() {
    }

    /** <p>A peer hash with predictable bytes. */
    private static final Hash PEER = peerHash();

    /** <p>The message id under test. */
    private static final long MSG_ID = 1234567890L;

    /** <p>A router hash with fixed bytes. */
    private static Hash peerHash() {
        byte[] data = new byte[Hash.HASH_LENGTH];
        for (int i = 0; i < data.length; i++) {data[i] = (byte) i;}
        return new Hash(data);
    }

    /**
     * <p>The line for a reply wrapped with a plain session tag.
     *
     * @return the line the job would log
     */
    private static String aesLine() {
        SessionTag tag = new SessionTag(true);
        return HandleDatabaseLookupMessageJob.encryptedReplyLine("AES", "Session", PEER, MSG_ID,
                                                                 tag.fingerprint());
    }

    /**
     * <p>The line for a reply wrapped with a ratchet tag.
     *
     * @return the line the job would log
     */
    private static String aeadLine() {
        RatchetSessionTag tag = new RatchetSessionTag(42L);
        return HandleDatabaseLookupMessageJob.encryptedReplyLine("AEAD", "Ratchet", PEER, MSG_ID,
                                                                 tag.fingerprint());
    }

    /**
     * <p>The peer is named by the six-character hash the console log viewer links,
     * and it is the only bracketed value on the line - the message id and the tag
     * are not hashes.
     */
    @Test
    public void onlyThePeerHashIsBracketed() {
        String s = aeadLine();
        assertTrue(s, s.contains("To [" + PEER.toShortBase64() + ']'));
        assertEquals("one opening bracket", 1, s.chars().filter(c -> c == '[').count());
        assertEquals("one closing bracket", 1, s.chars().filter(c -> c == ']').count());
    }

    /**
     * <p>The tag is named by eight characters of its Base 64, not the whole tag, and
     * the reply key never appears at all.
     */
    @Test
    public void theTagIsAFingerprintNotTheWholeTag() {
        RatchetSessionTag tag = new RatchetSessionTag(42L);
        String s = HandleDatabaseLookupMessageJob.encryptedReplyLine("AEAD", "Ratchet", PEER, MSG_ID,
                                                                     tag.fingerprint());
        assertTrue(s, s.contains("Ratchet Tag: " + tag.fingerprint()));
        assertFalse("whole tag printed: " + s, s.contains(tag.toBase64()));
        assertEquals("eight characters of tag", 8, tag.fingerprint().length());
    }

    /**
     * <p>Both paths say which cipher was used and which kind of tag carried the key,
     * so the two records are distinguishable and neither names a bare mode.
     */
    @Test
    public void bothPathsNameTheCipherAndTheTagKind() {
        String aes = aesLine();
        assertTrue(aes, aes.startsWith("Sending AES reply -> "));
        assertTrue(aes, aes.contains("Session Tag: "));
        String aead = aeadLine();
        assertTrue(aead, aead.startsWith("Sending AEAD reply -> "));
        assertTrue(aead, aead.contains("Ratchet Tag: "));
        assertFalse("the two records read the same", aes.equals(aead));
    }

    /**
     * <p>The message id rides on the finding's own line, so a reader can grep the id
     * across the dispatch and send records for the same reply without leaving the line
     * that says what happened to it.
     */
    @Test
    public void theMessageIdSharesTheFindingLine() {
        String[] parts = aeadLine().split("\n");
        assertTrue(parts[0], parts[0].contains("MsgID: " + MSG_ID));
        assertTrue(parts[0], parts[0].contains("To [" + PEER.toShortBase64() + ']'));
    }

    /**
     * <p>The finding is on the first line and the arrow points at the peer, never
     * dangling at the end of a line, and every emitted line fits the log budget.
     */
    @Test
    public void everyEmittedLineFitsTheBudget() {
        for (String line : new String[] {aesLine(), aeadLine()}) {
            for (String part : line.split("\n")) {
                assertTrue(part + " (" + part.length() + ')', part.length() <= 100);
                assertFalse("dangling arrow: " + part, part.endsWith("->"));
            }
        }
    }

    /**
     * <p>The counter that carries this rate once the record is debug material is the
     * one the write site names, so the two cannot drift apart.
     */
    @Test
    public void theCounterNameIsTheOneTheJobNames() {
        assertEquals("netDb.lookupRepliesEncrypted", HandleDatabaseLookupMessageJob.STAT_REPLIES_ENCRYPTED);
        assertFalse(HandleDatabaseLookupMessageJob.STAT_REPLIES_ENCRYPTED,
                    HandleDatabaseLookupMessageJob.STAT_REPLIES_ENCRYPTED.contains("AEAD"));
    }
}
