package net.i2p.data;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import org.junit.Test;

import net.i2p.crypto.EncType;

/**
 * <p>How a public key renders itself, which is how it reaches every log line that
 * names a recipient.
 *
 * <p>The type bracket was opened in the ternary and closed again by the append
 * after it, so a key with a known type printed {@code [ECIES_X25519]] ->} - a
 * doubled close that the console linkifier reads as a broken hash link, and the
 * form every garlic-config line carried. The unknown-type branch closed it once,
 * so the two branches disagreed with each other.
 *
 * @since 0.9.72+
 */
public class PublicKeyToStringTest {

    /**
     * <p>Runs the cases. The rendering under test is a method on a value built
     * here, so nothing router-shaped is needed.
     */
    public PublicKeyToStringTest() {
    }

    /**
     * <p>A key of a known type: the type name, then the key itself, with the type
     * bracket closed exactly once.
     */
    @Test
    public void aKnownTypeIsBracketedOnce() {
        byte[] data = new byte[32];
        for (int i = 0; i < data.length; i++) {data[i] = (byte) i;}
        PublicKey key = new PublicKey(EncType.parseEncType("ECIES_X25519"), data);
        String s = key.toString();
        int arrow = s.indexOf(" -> ");
        assertTrue(s, arrow > 0);
        String head = s.substring(0, arrow);
        assertEquals("[ECIES_X25519]", head);
        assertFalse(s, s.contains("]]"));
    }

    /**
     * <p>A key short enough to show is shown in full, bracketed as one value after
     * the arrow.
     */
    @Test
    public void aShortKeyIsShownAsBase64() {
        byte[] data = new byte[32];
        PublicKey key = new PublicKey(EncType.parseEncType("ECIES_X25519"), data);
        String s = key.toString();
        assertTrue(s, s.startsWith("[ECIES_X25519] -> ["));
        assertTrue(s, s.endsWith("]"));
    }

    /**
     * <p>A key too long to print is sized rather than dumped, and the size carries
     * its unit.
     */
    @Test
    public void aLongKeyIsSizedNotDumped() {
        byte[] data = new byte[256];
        PublicKey key = new PublicKey(EncType.parseEncType("ELGAMAL_2048"), data);
        String s = key.toString();
        assertTrue(s, s.startsWith("[ELGAMAL_2048] -> "));
        assertTrue(s, s.endsWith("Size: 256 bytes"));
    }

    /**
     * <p>An unrecognised encryption type is named with its code, and its bracket is
     * closed once - the branch that the known-type branch used to get wrong.
     */
    @Test
    public void anUnknownTypeCarriesItsCode() {
        byte[] data = new byte[40];
        PublicKey key = new PublicKey(42, data);
        String s = key.toString();
        assertTrue(s, s.startsWith("[Unknown type: 42] -> "));
        assertFalse(s, s.contains("]]"));
    }
}
