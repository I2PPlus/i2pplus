package net.i2p.router.startup;
/*
 * free (adj.): unencumbered; not under the control of others
 * Written by jrandom in 2003 and released into the public domain
 * with no warranty of any kind, either expressed or implied.
 * It probably won't make your computer catch on fire, or eat
 * your children, but it might.  Use at your own risk.
 */

import java.io.BufferedOutputStream;
import java.io.File;
import java.io.IOException;
import java.io.OutputStream;
import java.security.GeneralSecurityException;
import java.util.HashMap;
import java.util.Map;
import java.util.Properties;
import net.i2p.I2PAppContext;
import net.i2p.crypto.EncType;
import net.i2p.crypto.KeyPair;
import net.i2p.crypto.SigType;
import net.i2p.data.Base64;
import net.i2p.data.Certificate;
import net.i2p.data.DataFormatException;
import net.i2p.data.KeyCertificate;
import net.i2p.data.PrivateKey;
import net.i2p.data.PrivateKeyFile;
import net.i2p.data.PublicKey;
import net.i2p.data.SigningPrivateKey;
import net.i2p.data.SigningPublicKey;
import net.i2p.data.SimpleDataStructure;
import net.i2p.data.router.RouterIdentity;
import net.i2p.data.router.RouterInfo;
import net.i2p.router.Job;
import net.i2p.router.JobImpl;
import net.i2p.router.Router;
import net.i2p.router.RouterContext;
import net.i2p.router.util.EventLog;
import net.i2p.util.Log;
import net.i2p.util.SecureFileOutputStream;

/**
 * <p>Warning - misnamed. This creates a new RouterIdentity, i.e.
 * new router keys and hash. It then builds a new RouterInfo
 * and saves all the keys. This is generally run only once, on a new install.
 */
public class CreateRouterInfoJob extends JobImpl {
    /** <p>Logger for this class. */
    private final Log _log;
    /** <p>The job to run after the router info is published. */
    private final Job _next;

    /** <p>Router info filename. */
    public static final String INFO_FILENAME = "router.info";
    /** <p>Old router keys filename. */
    public static final String KEYS_FILENAME = "router.keys";
    /** <p>Router keys filename. */
    public static final String KEYS2_FILENAME = "router.keys.dat";

    /**
     * <p>One of the router's identity files - its key file, the published router info,
     * or the old-format key file - in the identity directory, where this build keeps
     * them. A file of that name still loose in the router directory is found there:
     * the startup pass moves it into the identity directory, and reading it where it
     * sits means a router does not quietly build itself a new identity because the
     * pass has not run yet.
     *
     * @param ctx the context whose directories are searched
     * @param name the file's name, one of the three filename constants above
     * @return the file to read or write, whether or not it exists yet
     * @since 0.9.72+
     */
    public static File identityFile(I2PAppContext ctx, String name) {
        File f = ctx.identityFile(name);
        if (f.exists())
            return f;
        File loose = new File(ctx.getRouterDir(), name);
        return loose.exists() ? loose : f;
    }

    /**
     * <p>The router's own key file: the one file holding its identity keys, read at
     * startup and rewritten whenever the identity is rebuilt. It sits in the identity
     * directory beside the router info built from it, so copying that directory moves
     * the identity to another installation and removing the directory forces a new
     * one.
     *
     * @param ctx the context whose directories are searched
     * @return the key file, whether or not it exists yet
     * @since 0.9.72+
     */
    public static File keysFile(I2PAppContext ctx) {
        return identityFile(ctx, KEYS2_FILENAME);
    }

    /**
     * <p>The router's published router info: the identity from its key file, this
     * router's addresses and its statistics, signed with the key file's signing key.
     * It is derived from the key file and rewritten on every start, so the key file is
     * the one of the two that has to be backed up.
     *
     * @param ctx the context whose directories are searched
     * @return the router info file, whether or not it exists yet
     * @since 0.9.72+
     */
    public static File infoFile(I2PAppContext ctx) {
        return identityFile(ctx, INFO_FILENAME);
    }
    /** <p>Property for router signature type. */
    static final String PROP_ROUTER_SIGTYPE = "router.sigType";
    /** <p>Property for router encryption type.
     * @since 0.9.48 */
    static final String PROP_ROUTER_ENCTYPE = "router.encType";
    /** <p>Signature type chosen for a new router. */
    private static final SigType DEFAULT_SIGTYPE = SigType.EdDSA_SHA512_Ed25519;
    /** <p>Encryption type chosen for a new router. */
    private static final EncType DEFAULT_ENCTYPE = EncType.ECIES_X25519;
    /** <p>Bits of entropy in the packet padding choice. */
    private static final int PADDING_ENTROPY = 32;

    /**
     * <p>Creates a new CreateRouterInfoJob.
     *
     * @param ctx the router context
     * @param next the job to run after creation
     */
    CreateRouterInfoJob(RouterContext ctx, Job next) {
        super(ctx);
        _next = next;
        _log = ctx.logManager().getLog(CreateRouterInfoJob.class);
    }

