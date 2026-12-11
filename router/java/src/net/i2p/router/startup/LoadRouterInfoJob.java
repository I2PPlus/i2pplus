package net.i2p.router.startup;
/*
 * free (adj.): unencumbered; not under the control of others
 * Written by jrandom in 2003 and released into the public domain
 * with no warranty of any kind, either expressed or implied.
 * It probably won't make your computer catch on fire, or eat
 * your children, but it might.  Use at your own risk.
 */

import java.io.BufferedInputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.util.concurrent.atomic.AtomicBoolean;
import net.i2p.crypto.EncType;
import net.i2p.crypto.KeyGenerator;
import net.i2p.crypto.SigType;
import net.i2p.data.Certificate;
import net.i2p.data.DataFormatException;
import net.i2p.data.Hash;
import net.i2p.data.PrivateKey;
import net.i2p.data.PublicKey;
import net.i2p.data.SigningPrivateKey;
import net.i2p.data.SigningPublicKey;
import net.i2p.data.router.RouterIdentity;
import net.i2p.data.router.RouterInfo;
import net.i2p.data.router.RouterPrivateKeyFile;
import net.i2p.router.JobImpl;
import net.i2p.router.RouterContext;
import net.i2p.router.BanLogger;
import net.i2p.router.crypto.FamilyKeyCrypto;
import net.i2p.router.networkdb.kademlia.PersistentDataStore;
import net.i2p.util.Log;

/**
 * <p>Run once or twice at startup by {@link StartupJob},
 * and then runs BootCommSystemJob.
 */
class LoadRouterInfoJob extends JobImpl {
    /** <p>Logger for this class. */
    private final Log _log;
    /** <p>Records routers that send bad data. */
    private final BanLogger _banLogger;
    /** <p>Our own router info, read once. */
    private RouterInfo _us;
    /** <p>True once the key length has been checked. */
    private static final AtomicBoolean _keyLengthChecked = new AtomicBoolean();
    /** <p>One chance in this many to rekey if the key is too short. */
    private static final int REKEY_PROBABILITY = 1;

    /**
     * <p>Opens the job's log and initializes the ban logger.
     * @param ctx the router context supplying the log and the ban logger
     */
    public LoadRouterInfoJob(RouterContext ctx) {
        super(ctx);
        _log = ctx.logManager().getLog(LoadRouterInfoJob.class);
        _banLogger = new BanLogger();
        _banLogger.initialize(ctx);
    }

    /**
     * <p>Name of this job.
     *
     * @return the name this job is listed under in the job queue and the logs,
     *         "Load Local RouterInfo"
     */
    @Override
    public String getName() { return "Load Local RouterInfo"; }

    /**
     * <p>Load the local RouterInfo, rebuilding it if the files are missing.
     */
    @Override
    public void runJob() {
        synchronized (getContext().router().routerInfoFileLock) {
            loadRouterInfo();
        }
        if (_us == null) {
            RebuildRouterInfoJob r = new RebuildRouterInfoJob(getContext());
            r.rebuildRouterInfo(false);
            // run a second time
            getContext().jobQueue().addJob(this);
        } else {
            getContext().router().setRouterInfo(_us);
            getContext().messageHistory().initialize(true);
            getContext().jobQueue().addJob(new BootCommSystemJob(getContext()));
        }
    }

