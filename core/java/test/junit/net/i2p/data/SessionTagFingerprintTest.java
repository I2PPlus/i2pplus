package net.i2p.data;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import org.junit.Test;

/**
 * <p>How a session tag is named in a log line. Its toString() base64s all 32
 * bytes, so every line that mentioned a tag carried the whole tag - 44
 * characters in the middle of a message a reader is trying to scan - and the
 * shorter bracketed form the routers used before was a fake link: the console
 * log viewer turns any bracketed eight characters into a lease-set link, and a
 * session tag is not a lease set.
 *
 * @since 0.9.72+
 */
public class SessionTagFingerprintTest {

    /**
     * <p>Runs the cases. The tag under test is built from fixed bytes, so the
     * expected fingerprint is fixed.
     */
    public SessionTagFingerprintTest() {
    }

    /**
     * <p>Builds a tag whose bytes are a pattern, so its Base 64 is predictable.
     *
     * @return a tag over {@link SessionTag#BYTE_LENGTH} bytes, non-null
     */
    private static SessionTag makeTag() {
        byte[] data = new byte[SessionTag.BYTE_LENGTH];
        for (int i = 0; i < data.length; i++) {data[i] = (byte) (i * 7 + 1);}
        return new SessionTag(data);
    }

    /**
     * <p>The fingerprint is eight characters of the tag's Base 64 - enough to match
     * one tag across lines - and never the whole 44-character tag.
     */
    @Test
    public void theFingerprintIsEightCharactersOfTheBase64() {
        SessionTag tag = makeTag();
        String whole = Base64.encode(tag.getData());
        assertEquals(44, whole.length());
        String fp = tag.fingerprint();
        assertEquals(8, fp.length());
        assertTrue(whole, whole.startsWith(fp));
        assertFalse(fp, fp.contains(whole));
    }

    /**
     * <p>No brackets: the console log viewer parses a bracketed eight characters as
     * a lease set and links it, so a bracketed tag fingerprint is a link to a
     * destination that does not exist.
     */
    @Test
    public void theFingerprintCarriesNoBrackets() {
        String fp = makeTag().fingerprint();
        assertFalse(fp, fp.contains("["));
        assertFalse(fp, fp.contains("]"));
    }

    /**
     * <p>Two tags that differ in the last byte still get different fingerprints -
     * the Base 64 of the leading bytes is what varies, so the prefix separates
     * tags built by different peers.
     */
    @Test
    public void differentTagsGetDifferentFingerprints() {
        byte[] one = new byte[SessionTag.BYTE_LENGTH];
        byte[] two = new byte[SessionTag.BYTE_LENGTH];
        one[0] = 1;
        two[1] = 1;
        String fp1 = new SessionTag(one).fingerprint();
        String fp2 = new SessionTag(two).fingerprint();
        assertFalse(fp1 + " == " + fp2, fp1.equals(fp2));
    }

    /**
     * <p>The same tag always names itself the same way, so a reader can grep for
     * one tag across a session's lines.
     */
    @Test
    public void theFingerprintIsStable() {
        byte[] data = new byte[SessionTag.BYTE_LENGTH];
        for (int i = 0; i < data.length; i++) {data[i] = (byte) i;}
        assertEquals(new SessionTag(data).fingerprint(), new SessionTag(data).fingerprint());
    }
}