    @Override
    public String getName() { return "Create New Local Router Info"; }

    @Override
    public void runJob() {
        if (_log.shouldDebug())
            _log.debug("Creating the new RouterInfo");
        // create a new router info and store it where LoadRouterInfoJob looks
        synchronized (getContext().router().routerInfoFileLock) {
            createRouterInfo();
        }
        getContext().jobQueue().addJob(_next);
    }

    /**
     * <p>Writes the router's two identity files into the identity directory:
     * {@code router.info} (standard RI format) and {@code router.keys.dat}. The four
     * individual key files an older build wrote under a key mirror directory are no
     * longer written - they are byte for byte inside {@code router.keys.dat}.
     * <p>
     * {@code router.keys.dat} file format: This is the
     * same "eepPriv.dat" format used by the client code,
     * as documented in {@link PrivateKeyFile}.
     * <p>
     * Old {@code router.keys} file format: Note that this is NOT the
     * same "eepPriv.dat" format used by the client code.
     *  <pre>
     *  - Private key (256 bytes)
     *  - Signing Private key (20 bytes)
     *  - Public key (256 bytes)
     *  - Signing Public key (128 bytes)
     *  Total 660 bytes
     * </pre>
     * <p>
     * Caller must hold Router.routerInfoFileLock.
     *
     * @return the created RouterInfo, or null on failure
     */
    RouterInfo createRouterInfo() {
        RouterContext ctx = getContext();
        SigType type = getSigTypeConfig(ctx);
        RouterInfo info = new RouterInfo();
        try {
            info.setAddresses(ctx.commSystem().createAddresses());
            // not necessary, in constructor
            //info.setPeers(new HashSet());
            info.setPublished(getCurrentPublishDate(ctx));
            EncType etype = getEncTypeConfig(ctx);
            KeyPair keypair = ctx.keyGenerator().generatePKIKeys(etype);
            PublicKey pubkey = keypair.getPublic();
            PrivateKey privkey = keypair.getPrivate();
            SimpleDataStructure[] signingKeypair = ctx.keyGenerator().generateSigningKeys(type);
            SigningPublicKey signingPubKey = (SigningPublicKey)signingKeypair[0];
            SigningPrivateKey signingPrivKey = (SigningPrivateKey)signingKeypair[1];
            RouterIdentity ident = new RouterIdentity();
            Certificate cert = createCertificate(ctx, signingPubKey, pubkey);
            ident.setCertificate(cert);
            ident.setPublicKey(pubkey);
            ident.setSigningPublicKey(signingPubKey);
            byte[] padding;
            int padLen = getPaddingLength(pubkey, signingPubKey);
            if (padLen > 0) {
                padding = new byte[padLen];
                if (padLen <= PADDING_ENTROPY) {
                    ctx.random().nextBytes(padding);
                } else {
                    ctx.random().nextBytes(padding, 0, PADDING_ENTROPY);
                    for (int i = PADDING_ENTROPY; i < padLen; i += PADDING_ENTROPY) {
                        System.arraycopy(padding, 0, padding, i, Math.min(PADDING_ENTROPY, padLen - i));
                    }
                }
                ident.setPadding(padding);
            } else {
                padding = null;
            }
            info.setIdentity(ident);
            Properties stats = ctx.statPublisher().publishStatistics(ident.getHash());
            info.setOptions(stats);

            info.sign(signingPrivKey);

            if (!info.isValid())
                throw new DataFormatException("RouterInfo we just built is invalid: " + info);

            // remove the old-format key file, from either place it may still sit
            identityFile(ctx, KEYS_FILENAME).delete();
            (new File(ctx.getRouterDir(), KEYS_FILENAME)).delete();

            // write router.info
            File ifile = infoFile(ctx);
            try (OutputStream fos1 = new BufferedOutputStream(new SecureFileOutputStream(ifile))) {
                info.writeBytes(fos1);
            }

            // write router.keys.dat
            File kfile = keysFile(ctx);
            PrivateKeyFile pkf = new PrivateKeyFile(kfile, pubkey, signingPubKey, cert,
                                                    privkey, signingPrivKey, padding);
            pkf.write();

            // set or overwrite old random keys
            Map<String, String> map = new HashMap<>(2);
            byte[] rk = new byte[32];
            ctx.random().nextBytes(rk);
            map.put(Router.PROP_IB_RANDOM_KEY, Base64.encode(rk));
            ctx.random().nextBytes(rk);
            map.put(Router.PROP_OB_RANDOM_KEY, Base64.encode(rk));
            ctx.router().saveConfig(map, null);

            ctx.keyManager().setKeys(pubkey, privkey, signingPubKey, signingPrivKey);

            if (_log.shouldInfo())
                _log.info("RouterInfo created -> Stored at " + ifile.getAbsolutePath() +
                          " * Private keys: " + kfile.getAbsolutePath() +
                          " * RouterInfo:" + info);
            ctx.router().eventLog().addEvent(EventLog.REKEYED, ident.calculateHash().toBase64());
        } catch (GeneralSecurityException gse) {
            _log.log(Log.CRIT, "Error building the new RouterInfo", gse);
            info = null;
        } catch (DataFormatException dfe) {
            _log.log(Log.CRIT, "Error building the new RouterInfo", dfe);
            info = null;
        } catch (IOException ioe) {
            _log.log(Log.CRIT, "Error writing out the new RouterInfo", ioe);
            info = null;
        }
        return info;
    }

