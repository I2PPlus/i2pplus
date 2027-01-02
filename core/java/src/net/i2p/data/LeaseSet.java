package net.i2p.data;

/*
 * free (adj.): unencumbered; not under the control of others
 * Written by jrandom in 2003 and released into the public domain
 * with no warranty of any kind, either expressed or implied.
 * It probably won't make your computer catch on fire, or eat
 * your children, but it might.  Use at your own risk.
 */

import net.i2p.I2PAppContext;
import net.i2p.crypto.EncType;
import net.i2p.crypto.SigType;
import net.i2p.util.ByteArrayStream;
import net.i2p.util.Clock;
import net.i2p.util.Log;
import net.i2p.util.RandomSource;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;

/**
 * <p>Defines the set of leases that a destination currently has available for routing messages.
 * <p>LeaseSet is the fundamental routing structure in I2P, containing:</p>
 * <ul>
 * <li><strong>Destination:</strong> The service endpoint identity</li>
 * <li><strong>Encryption Key:</strong> Public key for encrypting messages to the destination</li>
 * <li><strong>Signing Key:</strong> Public key for verifying LeaseSet authenticity</li>
 * <li><strong>Leases:</strong> List of tunnel endpoints and their validity periods</li>
 * <li><strong>Signature:</strong> Cryptographic signature proving authenticity</li>
 * </ul>
 * <p><strong>Lease Structure:</strong></p>
 * <ul>
 * <li><strong>Gateway:</strong> Router identity that hosts the tunnel endpoint</li>
 * <li><strong>Tunnel ID:</strong> Unique identifier for the tunnel on the gateway</li>
 * <li><strong>Expiration:</strong> Time when the lease becomes invalid</li>
 * </ul>
 * <p><strong>Encryption Support (Legacy):</strong></p>
 * <ul>
 * <li><strong>⚠️ SECURITY WARNING:</strong> Encryption is poorly designed and probably insecure</li>
 * <li><strong>Not Recommended:</strong> Use modern alternatives like {@link EncryptedLeaseSet}</li>
 * <li><strong>Limited Scope:</strong> Only encrypts gateway and tunnel ID data</li>
 * <li><strong>No Indication:</strong> Encrypted leases appear identical to unencrypted ones</li>
 * <li><strong>Keyring Required:</strong> Routers need desthash and key to decrypt</li>
 * </ul>
 * <p><strong>Encryption Process:</strong></p>
 * <ul>
 * <li><strong>Client Side:</strong> Encryption performed in I2CP client</li>
 * <li><strong>Router Side:</strong> Local router must decrypt for usage</li>
 * <li><strong>Network:</strong> Encrypted form transmitted to floodfills</li>
 * <li><strong>Access:</strong> Decrypted leases only available via {@link #getLease(int)}</li>
 * </ul>
 * <p><strong>Usage:</strong></p>
 * <ul>
 * <li><strong>Routing:</strong> Primary mechanism for message delivery in I2P</li>
 * <li><strong>Load Balancing:</strong> Multiple leases provide redundancy and distribution</li>
 * <li><strong>Mobility:</strong> Leases can be updated as endpoints change</li>
 * <li><strong>Discovery:</strong> Published to network database for lookup</li>
 * </ul>
 * <p><strong>Security Considerations:</strong></p>
 * <ul>
 * <li><strong>Signature Verification:</strong> Always verify LeaseSet signatures</li>
 * <li><strong>Expiration Checking:</strong> Ensure leases are still valid</li>
 * <li><strong>Encryption Avoidance:</strong> Legacy encryption should not be used</li>
 * <li><strong>Modern Alternatives:</strong> Use LeaseSet2, EncryptedLeaseSet, or MetaLeaseSet</li>
 * </ul>
 * <p><strong>Migration Path:</strong></p>
 * <ul>
 * <li><strong>LeaseSet2:</strong> Enhanced format with better security and features</li>
 * <li><strong>EncryptedLeaseSet:</strong> Proper encryption with authentication</li>
 * <li><strong>MetaLeaseSet:</strong> Advanced routing and load balancing</li>
 * </ul>
 * leases and the original leaseset signature.
 * <p>
 * Revocation (zero leases) isn't used anywhere. In addition:
 * - A revoked leaseset has an EarliestLeaseDate of -1, so it will never be stored successfully.
 * - Revocation of an encrypted leaseset will explode.
 * - So having an included signature at all is pointless?
 *
 */
