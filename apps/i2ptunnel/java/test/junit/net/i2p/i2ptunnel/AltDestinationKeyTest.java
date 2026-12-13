package net.i2p.i2ptunnel;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNotNull;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;

import org.junit.Test;

import net.i2p.crypto.EncType;
import net.i2p.crypto.SigType;
import net.i2p.data.Destination;
import net.i2p.data.PublicKey;
import net.i2p.data.SigningPublicKey;

/**
 * <p>The destination an alternate private key file is written for, sized the
 * way it is written.
 * <p>The alternate-key path assumed an ElGamal encryption key: it wrote a key
 * certificate naming crypto type 0 and padded only what the signing key left of
 * its 128-byte slot. For a destination generated elsewhere with a typed
 * encryption key - X25519 leaves 224 bytes of its slot - the padding was 224
 * bytes short of the key block, so the destination we wrote was 167 bytes and
 * our own parser ran off the end of it reading the 256-byte key the certificate
 * had promised.
 *
 * @since 0.9.72+
 */
public class AltDestinationKeyTest {

    /**
     * <p>Runs the cases. The destination is built by a static calculation from
     * two public keys, so no tunnel or router context is involved.
     */
    public AltDestinationKeyTest() {
    }

    /**
     * <p>Deterministic key bytes.
     *
     * @param len the length in bytes
     * @return the key data, filled with a counting pattern
     */
    private static byte[] keyBytes(int len) {
        byte[] rv = new byte[len];
        for (int i = 0; i < len; i++) {rv[i] = (byte) (i & 0xff);}
        return rv;
    }

    /**
     * <p>The bytes a destination writes, certificate included.
     *
     * @param d the destination to serialize
     * @return the bytes it wrote
     * @throws Exception not expected; the stream is a byte array
     */
    private static byte[] written(Destination d) throws Exception {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        d.writeBytes(out);
        return out.toByteArray();
    }

    /**
     * <p>Every encryption and signature pair fills both key slots, so the
     * destination is the 384-byte key block plus its certificate, and the
     * certificate names the encryption type of the key it was given rather
     * than ElGamal.
     *
     * @throws Exception not expected; every destination here is built fully set
     */
    @Test
    public void everyPairFillsBothKeySlots() throws Exception {
        for (EncType etype : EncType.values()) {
            if (etype.getPubkeyLen() > PublicKey.KEYSIZE_BYTES) {continue;}
            PublicKey pub = new PublicKey(etype, keyBytes(etype.getPubkeyLen()));
            for (SigType stype : SigType.values()) {
                String what = etype + " / " + stype;
                SigningPublicKey spk = new SigningPublicKey(stype, keyBytes(stype.getPubkeyLen()));
                Destination d = TunnelController.createAltDestination(pub, spk);
                int padLen = Math.max(0, PublicKey.KEYSIZE_BYTES - etype.getPubkeyLen()) +
                             Math.max(0, SigningPublicKey.KEYSIZE_BYTES - stype.getPubkeyLen());
                byte[] pad = d.getPadding();
                assertEquals(what + " padding", padLen, pad == null ? 0 : pad.length);
                assertEquals(what + " cert enc type", etype, d.getCertificate().toKeyCertificate().getEncType());
                assertEquals(what + " size", written(d).length, d.size());
                assertEquals(what + " parse back", d.size(),
                             Destination.create(new ByteArrayInputStream(written(d))).size());
            }
        }
    }

    /**
     * <p>An ElGamal destination - what we generate ourselves - is unaffected:
     * the certificate still names ElGamal, the padding is still only what the
     * signing key leaves of its slot, and the destination is the size it has
     * always been.
     *
     * @throws Exception not expected; every destination here is built fully set
     */
    @Test
    public void anElGamalDestinationIsUnchanged() throws Exception {
        PublicKey pub = new PublicKey(keyBytes(PublicKey.KEYSIZE_BYTES));
        Destination ed = TunnelController.createAltDestination(pub,
                new SigningPublicKey(SigType.EdDSA_SHA512_Ed25519, keyBytes(32)));
        assertEquals(96, ed.getPadding().length);
        assertEquals(391, ed.size());
        assertEquals(391, written(ed).length);
        Destination p521 = TunnelController.createAltDestination(pub,
                new SigningPublicKey(SigType.ECDSA_SHA512_P521, keyBytes(132)));
        byte[] pad = p521.getPadding();
        assertEquals(0, pad == null ? 0 : pad.length);
        assertEquals(395, p521.size());
        assertEquals(395, written(p521).length);
    }

    /**
     * <p>A typed encryption key keeps its shape through the alternate-key path:
     * an X25519 destination is 391 bytes with the full 320 bytes of padding,
     * not 167 bytes the reader cannot parse.
     *
     * @throws Exception not expected; every destination here is built fully set
     */
    @Test
    public void aTypedEncryptionKeyKeepsItsShape() throws Exception {
        PublicKey pub = new PublicKey(EncType.ECIES_X25519, keyBytes(32));
        Destination d = TunnelController.createAltDestination(pub,
                new SigningPublicKey(SigType.EdDSA_SHA512_Ed25519, keyBytes(32)));
        assertEquals(EncType.ECIES_X25519, d.getCertificate().toKeyCertificate().getEncType());
        assertEquals(320, d.getPadding().length);
        assertEquals(391, d.size());
        assertEquals(391, written(d).length);
        Destination back = Destination.create(new ByteArrayInputStream(written(d)));
        assertEquals(391, back.size());
        assertEquals(pub, back.getPublicKey());
        assertNotNull(back.getSigningPublicKey());
    }

    /**
     * <p>An encryption type the certificate cannot name - a key whose type is
     * unknown, so there is no code to put in the two certificate bytes - stays
     * ElGamal, as the one-argument certificate writes it, and still fills the
     * key block.
     *
     * @throws Exception not expected; every destination here is built fully set
     */
    @Test
    public void anUnknownEncryptionTypeStaysElGamal() throws Exception {
        PublicKey pub = new PublicKey(null, keyBytes(PublicKey.KEYSIZE_BYTES));
        Destination d = TunnelController.createAltDestination(pub,
                new SigningPublicKey(SigType.EdDSA_SHA512_Ed25519, keyBytes(32)));
        assertEquals(EncType.ELGAMAL_2048, d.getCertificate().toKeyCertificate().getEncType());
        assertEquals(96, d.getPadding().length);
        assertEquals(391, d.size());
        assertEquals(391, written(d).length);
    }
}
