package net.i2p.data;

import static org.junit.Assert.assertEquals;

import java.io.ByteArrayOutputStream;
import java.io.IOException;

import org.junit.Test;

import net.i2p.crypto.EncType;
import net.i2p.crypto.SigType;

/**
 * <p>How many bytes a v1 lease set is, against the bytes it writes.
 * <p>{@link LeaseSet#size()} feeds the length in the I2CP {@code
 * CreateLeaseSetMessage} reply, and it counted the lease set's encryption key
 * as {@link PublicKey#KEYSIZE_BYTES} - the 256 bytes of ElGamal - while the
 * writer emits the key at its own length. A client whose lease set uses a
 * 32-byte X25519 encryption key was therefore sized 224 bytes too long, and
 * one using EC P521 132 bytes too short.
 *
 * @since 0.9.72+
 */
public class LeaseSetSizeTest {

    /** <p>Bytes of a v1 lease: gateway hash, tunnel id, end date. */
    private static final int LEASE_BYTES = 44;

    /**
     * <p>Runs the cases. A lease set is assembled here out of keys and leases,
     * so no router or I2CP session is involved.
     */
    public LeaseSetSizeTest() {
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
     * <p>A destination with an EC P521 signing key, the shape that already
     * exposes a mis-sized destination to everything that holds it.
     *
     * @return the destination, fully set
     * @throws IOException never, the wire is a byte array
     * @throws DataFormatException if the hand-built wire is malformed
     */
    private static Destination p521Destination() throws IOException, DataFormatException {
        Destination d = new Destination();
        d.setPublicKey(new PublicKey(EncType.ECIES_X25519, keyBytes(32)));
        d.setSigningPublicKey(new SigningPublicKey(SigType.ECDSA_SHA512_P521, keyBytes(132)));
        KeyCertificate kcert = new KeyCertificate(SigType.ECDSA_SHA512_P521, EncType.ECIES_X25519);
        System.arraycopy(keyBytes(132), 128, kcert.getPayload(), KeyCertificate.HEADER_LENGTH, 4);
        d.setPadding(keyBytes(224));
        d.setCertificate(kcert);
        return d;
    }

    /**
     * <p>A lease set with the given encryption key, a P521 signing key, the
     * given number of leases and a DSA signature.
     *
     * @param etype the encryption key type to use
     * @param leases how many leases to add, 0 for a revoked lease set
     * @return the lease set, ready to write
     * @throws IOException never, the destination is a byte array
     * @throws DataFormatException if the hand-built destination is malformed
     */
    private static LeaseSet leaseSet(EncType etype, int leases) throws IOException, DataFormatException {
        LeaseSet ls = new LeaseSet();
        ls.setDestination(p521Destination());
        ls.setEncryptionKey(new PublicKey(etype, keyBytes(etype.getPubkeyLen())));
        ls.setSigningKey(new SigningPublicKey(SigType.ECDSA_SHA512_P521, keyBytes(132)));
        for (int i = 0; i < leases; i++) {
            Lease lease = new Lease();
            lease.setGateway(new Hash(keyBytes(32)));
            TunnelId id = new TunnelId();
            id.setTunnelId(i + 1);
            lease.setTunnelId(id);
            lease.setEndDate(1700000000000L + i);
            ls.addLease(lease);
        }
        ls.setSignature(new Signature(SigType.DSA_SHA1, keyBytes(Signature.SIGNATURE_BYTES)));
        return ls;
    }

    /**
     * <p>The bytes a lease set writes, signature included.
     *
     * @param ls the lease set to serialize
     * @return the bytes it wrote
     * @throws IOException never, a byte array stream does not fail
     * @throws DataFormatException if the lease set is not fully set
     */
    private static byte[] written(LeaseSet ls) throws IOException, DataFormatException {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        ls.writeBytes(out);
        return out.toByteArray();
    }

    /**
     * <p>Every encryption type an identity may hold is sized at its own length,
     * so the size plus the signature is exactly what the writer emits.
     *
     * @throws Exception not expected; every structure here is built fully set
     */
    @Test
    public void everyEncryptionKeyIsCountedAtItsOwnLength() throws Exception {
        for (EncType etype : EncType.values()) {
            if (etype.getPubkeyLen() > PublicKey.KEYSIZE_BYTES) {continue;}
            LeaseSet ls = leaseSet(etype, 2);
            int expected = ls.getDestination().size() + etype.getPubkeyLen() +
                           ls.getSigningKey().length() + 1 + 2 * LEASE_BYTES;
            assertEquals(etype.toString(), expected, ls.size());
            assertEquals(etype.toString(), ls.size() + Signature.SIGNATURE_BYTES, written(ls).length);
        }
    }

    /**
     * <p>The legacy ElGamal lease set is unchanged: 256 bytes of encryption key
     * is both what it writes and what it has always claimed.
     *
     * @throws Exception not expected; every structure here is built fully set
     */
    @Test
    public void aLegacyElGamalLeaseSetIsUnchanged() throws Exception {
        LeaseSet ls = leaseSet(EncType.ELGAMAL_2048, 2);
        assertEquals(PublicKey.KEYSIZE_BYTES, ls.getEncryptionKey().length());
        assertEquals(ls.size() + Signature.SIGNATURE_BYTES, written(ls).length);
    }

    /**
     * <p>A revoked lease set, with no leases at all, still sizes and writes the
     * same number of bytes: the count byte is the only lease-related thing left.
     *
     * @throws Exception not expected; every structure here is built fully set
     */
    @Test
    public void aRevokedLeaseSetSizesItsKeyBlock() throws Exception {
        LeaseSet ls = leaseSet(EncType.ECIES_X25519, 0);
        assertEquals(0, ls.getLeaseCount());
        assertEquals(ls.getDestination().size() + 32 + ls.getSigningKey().length() + 1, ls.size());
        assertEquals(ls.size() + Signature.SIGNATURE_BYTES, written(ls).length);
    }
}