public class LeaseSet extends DatabaseEntry {
    /** <p>Destination this LeaseSet is for. */
    protected Destination _destination;
    /** <p>Encryption public key for the destination. */
    protected PublicKey _encryptionKey;
    /**
     * <p>Revocation or blinded signing key.
     * For LS1, the revocation key; for LS2, null except the blinded key for encrypted LS2.
     */
    protected SigningPublicKey _signingKey;
    /**
     * <p>Leases must stay in the order received, or signature verification will fail.
     */
    protected final List<Lease> _leases;
    /**
     * <p>Earliest expiration time among all leases.
     * Cached because {@link #isCurrent} and getEarliestLeaseDate() are called frequently.
     */
    private long _firstExpiration;
    /** <p>Latest expiration time among all leases. */
    protected long _lastExpiration;
    /** <p>Decrypted leases backing store. */
    private List<Lease> _decryptedLeases;
    /** <p>Whether decryption was successful. */
    private boolean _decrypted;
    /** <p>Whether decryption has been attempted. */
    protected boolean _checked;
    /** <p>Cached serialized byte array for performance. */
    protected volatile byte[] _byteified;

    /**
     * <p>Unlimited before 0.6.3;
     * 6 as of 0.6.3;
     * Increased in version 0.9.
     * <p>
     * Leasesets larger than 6 should be used with caution,
     * as each lease adds 44 bytes, and routers older than version 0.9
     * will not be able to connect as they will throw an exception in
     * {@link #readBytes}. Also, the churn will be quite rapid, leading to
     * frequent netdb stores and transmission on existing connections.
     * <p>
     * However we increase it now in case some hugely popular eepsite arrives.
     * Strategies elsewhere in the router to efficiently handle
     * large leasesets are TBD.
     */
    public static final int MAX_LEASES = 16;

    /** <p>Creates a new leaseset with default values. */
    public LeaseSet() {
        _leases = new ArrayList<>(2);
        _firstExpiration = Long.MAX_VALUE;
    }

    /**
     * <p>Same as {@link #getEarliestLeaseDate()}.
     * @return milliseconds since the epoch of the earliest lease expiry
     */
    @Override
    public long getDate() {
        return getEarliestLeaseDate();
    }

    /** <p>Keys and certificate for this lease set. */
    @Override
    public KeysAndCert getKeysAndCert() {
        return _destination;
    }

    /** <p>Lease set type for the network database. */
    @Override
    public int getType() {
        return KEY_TYPE_LEASESET;
    }

    /**
     * <p>Warning - will be null for LS2 EncryptedLeaseSets if not decrypted.
     *
     * @return Destination or null
     */
    public Destination getDestination() {
        return _destination;
    }

    /**
     * <p>Destination for this leaseset.
     *
     * @param dest the destination this leaseset is published under
     * @throws IllegalStateException if already signed
     */
    public void setDestination(Destination dest) {
        if (_signature != null) {
            throw new IllegalStateException();
        }
        _destination = dest;
    }

    /**
     * <p>Encryption public key.
     * @return the encryption public key
     */
    public PublicKey getEncryptionKey() {
        return _encryptionKey;
    }

    /**
     * <p>If more than one key, return the first supported one.
     * If none supported, return null.
     *
     * @param supported what return types are allowed
     * @return ElGamal key or null if ElGamal not in supported
     * @since 0.9.44
     */
    public PublicKey getEncryptionKey(Set<EncType> supported) {
        if (supported.contains(EncType.ELGAMAL_2048)) {
            return _encryptionKey;
        }
        return null;
    }

    /**
     * <p>Encryption public key for this leaseset.
     *
     * @param encryptionKey the ElGamal or ECIES key tunnel build requests are
     *                      encrypted to, matched to the receiver by the key type
     * @throws IllegalStateException if already signed
     */
    public void setEncryptionKey(PublicKey encryptionKey) {
        if (_signature != null) {
            throw new IllegalStateException();
        }
        _encryptionKey = encryptionKey; // subclasses may set an ECIES key
    }

    /**
     * <p>The revocation key.
     * Undeprecated as of 0.9.38, used for the blinded key in EncryptedLeaseSet.
     *
     * @return the revocation key for LS1, null for LS2 except blinded key for encrypted LS2
     */
    public SigningPublicKey getSigningKey() {
        return _signingKey;
    }

