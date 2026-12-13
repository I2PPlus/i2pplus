package net.i2p.data;

import static org.junit.Assert.assertArrayEquals;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertTrue;
import static org.junit.Assert.fail;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.util.Arrays;
import java.util.EnumMap;
import java.util.Map;

import org.junit.Test;

import net.i2p.client.I2PClient;
import net.i2p.client.I2PClientFactory;
import net.i2p.crypto.EncType;
import net.i2p.crypto.SHA256Generator;
import net.i2p.crypto.SigType;

/**
 * <p>How many bytes a destination is, and whether that number matches the bytes
 * actually written.
 * <p>Every caller that reserves space before writing asks for {@link
 * Destination#size()}: the I2CP {@code DestReplyMessage} and {@code
 * HostReplyMessage} buffers, the streaming packet's FROM option and signature
 * offset, and the buffer the identity hash is taken over. The size was built
 * from the legacy key slots - 256 bytes of ElGamal plus 128 of DSA - and a key
 * certificate of 7 bytes, so a P521 destination claimed 391 for the 395 it
 * wrote and an RSA-2048 destination claimed 391 for 519. The same 256/128
 * assumption in the {@code Destination} constructor then refused to read back
 * what our own key generator had just written, with "Bad total length 388".
 * <p>A signing key longer than its 128-byte slot keeps its first 128 bytes in
 * the slot and the remainder in the key certificate payload, so the certificate
 * is 7 bytes plus the overflow: P521 132 (4 over), RSA-2048 256 (128), RSA-3072
 * 384 (256), RSA-4096 512 (384). A key shorter than its slot is padded up to it
 * instead. Either way the key block is 384 bytes, so the destination is 387
 * with a null certificate and 391 plus the overflow with a key certificate.
 *
 * @since 0.9.72+
 */
public class DestinationSizeTest {

    /** <p>Bytes of a key certificate that are not key material: type, length, sig and enc codes. */
    private static final int CERT_OVERHEAD = 7;

    /** <p>Bytes of a destination that are not the certificate: the two key slots. */
    private static final int KEY_BLOCK = PublicKey.KEYSIZE_BYTES + SigningPublicKey.KEYSIZE_BYTES;

    /**
     * <p>Runs the cases. Everything under test is built here out of key and
     * certificate objects, so no router context is needed.
     */
    public DestinationSizeTest() {
    }

    /**
     * <p>A deterministic key of the given length, so a written destination can be
     * compared byte for byte against what it should hold.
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
     * <p>The padding a typed key pair needs to fill both key slots: what the
     * encryption key leaves of 256, plus what the signing key leaves of 128 when
     * it is the shorter one. A signing key that overflows the slot leaves
     * nothing, its extra bytes travelling in the certificate.
     *
     * @param etype the encryption type
     * @param stype the signature type
     * @return the padding, empty when both keys fill their slots
     */
    private static byte[] paddingFor(EncType etype, SigType stype) {
        int len = Math.max(0, PublicKey.KEYSIZE_BYTES - etype.getPubkeyLen()) +
                  Math.max(0, SigningPublicKey.KEYSIZE_BYTES - stype.getPubkeyLen());
        byte[] rv = new byte[len];
        // one repeated 32-byte block, the form identity generation uses so that
        // a long padding compresses down to it
        for (int i = 0; i < len; i++) {rv[i] = (byte) (0xa0 ^ (i & 31));}
        return rv;
    }

    /**
     * <p>A destination holding typed keys of the given pair, with the overflow
     * bytes of a long signing key stored where the writer puts them - in the
     * key certificate payload.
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
        d.setPadding(paddingFor(etype, stype));
        d.setCertificate(kcert);
        return d;
    }

    /**
     * <p>The wire form a destination parser reads: the two keys as untyped blobs
     * of 256 and 128 bytes, then the certificate that declares what they really
     * are, its payload carrying the bytes of a signing key too long for its slot.
     *
     * @param etype the encryption type
     * @param stype the signature type
     * @return the serialized destination, as it arrives on the wire
     */
    private static byte[] legacyWire(EncType etype, SigType stype) {
        byte[] spk = keyBytes(SigningPublicKey.KEYSIZE_BYTES);
        KeyCertificate kcert = new KeyCertificate(stype, etype);
        int overflow = stype.getPubkeyLen() - SigningPublicKey.KEYSIZE_BYTES;
        if (overflow > 0) {
            byte[] tail = keyBytes(stype.getPubkeyLen());
            System.arraycopy(tail, SigningPublicKey.KEYSIZE_BYTES,
                             kcert.getPayload(), KeyCertificate.HEADER_LENGTH, overflow);
        }
        byte[] pk = keyBytes(PublicKey.KEYSIZE_BYTES);
        byte[] cert = new byte[kcert.size()];
        kcert.writeBytes(cert, 0);
        byte[] wire = new byte[pk.length + spk.length + cert.length];
        System.arraycopy(pk, 0, wire, 0, pk.length);
        System.arraycopy(spk, 0, wire, pk.length, spk.length);
        System.arraycopy(cert, 0, wire, pk.length + spk.length, cert.length);
        return wire;
    }

