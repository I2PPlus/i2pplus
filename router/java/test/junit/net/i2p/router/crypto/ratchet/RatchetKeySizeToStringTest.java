package net.i2p.router.crypto.ratchet;

import static org.junit.Assert.*;
import static org.mockito.Mockito.mock;

import com.southernstorm.noise.protocol.HandshakeState;

import net.i2p.I2PAppContext;
import net.i2p.crypto.HKDF;
import net.i2p.data.SessionKey;

import org.junit.Test;

/**
 * <p>The debug toString()s of the ratchet key holders report the key's size,
 * never its bytes. {@link RatchetTagSet#toString()} is appended to an INFO
 * line when a tag misses its set - a path any peer can trigger - and it used
 * to print the ratchet root key and every consumed session key in full
 * base64. {@link SessionKeyAndNonce}, {@link SingleTagSet} and
 * {@link RatchetEntry} sat on the same path. The tags, the public key and
 * the counters stay: they are what correlates a session.
 *
 * @since 0.9.72+
 */
public class RatchetKeySizeToStringTest {

    /** <p>Deterministic root key bytes, so the leaked string is knowable. */
    private static final byte[] ROOT = keyData((byte) 0);

    /** <p>Deterministic session key bytes. */
    private static final byte[] DATA = keyData((byte) 1);

    /**
     * <p>A fresh test instance per method, as JUnit builds one per test; the
     * class carries only the fixed key bytes.
     *
     * @since 0.9.72+
     */
    public RatchetKeySizeToStringTest() {}

    /**
     * <p>Deterministic key bytes.
     *
     * @param offset first byte value
     * @return 32 bytes
     */
    private static byte[] keyData(byte offset) {
        byte[] data = new byte[32];
        for (int i = 0; i < data.length; i++) {
            data[i] = (byte) (i + offset);
        }
        return data;
    }

    /**
     * <p>A session key and nonce built for an outbound Existing Session.
     *
     * @return the key
     */
    private static SessionKeyAndNonce keyAndNonce() {
        return new SessionKeyAndNonce(DATA, 7);
    }

    /**
     * <p>The session key and nonce reports its kind, its size and its nonce, not
     * the key, and carries no brackets of its own.
     */
    @Test
    public void testSessionKeyAndNonceReportsSize() {
        SessionKeyAndNonce key = keyAndNonce();
        String s = key.toString();
        assertTrue(s, s.contains("Key: 32 bytes"));
        assertTrue(s, s.contains("Nonce: 7"));
        assertTrue(s, s.contains("Session: Established"));
        assertFalse("key bytes leaked: " + s, s.contains(key.toBase64()));
        assertFalse("bracketed: " + s, s.contains("[") || s.contains("]"));
        assertFalse("bare abbreviation: " + s, s.contains(" ES"));
    }

    /**
     * <p>A New Session Reply holds no AEAD key and no nonce, so the fragments say
     * what is missing instead of printing a zero the branch makes inevitable.
     */
    @Test
    public void testNewSessionReplySaysWhatItLacks() {
        SessionKeyAndNonce key = new SessionKeyAndNonce(mock(HandshakeState.class));
        String s = key.toString();
        assertTrue(s, s.contains("Session: New Session Reply"));
        assertTrue(s, s.contains("Key: not derived yet"));
        assertFalse(s, s.contains("Nonce"));
        assertFalse("bracketed: " + s, s.contains("[") || s.contains("]"));
    }

    /**
     * <p>The tag set dump - logged at INFO on a peer-triggered tag miss - carries
     * no root key and no session key bytes.
     */
    @Test
    public void testTagSetDumpCarriesNoKeyBytes() {
        I2PAppContext ctx = I2PAppContext.getGlobalContext();
        HKDF hkdf = new HKDF(ctx);
        RatchetTagSet ts = new RatchetTagSet(hkdf, null, null, new SessionKey(ROOT),
                                             new SessionKey(DATA), ctx.clock().now(),
                                             0, 0, 8, 16);
        String s = ts.toString();
        SessionKey root = new SessionKey(ROOT);
        assertFalse("root key leaked: " + s, s.contains(root.toBase64()));
        assertTrue(s, s.contains("Root Key: 32 bytes"));
    }

    /**
     * <p>The single-use tag set names its tag by the eight-character fingerprint
     * and labels the key size, with no brackets and no live tag.
     */
    @Test
    public void testSingleTagSetReportsSize() {
        SessionTagListener lsnr = new SessionTagListener() {
            @Override
            public boolean addTag(RatchetSessionTag tag, RatchetTagSet ts) {
                return true;
            }

            @Override
            public void expireTag(RatchetSessionTag tag, RatchetTagSet ts) {}
        };
        RatchetSessionTag tag = new RatchetSessionTag(42L);
        SingleTagSet sts = new SingleTagSet(lsnr, new SessionKey(DATA), tag,
                                            System.currentTimeMillis(), 60000L);
        String s = sts.toString();
        SessionKey key = new SessionKey(DATA);
        assertTrue(s, s.contains("Key: 32 bytes"));
        assertTrue(s, s.contains("Tag: " + tag.fingerprint()));
        assertFalse("whole tag printed: " + s, s.contains(tag.toBase64()));
        assertFalse("key bytes leaked: " + s, s.contains(key.toBase64()));
        assertFalse("bracketed: " + s, s.contains("[") || s.contains("]"));
    }