    /**
     * <p>The revocation key. Unused except for encrypted LS2.
     * Must be the same type as the Destination's SigningPublicKey.
     *
     * @param key the revocation key, which must match the signing public key
     *            type of the destination or the leaseset cannot be verified
     * @throws IllegalArgumentException if different type
     */
    public void setSigningKey(SigningPublicKey key) {
        if (key != null && _destination != null && key.getType() != _destination.getSigningPublicKey().getType()) {
            throw new IllegalArgumentException("Signing key type mismatch");
        }
        _signingKey = key;
    }

    /**
     * <p>Record the local client that received this leaseset.
     * <p>
     * As of 0.9.65, no longer sets receivedAsReply to true.
     *
     * @param localClient may be null
     * @since 0.9.47
     */
    @Override
    public void setReceivedBy(Hash localClient) {
        super.setReceivedBy(localClient);
    }

    /**
     * <p>Adds a lease to this leaseset.
     *
     * @param lease the lease to add, which must have a gateway and, outside a
     *              meta LeaseSet2, a tunnel ID
     * @throws IllegalStateException if already signed
     */
    public void addLease(Lease lease) {
        if (lease == null) throw new IllegalArgumentException("Error:! Null lease!");
        if (lease.getGateway() == null) throw new IllegalArgumentException("Error: Lease has no gateway!");
        if (getType() != KEY_TYPE_META_LS2 && lease.getTunnelId() == null) {
            throw new IllegalArgumentException("Error: Lease has no tunnel!");
        }
        if (_signature != null) {
            throw new IllegalStateException();
        }
        if (_leases.size() >= MAX_LEASES) {
            throw new IllegalArgumentException("Error: Too many leases! -> Maximum permitted is " + MAX_LEASES);
        }
        _leases.add(lease);
        long expire = lease.getEndTime();
        if (expire < _firstExpiration) {
            _firstExpiration = expire;
        }
        if (expire > _lastExpiration) {
            _lastExpiration = expire;
        }
    }

    /**
     * <p>Number of leases in this leaseset.
     *
     * @return 0-16
     *         A LeaseSet with no leases is revoked.
     */
    public int getLeaseCount() {
        if (isEncrypted()) {
            return Math.max(0, _leases.size() - 1);
        } else {
            return _leases.size();
        }
    }

    /**
     * <p>Lease at the given index.
     *
     * @param index the lease index
     * @return the decrypted lease when encrypted, otherwise the stored one
     */
    public Lease getLease(int index) {
        if (isEncrypted()) {
            return _decryptedLeases.get(index);
        } else {
            return _leases.get(index);
        }
    }

    /**
     * <p>Retrieve the end date of the earliest lease included in this leaseSet.
     * This is the date that should be used in comparisons for leaseSet age - to
     * determine which LeaseSet was published more recently (later earliestLeaseSetDate
     * means it was published later)
     * <p>
     * Warning - do not use this for version comparison for LeaseSet2.
     * Use {@link net.i2p.data.LeaseSet2#getPublished} instead.
     *
     * @return earliest end date of any lease in the set, or -1 if there are no leases
     */
    public long getEarliestLeaseDate() {
        if (_leases.isEmpty()) {
            return -1;
        }
        return _firstExpiration;
    }

    /**
     * <p>Retrieve the end date of the latest lease included in this leaseSet.
     * This is the date used in isCurrent().
     *
     * @return latest end date of any lease in the set, or 0 if there are no leases
     * @since 0.9.7
     */
    public long getLatestLeaseDate() {
        return _lastExpiration;
    }

    /**
     * <p>Verify that the signature matches the leaseset's destination's signing public key.
     * As of 0.9.47, revocation is not checked.
     *
     * @return true only if the signature matches
     */
    @Override
    public boolean verifySignature() {
        return super.verifySignature();
    } // Revocation unused (see above)

    /**
     * <p>Verify that the signature matches the provided signing key.
     * As of 0.9.47, revocation is not checked.
     *
     * @param signingKey the key to verify against (if null, falls back to internal key)
     * @return true only if the signature matches
     * @deprecated Use {@link #verifySignature()} instead; this method previously ignored the parameter
     */
    @Deprecated
    public boolean verifySignature(SigningPublicKey signingKey) {
        if (signingKey == null) return verifySignature();
        if (_signature == null) return false;
        byte[] data = getBytes();
        if (data == null || data.length == 0) return false;
        SigType type = signingKey.getType();
        if (type == null || type.getBaseAlgorithm() == net.i2p.crypto.SigAlgo.RSA) return false;
        return net.i2p.crypto.DSAEngine.getInstance().verifySignature(_signature, data, signingKey);
    }

