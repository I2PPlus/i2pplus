package net.i2p.data;

import static org.junit.Assert.assertArrayEquals;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertTrue;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.IOException;
import java.util.Arrays;

import org.junit.Test;

import net.i2p.I2PException;
import net.i2p.client.I2PClient;
import net.i2p.client.I2PClientFactory;
import net.i2p.client.I2PSessionException;
import net.i2p.crypto.EncType;
import net.i2p.crypto.SigType;

/**
 * <p>What a signed destination's signature covers, and whether the size of a
 * destination is visible where a person or a program can check it.
 * <p>Signing and verifying each built their own 256 + 128 byte block out of
 * {@link PublicKey#KEYSIZE_BYTES} and {@link SigningPublicKey#KEYSIZE_BYTES},
 * copying that many bytes out of each key. A key shorter than the legacy slot -
 * any Ed25519 or ECDSA P256/P384 destination - threw
 * ArrayIndexOutOfBoundsException before a signature was even attempted, and the
 * padding that brings a typed key pair up to the key block was left out of the
 * signed bytes entirely, so a signature made over one destination shape was
 * checked against another.
 * <p>The signed block is now the destination's own key block: the bytes it
 * writes, certificate left off, which is 384 for every crypto type pair a
 * destination can hold.
 *
 * @since 0.9.72+
 */
public class PrivateKeyFileSignedCertTest {

    /** <p>Bytes a destination signs: the two key slots, padding included. */
    private static final int SIGNED_BYTES = PublicKey.KEYSIZE_BYTES + SigningPublicKey.KEYSIZE_BYTES;

