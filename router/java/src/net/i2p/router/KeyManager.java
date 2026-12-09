package net.i2p.router;
/*
 * free (adj.): unencumbered; not under the control of others
 * Written by jrandom in 2003 and released into the public domain
 * with no warranty of any kind, either expressed or implied.
 * It probably won't make your computer catch on fire, or eat
 * your children, but it might.  Use at your own risk.
 */

import java.io.BufferedInputStream;
import java.io.BufferedOutputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import net.i2p.I2PAppContext;
import net.i2p.crypto.SigType;
import net.i2p.data.DataFormatException;
import net.i2p.data.DataStructure;
import net.i2p.data.Destination;
import net.i2p.data.Hash;
import net.i2p.data.PrivateKey;
import net.i2p.data.PublicKey;
import net.i2p.data.SigningPrivateKey;
import net.i2p.data.SigningPublicKey;
import net.i2p.router.startup.CreateRouterInfoJob;
import net.i2p.util.Log;
import net.i2p.util.SecureDirectory;
import net.i2p.util.SecureFileOutputStream;

/**
 * Manages all router cryptographic key pairs including persistent storage of router keys and in-memory management of LeaseSet keys for secure communications.
 */
public class KeyManager {
    /** Logger for the key manager. */
    private final Log _log;
    /** The router context. */
    private final RouterContext _context;
    /** Our router's private key. */
    private PrivateKey _privateKey;
    /** Our router's public key. */
    private PublicKey _publicKey;
    /** Our router's signing private key. */
    private SigningPrivateKey _signingPrivateKey;
    /** Our router's signing public key. */
    private SigningPublicKey _signingPublicKey;
    /** The lease set keys, by destination hash. */
    private final Map<Hash, LeaseSetKeys> _leaseSetKeys; // Destination --> LeaseSetKeys
    /**
     * Config key naming the directory the router's own keys are mirrored into.
     * The value is a name in the key directory, not a path.
     */

    public static final String PROP_KEYDIR = "router.keyBackupDir";
    /**
     * Default name of the directory the router's four key files are mirrored
     * into, under the key directory.
     */
    public static final String DEFAULT_KEYDIR = "router-keys";
    /** Path to the private enc key file. */
    public static final String KEYFILE_PRIVATE_ENC = "privateEncryption.key";
    /** Path to the public enc key file. */
    public static final String KEYFILE_PUBLIC_ENC = "publicEncryption.key";
    /** Path to the private signing key file. */
    public static final String KEYFILE_PRIVATE_SIGNING = "privateSigning.key";
    /** Path to the public signing key file. */
    public static final String KEYFILE_PUBLIC_SIGNING = "publicSigning.key";
    /**
     * The directory the router's four key files are mirrored into: the configured
     * name under the key directory. Package visible so a test can pin where the
     * mirror lands without booting a router.
     *
     * @param ctx the context whose key directory holds the mirror
     * @return the mirror directory, which may not exist yet
     * @since 0.9.72+
     */
    static File keyMirrorDir(I2PAppContext ctx) {
        String keyDir = ctx.getProperty(PROP_KEYDIR, DEFAULT_KEYDIR);
        return new SecureDirectory(ctx.getKeyDir(), keyDir);
    }

    /**
     * Create a key manager.
     *
     * @param context the router context
     */
    public KeyManager(RouterContext context) {
        _context = context;
        _log = _context.logManager().getLog(KeyManager.class);
        _leaseSetKeys = new ConcurrentHashMap<>();
    }

    /**
     * Configure the router's keys.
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
        queueWrite();
    }

    /**
     * Router key.
     *
     * @return will be null on error or before startup() or {@link #setKeys} is called
     */
    public synchronized PrivateKey getPrivateKey() { return _privateKey; }

    /**
     * Router key.
     *
     * @return will be null on error or before startup() or setKeys() is called
     */
    public synchronized PublicKey getPublicKey() { return _publicKey; }