    /**
     * <p>Determine whether ANY lease is currently valid, at least within a given
     * fudge factor.
     *
     * @param fudge milliseconds fudge factor to allow between the current time
     * @return true if there are current leases, false otherwise
     */
    public boolean isCurrent(long fudge) {
        long now = Clock.getInstance().now();
        return _lastExpiration > now - fudge;
    }

    /** <p>Without the signature! */
    @Override
    protected byte[] getBytes() {
        if (_byteified != null) {
            return _byteified;
        }
        if ((_destination == null) || (_encryptionKey == null) || (_signingKey == null)) {
            return new byte[0];
        }
        int len = size();
        ByteArrayStream out = new ByteArrayStream(len);
        try {
            _destination.writeBytes(out);
            _encryptionKey.writeBytes(out);
            _signingKey.writeBytes(out);
            out.write((byte) _leases.size());
            for (Lease lease : _leases) {
                lease.writeBytes(out);
            }
        } catch (IOException ioe) {
            return new byte[0];
        } catch (DataFormatException dfe) {
            return new byte[0];
        }
        byte[] rv = out.toByteArray();
        if (getReceivedAsPublished()) {
            _byteified = rv;
        } // if we are floodfill and this was published to us
        return rv;
    }

    /**
     * <p>This does NOT validate the signature.
     *
     * @throws IllegalStateException if called more than once or Destination already set
     */
    @Override
    public void readBytes(InputStream in) throws DataFormatException, IOException {
        if (_destination != null) {
            throw new IllegalStateException();
        }
        _destination = Destination.create(in);
        _encryptionKey = PublicKey.create(in);
        // revocation signing key must be same type as the destination signing key
        SigType type = _destination.getSigningPublicKey().getType();
        // Even if not verifying, we have to construct a Signature object
        // below, which will fail for null type.
        if (type == null) {
            throw new DataFormatException("Unknown Signature Type");
        }
        _signingKey = new SigningPublicKey(type);
        // EOF will be thrown in signature read below
        _signingKey.readBytes(in);
        int numLeases = in.read();
        if (numLeases > MAX_LEASES) {
            throw new DataFormatException("Error: Too many leases (" + numLeases + ") -> Maximum permitted is " + MAX_LEASES);
        }
        for (int i = 0; i < numLeases; i++) {
            Lease lease = new Lease();
            lease.readBytes(in);
            addLease(lease);
        }
        // signature must be same type as the destination signing key
        _signature = new Signature(type);
        _signature.readBytes(in);
    }

    /**
     * <p>This does NOT validate the signature.
     */
    @Override
    public void writeBytes(OutputStream out) throws DataFormatException, IOException {
        if ((_destination == null) || (_encryptionKey == null) || (_signingKey == null) || (_signature == null)) {
            throw new DataFormatException("Not enough data to write out a LeaseSet");
        }
        _destination.writeBytes(out);
        _encryptionKey.writeBytes(out);
        _signingKey.writeBytes(out);
        out.write((byte) _leases.size());
        for (Lease lease : _leases) {
            lease.writeBytes(out);
        }
        _signature.writeBytes(out);
    }

    /**
     * <p>Number of bytes, NOT including signature.
     * Must match {@link #writeBytes(OutputStream)}, so the encryption key is
     * counted at its own length: a v1 lease set handed out by a client using a
     * typed (XDH) encryption key is not the 256 bytes of ElGamal.
     *
     * @return the size in bytes
     */
    public int size() {
        return _destination.size() + _encryptionKey.length() // encryptionKey
                + _signingKey.length() // signingKey
                + 1 // number of leases
                + _leases.size() * 44;
    }

    /** <p>{@inheritDoc} */
    @Override
    public boolean equals(Object object) {
        if (object == this) {
            return true;
        }
        if ((object == null) || !(object instanceof LeaseSet)) {
            return false;
        }
        LeaseSet ls = (LeaseSet) object;
        return DataHelper.eq(_signature, ls.getSignature()) && DataHelper.eq(_leases, ls._leases) && DataHelper.eq(getEncryptionKey(), ls.getEncryptionKey()) && DataHelper.eq(_signingKey, ls.getSigningKey()) && DataHelper.eq(_destination, ls.getDestination());
    }