    /**
     * <p>Runs the cases. Keyrings come from our own generator and are read back
     * through the file parser, so no router is involved.
     */
    public PrivateKeyFileSignedCertTest() {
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
     * <p>A destination holding typed keys, with the overflow of a signing key
     * longer than its slot stored in the key certificate where the writer puts
     * it.
     *
     * @param etype the encryption type, whose key must fit the 256-byte slot
     * @param stype the signature type
     * @return the destination, with keys, padding and certificate all set
     */
    private static Destination typedDestination(EncType etype, SigType stype) {
        Destination d = new Destination();
        d.setPublicKey(new PublicKey(etype, keyBytes(etype.getPubkeyLen())));
        SigningPublicKey spk = new SigningPublicKey(stype, keyBytes(stype.getPubkeyLen()));
        d.setSigningPublicKey(spk);
        KeyCertificate kcert = new KeyCertificate(stype, etype);
        int overflow = stype.getPubkeyLen() - SigningPublicKey.KEYSIZE_BYTES;
        if (overflow > 0) {
            System.arraycopy(spk.getData(), SigningPublicKey.KEYSIZE_BYTES,
                             kcert.getPayload(), KeyCertificate.HEADER_LENGTH, overflow);
        }
        byte[] padding = new byte[Math.max(0, PublicKey.KEYSIZE_BYTES - etype.getPubkeyLen()) +
                                  Math.max(0, SigningPublicKey.KEYSIZE_BYTES - stype.getPubkeyLen())];
        d.setPadding(padding);
        d.setCertificate(kcert);
        return d;
    }

    /**
     * <p>The bytes a destination writes, certificate included.
     *
     * @param d the destination to serialize
     * @return the bytes it wrote
     * @throws IOException never, a byte array stream does not fail
     * @throws DataFormatException if the destination is not fully set
     */
    private static byte[] written(Destination d) throws IOException, DataFormatException {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        d.writeBytes(out);
        return out.toByteArray();
    }

    /**
     * <p>A keyring for the given signature type, as our own generator writes
     * it: destination, private key, signing private key.
     *
     * @param stype the signature type to generate
     * @return the keyring bytes
     * @throws I2PException if the type is unavailable or keygen fails
     * @throws IOException never, a byte array stream does not fail
     */
    private static byte[] keyring(SigType stype) throws I2PException, IOException {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        I2PClient client = I2PClientFactory.createClient();
        client.createDestination(out, stype);
        return out.toByteArray();
    }

    /**
     * <p>Reads a keyring back the way a {@code .dat} file is read.
     *
     * @param stype the signature type the keyring was generated for
     * @return the key file, with destination and private keys set
     * @throws I2PException if the type is unavailable or keygen fails
     * @throws IOException never, the keyring is a byte array
     * @throws I2PSessionException if the keyring cannot be parsed
     */
    private static PrivateKeyFile keyFile(SigType stype) throws I2PException, IOException, I2PSessionException {
        return new PrivateKeyFile(new ByteArrayInputStream(keyring(stype)));
    }

    /**
     * <p>Every signature type signs the same 384 bytes it would put on the wire
     * under its key block, whatever the width of the key: a P521 signing key
     * contributes its first 128 bytes and the certificate carries the other
     * four, an Ed25519 key contributes 32 and the padding the rest.
     *
     * @throws Exception not expected; every structure here is built fully set
     */
    @Test
    public void theSignedBlockIsTheKeyBlockForEverySignatureType() throws Exception {
        for (SigType stype : SigType.values()) {
            Destination d = typedDestination(EncType.ELGAMAL_2048, stype);
            byte[] signed = PrivateKeyFile.getSignedBytes(d);
            assertEquals(stype + " signed length", SIGNED_BYTES, signed.length);
            byte[] all = written(d);
            assertEquals(stype + " signed length is the wire minus the certificate",
                         all.length - d.getCertificate().size(), signed.length);
            assertArrayEquals(stype + " signed bytes", Arrays.copyOf(all, SIGNED_BYTES), signed);
        }
    }

    /**
     * <p>The legacy block is byte for byte the two keys, so a signature made
     * before this change still verifies: 256 bytes of ElGamal, then 128 of DSA,
     * with nothing between them.
     */
    @Test
    public void aLegacySignedBlockIsTheTwoKeysByteForByte() {
        byte[] pk = keyBytes(PublicKey.KEYSIZE_BYTES);
        byte[] spk = keyBytes(SigningPublicKey.KEYSIZE_BYTES);
        Destination d = new Destination();
        d.setPublicKey(new PublicKey(pk));
        d.setSigningPublicKey(new SigningPublicKey(spk));
        d.setCertificate(Certificate.NULL_CERT);
        byte[] signed = PrivateKeyFile.getSignedBytes(d);
        assertEquals(SIGNED_BYTES, signed.length);
        assertArrayEquals(pk, Arrays.copyOfRange(signed, 0, PublicKey.KEYSIZE_BYTES));
        assertArrayEquals(spk, Arrays.copyOfRange(signed, PublicKey.KEYSIZE_BYTES, SIGNED_BYTES));
    }

    /**
     * <p>An Ed25519 destination can be signed by a DSA one and the signature
     * verifies against the same block. The fixed-size arraycopy used to reach
     * 96 bytes past a 32-byte Ed25519 key, so the CLI died before it signed
     * anything.
     *
     * @throws Exception if keygen or the key file parse fails
     *
     * @throws Exception not expected; every structure here is built fully set
     */
    @Test
    public void anEd25519DestinationIsSignedAndVerified() throws Exception {
        PrivateKeyFile pkf = keyFile(SigType.EdDSA_SHA512_Ed25519);
        PrivateKeyFile signer = keyFile(SigType.DSA_SHA1);
        Certificate c = pkf.setSignedCert(signer);
        assertNotNull("no signed certificate", c);
        assertEquals(Certificate.CERTIFICATE_TYPE_SIGNED, c.getCertificateType());
        byte[] payload = c.getPayload();
        assertEquals(Hash.HASH_LENGTH + Signature.SIGNATURE_BYTES, payload.length);
        byte[] sig = Arrays.copyOf(payload, Signature.SIGNATURE_BYTES);
        Destination signed = pkf.getDestination();
        assertEquals(SIGNED_BYTES, PrivateKeyFile.getSignedBytes(signed).length);
        Signature signature = new Signature();
        signature.setData(sig);
        assertTrue("signature does not verify",
                   PrivateKeyFile.checkSignature(signature, PrivateKeyFile.getSignedBytes(signed),
                                                 signer.getDestination().getSigningPublicKey()));
    }

    /**
     * <p>Changing a destination's certificate type keeps the padding, because
     * the padding is part of the key block: an Ed25519 destination switched to
     * a hidden certificate is still 387 bytes and still parses back, rather
     * than 291 bytes the reader runs off the end of.
     *
     * @throws Exception if keygen or the key file parse fails
     *
     * @throws Exception not expected; every structure here is built fully set
     */
    @Test
    public void aCertTypeChangeKeepsThePadding() throws Exception {
        PrivateKeyFile pkf = keyFile(SigType.EdDSA_SHA512_Ed25519);
        Destination before = pkf.getDestination();
        assertEquals(391, before.size());
        pkf.setCertType(Certificate.CERTIFICATE_TYPE_HIDDEN);
        Destination after = pkf.getDestination();
        assertEquals(387, after.size());
        assertEquals(387, written(after).length);
        Destination back = Destination.create(new ByteArrayInputStream(written(after)));
        assertEquals(387, back.size());
        assertEquals(before.getSigningPublicKey(), after.getSigningPublicKey());
    }

    /**
     * <p>The key file prints the destination's serialized size beside it, so a
     * reported size can be checked against the base64 that follows it. A P521
     * destination is 395 bytes, and the size claimed for it used to be 391.
     *
     * @throws Exception if keygen or the key file parse fails
     *
     * @throws Exception not expected; every structure here is built fully set
     */
    @Test
    public void theSizeIsReportedWithTheDestination() throws Exception {
        PrivateKeyFile pkf = keyFile(SigType.ECDSA_SHA512_P521);
        Destination d = pkf.getDestination();
        assertEquals(395, d.size());
        String s = pkf.toString();
        assertTrue("[" + s.substring(0, Math.min(s.length(), 200)) + "]", s.contains("\nSize       : 395 bytes"));
        byte[] decoded = Base64.decode(d.toBase64());
        assertEquals(395, decoded.length);
        PrivateKeyFile legacy = keyFile(SigType.DSA_SHA1);
        assertTrue(legacy.toString().contains("\nSize       : 387 bytes"));
    }

    /**
     * <p>A key file written for a router identity prints that identity's size
     * too, since the same line serves both.
     *
     * @throws Exception not expected; every structure here is built fully set
     */
    @Test
    public void aRouterIdentityKeyFileReportsItsSize() throws Exception {
        PrivateKeyFile pkf = keyFile(SigType.RSA_SHA256_2048);
        Destination d = pkf.getDestination();
        assertEquals(519, d.size());
        assertTrue(pkf.toString().contains("\nSize       : 519 bytes"));
    }

    /**
     * <p>Changing the signature type of a destination built with a typed
     * encryption key - one generated elsewhere, or a router-style key file -
     * keeps that key's shape. The new certificate names the encryption type
     * that is actually there, not ElGamal, and the padding fills what is left
     * of both key slots, so the destination is still 391 bytes and parses back.
     * The old code wrote a certificate claiming ElGamal and padded only the
     * signing slot, leaving the key block 224 bytes short of what the reader
     * reads.
     *
     * @throws Exception not expected; every structure here is built fully set
     */
    @Test
    public void aCertChangeKeepsATypedEncryptionKey() throws Exception {
        Destination orig = typedDestination(EncType.ECIES_X25519, SigType.DSA_SHA1);
        // never opened - setKeyCert works on the destination held in memory
        PrivateKeyFile pkf = new PrivateKeyFile(new File("unused.dat"), orig,
                new PrivateKey(EncType.ECIES_X25519, keyBytes(32)),
                new SigningPrivateKey(SigType.DSA_SHA1, keyBytes(20)));
        Certificate c = pkf.setKeyCert(SigType.EdDSA_SHA512_Ed25519);
        assertEquals(EncType.ECIES_X25519, c.toKeyCertificate().getEncType());
        Destination d = pkf.getDestination();
        assertEquals(320, d.getPadding().length);
        assertEquals(391, d.size());
        assertEquals(391, written(d).length);
        Destination back = Destination.create(new ByteArrayInputStream(written(d)));
        assertEquals(391, back.size());
        assertEquals(orig.getPublicKey(), back.getPublicKey());
        // a signing key wider than its slot leaves nothing of that slot, and
        // the encryption slot is still padded out in full
        c = pkf.setKeyCert(SigType.ECDSA_SHA512_P521);
        assertEquals(EncType.ECIES_X25519, c.toKeyCertificate().getEncType());
        d = pkf.getDestination();
        assertEquals(224, d.getPadding().length);
        assertEquals(395, d.size());
        assertEquals(395, written(d).length);
        assertEquals(395, Destination.create(new ByteArrayInputStream(written(d))).size());
    }

    /**
     * <p>Our own ElGamal destinations are unaffected by that fix: the
     * certificate still names ElGamal, the padding is still only what the
     * signing key leaves of its 128-byte slot, and the destination is the size
     * it has always been.
     *
     * @throws Exception not expected; every structure here is built fully set
     */
    @Test
    public void aCertChangeOnAnElGamalDestinationIsUnchanged() throws Exception {
        Destination orig = typedDestination(EncType.ELGAMAL_2048, SigType.DSA_SHA1);
        PrivateKeyFile pkf = new PrivateKeyFile(new File("unused.dat"), orig,
                new PrivateKey(keyBytes(PublicKey.KEYSIZE_BYTES)),
                new SigningPrivateKey(SigType.DSA_SHA1, keyBytes(20)));
        Certificate c = pkf.setKeyCert(SigType.EdDSA_SHA512_Ed25519);
        assertEquals(EncType.ELGAMAL_2048, c.toKeyCertificate().getEncType());
        Destination d = pkf.getDestination();
        assertEquals(96, d.getPadding().length);
        assertEquals(391, d.size());
        assertEquals(391, written(d).length);
        c = pkf.setKeyCert(SigType.ECDSA_SHA512_P521);
        d = pkf.getDestination();
        byte[] pad = d.getPadding();
        // both slots are full, so there is no padding to hold at all
        assertEquals(0, pad == null ? 0 : pad.length);
        assertEquals(395, d.size());
        assertEquals(395, written(d).length);
        assertEquals(395, Destination.create(new ByteArrayInputStream(written(d))).size());
    }
}