    /**
     * <p>The bytes one writer produces, from the stream form of
     * {@link KeysAndCert#writeBytes}.
     *
     * @param d the destination to serialize
     * @return the bytes it wrote
     * @throws IOException never, a byte array stream does not fail
     * @throws DataFormatException if the destination is not fully set
     */
    private static byte[] streamBytes(Destination d) throws IOException, DataFormatException {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        d.writeBytes(out);
        return out.toByteArray();
    }

    /**
     * <p>The encryption types an identity may hold. The post-quantum internal
     * and ciphertext variants are 800 to 1568 bytes and are never serialized in
     * an identity, so they are out of the grid.
     *
     * @return the identity-legal encryption types
     */
    private static EncType[] identityEncTypes() {
        EncType[] all = EncType.values();
        EncType[] rv = new EncType[all.length];
        int n = 0;
        for (EncType etype : all) {
            if (etype.getPubkeyLen() <= PublicKey.KEYSIZE_BYTES) {rv[n++] = etype;}
        }
        return Arrays.copyOf(rv, n);
    }

    /**
     * <p>Every encryption and signature type pair sizes itself the way it
     * writes, in both writer forms, and its key block is the 384 bytes the
     * parser expects.
     *
     * @throws Exception not expected; every structure here is built fully set
     */
    @Test
    public void everyCryptoPairSizesWhatItWrites() throws Exception {
        for (EncType etype : identityEncTypes()) {
            for (SigType stype : SigType.values()) {
                String what = etype + " / " + stype;
                Destination d = typedDestination(etype, stype);
                int expected = KEY_BLOCK + CERT_OVERHEAD +
                               Math.max(0, stype.getPubkeyLen() - SigningPublicKey.KEYSIZE_BYTES);
                assertEquals(what, expected, d.size());
                byte[] buf = new byte[d.size() + 16];
                assertEquals(what, d.size(), d.writeBytes(buf, 0));
                assertEquals(what, d.size(), streamBytes(d).length);
            }
        }
    }

    /**
     * <p>The sizes a reader sees for the standard types: 387 for the legacy
     * DSA/ElGamal destination, 391 for every type that fits the key slots, and
     * 391 plus the signing-key overflow for the four that do not.
     *
     * @throws Exception not expected; every structure here is built fully set
     */
    @Test
    public void theStandardTypesHaveKnownSizes() throws Exception {
        EncType elg = EncType.ELGAMAL_2048;
        Destination legacy = new Destination();
        legacy.setPublicKey(new PublicKey(keyBytes(PublicKey.KEYSIZE_BYTES)));
        legacy.setSigningPublicKey(new SigningPublicKey(keyBytes(SigningPublicKey.KEYSIZE_BYTES)));
        legacy.setCertificate(Certificate.NULL_CERT);
        assertEquals("DSA_SHA1 / ELGAMAL_2048", 387, legacy.size());
        assertEquals(387, streamBytes(legacy).length);

        Map<SigType, Integer> expected = new EnumMap<>(SigType.class);
        expected.put(SigType.DSA_SHA1, 391);
        expected.put(SigType.ECDSA_SHA256_P256, 391);
        expected.put(SigType.ECDSA_SHA384_P384, 391);
        expected.put(SigType.EdDSA_SHA512_Ed25519, 391);
        expected.put(SigType.EdDSA_SHA512_Ed25519ph, 391);
        expected.put(SigType.RedDSA_SHA512_Ed25519, 391);
        expected.put(SigType.ECDSA_SHA512_P521, 395);
        expected.put(SigType.RSA_SHA256_2048, 519);
        expected.put(SigType.RSA_SHA384_3072, 647);
        expected.put(SigType.RSA_SHA512_4096, 775);
        // a signature type added to the enum has to be sized here as well
        assertEquals(SigType.values().length, expected.size());
        for (Map.Entry<SigType, Integer> entry : expected.entrySet()) {
            Destination d = typedDestination(elg, entry.getKey());
            assertEquals(entry.getKey().toString(), entry.getValue().intValue(), d.size());
            assertEquals(entry.getKey().toString(), entry.getValue().intValue(), streamBytes(d).length);
        }
    }

    /**
     * <p>Every type pair parses back from the wire form with the key lengths and
     * padding the certificate declares, and the parsed destination sizes itself
     * the same number of bytes it occupies on the wire. The constructor check
     * used to add the untruncated signing key to the padding, so it threw "Bad
     * total length 388" for P521 and 512 for RSA-2048 against destinations our
     * own generator had written.
     *
     * @throws Exception not expected; every structure here is built fully set
     */
    @Test
    public void everyWireFormParsesBackAtItsOwnSize() throws Exception {
        for (EncType etype : identityEncTypes()) {
            for (SigType stype : SigType.values()) {
                String what = etype + " / " + stype;
                byte[] wire = legacyWire(etype, stype);
                Destination d;
                try {
                    d = Destination.create(new ByteArrayInputStream(wire));
                } catch (IllegalArgumentException iae) {
                    fail(what + " -> " + iae.getMessage());
                    return;
                }
                assertEquals(what + " key lengths", etype.getPubkeyLen(), d.getPublicKey().length());
                assertEquals(what + " signing key length", stype.getPubkeyLen(), d.getSigningPublicKey().length());
                byte[] padding = d.getPadding();
                assertNotNull(what + " padding", padding);
                assertEquals(what + " padding length", paddingFor(etype, stype).length, padding.length);
                assertEquals(what, wire.length, d.size());
                assertEquals(what, wire.length, streamBytes(d).length);
            }
        }
    }

