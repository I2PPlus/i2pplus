package net.i2p.data;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.fail;

import org.junit.Test;

import net.i2p.crypto.EncType;
import net.i2p.crypto.SigType;

/**
 * <p>How long a key certificate has to be for the signing type it names.
 *
 * <p>The certificate is a four-byte header - the signing type, then the encryption
 * type - and a signing type whose public key runs longer than 128 bytes stores the
 * difference after that header. A certificate that stopped short of the difference used
 * to be accepted here, and the shortfall surfaced later as an index error in some other
 * reader, or as a key that parsed short and never verified - after the destination
 * carrying it had been published and stored in the netdb.
 *
 * @since 0.9.72+
 */
public class KeyCertificateLengthTest {

    /** <p>The header: two bytes of signing type, two of encryption type. */
    private static final int HEADER = KeyCertificate.HEADER_LENGTH;

    /**
     * <p>Builds nothing - a key certificate is built from the bytes a peer sends.
     */
    public KeyCertificateLengthTest() {
    }

    /**
     * <p>A signing type with a public key of 128 bytes or fewer stores nothing after
     * the header, so a header-only certificate is the whole of it.
     */
    @Test
    public void aShortKeyNeedsNoExtraBytes() throws DataFormatException {
        assertEquals(32, SigType.EdDSA_SHA512_Ed25519.getPubkeyLen());
        new KeyCertificate(cert(SigType.EdDSA_SHA512_Ed25519, EncType.ECIES_X25519, 0));
    }

    /**
     * <p>P-521's public key is 132 bytes, four more than the 128 the header assumes, so
     * those four bytes are part of the certificate: without them it is not a P-521
     * certificate, however well-formed the header is.
     */
    @Test
    public void aP521CertificateMustCarryFourExtraBytes() throws DataFormatException {
        assertEquals(132, SigType.ECDSA_SHA512_P521.getPubkeyLen());
        new KeyCertificate(cert(SigType.ECDSA_SHA512_P521, EncType.ECIES_X25519, 4));
        try {
            new KeyCertificate(cert(SigType.ECDSA_SHA512_P521, EncType.ECIES_X25519, 0));
            fail("P-521 certificate with no extra bytes accepted");
        } catch (DataFormatException expected) {
        }
    }

    /**
     * <p>RSA-2048 is the other end of the same rule - a 256-byte public key, 128 of
     * them after the header. A header-only certificate for it is 128 bytes short, and
     * that is the difference between a destination that fails to parse and one that
     * parses and then fails to verify.
     */
    @Test
    public void anRsa2048CertificateMustCarry128ExtraBytes() throws DataFormatException {
        assertEquals(256, SigType.RSA_SHA256_2048.getPubkeyLen());
        new KeyCertificate(cert(SigType.RSA_SHA256_2048, EncType.ECIES_X25519, 128));
        try {
            new KeyCertificate(cert(SigType.RSA_SHA256_2048, EncType.ECIES_X25519, 127));
            fail("RSA-2048 certificate one byte short accepted");
        } catch (DataFormatException expected) {
        }
    }

    /**
     * <p>An unknown signing type cannot be length-checked - there is no key length to
     * check against - so it is left for the destination parser to reject on the type.
     */
    @Test
    public void anUnknownSigningTypeIsNotLengthChecked() throws DataFormatException {
        byte[] payload = new byte[HEADER];
        payload[0] = (byte) 0x0f;
        payload[1] = (byte) 0xfa;
        KeyCertificate kc = new KeyCertificate(payload);
        assertNull(kc.getSigType());
    }

    /**
     * <p>The checks already in place stay: a payload that cannot even hold the header is
     * rejected, and a null payload is still allowed, because a destination may legitimately
     * carry no key certificate at all.
     *
     * @throws DataFormatException if the null payload is refused
     */
    @Test
    public void theExistingRulesStillHold() throws DataFormatException {
        try {
            new KeyCertificate(new byte[HEADER - 1]);
            fail("header shorter than the header accepted");
        } catch (DataFormatException expected) {
        }
        new KeyCertificate((byte[]) null);
    }

    /**
     * <p>Builds the bytes of a key certificate for a signing and encryption type.
     *
     * @param sig the signing type named in the first two bytes
     * @param enc the encryption type named in the second two
     * @param extra number of key bytes to follow the header
     * @return the certificate as the wire carries it
     */
    private static byte[] cert(SigType sig, EncType enc, int extra) {
        byte[] payload = new byte[HEADER + extra];
        payload[0] = (byte) (sig.getCode() >> 8);
        payload[1] = (byte) sig.getCode();
        payload[2] = (byte) (enc.getCode() >> 8);
        payload[3] = (byte) enc.getCode();
        return payload;
    }
}
