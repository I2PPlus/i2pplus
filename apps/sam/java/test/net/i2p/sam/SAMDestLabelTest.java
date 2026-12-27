package net.i2p.sam;

import static org.junit.Assert.*;

import java.io.ByteArrayOutputStream;

import org.junit.Test;

import net.i2p.crypto.SigType;
import net.i2p.data.Base64;
import net.i2p.data.Destination;

/**
 * <p>Pins how a destination is written in a SAM log line. The console log turns
 * a bracketed eight-character base32 string into a link to that destination, and
 * reads a bracketed six-character base64 string as a router instead, so a
 * destination named any other way is either dead text in the log viewer or a link
 * to the wrong kind of object.
 *
 * @since 0.9.72+
 */
public class SAMDestLabelTest {

    /**
     * <p>One instance per test method, as JUnit builds a fresh test object for
     * each one; the helper is static and carries nothing.
     */
    public SAMDestLabelTest() {}

    /**
     * <p>A destination is named by the first eight characters of its base32 hash,
     * in brackets - the same characters its .b32.i2p address starts with.
     */
    @Test
    public void aDestinationIsItsShortBase32Hash() throws Exception {
        ByteArrayOutputStream priv = new ByteArrayOutputStream(663);
        ByteArrayOutputStream pub = new ByteArrayOutputStream(391);
        SAMUtils.genRandomKey(priv, pub, SigType.DSA_SHA1);
        Destination dest = new Destination(Base64.encode(pub.toByteArray()));
        String label = SAMUtils.destLabel(dest);
        assertEquals(10, label.length());
        assertEquals('[', label.charAt(0));
        assertEquals(']', label.charAt(label.length() - 1));
        String hash = dest.calculateHash().toBase32();
        assertEquals(hash.substring(0, 8), label.substring(1, label.length() - 1));
    }

    /**
     * <p>A destination with no hash to name it by still gets a bracketed value, so
     * the row never reads as a missing value or points at a different destination.
     */
    @Test
    public void anUnusableDestinationStillHasALabel() {
        assertEquals(SAMUtils.DEST_LABEL_UNKNOWN, SAMUtils.destLabel(null));
        assertEquals(SAMUtils.DEST_LABEL_UNKNOWN, SAMUtils.destLabel(new Destination()));
    }
}