    /**
     * <p>A destination our own key generator writes, for every signature type
     * this JVM can build, comes back through the parser at the same size, with
     * the same hash and the same bytes. The sizes are pinned one by one because
     * they are what the log and the console report.
     *
     * @throws Exception not expected; every structure here is built fully set
     */
    @Test
    public void aGeneratedDestinationRoundTrips() throws Exception {
        I2PClient client = I2PClientFactory.createClient();
        SigType[] types = {SigType.DSA_SHA1, SigType.EdDSA_SHA512_Ed25519, SigType.ECDSA_SHA256_P256,
                           SigType.ECDSA_SHA384_P384, SigType.ECDSA_SHA512_P521, SigType.RSA_SHA256_2048};
        int[] expected = {387, 391, 391, 391, 395, 519};
        for (int i = 0; i < types.length; i++) {
            SigType stype = types[i];
            if (!stype.isAvailable()) {continue;}
            ByteArrayOutputStream keyring = new ByteArrayOutputStream();
            Destination d = client.createDestination(keyring, stype);
            byte[] wire = streamBytes(d);
            assertEquals(stype + " size", expected[i], d.size());
            assertEquals(stype + " written bytes", d.size(), wire.length);
            Destination d2 = Destination.create(new ByteArrayInputStream(wire));
            assertEquals(stype + " parsed size", d.size(), d2.size());
            assertEquals(stype + " hash", d.getHash(), d2.getHash());
            assertArrayEquals(stype + " re-serialized bytes", wire, streamBytes(d2));
        }
    }

    /**
     * <p>Padding compressed to one repeated 32-byte block is counted, and
     * written, in full: a destination with a 32-byte X25519 key and a 32-byte
     * Ed25519 key holds 320 bytes of it as one block in memory and writes all
     * 320, so it stays at the 391 bytes of a destination that fits its slots.
     *
     * @throws Exception not expected; every structure here is built fully set
     */
    @Test
    public void compressedPaddingIsCountedInFull() throws Exception {
        EncType etype = EncType.ECIES_X25519;
        SigType stype = SigType.EdDSA_SHA512_Ed25519;
        Destination d = typedDestination(etype, stype);
        assertTrue("one repeated block is stored compressed", d.isCompressible());
        assertEquals("expanded back to the full padding", 320, d.getPadding().length);
        assertEquals(391, d.size());
        byte[] wire = streamBytes(d);
        assertEquals(391, wire.length);
        // [32 bytes of key][224 + 96 bytes of the repeated block][32 bytes of signing key][cert]
        byte[] block = Arrays.copyOfRange(wire, 32, 64);
        for (int off = 32; off < 32 + 320; off += 32) {
            assertArrayEquals("padding block at " + off, block, Arrays.copyOfRange(wire, off, off + 32));
        }
    }

    /**
     * <p>The identity hash is taken over exactly the bytes the destination
     * writes, so the buffer that holds them cannot be sized from a constant:
     * 384 plus a 7-byte certificate is 128 bytes short of an RSA-2048
     * destination.
     *
     * @throws Exception not expected; every structure here is built fully set
     */
    @Test
    public void theHashIsOfTheBytesWritten() throws Exception {
        Destination d = typedDestination(EncType.ELGAMAL_2048, SigType.RSA_SHA256_2048);
        byte[] wire = streamBytes(d);
        assertEquals(519, wire.length);
        assertEquals(d.getHash(), SHA256Generator.getInstance().calculateHash(wire));
    }

    /**
     * <p>An encryption type the parser does not know keeps the full 256-byte
     * slot and the size that goes with it. The type code travels in two
     * certificate bytes, so it cannot name a key wider than the slot; a code
     * that names nothing at all must not shrink the key block or leave the
     * padding short.
     *
     * @throws Exception not expected; every structure here is built fully set
     */
    @Test
    public void anUnknownEncryptionTypeKeepsTheFullSlot() throws Exception {
        byte[] wire = legacyWire(EncType.ELGAMAL_2048, SigType.DSA_SHA1);
        // the certificate's two encryption-type bytes, at the end of the wire
        int codeOff = wire.length - 2;
        wire[codeOff] = 0;
        wire[codeOff + 1] = 42;
        Destination d = Destination.create(new ByteArrayInputStream(wire));
        assertEquals(391, wire.length);
        assertEquals(391, d.size());
        assertEquals("unknown type keeps the 256-byte key", PublicKey.KEYSIZE_BYTES, d.getPublicKey().length());
        assertEquals(391, streamBytes(d).length);
    }
}