    /**
     * Router key.
     *
     * @return will be null on error or before startup() or setKeys() is called
     */
    public synchronized SigningPrivateKey getSigningPrivateKey() { return _signingPrivateKey; }

    /**
     * Router key.
     *
     * @return will be null on error or before startup() or setKeys() is called
     */
    public synchronized SigningPublicKey getSigningPublicKey() { return _signingPublicKey; }

    /**
     * Client with a single key.
     *
     * @param dest the destination these keys belong to
     * @param leaseRevocationPrivateKey unused, may be null
     * @param endpointDecryptionKey the key that decrypts transport messages to the destination
     */
    public void registerKeys(Destination dest, SigningPrivateKey leaseRevocationPrivateKey, PrivateKey endpointDecryptionKey) {
        if (_log.shouldInfo())
            _log.info("Registering keys for destination [" + dest.toBase32().substring(0, 8) + "]");
        LeaseSetKeys keys = new LeaseSetKeys(dest, leaseRevocationPrivateKey, endpointDecryptionKey);
        _leaseSetKeys.put(dest.calculateHash(), keys);
    }

    /**
     * Client with multiple keys.
     *
     * @param dest the destination these keys belong to
     * @param leaseRevocationPrivateKey unused, may be null
     * @param endpointDecryptionKeys the keys that decrypt transport messages to the destination
     * @since 0.9.44
     */
    public void registerKeys(Destination dest, SigningPrivateKey leaseRevocationPrivateKey, List<PrivateKey> endpointDecryptionKeys) {
        if (_log.shouldInfo())
            _log.info("Registering keys for destination [" + dest.toBase32().substring(0, 8) + "]");
        LeaseSetKeys keys = new LeaseSetKeys(dest, leaseRevocationPrivateKey, endpointDecryptionKeys);
        _leaseSetKeys.put(dest.calculateHash(), keys);
    }

    /**
     * Queue a background job to synchronize keys to disk.
     * This method is called internally after key modifications.
     */
    private void queueWrite() {
        _context.jobQueue().addJob(new SynchronizeKeysJob());
    }

    /**
     * Unregister keys for a destination, removing them from memory.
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
     * The keys registered for a destination.
     *
     * @param dest the destination to look up
     * @return the LeaseSetKeys for the destination, or null if not found
     */
    public LeaseSetKeys getKeys(Destination dest) {
        return getKeys(dest.calculateHash());
    }

    /**
     * Client session lease set keys.
     *
     * @param dest the hash of the destination to look up
     * @return the LeaseSetKeys registered for the destination, or null if there are none
     */
    public LeaseSetKeys getKeys(Hash dest) {
            return _leaseSetKeys.get(dest);
    }

    /**
     * Read/Write the 4 files in the key mirror directory
     * As of 0.9.4 this is run on-demand only, there's no need to
     * periodically sync.
     * Actually, there's little need for this at all.
     * If {@code router.keys} is corrupt, we should just make a new router identity,
     * there's no real reason to try so hard to recover our old keys.
     */
    private class SynchronizeKeysJob extends JobImpl {
        /** Builds the key synchronization job. */
        public SynchronizeKeysJob() {
            super(KeyManager.this._context);
        }
        /** Execute the job. */

        public void runJob() {
            File dir = keyMirrorDir(getContext());
            if (!dir.exists())
                dir.mkdirs();
            if (dir.exists() && dir.isDirectory() && dir.canRead() && dir.canWrite()) {
                synchronized(KeyManager.this) {
                    syncKeys(dir);
                }
            } else {
                _log.log(Log.CRIT, "Unable to synchronize keys in " + dir + " - permissions problem?");
            }
        }

        /**
         * Synchronizes the router keys with the files in the directory.
         *
         * @param keyDir the key directory
         */
        private void syncKeys(File keyDir) {
            syncPrivateKey(keyDir);
            syncPublicKey(keyDir);
            SigType type = CreateRouterInfoJob.getSigTypeConfig(getContext());
            syncSigningKey(keyDir, type);
            syncVerificationKey(keyDir, type);
        }

