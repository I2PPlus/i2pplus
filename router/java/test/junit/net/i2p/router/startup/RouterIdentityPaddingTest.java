package net.i2p.router.startup;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertTrue;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;

import org.junit.Test;

import net.i2p.crypto.EncType;
import net.i2p.crypto.SigType;
import net.i2p.data.KeyCertificate;
import net.i2p.data.PublicKey;
import net.i2p.data.SigningPublicKey;
import net.i2p.data.router.RouterIdentity;

/**
 * <p>How much padding a router identity gets, and whether the identity written
 * with it can be read back.
 * <p>The padding brings a typed key pair up to the two key slots of the wire
 * format, 256 bytes for the encryption key and 128 for the signing key. The
 * length was computed by subtracting each key's length from its slot, so a
 * signing key wider than its slot - ECDSA P521 at 132 bytes, RSA at 256 and up
 * - subtracted a negative and shortened the padding by the overflow. A router
 * with a post-quantum encryption key and a P521 or RSA signing key wrote an
 * identity four or more bytes shorter than the reader expects, and its own
 * router.info then parsed back with the keys out of place.
 *
 * @since 0.9.72+
 */
public class RouterIdentityPaddingTest {

    /**
     * <p>Runs the cases. The padding length is a static calculation and the
     * round trip is bytes in and bytes out, so no router is needed.
     */
    public RouterIdentityPaddingTest() {
    }

    /**
     * <p>A repeating 32-byte block, the form identity generation uses so that a
     * long padding compresses down to it.
     *
     * @param len the length in bytes
     * @return len bytes of one 32-byte block, repeated as many times as needed
     */
    private static byte[] padding(int len) {
        byte[] rv = new byte[len];
        for (int i = 0; i < len; i++) {rv[i] = (byte) (0x5a ^ (i & 31));}
        return rv;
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
     * <p>An identity holding typed keys of the given pair, padded by the length
     * under test, with the overflow of a wide signing key in the certificate
     * where the writer puts it.
     *
     * @param etype the encryption type
     * @param stype the signature type
     * @return the identity, ready to write
     */
    private static RouterIdentity identity(EncType etype, SigType stype) {
        PublicKey pk = new PublicKey(etype, keyBytes(etype.getPubkeyLen()));
        SigningPublicKey spk = new SigningPublicKey(stype, keyBytes(stype.getPubkeyLen()));
        KeyCertificate kcert = new KeyCertificate(stype, etype);
        int overflow = stype.getPubkeyLen() - SigningPublicKey.KEYSIZE_BYTES;
        if (overflow > 0) {
            System.arraycopy(spk.getData(), SigningPublicKey.KEYSIZE_BYTES,
                             kcert.getPayload(), KeyCertificate.HEADER_LENGTH, overflow);
        }
        RouterIdentity ident = new RouterIdentity();
        ident.setCertificate(kcert);
        ident.setPublicKey(pk);
        ident.setSigningPublicKey(spk);
        int padLen = CreateRouterInfoJob.getPaddingLength(pk, spk);
        if (padLen > 0) {ident.setPadding(padding(padLen));}
        return ident;
    }

    /**
     * <p>Each key slot contributes only what its key leaves of it, never less
     * than nothing: EC P256 leaves 192 of the encryption slot, X25519 and the
     * ML-KEM hybrids leave 224, Ed25519 leaves 96 of the signing slot, and a
     * signing key at or above 128 bytes leaves none.
     */
    @Test
    public void eachSlotContributesOnlyWhatItsKeyLeaves() {
        for (EncType etype : EncType.values()) {
            if (etype.getPubkeyLen() > PublicKey.KEYSIZE_BYTES) {continue;}
            for (SigType stype : SigType.values()) {
                String what = etype + " / " + stype;
                PublicKey pk = new PublicKey(etype, keyBytes(etype.getPubkeyLen()));
                SigningPublicKey spk = new SigningPublicKey(stype, keyBytes(stype.getPubkeyLen()));
                int expected = Math.max(0, PublicKey.KEYSIZE_BYTES - etype.getPubkeyLen()) +
                               Math.max(0, SigningPublicKey.KEYSIZE_BYTES - stype.getPubkeyLen());
                assertEquals(what, expected, CreateRouterInfoJob.getPaddingLength(pk, spk));
            }
        }
    }

    /**
     * <p>A P521 signing key is four bytes wider than its slot, so it leaves no
     * padding rather than negative padding: an X25519 encryption key paired
     * with it needs the full 224 bytes of the encryption slot, and used to get
     * 220.
     */
    @Test
    public void aSigningKeyWiderThanItsSlotLeavesNoPadding() {
        PublicKey pk = new PublicKey(EncType.ECIES_X25519, keyBytes(32));
        SigningPublicKey spk = new SigningPublicKey(SigType.ECDSA_SHA512_P521, keyBytes(132));
        assertEquals(224, CreateRouterInfoJob.getPaddingLength(pk, spk));
        SigningPublicKey rsa = new SigningPublicKey(SigType.RSA_SHA256_2048, keyBytes(256));
        assertEquals(224, CreateRouterInfoJob.getPaddingLength(pk, rsa));
        assertEquals(0, CreateRouterInfoJob.getPaddingLength(new PublicKey(keyBytes(256)),
                                                             new SigningPublicKey(keyBytes(128))));
    }

    /**
     * <p>An identity padded this way writes exactly the bytes it claims and
     * reads back with its keys and its padding intact, for every crypto pair the
     * wire can carry. The short padding of the old calculation made the reader
     * run off the end of the key block and take the certificate as key data.
     *
     * @throws Exception not expected; every identity here is built fully set
     */
    @Test
    public void anIdentityPaddedThisWayReadsBack() throws Exception {
        for (EncType etype : EncType.values()) {
            if (etype.getPubkeyLen() > PublicKey.KEYSIZE_BYTES) {continue;}
            for (SigType stype : SigType.values()) {
                String what = etype + " / " + stype;
                RouterIdentity ident = identity(etype, stype);
                ByteArrayOutputStream out = new ByteArrayOutputStream();
                ident.writeBytes(out);
                byte[] wire = out.toByteArray();
                assertEquals(what, ident.size(), wire.length);
                RouterIdentity in = new RouterIdentity();
                in.readBytes(new ByteArrayInputStream(wire));
                assertEquals(what + " encryption key", ident.getPublicKey(), in.getPublicKey());
                assertEquals(what + " signing key", ident.getSigningPublicKey(), in.getSigningPublicKey());
                assertEquals(what + " certificate", ident.getCertificate(), in.getCertificate());
                byte[] pad = ident.getPadding();
                byte[] padIn = in.getPadding();
                assertEquals(what + " padding length", pad == null ? 0 : pad.length,
                             padIn == null ? 0 : padIn.length);
                assertEquals(what + " hash", ident.getHash(), in.getHash());
            }
        }
    }
}