    /** <p>The destination has enough randomness in it to use it by itself for speed. */
    @Override
    public int hashCode() {
        if (_destination == null) {
            return 0;
        }
        return _destination.hashCode();
    }

    /**
     * <p>A string representation of this LeaseSet, as a log entry: the class name
     * first, then one {@code " * "} bullet per field. The class name leads so a
     * caller writing {@code "Created and signed " + leaseSet} reads as a sentence
     * instead of ending in a dangling space.
     */
    @Override
    public String toString() {
        StringBuilder buf = new StringBuilder(128);
        buf.append("LeaseSet");
        if (_destination != null) {
            buf.append("\n* Destination: [").append(_destination.calculateHash().toShortBase32()).append(']');
        }
        if (_encryptionKey != null) {
            buf.append("\n* EncryptionKey: ").append(_encryptionKey);
        }
        if (_signingKey != null) {
            buf.append("\n* Signing Key: ").append(_signingKey);
        }
        if (_signature != null) {
            buf.append("\n* Signature: ").append(_signature);
        }
        for (int i = 0; i < getLeaseCount(); i++) {
            buf.append(getLease(i));
        }
        return buf.toString();
    }

    /** <p>Combined length of gateway hash and tunnel ID. */
    private static final int DATA_LEN = Hash.HASH_LENGTH + 4;
    /** <p>AES initialization vector length in bytes. */
    private static final int IV_LEN = 16;

    /**
     * <p>Encrypt the gateway and tunnel ID of each lease, leaving the expire dates unchanged.
     * This adds an extra dummy lease, because AES data must be padded to 16 bytes.
     * The fact that it is encrypted is not stored anywhere.
     * Must be called after all the leases are in place, but before sign().
     *
     * @param key the session key whose first block is the AES key, with the
     *            remainder used to derive the initialization vector
     */
    public void encrypt(SessionKey key) {
        try {
            encryp(key);
        } catch (DataFormatException dfe) {
            Log log = I2PAppContext.getGlobalContext().logManager().getLog(LeaseSet.class);
            log.error("Error encrypting a Lease -> Destination: [" +
                      _destination.calculateHash().toShortBase32() + "]", dfe);
        } catch (IOException ioe) {
            Log log = I2PAppContext.getGlobalContext().logManager().getLog(LeaseSet.class);
            log.error("Error encrypting a Lease -> Destination: [" +
                      _destination.calculateHash().toShortBase32() + "]", ioe);
        }
    }

    /**
     * <p>Encrypts the lease set in seven steps.
     * <ul>
     * <li>Put the {Gateway Hash, TunnelID} pairs for all the leases in a buffer</li>
     * <li>Pad with random data to a multiple of 16 bytes</li>
     * <li>Use the first part of the dest's public key as an IV</li>
     * <li>Encrypt</li>
     * <li>Pad with random data to a multiple of 36 bytes</li>
     * <li>Add an extra lease</li>
     * <li>Replace the Hash and TunnelID in each Lease</li>
     * </ul>
     *
     * @param key the AES session key to encrypt the lease data with
     * @throws DataFormatException if a lease's gateway or tunnel ID is not set
     * @throws IOException if the lease data cannot be written
     */
    private void encryp(SessionKey key) throws DataFormatException, IOException {
        int size = _leases.size();
        if (size < 1 || size > MAX_LEASES - 1) {
            throw new IllegalArgumentException("Bad number of leases (" + size + ") for encrypted LeaseSet");
        }
        int datalen = ((DATA_LEN * size / 16) + 1) * 16;
        ByteArrayStream baos = new ByteArrayStream(datalen);
        for (int i = 0; i < size; i++) {
            _leases.get(i).getGateway().writeBytes(baos);
            _leases.get(i).getTunnelId().writeBytes(baos);
        }
        // pad out to multiple of 16 with random data before encryption
        int padlen = datalen - (DATA_LEN * size);
        byte[] pad = new byte[padlen];
        RandomSource.getInstance().nextBytes(pad);
        baos.write(pad);
        byte[] iv = new byte[IV_LEN];
        System.arraycopy(_destination.getPublicKey().getData(), 0, iv, 0, IV_LEN);
        byte[] enc = new byte[DATA_LEN * (size + 1)];
        I2PAppContext.getGlobalContext().aes().encrypt(baos.toByteArray(), 0, enc, 0, key, iv, datalen);
        // pad out to multiple of 36 with random data after encryption
        // (even for 4 leases, where 36*4 is a multiple of 16, we add another, just to be consistent)
        padlen = enc.length - datalen;
        RandomSource.getInstance().nextBytes(enc, datalen, padlen);
        // add the padded lease...
        Lease padLease = new Lease();
        padLease.setEndDate(_leases.get(0).getEndTime());
        _leases.add(padLease);
        // ...and replace all the gateways and tunnel ids
        ByteArrayInputStream bais = new ByteArrayInputStream(enc);
        for (int i = 0; i < size + 1; i++) {
            Hash h = new Hash();
            h.readBytes(bais);
            _leases.get(i).setGateway(h);
            TunnelId t = new TunnelId();
            t.readBytes(bais);
            _leases.get(i).setTunnelId(t);
        }
    }