        /**
         * Synchronizes the private key with its file.
         *
         * @param keyDir the key directory
         */
        private void syncPrivateKey(File keyDir) {
            DataStructure ds;
            File keyFile = new File(keyDir, KEYFILE_PRIVATE_ENC);
            boolean exists = (_privateKey != null);
            if (exists)
                ds = _privateKey;
            else
                ds = new PrivateKey();
            DataStructure readin = syncKey(keyFile, ds, exists);
            if (readin != null && !exists)
                _privateKey = (PrivateKey) readin;
        }

        /**
         * Synchronizes the public key with its file.
         *
         * @param keyDir the key directory
         */
        private void syncPublicKey(File keyDir) {
            DataStructure ds;
            File keyFile = new File(keyDir, KEYFILE_PUBLIC_ENC);
            boolean exists = (_publicKey != null);
            if (exists)
                ds = _publicKey;
            else
                ds = new PublicKey();
            DataStructure readin = syncKey(keyFile, ds, exists);
            if (readin != null && !exists)
                _publicKey = (PublicKey) readin;
        }

        /**
         * Synchronize the signing private key with the file on disk.
         *
         * @param keyDir the key directory
         * @param type the SigType to expect on read-in, ignored on write
         */
        private void syncSigningKey(File keyDir, SigType type) {
            DataStructure ds;
            File keyFile = new File(keyDir, KEYFILE_PRIVATE_SIGNING);
            boolean exists = (_signingPrivateKey != null);
            if (exists)
                ds = _signingPrivateKey;
            else
                ds = new SigningPrivateKey(type);
            DataStructure readin = syncKey(keyFile, ds, exists);
            if (readin != null && !exists)
                _signingPrivateKey = (SigningPrivateKey) readin;
        }

        /**
         * Synchronize the signing public key with the file on disk.
         *
         * @param keyDir the key directory
         * @param type the SigType to expect on read-in, ignored on write
         */
        private void syncVerificationKey(File keyDir, SigType type) {
            DataStructure ds;
            File keyFile = new File(keyDir, KEYFILE_PUBLIC_SIGNING);
            boolean exists = (_signingPublicKey != null);
            if (exists)
                ds = _signingPublicKey;
            else
                ds = new SigningPublicKey(type);
            DataStructure readin = syncKey(keyFile, ds, exists);
            if (readin != null && !exists)
                _signingPublicKey  = (SigningPublicKey) readin;
        }

        /**
         * Synchronize the given structure with the file on disk.
         *
         * @param keyFile the file holding the serialized structure
         * @param structure non-null, filled-in if exists is true, or without data if exists is false
         * @param exists write to file if true, read from file if false
         * @return structure or null on read error
         */
        private DataStructure syncKey(File keyFile, DataStructure structure, boolean exists) {
            try {
                if (exists) {
                    try (OutputStream out = new BufferedOutputStream(new SecureFileOutputStream(keyFile))) {
                        structure.writeBytes(out);
                    }
                    return structure;
                } else {
                    if (keyFile.exists()) {
                        try (InputStream in = new BufferedInputStream(new FileInputStream(keyFile))) {
                            structure.readBytes(in);
                        }
                        return structure;
                    } else {
                        // we don't have it, and its not on disk.  oh well.
                        return null;
                    }
                }
            } catch (IOException ioe) {
                _log.error("Error syncing the structure to " + keyFile.getAbsolutePath(), ioe);
            } catch (DataFormatException dfe) {
                _log.error("Error syncing the structure with " + keyFile.getAbsolutePath(), dfe);
            }

            if (exists)
                return structure;
            else
                return null;
        }
        /** Return the name. */

        public String getName() { return "Synchronize Keys to Disk"; }
    }
}
