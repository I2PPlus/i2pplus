package net.i2p.sam.client;

import static org.junit.Assert.assertEquals;

import java.security.SecureRandom;

import org.junit.Test;

import net.i2p.crypto.KeyGenerator;
import net.i2p.crypto.SigType;
import net.i2p.data.Destination;
import net.i2p.data.KeyCertificate;
import net.i2p.data.PublicKey;
import net.i2p.data.SigningPublicKey;
import net.i2p.data.SimpleDataStructure;

/**
 * <p>Pins how the two SAM client tools name a destination the bridge reported. The
 * console log links a bracketed eight-character base32 string to that destination and
 * reads a bracketed six-character base64 string as a router instead, so a prefix of the
 * address text the SAM server reported is dead text in the log viewer, and the whole
 * address - some 450 characters of it - buries the row it sits on.
 *
 * @since 0.9.72+
 */
public class ClientDestinationLabelTest {

    /** <p>Bytes for the key fields a destination has to carry before it can be hashed.</p> */
    private static final SecureRandom RANDOM = new SecureRandom();

    /**
     * <p>One instance per test method, as JUnit builds a fresh test object for each
     * one; the helper is static and carries nothing.
     */
    public ClientDestinationLabelTest() {}

    /**
     * <p>A destination carrying the key material a live one has, so that its hash
     * exists and it survives the base64 round trip the SAM stream uses.
     *
     * @return a destination that round-trips through {@link Destination#create}
     * @throws Exception if the keys cannot be generated
     */
    private static Destination destination() throws Exception {
        KeyGenerator kg = KeyGenerator.getInstance();
        SimpleDataStructure[] signing = kg.generateSigningKeys(SigType.EdDSA_SHA512_Ed25519);
        SigningPublicKey spk = (SigningPublicKey) signing[0];
        Destination dest = new Destination();
        // a full-size encryption key: the certificate declares the legacy wire
        // format, so a short ECIES key cannot be read back from base64
        byte[] pk = new byte[PublicKey.KEYSIZE_BYTES];
        RANDOM.nextBytes(pk);
        dest.setPublicKey(new PublicKey(pk));
        dest.setSigningPublicKey(spk);
        byte[] pad = new byte[128 - spk.getType().getPubkeyLen()];
        RANDOM.nextBytes(pad);
        dest.setPadding(pad);
        dest.setCertificate(new KeyCertificate(spk));
        return dest;
    }

    /**
     * <p>A destination the SAM server reported is named by the first eight characters
     * of its base32 hash, in brackets - the same characters its {@code .b32.i2p}
     * address starts with, and the only form the console log links.
     *
     * @throws Exception if the destination's keys cannot be generated
     */
    @Test
    public void aDestinationIsItsShortBase32Hash() throws Exception {
        Destination dest = destination();
        String label = SAMClientLog.destinationLabel(dest.toBase64());
        assertEquals(10, label.length());
        assertEquals('[', label.charAt(0));
        assertEquals(']', label.charAt(label.length() - 1));
        assertEquals(dest.calculateHash().toBase32().substring(0, 8), label.substring(1, 9));
    }

    /**
     * <p>A name that is not a destination - the placeholder this tool uses for a fake
     * session, a base32 address, an empty string, nothing at all - gets one bracketed
     * word, so the row never reads as a missing value and never points at a
     * destination it is not about.
     */
    @Test
    public void aNameThatIsNotADestinationHasNoHash() {
        assertEquals("[unknown]", SAMClientLog.destinationLabel("FAKEFROM"));
        assertEquals("[unknown]", SAMClientLog.destinationLabel("abcdefghijklmnopqrstuvwxyz234567.b32.i2p"));
        assertEquals("[unknown]", SAMClientLog.destinationLabel(""));
        assertEquals("[unknown]", SAMClientLog.destinationLabel(null));
    }
}