    /**
     * <p>Padding length to bring a typed key pair up to the two key slots of
     * the identity wire format: 256 bytes for the encryption key and 128 for
     * the signing key. Each slot contributes only what its key leaves of it,
     * never less than nothing - EC P256 64 leaves 192, X25519 and the three
     * ML-KEM hybrids 32 leave 224, Ed25519 32 leaves 96 - and a signing key
     * that overflows its slot (P521 132, RSA 256 and up) leaves none, the
     * extra bytes travelling in the key certificate instead. This is the same
     * rule {@link PublicKey#getPadding(net.i2p.data.KeyCertificate)} and
     * {@link SigningPublicKey#getPadding(net.i2p.data.KeyCertificate)} apply
     * when the identity is read back.
     * <p>A term that went negative used to shorten the padding below what the
     * reader expects, so a PQ encryption key paired with a P521 or RSA signing
     * key wrote a router identity that could not be parsed back in.
     *
     * @param pubkey the encryption public key
     * @param signingPubKey the signing public key
     * @return the padding length in bytes, 0 when both keys fill their slots
     * @since 0.9.72+
     */
    static int getPaddingLength(PublicKey pubkey, SigningPublicKey signingPubKey) {
        return Math.max(0, PublicKey.KEYSIZE_BYTES - pubkey.length()) +
               Math.max(0, SigningPublicKey.KEYSIZE_BYTES - signingPubKey.length());
    }

    /**
     * <p>The configured SigType to expect on read-in.
     *
     * @param ctx the router context
     * @return the configured signature type
     * @since 0.9.16
     */
    public static SigType getSigTypeConfig(RouterContext ctx) {
        SigType cstype = DEFAULT_SIGTYPE;
        String sstype = ctx.getProperty(PROP_ROUTER_SIGTYPE);
        if (sstype != null) {
            SigType ntype = SigType.parseSigType(sstype);
            if (ntype != null)
                cstype = ntype;
        }
        // fallback?
        if (cstype != SigType.DSA_SHA1 && !cstype.isAvailable()) {
            // Loud - a silently downgraded router identity is a weak default.
            ctx.logManager().getLog(CreateRouterInfoJob.class)
               .error("Configured signature type " + cstype + " is not available on this JVM, " +
                      "falling back to legacy 1024-bit DSA-SHA1 for the router identity",
                      new Exception("Why"));
            cstype = SigType.DSA_SHA1;
        }
        return cstype;
    }

    /**
     * <p>The configured EncType to expect on read-in.
     *
     * @param ctx the router context
     * @return the configured encryption type
     * @since 0.9.48
     */
    public static EncType getEncTypeConfig(RouterContext ctx) {
        EncType cstype = DEFAULT_ENCTYPE;
        String sstype = ctx.getProperty(PROP_ROUTER_ENCTYPE);
        if (sstype != null) {
            EncType ntype = EncType.parseEncType(sstype);
            if (ntype != null)
                cstype = ntype;
        }
        // fallback?
        if (cstype != EncType.ELGAMAL_2048 && !cstype.isAvailable())
            cstype = EncType.ELGAMAL_2048;
        return cstype;
    }

    /**
     * <p>We probably don't want to expose the exact time at which a router published its info.
     * perhaps round down to the nearest minute?  10 minutes?  30 minutes?  day?
     *
     * @param context the router context
     * @return the current time as publish date
     */
    static long getCurrentPublishDate(RouterContext context) {
        return context.clock().now();
    }

    /**
     * <p>Only called at startup via {@link LoadRouterInfoJob} and RebuildRouterInfoJob.
     * Not called by periodic RepublishLocalRouterInfoJob.
     * We don't want to change the cert on the fly as it changes the router hash.
     * {@link net.i2p.data.router.RouterInfo#isHidden} checks the capability, but
     * {@link net.i2p.data.router.RouterIdentity#isHidden} checks the cert.
     * There's no reason to ever add a hidden cert?
     *
     * @param ctx the router context, consulted for the hidden property
     * @param spk the signing public key to certify
     * @param pk the encryption public key to certify
     * @return the certificate for a new RouterInfo - probably a null cert.
     * @since 0.9.16 moved from Router
     */
    private static Certificate createCertificate(RouterContext ctx, SigningPublicKey spk, PublicKey pk) {
        if (spk.getType() != SigType.DSA_SHA1 || pk.getType() != EncType.ELGAMAL_2048)
            return new KeyCertificate(spk, pk);
        if (ctx.getBooleanProperty(Router.PROP_HIDDEN))
            return new Certificate(Certificate.CERTIFICATE_TYPE_HIDDEN, null);
        return Certificate.NULL_CERT;
    }
}