    /**
     * <p>Loads {@code router.info} and either {@code router.keys.dat} or
     * {@code router.keys}, both from the identity directory.
     * <p>
     * See CreateRouterInfoJob for file formats.
     */
    private void loadRouterInfo() {
        RouterInfo info = null;
        File rif = CreateRouterInfoJob.infoFile(getContext());
        boolean infoExists = rif.exists();
        File rkf = CreateRouterInfoJob.identityFile(getContext(), CreateRouterInfoJob.KEYS_FILENAME);
        boolean keysExist = rkf.exists();
        File rkf2 = CreateRouterInfoJob.keysFile(getContext());
        boolean keys2Exist = rkf2.exists();

        InputStream fis1 = null; // NOSONAR S2093: conditionally created/closed in complex flow
        try {
            // if we have a routerinfo but no keys, things go bad in a hurry:
            // CRIT   ...rkdb.PublishLocalRouterInfoJob: Internal error - signing private key not known?  rescheduling publish for 30s
            // CRIT      net.i2p.router.Router         : Internal error - signing private key not known? Impossible?
            // CRIT   ...sport.udp.EstablishmentManager: Error in the establisher java.lang.NullPointerException
            // at net.i2p.router.transport.udp.PacketBuilder.buildSessionConfirmedPacket(PacketBuilder.java:574)
            // so pretend the RI isn't there if there is no keyfile
            if (infoExists && (keys2Exist || keysExist)) {
                fis1 = new BufferedInputStream(new FileInputStream(rif));
                info = new RouterInfo();
                info.readBytes(fis1);
                // Catch this here before it all gets worse
                if (!info.isValid())
                    throw new DataFormatException("Our RouterInfo has a bad signature");
                if (_log.shouldDebug())
                    _log.debug("Reading in RouterInfo from " + rif.getAbsolutePath() + " and it has " + info.getAddresses().size() + " addresses");
                // don't reuse if family name changed
                String oldFamily = info.getOption(FamilyKeyCrypto.OPT_NAME);
                if (oldFamily == null) {
                    _us = info;
                } else if (oldFamily.equals(getContext().getProperty(FamilyKeyCrypto.PROP_FAMILY_NAME))) {
                    // This keeps the signature the same across restarts,
                    // which is good because ECDSA creates a different signature each time,
                    // but in some situations such as leaving and re-joining or recreating a family,
                    // or copying router.info to a new router,
                    // could lead to a bad signature being perpetuated forever.
                    // Here we ignore and delete router.info if the sig is invalid.
                    FamilyKeyCrypto fkc = getContext().router().getFamilyKeyCrypto();
                    if (fkc != null && fkc.verifyOurFamily(info)) {
                        _us = info;
                    } else {
                        _log.logAlways(Log.WARN, "NetDb family keys are invalid");
                        // close and delete so we don't infinite loop
                        try { fis1.close(); } catch (IOException ioe2) { /* ignored */ }
                        fis1 = null;
                        rif.delete();
                    }
                } else {
                    _log.logAlways(Log.WARN, "NetDb family name changed");
                    // close and delete so we don't infinite loop
                    try { fis1.close(); } catch (IOException ioe2) { /* ignored */ }
                    fis1 = null;
                    rif.delete();
                }
                if (_us != null) {
                    long now = getContext().clock().now();
                    long riTime = _us.getPublished();
                    if (riTime > now || now - riTime > 45*60*1000) {
                        // prevent netdb store failure and rekey
                        _us = null;
                        if (fis1 != null) try { fis1.close(); } catch (IOException ioe2) { /* ignored */ }
                        fis1 = null;
                        rif.delete();
                    }
                }
            }

            if (keys2Exist || keysExist) {
                KeyData kd = readKeyData(rkf, rkf2);
                PublicKey pubkey = kd.routerIdentity.getPublicKey();
                SigningPublicKey signingPubKey = kd.routerIdentity.getSigningPublicKey();
                PrivateKey privkey = kd.privateKey;
                SigningPrivateKey signingPrivKey = kd.signingPrivateKey;
                SigType stype = signingPubKey.getType();
                EncType etype = pubkey.getType();

                // check if the sigtype or enctype config changed
                SigType cstype = CreateRouterInfoJob.getSigTypeConfig(getContext());
                boolean sigTypeChanged = stype != cstype;
                EncType cetype = CreateRouterInfoJob.getEncTypeConfig(getContext());
                boolean encTypeChanged = etype != cetype;
                if ((sigTypeChanged && getContext().getProperty(CreateRouterInfoJob.PROP_ROUTER_SIGTYPE) == null) ||
                    (encTypeChanged && getContext().getProperty(CreateRouterInfoJob.PROP_ROUTER_ENCTYPE) == null)) {
                    // Not explicitly configured, and default has changed
                    // Give a chance of rekeying for each restart
                    if (getContext().random().nextInt(REKEY_PROBABILITY) > 0) {
                        sigTypeChanged = false;
                        encTypeChanged = false;
                        if (_log.shouldWarn())
                            _log.warn("Deferred RouterInfo rekey from " + stype + '/' + etype + " to " + cstype + '/' + cetype);
                    }
                }

                if (sigTypeChanged || encTypeChanged || shouldRebuild(privkey)) {
                    if (_us != null) {
                        Hash h = _us.getIdentity().getHash();
                        _log.logAlways(Log.WARN, "Deleting old Router Identity [" + h.toShortBase64() + "]");
                        // the netdb hasn't started yet, but we want to delete the RI
                        File f = PersistentDataStore.getRouterInfoFile(getContext(), h);
                        f.delete();
                        // the banlist can be called at any time
                        getContext().banlist().banlistRouterForever(h, "Our previous identity");
                        _banLogger.logBanForever(h, getContext(), "Our previous identity");
                        _us = null;
                    }
                    if (sigTypeChanged)
                        _log.logAlways(Log.WARN, "Rebuilding RouterInfo with new signature type " + cstype);
                    if (encTypeChanged)
                        _log.logAlways(Log.WARN, "Rebuilding RouterInfo with new encryption type " + cetype);
                    // windows... close before deleting
                    if (fis1 != null) {
                        try { fis1.close(); } catch (IOException ioe) { /* ignored */ }
                        fis1 = null;
                    }
                    rif.delete();
                    rkf.delete();
                    rkf2.delete();
                    return;
                }

                getContext().keyManager().setKeys(pubkey, privkey, signingPubKey, signingPrivKey);
            }
        } catch (IOException ioe) {
            _log.log(Log.CRIT, "Error reading RouterInfo from " + rif.getAbsolutePath() + " and the keys from " + rkf.getAbsolutePath(), ioe);
            _us = null;
            // windows... close before deleting
            if (fis1 != null) {
                try { fis1.close(); } catch (IOException ioe2) { /* ignored */ }
                fis1 = null;
            }
            rif.delete();
            rkf.delete();
            rkf2.delete();
        } catch (DataFormatException dfe) {
            _log.log(Log.CRIT, "Corrupt RouterInfo or keys at " + rif.getAbsolutePath() + " / " + rkf.getAbsolutePath(), dfe);
            _us = null;
            // windows... close before deleting
            if (fis1 != null) {
                try { fis1.close(); } catch (IOException ioe) { /* ignored */ }
                fis1 = null;
            }
            rif.delete();
            rkf.delete();
            rkf2.delete();
        } finally {
            if (fis1 != null) try { fis1.close(); } catch (IOException ioe) { /* ignored */ }
        }
    }