    /**
     * <p>Decrypt the leases, except for the last one which is partially padding.
     * Store the new decrypted leases in a backing store,
     * and keep the original leases so that verify() still works and the
     * encrypted leaseset can be sent on to others (via {@link #writeBytes(OutputStream)}).
     *
     * @param key the AES session key to decrypt the lease data with
     * @throws DataFormatException if there are fewer than two leases, or the data is invalid
     * @throws IOException if the lease data cannot be read
     */
    private void decrypt(SessionKey key) throws DataFormatException, IOException {
        int size = _leases.size();
        if (size < 2) {
            throw new DataFormatException("Bad number of leases (" + size + ") decrypting [" + _destination.calculateHash().toShortBase32() + "] -> Is this destination encrypted?");
        }
        int datalen = DATA_LEN * size;
        ByteArrayStream baos = new ByteArrayStream(datalen);
        for (int i = 0; i < size; i++) {
            _leases.get(i).getGateway().writeBytes(baos);
            _leases.get(i).getTunnelId().writeBytes(baos);
        }
        byte[] iv = new byte[IV_LEN];
        System.arraycopy(_destination.getPublicKey().getData(), 0, iv, 0, IV_LEN);
        int enclen = ((DATA_LEN * (size - 1) / 16) + 1) * 16;
        byte[] enc = new byte[enclen];
        System.arraycopy(baos.toByteArray(), 0, enc, 0, enclen);
        byte[] dec = new byte[enclen];
        I2PAppContext.getGlobalContext().aes().decrypt(enc, 0, dec, 0, key, iv, enclen);
        ByteArrayInputStream bais = new ByteArrayInputStream(dec);
        _decryptedLeases = new ArrayList<>(size - 1);
        for (int i = 0; i < size - 1; i++) {
            Lease l = new Lease();
            Hash h = new Hash();
            h.readBytes(bais);
            l.setGateway(h);
            TunnelId t = new TunnelId();
            t.readBytes(bais);
            l.setTunnelId(t);
            l.setEndDate(_leases.get(i).getEndTime());
            _decryptedLeases.add(l);
        }
    }

    /**
     * <p>True if it was encrypted, and we decrypted it successfully.
     * @return true if it was encrypted, and we decrypted it successfully.
     *         Decrypts on first call.
     */
    private synchronized boolean isEncrypted() {
        if (_decrypted) {
            return true;
        }
        // If the encryption key is not set yet, it can't have been encrypted yet.
        // Router-side I2CP sets the destination (but not the encryption key)
        // on an unsigned LS which is pending signature (and possibly encryption)
        // by the client, and we don't want to attempt 'decryption' on it.
        if (_checked || _encryptionKey == null || _destination == null) {
            return false;
        }
        SessionKey key = I2PAppContext.getGlobalContext().keyRing().get(_destination.calculateHash());
        if (key != null) {
            try {
                decrypt(key);
                _decrypted = true;
            } catch (DataFormatException dfe) {
                Log log = I2PAppContext.getGlobalContext().logManager().getLog(LeaseSet.class);
                log.error("Error decrypting [" + _destination.calculateHash().toShortBase32() +
                          "] -> Is this destination encrypted?", dfe);
            } catch (IOException ioe) {
                Log log = I2PAppContext.getGlobalContext().logManager().getLog(LeaseSet.class);
                log.error("Error decrypting [" + _destination.calculateHash().toShortBase32() +
                          "] -> Is this destination encrypted?", ioe);
            }
        }
        _checked = true;
        return _decrypted;
    }
}
