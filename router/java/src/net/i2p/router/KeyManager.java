package net.i2p.router;
/*
 * free (adj.): unencumbered; not under the control of others
 * Written by jrandom in 2003 and released into the public domain
 * with no warranty of any kind, either expressed or implied.
 * It probably won't make your computer catch on fire, or eat
 * your children, but it might.  Use at your own risk.
 */

import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import net.i2p.data.Destination;
import net.i2p.data.Hash;
import net.i2p.data.PrivateKey;
import net.i2p.data.PublicKey;
import net.i2p.data.SigningPrivateKey;
import net.i2p.data.SigningPublicKey;
import net.i2p.util.Log;

/**
 * <p>Manages the router's cryptographic key pairs in memory - the router's own four
 * keys and the lease set keys of its clients - and answers the lookups made while
 * routing. The router's keys are read and written by
 * {@link net.i2p.router.startup.CreateRouterInfoJob} as one file,
 * <code>router.keys.dat</code>; this class holds no copy of its own.
 */
public class KeyManager {
    /** <p>Logger for the key manager. */
    private final Log _log;
    /** <p>The router context. */
    private final RouterContext _context;
    /** <p>Our router's private key. */
    private PrivateKey _privateKey;
    /** <p>Our router's public key. */
    private PublicKey _publicKey;
    /** <p>Our router's signing private key. */
    private SigningPrivateKey _signingPrivateKey;
    /** <p>Our router's signing public key. */
    private SigningPublicKey _signingPublicKey;
    /** <p>The lease set keys, by destination hash. */
    private final Map<Hash, LeaseSetKeys> _leaseSetKeys; // Destination --> LeaseSetKeys

    /**
     * <p>Create a key manager.
     *
     * @param context the router context
     */
    public KeyManager(RouterContext context) {
        _context = context;
        _log = _context.logManager().getLog(KeyManager.class);
        _leaseSetKeys = new ConcurrentHashMap<>();
    }

    /**
     * <p>Configure the router's keys.
     *
     * @param key1 the router's public encryption key, published to peers and clients
     * @param key2 the router's private encryption key
     * @param key3 the router's signing public key, which certifies the router's identity
     * @param key4 the router's signing private key
     * @since 0.9.4 replace individual setters
     */
    public void setKeys(PublicKey key1, PrivateKey key2, SigningPublicKey key3, SigningPrivateKey key4) {
        synchronized(this) {
            _publicKey = key1;
            _privateKey = key2;
            _signingPublicKey = key3;
            _signingPrivateKey = key4;
        }
    }

    /**
     * <p>Router key.
     *
     * @return will be null on error or before startup() or {@link #setKeys} is called
     */
    public synchronized PrivateKey getPrivateKey() { return _privateKey; }

    /**
     * <p>Router key.
     *
     * @return will be null on error or before startup() or setKeys() is called
     */
    public synchronized PublicKey getPublicKey() { return _publicKey; }

    /**
     * <p>Router key.
     *
     * @return will be null on error or before startup() or setKeys() is called
     */
    public synchronized SigningPrivateKey getSigningPrivateKey() { return _signingPrivateKey; }

    /**
     * <p>Router key.
     *
     * @return will be null on error or before startup() or setKeys() is called
     */
    public synchronized SigningPublicKey getSigningPublicKey() { return _signingPublicKey; }

    /**
     * <p>Client with a single key.
     *
     * @param dest the destination these keys belong to
     * @param leaseRevocationPrivateKey unused, may be null
     * @param endpointDecryptionKey the key that decrypts transport messages to the destination
     */
    public void registerKeys(Destination dest, SigningPrivateKey leaseRevocationPrivateKey, PrivateKey endpointDecryptionKey) {
        if (_log.shouldInfo())
            _log.info("Registering keys for destination [" + dest.calculateHash().toShortBase32() + "]");
        LeaseSetKeys keys = new LeaseSetKeys(dest, leaseRevocationPrivateKey, endpointDecryptionKey);
        _leaseSetKeys.put(dest.calculateHash(), keys);
    }

    /**
     * <p>Client with multiple keys.
     *
     * @param dest the destination these keys belong to
     * @param leaseRevocationPrivateKey unused, may be null
     * @param endpointDecryptionKeys the keys that decrypt transport messages to the destination
     * @since 0.9.44
     */
    public void registerKeys(Destination dest, SigningPrivateKey leaseRevocationPrivateKey, List<PrivateKey> endpointDecryptionKeys) {
        if (_log.shouldInfo())
            _log.info("Registering keys for destination [" + dest.calculateHash().toShortBase32() + "]");
        LeaseSetKeys keys = new LeaseSetKeys(dest, leaseRevocationPrivateKey, endpointDecryptionKeys);
        _leaseSetKeys.put(dest.calculateHash(), keys);
    }

    /**
     * <p>Unregister keys for a destination, removing them from memory.
     * Does not delete backup files from disk.
     *
     * @param dest the destination whose keys should be unregistered
     * @return the LeaseSetKeys that were removed, or null if not found
     */
    public LeaseSetKeys unregisterKeys(Destination dest) {
        if (_log.shouldInfo())
            _log.info("Unregistering keys for destination [" + dest.calculateHash().toShortBase32() + "]");
        return _leaseSetKeys.remove(dest.calculateHash());
    }

    /**
     * <p>The keys registered for a destination.
     *
     * @param dest the destination to look up
     * @return the LeaseSetKeys for the destination, or null if not found
     */
    public LeaseSetKeys getKeys(Destination dest) {
        return getKeys(dest.calculateHash());
    }

    /**
     * <p>Client session lease set keys.
     *
     * @param dest the hash of the destination to look up
     * @return the LeaseSetKeys registered for the destination, or null if there are none
     */
    public LeaseSetKeys getKeys(Hash dest) {
            return _leaseSetKeys.get(dest);
    }
}