    /**
     * <p>Does our RI ElGamal private key length match the configuration?
     * If not, return true.
     *
     * @param privkey the router's ElGamal private key whose data length is checked
     * @return true if the ElGamal key length disagrees with the configured
     *         exponent, so the RouterInfo must be rebuilt; at most once ever
     * @since 0.9.8
     */
    private boolean shouldRebuild(PrivateKey privkey) {
        if (privkey.getType() != EncType.ELGAMAL_2048)
            return false;
        // Prevent returning true more than once, ever.
        // If we are called a second time, it's probably because we failed
        // to delete router.keys for some reason.
        if (!_keyLengthChecked.compareAndSet(false, true))
            return false;
        byte[] pkd = privkey.getData();
        boolean haslong = false;
        for (int i = 0; i < 8; i++) {
            if (pkd[i] != 0) {
                haslong = true;
                break;
            }
        }
        boolean uselong = getContext().keyGenerator().useLongElGamalExponent();
        // transition to a longer key (update to 0.9.8)
        if (uselong && !haslong)
            _log.logAlways(Log.WARN, "Rebuilding RouterInfo with longer key");
        // transition to a shorter key, should be rare (copy files to different hardware,
        // jbigi broke, user overrides in advanced config, ...)
        if (!uselong && haslong)
            _log.logAlways(Log.WARN, "Rebuilding RouterInfo with faster key");
        return uselong != haslong;
    }

    /**
     * <p>Key data container for router information.
     *
     * @since 0.9.16
     */
    public static class KeyData {
        /**
         * <p>Router identity of this router.
         */
        public final RouterIdentity routerIdentity;
        /**
         * <p>ElGamal private key for this router.
         */
        public final PrivateKey privateKey;
        /**
         * <p>Signing private key for this router.
         */
        public final SigningPrivateKey signingPrivateKey;

        /**
         * <p>Pairs a router identity with the private keys that match it.
         * @param ri the identity whose public keys these private keys belong to
         * @param pk the private key matching the identity's encryption public key
         * @param spk the signing private key matching the identity's signing public key
         */
        public KeyData(RouterIdentity ri, PrivateKey pk, SigningPrivateKey spk) {
            routerIdentity = ri;
            privateKey = pk;
            signingPrivateKey = spk;
        }
    }

    /**
     * <p>Read key data from the specified files.
     *
     * @param rkf1 in {@code router.keys} format, tried second
     * @param rkf2 in eepPriv.dat format, tried first
     * @return non-null, throws IOE if neither exists
     * @throws DataFormatException if the stored key pairs do not validate against each other
     * @throws IOException if a key file exists but cannot be opened or read
     * @since 0.9.16
     */
    public static KeyData readKeyData(File rkf1, File rkf2) throws DataFormatException, IOException {
        RouterIdentity ri;
        PrivateKey privkey;
        SigningPrivateKey signingPrivKey;
        if (rkf2.exists()) {
            RouterPrivateKeyFile pkf = new RouterPrivateKeyFile(rkf2);
            ri = pkf.getRouterIdentity();
            if (!pkf.validateKeyPairs())
                throw new DataFormatException("Key pairs invalid");
            privkey = pkf.getPrivKey();
            signingPrivKey = pkf.getSigningPrivKey();
        } else {
            try (InputStream fis = new BufferedInputStream(new FileInputStream(rkf1))) {
                privkey = new PrivateKey();
                privkey.readBytes(fis);
                signingPrivKey = new SigningPrivateKey();
                signingPrivKey.readBytes(fis);
                PublicKey pubkey = new PublicKey();
                pubkey.readBytes(fis);
                SigningPublicKey signingPubKey = new SigningPublicKey();
                signingPubKey.readBytes(fis);

                // validate
                try {
                    if (!pubkey.equals(KeyGenerator.getPublicKey(privkey)))
                        throw new DataFormatException("Key pairs invalid");
                    if (!signingPubKey.equals(KeyGenerator.getSigningPublicKey(signingPrivKey)))
                        throw new DataFormatException("Key pairs invalid");
                } catch (IllegalArgumentException iae) {
                    throw new DataFormatException("Key pairs invalid", iae);
                }

                ri = new RouterIdentity();
                ri.setPublicKey(pubkey);
                ri.setSigningPublicKey(signingPubKey);
                ri.setCertificate(Certificate.NULL_CERT);
            }
        }
        return new KeyData(ri, privkey, signingPrivKey);
    }
}