    /**
     * <p>The entry dump rides on the session key and nonce's own size form, leads
     * with the tag's fingerprint, and carries no brackets.
     */
    @Test
    public void testRatchetEntryCarriesNoKeyBytes() {
        RatchetSessionTag tag = new RatchetSessionTag(7L);
        RatchetEntry entry = new RatchetEntry(tag, keyAndNonce(), 3, 1);
        String s = entry.toString();
        assertFalse("key bytes leaked: " + s, s.contains(keyAndNonce().toBase64()));
        assertTrue(s, s.contains("Key: 32 bytes"));
        assertTrue(s, s.startsWith("Tag: " + tag.fingerprint()));
        assertFalse("bracketed: " + s, s.contains("[") || s.contains("]"));
        assertTrue("line is " + s.length() + " chars", s.length() <= 100);
    }

    /**
     * <p>The tag set dump says which kind of session it belongs to in words - the
     * bare NSR and ES abbreviations named nothing to a reader with no source
     * open.
     */
    @Test
    public void testTagSetDumpNamesTheSessionKind() {
        I2PAppContext ctx = I2PAppContext.getGlobalContext();
        RatchetTagSet ts = new RatchetTagSet(new HKDF(ctx), null, null, new SessionKey(ROOT),
                                             new SessionKey(DATA), ctx.clock().now(),
                                             0, 0, 8, 16);
        String s = ts.toString();
        assertTrue(s, s.contains("Established Session TagSet"));
        assertFalse("bare abbreviation: " + s, s.contains(" ES "));
        assertFalse("bare abbreviation: " + s, s.contains(" NSR "));
    }

    /**
     * <p>The labelled form puts the caller's label on the key's own line, and
     * the default form keeps the class name. The key is a prefix, so a
     * comparison of three keys costs three short lines, not three lines of
     * 44-character base64.
     */
    @Test
    public void testNextSessionKeyLabel() {
        NextSessionKey key = new NextSessionKey(DATA, 3, false, false);
        String labelled = key.toString("Stored");
        assertTrue(labelled, labelled.startsWith("\n* Stored: "));
        String plain = key.toString();
        assertTrue(plain, plain.startsWith("\n* NextSessionKey: "));
        assertTrue(labelled, labelled.contains("ECIES_X25519"));
        assertTrue(labelled, labelled.contains(key.toBase64().substring(0, 8)));
        assertFalse("whole key printed: " + labelled, labelled.contains(key.toBase64()));
        assertEquals("one continuation line", 1, labelled.chars().filter(c -> c == '\n').count());
        assertTrue("line is " + labelled.length() + " chars", labelled.length() <= 100);
    }

    /**
     * <p>A request or ack carries no key data, and its line says so rather than
     * printing an empty field.
     */
    @Test
    public void testNextSessionKeyWithoutData() {
        NextSessionKey key = new NextSessionKey(3, true, false);
        String labelled = key.toString("Received");
        assertTrue(labelled, labelled.contains("no key data"));
        assertTrue(labelled, labelled.contains("Reverse? true"));
    }

    /**
     * <p>The three-key comparison is one continuation line of prefixes, so the
     * warning that needs it costs two emitted lines, not four, and it names the
     * ID once.
     */
    @Test
    public void testKeyComparisonIsOneLine() {
        NextSessionKey received = new NextSessionKey(DATA, 3, true, false);
        NextSessionKey stored = new NextSessionKey(ROOT, 3, true, false);
        NextSessionKey storedWithData = new NextSessionKey(keyData((byte) 2), 3, true, false);
        String s = NextSessionKey.keyComparison(received, stored, storedWithData);
        assertEquals("one continuation line", 1, s.chars().filter(c -> c == '\n').count());
        assertTrue(s, s.startsWith("\n* Received: ECIES_X25519 "));
        assertEquals("the ID is named once", 1, s.split("ID: ").length - 1);
        assertTrue(s, s.contains("Stored: " + stored.toBase64().substring(0, 8)));
        assertTrue(s, s.contains("Stored with data: " + storedWithData.toBase64().substring(0, 8)));
        assertFalse("whole key printed: " + s, s.contains(received.toBase64()));
        assertTrue("line is " + s.length() + " chars", s.length() <= 100);
    }
}
