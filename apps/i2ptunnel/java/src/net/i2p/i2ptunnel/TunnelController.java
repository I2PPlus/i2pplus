package net.i2p.i2ptunnel;

import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.security.GeneralSecurityException;
import java.util.ArrayList;
import java.util.Collection;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Properties;
import java.util.Set;
import net.i2p.I2PAppContext;
import net.i2p.I2PException;
import net.i2p.client.I2PClient;
import net.i2p.client.I2PClientFactory;
import net.i2p.client.I2PSession;
import net.i2p.client.I2PSessionException;
import net.i2p.client.streaming.I2PSocketOptions;
import net.i2p.crypto.KeyGenerator;
import net.i2p.crypto.SigType;
import net.i2p.data.DataHelper;
import net.i2p.data.Destination;
import net.i2p.data.KeyCertificate;
import net.i2p.data.PrivateKey;
import net.i2p.data.PrivateKeyFile;
import net.i2p.data.PublicKey;
import net.i2p.data.SigningPrivateKey;
import net.i2p.data.SigningPublicKey;
import net.i2p.data.SimpleDataStructure;
import net.i2p.i2ptunnel.socks.I2PSOCKSTunnel;
import net.i2p.util.FileUtil;
import net.i2p.util.I2PAppThread;
import net.i2p.util.Log;
import net.i2p.util.RandomSource;
import net.i2p.util.SecureFileOutputStream;
import net.i2p.util.SimpleTimer2;
import net.i2p.util.SystemVersion;

/**
 * <p>Coordinate the runtime operation and configuration of a single I2PTunnel.
 * An I2PTunnel tracks one or more I2PTunnelTasks and one or more I2PSessions.
 * Usually one of each.
 * <p>
 * These objects are bundled together under a TunnelControllerGroup where the
 * entire group is stored / loaded from a single config file.
 * <p>
 * This is the class used by several plugins to create tunnels, so
 * take care to maintain the public methods as a stable API.
 */
public class TunnelController implements Logging {
    /** <p>Logger for the tunnel controller. */
    private final Log _log;
    /** <p>The tunnel's configuration properties. Volatile: replaced wholesale by setConfig() on the console thread while readers run on tunnel and log threads. */
    private volatile Properties _config;
    /** <p>File the configuration is saved to. */
    private File _configFile;
    /** <p>The tunnel object being controlled. */
    private final I2PTunnel _tunnel;
    /** <p>Status messages shown on the tunnel page. */
    private final List<String> _messages;
    /** <p>The tunnel's open I2CP sessions. */
    private List<I2PSession> _sessions;
    /** <p>Current state of the tunnel. */
    private volatile TunnelState _state;
    /** <p>The queued private key file check event. */
    private volatile SimpleTimer2.TimedEvent _pkfc;
    /** <p>When the startup delay ends, zero while running. */
    private volatile long _startupDelayEndTime;
    /** <p>Suppress log messages during tunnel restart. Volatile: toggled by the restarting thread, read by log callers. */
    private volatile boolean _suppressLog;
    /**
     * <p>Count of the stops and destroys that have taken effect on this tunnel.
     * Volatile: read by a restart thread waiting out its delay while the console
     * request thread, or another restart, stops the tunnel underneath it.
     */
    private volatile long _lifecycleGeneration;

    /**
     * <p>The tunnel state.
     */
    public enum TunnelState {
        /** <p>Start on load. */
        START_ON_LOAD,
        /** <p>Starting. */
        STARTING,
        /** <p>Running. */
        RUNNING,
        /** <p>Stopping. */
        STOPPING,
        /** <p>Stopped. */
        STOPPED,
        /** <p>Destroying. */
        DESTROYING,
        /** <p>Destroyed. */
        DESTROYED,
        /** <p>Delayed start pending. */
        DELAYED_START_PENDING,
    }

    /**
     * <p>The directory destination-key backups are copied into -
     * {@link I2PAppContext#DESTINATION_BACKUP_DIR_NAME} under the key directory.
     * Public so the console's tunnel page writes where the controller writes,
     * instead of rebuilding the path from its own idea of where key files live.
     *
     * @param ctx the context whose key directory holds the backups
     * @return the backup directory, which may not exist yet
     * @since 0.9.72+
     */
    public static File keyBackupDir(I2PAppContext ctx) {
        return new File(ctx.getKeyDir(), I2PAppContext.DESTINATION_BACKUP_DIR_NAME);
    }

    /** <p>Human-readable description, shown in the tunnel list. */
    public static final String PROP_DESCR = "description";
    /** <p>Base64-encoded I2P destination, for the client types that require one. */
    public static final String PROP_DEST = "targetDestination";
    /** <p>Host the router's I2CP listener is on. */
    public static final String PROP_I2CP_HOST = "i2cpHost";
    /** <p>Port the router's I2CP listener is on. */
    public static final String PROP_I2CP_PORT = "i2cpPort";
    /** <p>Local interface the tunnel binds its localhost side to. */
    public static final String PROP_INTFC = "interface";
    /** <p>Path to the private key file, which may be relative. */
    public static final String PROP_FILE = "privKeyFile";
    /** <p>Local port the tunnel's localhost side listens on. */
    public static final String PROP_LISTEN_PORT = "listenPort";
    /** <p>Display name of the tunnel. */
    public static final String PROP_NAME = "name";
    /** <p>Comma-separated proxy list to chain a client tunnel through. */
    public static final String PROP_PROXIES = "proxyList";
    /** <p>"true" to let client tunnels share tunnels with each other. */
    public static final String PROP_SHARED = "sharedClient";
    /** <p>Host sent in the HTTP Host header while spoofing. */
    public static final String PROP_SPOOFED_HOST = "spoofedHost";
    /** <p>"true" to start the tunnel when the router starts. */
    public static final String PROP_START = "startOnLoad";
    /** <p>Host or IP address of the target on the localhost side. */
    public static final String PROP_TARGET_HOST = "targetHost";
    /** <p>Port of the target on the localhost side. */
    public static final String PROP_TARGET_PORT = "targetPort";
    /** <p>Tunnel type, one of the TYPE_ values below. */
    public static final String PROP_TYPE = "type";
    /** <p>Path to the streaming filter definition file. */
    public static final String PROP_FILTER = "filterDefinition";
        /** <p>Configuration file property. */
        public static final String PROP_CONFIG_FILE = "configFile";
        /** <p>Tunnel gzip property. */
        public static final String PROP_TUN_GZIP = "i2ptunnel.gzip";

    /**
     * <p>Configuration property for the minimum startup delay in seconds.
     * Only applies to server tunnels.
     */
    public static final String PROP_STARTUP_DELAY_MIN = "startupDelayMin";

    /**
     * <p>Configuration property for the maximum startup delay in seconds.
     * Only applies to server tunnels.
     */
    public static final String PROP_STARTUP_DELAY_MAX = "startupDelayMax";

    /** <p>Default minimum startup delay in seconds. */
    public static final int DEFAULT_STARTUP_DELAY_MIN = 0;

    /** <p>Default maximum startup delay in seconds. */
    public static final int DEFAULT_STARTUP_DELAY_MAX = 0;

    /**
     * <p>Configuration property for the minimum shutdown delay in seconds.
     * Only applies to server tunnels.
     * <p>The delay is measured backwards from the router leaving: on a graceful
     * restart the server is stopped this many seconds at least <em>before</em> the
     * router begins its shutdown, so the site is already offline when its tunnels
     * go away. The router defers its own shutdown until every delayed server has
     * stopped.
     */
    public static final String PROP_SHUTDOWN_DELAY_MIN = "shutdownDelayMin";

    /**
     * <p>Configuration property for the maximum shutdown delay in seconds.
     * Only applies to server tunnels.
     * <p>The delay actually used is drawn between this and the minimum, so a site
     * does not go offline at the same offset of every restart. A server with no
     * range - min equal to max - is not delayed at all and stops with the shutdown
     * itself. On a shutdown that has to finish, such as a SIGTERM, the schedule is
     * cut to the time that shutdown is willing to wait.
     */
    public static final String PROP_SHUTDOWN_DELAY_MAX = "shutdownDelayMax";

    /** <p>Default minimum shutdown delay in seconds. */
    public static final int DEFAULT_SHUTDOWN_DELAY_MIN = 0;

    /** <p>Default maximum shutdown delay in seconds. */
    public static final int DEFAULT_SHUTDOWN_DELAY_MAX = 0;

    /** <p>Per-source connection limit over a one-minute window. */
    public static final String PROP_MAX_CONNS_MIN = "i2p.streaming.maxConnsPerMinute";
    /** <p>Per-source connection limit over a one-hour window. */
    public static final String PROP_MAX_CONNS_HOUR = "i2p.streaming.maxConnsPerHour";
    /** <p>Per-source connection limit over a one-day window. */
    public static final String PROP_MAX_CONNS_DAY = "i2p.streaming.maxConnsPerDay";
    /** <p>Connection limit summed over all sources over a one-minute window. */
    public static final String PROP_MAX_TOTAL_CONNS_MIN = "i2p.streaming.maxTotalConnsPerMinute";
    /** <p>Connection limit summed over all sources over a one-hour window. */
    public static final String PROP_MAX_TOTAL_CONNS_HOUR = "i2p.streaming.maxTotalConnsPerHour";
    /** <p>Connection limit summed over all sources over a one-day window. */
    public static final String PROP_MAX_TOTAL_CONNS_DAY = "i2p.streaming.maxTotalConnsPerDay";
    /** <p>Maximum streams open on the tunnel at once. */
    public static final String PROP_MAX_STREAMS = "i2p.streaming.maxConcurrentStreams";
    /** <p>Set "true" once the user has chosen a limit, so the defaults are not written over it. */
    public static final String PROP_LIMITS_SET = "i2p.streaming.limitsManuallySet";
    /** <p>Per-source connection limit over a one-minute window, used when unset. */
    public static final int DEFAULT_MAX_CONNS_MIN = 200;
    /** <p>Per-source connection limit over a one-hour window, used when unset. */
    public static final int DEFAULT_MAX_CONNS_HOUR = 1200;
    /** <p>Per-source connection limit over a one-day window, used when unset. */
    public static final int DEFAULT_MAX_CONNS_DAY = 4000;
    /** <p>All-source connection limit over a one-minute window, used when unset. */
    public static final int DEFAULT_MAX_TOTAL_CONNS_MIN = 800;
    /** <p>All-source connection limit over a one-hour window, used when unset. */
    public static final int DEFAULT_MAX_TOTAL_CONNS_HOUR = 4800;
    /** <p>All-source connection limit over a one-day window, used when unset. */
    public static final int DEFAULT_MAX_TOTAL_CONNS_DAY = 19200;
    /** <p>Maximum concurrent streams used when unset. */
    public static final int DEFAULT_MAX_STREAMS = 400;

        /** <p>Streaming limit action property. */
        public static final String PROP_LIMIT_ACTION = "i2p.streaming.limitAction";

        /** <p>Option prefix. */
        public static final String PFX_OPTION = "option.";

    /** <p>Option keeping the client key across restarts. */
    private static final String OPT_PERSISTENT = PFX_OPTION + "persistentClientKey";
    /** <p>Config key to bundle reply keys. */
    public static final String OPT_BUNDLE_REPLY = PFX_OPTION + "shouldBundleReplyInfo";
    /** <p>Option setting the transient tags sent per session. */
    private static final String OPT_TAGS_SEND = PFX_OPTION + "crypto.tagsToSend";
    /** <p>Option setting the low tag replenishment threshold. */
    private static final String OPT_LOW_TAGS = PFX_OPTION + "crypto.lowTagThreshold";
    /** <p>Option setting the signature type of the tunnel key. */
    private static final String OPT_SIG_TYPE = PFX_OPTION + I2PClient.PROP_SIGTYPE;
        /** <p>Option naming an alternate private key file. */
        private static final String OPT_ALT_PKF = PFX_OPTION + I2PTunnelServer.PROP_ALT_PKF;

    /**
     * <p>Streaming connection limit options.
     */
    private static final String OPT_MAX_CONNS_MIN = PFX_OPTION + PROP_MAX_CONNS_MIN;
    /** <p>Option limiting connections per hour. */
    private static final String OPT_MAX_CONNS_HOUR = PFX_OPTION + PROP_MAX_CONNS_HOUR;
    /** <p>Option limiting connections per day. */
    private static final String OPT_MAX_CONNS_DAY = PFX_OPTION + PROP_MAX_CONNS_DAY;
    /** <p>Option limiting all connections per minute. */
    private static final String OPT_MAX_TOTAL_CONNS_MIN = PFX_OPTION + PROP_MAX_TOTAL_CONNS_MIN;
    /** <p>Option limiting all connections per hour. */
    private static final String OPT_MAX_TOTAL_CONNS_HOUR = PFX_OPTION + PROP_MAX_TOTAL_CONNS_HOUR;
    /** <p>Option limiting all connections per day. */
    private static final String OPT_MAX_TOTAL_CONNS_DAY = PFX_OPTION + PROP_MAX_TOTAL_CONNS_DAY;
    /** <p>Option limiting simultaneous streams. */
    private static final String OPT_MAX_STREAMS = PFX_OPTION + PROP_MAX_STREAMS;
    /** <p>Option marking the connection limits as set. */
    private static final String OPT_LIMITS_SET = PFX_OPTION + PROP_LIMITS_SET;
    /** <p>Config key for max posts (delegated to HTTPServer). */
    public static final String OPT_POST_MAX = PFX_OPTION + I2PTunnelHTTPServer.OPT_POST_MAX;
    /** <p>Config key for max total posts (delegated to HTTPServer). */
    public static final String OPT_POST_TOTAL_MAX = PFX_OPTION + I2PTunnelHTTPServer.OPT_POST_TOTAL_MAX;

        /** <p>Option choosing the action when limits are hit. */
        private static final String OPT_LIMIT_ACTION = PFX_OPTION + PROP_LIMIT_ACTION;
    /** <p>Option turning I2CP gzip compression on or off. */
    private static final String OPT_I2CP_GZIP = PFX_OPTION + I2PClient.PROP_GZIP;

    /** <p>Option listing the lease set encryption types. */
    private static final String OPT_ENCTYPE = PFX_OPTION + "i2cp.leaseSetEncType";

        /** <p>Option setting the outbound message priority. */
        private static final String OPT_PRIORITY = PFX_OPTION + "outbound.priority";

    /** <p>Outbound HTTP CONNECT proxy for tunnelling, optionally via an outproxy. */
    public static final String TYPE_CONNECT = "connectclient";
    /** <p>HTTP server that also runs a proxy port on the same destination. */
    public static final String TYPE_HTTP_BIDIR_SERVER = "httpbidirserver";
    /** <p>Outbound HTTP proxy. */
    public static final String TYPE_HTTP_CLIENT = "httpclient";
    /** <p>HTTP server forwarding requests to a localhost target, spoofing the Host header. */
    public static final String TYPE_HTTP_SERVER = "httpserver";
    /** <p>Outbound IRC client. */
    public static final String TYPE_IRC_CLIENT = "ircclient";
    /** <p>IRC server forwarding to a localhost target. */
    public static final String TYPE_IRC_SERVER = "ircserver";
    /** <p>Outbound SOCKS4a/5 proxy. */
    public static final String TYPE_SOCKS = "sockstunnel";
    /** <p>Outbound SOCKS proxy that also runs the IRC filters over the connection. */
    public static final String TYPE_SOCKS_IRC = "socksirctunnel";
    /** <p>Client listening on a local port and forwarding to a fixed destination. */
    public static final String TYPE_STD_CLIENT = "client";
    /** <p>Server forwarding incoming streams to a localhost host and port. */
    public static final String TYPE_STD_SERVER = "server";
    /** <p>Client in the UI and I2P side but a server on the localhost side. */
    public static final String TYPE_STREAMR_CLIENT = "streamrclient";
    /** <p>Server in the UI and I2P side but a client on the localhost side. */
    public static final String TYPE_STREAMR_SERVER = "streamrserver";

    /**
     * <p>This is guaranteed to be available.
     */
    public static final SigType PREFERRED_SIGTYPE;
    static {
        if (SystemVersion.isGNU() || SystemVersion.isAndroid()) {
            if (SigType.ECDSA_SHA256_P256.isAvailable())
                PREFERRED_SIGTYPE = SigType.ECDSA_SHA256_P256;
            else
                PREFERRED_SIGTYPE = SigType.DSA_SHA1;
        } else {
            PREFERRED_SIGTYPE = SigType.EdDSA_SHA512_Ed25519;
        }
    }

    /**
     * <p>Create a new controller for a tunnel out of the specific config options.
     * The config may contain a large number of options - only ones that begin in
     * the prefix should be used (and, in turn, that prefix should be stripped off
     * before being interpreted by this controller)
     * <p>
     * If config contains the "configFile" property, it will be set as the config path
     * and may be retrieved with {@link #getConfigFile()}.
     * <p>
     * Defaults in config properties are not recommended, they may or may not be honored.
     *
     * @param config original key=value mapping non-null
     * @param prefix beginning of key values that are relevant to this tunnel
     */
    public TunnelController(Properties config, String prefix) {
        this(config, prefix, true);
    }

    /**
     * <p>Create a new controller for a tunnel out of the specific config options.
     * The config may contain a large number of options - only ones that begin in
     * the prefix should be used (and, in turn, that prefix should be stripped off
     * before being interpreted by this controller)
     * <p>
     * If config contains the "configFile" property, it will be set as the config path
     * and may be retrieved with getConfigFile().
     * <p>
     * Defaults in config properties are not recommended, they may or may not be honored.
     *
     * @param config original key=value mapping non-null
     * @param prefix beginning of key values that are relevant to this tunnel
     * @param createKey for servers, whether we want to create a brand new destination
     *                  with private keys at the location specified or not (does not
     *                  overwrite existing ones)
     */
    public TunnelController(Properties config, String prefix, boolean createKey) {
        _tunnel = new I2PTunnel(this);
        _log = I2PAppContext.getGlobalContext().logManager().getLog(TunnelController.class);
        setConfig(config, prefix);
        _messages = new ArrayList<>(4);
        boolean keyOK = true;
        if (createKey && (!isClient() || getPersistentClientKey())) {
            keyOK = createPrivateKey();
            if (keyOK && !isClient() && !getType().equals(TYPE_STREAMR_SERVER)) {
                // check rv?
                createAltPrivateKey();
            }
        }
        _state = keyOK && getStartOnLoad() ? TunnelState.START_ON_LOAD : TunnelState.STOPPED;
    }

    /**
     * <p>The I2PTunnel
     * <p>
     * for advanced plugin usage.
     * @return the I2PTunnel client built around this controller, which holds the I2CP
     * session and runs the tunnel on {@link #startTunnel}
     */
    public I2PTunnel getTunnel() {
        return _tunnel;
    }

    /**
     * <p>Create a new private key, if no filename is specified or creation fails.
     * @return true if the key file already existed or a new one was written
     */
    private boolean createPrivateKey() {
        I2PClient client = I2PClientFactory.createClient();
        File keyFile = getPrivateKeyFile();
        if (keyFile == null) {
            log("No filename specified for the private key");
            return false;
        }

        if (keyFile.exists()) {
            return true;
        } else {
            File parent = keyFile.getParentFile();
            if ( (parent != null) && (!parent.exists()) )
                parent.mkdirs();
        }
        try (FileOutputStream fos = new SecureFileOutputStream(keyFile)) {
            SigType stype = PREFERRED_SIGTYPE;
            String st = _config.getProperty(OPT_SIG_TYPE);
            if (st != null) {
                SigType type = SigType.parseSigType(st);
                if (type != null && type.isAvailable())
                    stype = type;
                else
                    log("Unsupported signature type " + st + ", reverting to " + stype);
            }
            Destination dest = client.createDestination(fos, stype);
            String destStr = dest.toBase64();
            log("Private key created and saved in " + keyFile.getAbsolutePath());
            log("You should backup this file in a secure place.");
            log("New destination: " + destStr);
            String b32 = dest.toBase32();
            log("Base32: " + b32);
            File backupDir = keyBackupDir(I2PAppContext.getGlobalContext());
            if (backupDir.isDirectory() || backupDir.mkdir()) {
                String name = b32 + '-' + I2PAppContext.getGlobalContext().clock().now() + ".dat";
                File backup = new File(backupDir, name);
                if (FileUtil.copy(keyFile, backup, false, true)) {
                    SecureFileOutputStream.setPerms(backup);
                    log("Private key backup saved to " + backup.getAbsolutePath());
                }
            }
        } catch (I2PException ie) {
            if (_log.shouldError())
                _log.error("Error creating new destination", ie);
            log("✖ Error creating new destination: " + ie.getMessage());
            return false;
        } catch (IOException ioe) {
            if (_log.shouldError())
                _log.error("Error creating writing the destination to " + keyFile.getAbsolutePath(), ioe);
            log("✖ Error writing the keys to " + keyFile.getAbsolutePath());
            return false;
        }
        return true;
    }

    /**
     * <p>Creates alternate Destination with the same encryption keys as the primary Destination,
     * but a different signing key.
     * <p>
     * Must have already called {@link #createPrivateKey()} successfully.
     * Does nothing unless option OPT_ALT_PKF is set with the privkey file name.
     * Does nothing if the file already exists.
     *
     * @return true if the alternate key file already existed or a new one was
     *         written, false if the option or signature type disallows it
     */
    private boolean createAltPrivateKey() {
        if (PREFERRED_SIGTYPE == SigType.DSA_SHA1)
            return false;
        File keyFile = getPrivateKeyFile();
        if (keyFile == null)
            return false;
        if (!keyFile.exists())
            return false;
        File altFile = getAlternatePrivateKeyFile();
        if (altFile == null)
            return false;
        if (altFile.equals(keyFile))
            return false;
        if (altFile.exists())
            return true;
        PrivateKeyFile pkf = new PrivateKeyFile(keyFile);
        try {
            Destination dest = pkf.getDestination();
            if (dest == null)
                return false;
            if (dest.getSigType() != SigType.DSA_SHA1)
                return false;
            PublicKey pub = dest.getPublicKey();
            PrivateKey priv = pkf.getPrivKey();
            SimpleDataStructure[] signingKeys = KeyGenerator.getInstance().generateSigningKeys(PREFERRED_SIGTYPE);
            SigningPublicKey signingPubKey = (SigningPublicKey) signingKeys[0];
            SigningPrivateKey signingPrivKey = (SigningPrivateKey) signingKeys[1];
            Destination d = createAltDestination(pub, signingPubKey);

            try (FileOutputStream out = new SecureFileOutputStream(altFile)) {
                d.writeBytes(out);
                priv.writeBytes(out);
                signingPrivKey.writeBytes(out);
            }

            String destStr = d.toBase64();
            log("✔ Alternate private key created and saved in " + altFile.getAbsolutePath());
            log("• You should backup this file in a secure place.");
            log("• New alternate destination: " + destStr);
            String b32 = d.toBase32();
            log("• Base32: " + b32);
            File backupDir = keyBackupDir(I2PAppContext.getGlobalContext());
            if (backupDir.isDirectory() || backupDir.mkdir()) {
                String name = b32 + '-' + I2PAppContext.getGlobalContext().clock().now() + ".dat";
                File backup = new File(backupDir, name);
                if (FileUtil.copy(altFile, backup, false, true)) {
                    SecureFileOutputStream.setPerms(backup);
                    log("✔ Alternate private key backup saved to " + backup.getAbsolutePath());
                }
            }
            return true;
        } catch (GeneralSecurityException e) {
            log("✖ Error creating keys " + e);
            return false;
        } catch (I2PSessionException e) {
            log("✖ Error creating keys " + e);
            return false;
        } catch (I2PException e) {
            log("✖ Error creating keys " + e);
            return false;
        } catch (IOException e) {
            log("✖ Error creating keys " + e);
            return false;
        } catch (RuntimeException e) {
            log("✖ Error creating keys " + e);
            return false;
        }
    }

    /**
     * <p>The destination for an alternate key file: the encryption key we are
     * keeping, a new signing key, and the certificate and padding that describe
     * that pair. The certificate names the encryption type of the key actually
     * held rather than assuming ElGamal, so a destination generated elsewhere
     * with a typed encryption key keeps its shape; a key of unknown type has no
     * code to put in the certificate and stays ElGamal, as the one-argument
     * certificate writes it.
     *
     * @param pub the encryption key of the destination being re-keyed, not null
     * @param signingPubKey the new signing public key, not null
     * @return a fully set destination, ready to write, its key block the 384
     *         bytes the reader expects
     * @since 0.9.72+
     */
    static Destination createAltDestination(PublicKey pub, SigningPublicKey signingPubKey) {
        Destination d = new Destination();
        d.setPublicKey(pub);
        d.setSigningPublicKey(signingPubKey);
        d.setCertificate(pub.getType() != null ? new KeyCertificate(signingPubKey, pub)
                                               : new KeyCertificate(signingPubKey));
        // The padding fills whatever each key slot leaves of itself, 256 bytes
        // for the encryption key and 128 for the signing key. A key at or wider
        // than its slot leaves nothing of that slot.
        int padLen = Math.max(0, PublicKey.KEYSIZE_BYTES - pub.length()) +
                     Math.max(0, SigningPublicKey.KEYSIZE_BYTES - signingPubKey.length());
        if (padLen > 0) {
            byte[] pad = new byte[padLen];
            RandomSource.getInstance().nextBytes(pad);
            d.setPadding(pad);
        }
        return d;
    }

    /**
     * <p>Passed to {@link #startTunnelBackground(long)} by a caller that has no
     * pending start to invalidate and wants the tunnel started whatever has
     * happened to it since.
     */
    private static final long ANY_GENERATION = -1;

    /**
     * <p>Starts the tunnel in a background thread.
     * <p>
     * This method spawns a new thread to start the tunnel, allowing
     * the calling thread to return immediately. The tunnel state
     * transitions to STARTING, and the actual startup is performed
     * in the background thread.
     * </p>
     *
     * @see #startTunnel()
     */
    public void startTunnelBackground() {
        startTunnelBackground(ANY_GENERATION);
    }

    /**
     * <p>Starts the tunnel in a background thread unless a stop or a destroy has
     * taken effect since the caller read {@link #getLifecycleGeneration()}.
     * <p>
     * A restart is a stop, a delay for the sockets to close, then a start, and
     * the delay is not on the caller's thread any more, so the start is queued
     * against state that another request may have changed in the meantime - a
     * stop, a delete or a second restart committed from a different console tab.
     * Without this check the stale start wins and the tunnel comes back up after
     * the operator took it down.
     *
     * @param generation the generation the caller stopped the tunnel at, or
     *                   {@link #ANY_GENERATION} to start regardless
     * @return true if the tunnel was handed a start, false if it was superseded
     *         or was not stopped in the first place
     * @since 0.9.72+
     */
    public boolean startTunnelBackground(long generation) {
        synchronized (this) {
            if (!isStartStillValid(generation, _lifecycleGeneration)) {
                if (_log.shouldInfo())
                    _log.info("Skipping the start of " + getName() +
                              " -> Superseded by a stop or a destroy");
                return false;
            }
            if (_state != TunnelState.STOPPED && _state != TunnelState.START_ON_LOAD && _state != TunnelState.DELAYED_START_PENDING)
                return false;
            changeState(TunnelState.STARTING);
        }
        new I2PAppThread(new Runnable() { public void run() { startTunnel(); } }, "TunStart").start();
        return true;
    }

    /**
     * <p>Whether a start queued against a lifecycle generation still describes what
     * the caller asked for. A start is queued behind a delay, and anything that
     * stops or destroys the tunnel during that delay supersedes it.
     *
     * @param requested the generation the caller stopped the tunnel at, or
     *                  {@link #ANY_GENERATION} for a caller with nothing to
     *                  invalidate
     * @param current the tunnel's generation right now
     * @return true to go ahead with the start, false to drop it
     * @since 0.9.72+
     */
    public static boolean isStartStillValid(long requested, long current) {
        return requested == ANY_GENERATION || requested == current;
    }

    /**
     * <p>How many times this tunnel has been stopped or destroyed. Read it before
     * stopping the tunnel and hand it to
     * {@link #startTunnelBackground(long)} to have a queued start dropped if
     * anything else has taken the tunnel down since.
     *
     * @return the lifecycle generation, starting at zero and incremented by each
     *         stop and each destroy
     * @since 0.9.72+
     */
    public long getLifecycleGeneration() {
        return _lifecycleGeneration;
    }

    /**
     * <p>Start up the tunnel (if it isn't already running).
     */
    public void startTunnel() {
        synchronized (this) {
            if (_state != TunnelState.STOPPED && _state != TunnelState.START_ON_LOAD && _state != TunnelState.STARTING) {
                if (_state == TunnelState.RUNNING) {
                    if (_log.shouldInfo()) {_log.info("Already running");}
                    log("✖ Tunnel " + getName() + " is already running");
                }
                return;
            }
            changeState(TunnelState.STARTING);
        }
        try {
            doStartTunnel();
        } catch (RuntimeException e) {
            // The producer's message carries the reason (a bad key file names the
            // file and says what is wrong with it); the cause chain and trace go to
            // the log so nothing is lost for the few failures that do not.
            String why = e.getMessage() != null ? e.getMessage() : e.getClass().getSimpleName();
            _log.error("Error starting tunnel [" + getName() + "]\n* " + why, e);
            log("✖ Error starting tunnel [" + getName() + "] -> " + why);
            // if we don't acquire() then the release() in stopTunnel() won't work
            acquire();
            stopTunnel();
        }
    }

    /**
     * <p>Configures and controls a single tunnel.
     * <p>
     * Contains persistent configuration (loaded/saved from config file) and runtime state.
     * Used to start, stop, and monitor individual tunnels. Generally one
     * TunnelController per user-configured tunnel, though some (e.g. shared clients)
     * may have multiple.
     * <p>
     * Bundled under TunnelControllerGroup for storage/loading from single config file.
     * Used by plugins to create tunnels - maintain public methods as stable API.
     */
    private void doStartTunnel() {
        synchronized (this) {
            if (_state != TunnelState.STARTING) {return;}
        }

        String type = getType();
        if ( (type == null) || (type.length() <= 0) ) {
            changeState(TunnelState.STOPPED);
            if (_log.shouldError()) {_log.error("Cannot start tunnel - no type specified");}
            return;
        }
        // Config options may have changed since instantiation, so do this again.
        // Or should we take it out of the constructor completely?
        if (!isClient() || getPersistentClientKey()) {
            boolean ok = createPrivateKey();
            if (!ok) {
                changeState(TunnelState.STOPPED);
                log("✖ Failed to start tunnel [" + getName() + "] as private key file could not be created");
                return;
            }
            if (!isClient() && !getType().equals(TYPE_STREAMR_SERVER)) {createAltPrivateKey();} // check rv?
        }
        setI2CPOptions();
        setSessionOptions();
        if (TYPE_HTTP_CLIENT.equals(type)) {startHttpClient();}
        else if(TYPE_IRC_CLIENT.equals(type)) {startIrcClient();}
        else if(TYPE_SOCKS.equals(type)) {startSocksClient();}
        else if(TYPE_SOCKS_IRC.equals(type)) {startSocksIRCClient();}
        else if(TYPE_CONNECT.equals(type)) {startConnectClient();}
        else if (TYPE_STD_CLIENT.equals(type)) {startClient();}
        else if (TYPE_STREAMR_CLIENT.equals(type)) {startStreamrClient();}
        else if (TYPE_STD_SERVER.equals(type)) {startServer();}
        else if (TYPE_HTTP_SERVER.equals(type)) {startHttpServer();}
        else if (TYPE_HTTP_BIDIR_SERVER.equals(type)) {startHttpBidirServer();}
        else if (TYPE_IRC_SERVER.equals(type)) {startIrcServer();}
        else if (TYPE_STREAMR_SERVER.equals(type)) {startStreamrServer();}
        else {
            changeState(TunnelState.STOPPED);
            if (_log.shouldError()) {_log.error("Cannot start tunnel - unknown type [" + type + "]");}
            return;
        }
        acquire();
        changeState(TunnelState.RUNNING);
        if ((!isClient() || getPersistentClientKey()) && getIsOfflineKeysAnySession()) {
            File f = getPrivateKeyFile();
            File f2 = getAlternatePrivateKeyFile();
            // cancel any existing checker (e.g. on restart) before scheduling a new one
            if (_pkfc != null) {_pkfc.cancel();}
            _pkfc = new PKFChecker(f, f2);
            _pkfc.schedule(5*60*1000L);
        }
    }

    /** <p>Starts an http proxy client tunnel. */
    private void startHttpClient() {
        setListenOn();
        String listenPort = getListenPort();
        String proxyList = getProxyList();
        String sharedClient = getSharedClient();
        if (proxyList == null)
            _tunnel.runHttpClient(new String[] { listenPort, sharedClient }, this);
        else
            _tunnel.runHttpClient(new String[] { listenPort, sharedClient, proxyList }, this);
    }

    /** <p>Starts a connect client tunnel. */
    private void startConnectClient() {
        setListenOn();
        String listenPort = getListenPort();
        String proxyList = getProxyList();
        String sharedClient = getSharedClient();
        if (proxyList == null)
            _tunnel.runConnectClient(new String[] { listenPort, sharedClient }, this);
        else
            _tunnel.runConnectClient(new String[] { listenPort, sharedClient, proxyList }, this);
    }

    /** <p>Starts an IRC client tunnel. */
    private void startIrcClient() {
        setListenOn();
        String listenPort = getListenPort();
        String dest = getTargetDestination();
        String sharedClient = getSharedClient();
        if (getPersistentClientKey()) {
            String privKeyFile = getPrivKeyFile();
            _tunnel.runIrcClient(new String[] { listenPort, dest, sharedClient, privKeyFile }, this);
        } else {
            _tunnel.runIrcClient(new String[] { listenPort, dest, sharedClient }, this);
        }
    }

    /** <p>Starts a SOCKS proxy client tunnel. */
    private void startSocksClient() {
        setListenOn();
        String listenPort = getListenPort();
        String sharedClient = getSharedClient();
        String proxyList = getProxyList();
        if (proxyList != null) {
            // set the outproxy property the socks tunnel wants
            Properties props = _tunnel.getClientOptions();
            if (!props.containsKey(I2PSOCKSTunnel.PROP_PROXY_DEFAULT))
                props.setProperty(I2PSOCKSTunnel.PROP_PROXY_DEFAULT, proxyList);
        }
        if (getPersistentClientKey()) {
            String privKeyFile = getPrivKeyFile();
            _tunnel.runSOCKSTunnel(new String[] { listenPort, "false", privKeyFile }, this);
        } else {
            _tunnel.runSOCKSTunnel(new String[] { listenPort, sharedClient }, this);
        }
    }

        /** <p>Starts a combined SOCKS and IRC client tunnel. */
        private void startSocksIRCClient() {
        setListenOn();
        String listenPort = getListenPort();
        String sharedClient = getSharedClient();
        String proxyList = getProxyList();
        if (proxyList != null) {
            // set the outproxy property the socks tunnel wants
            Properties props = _tunnel.getClientOptions();
            if (!props.containsKey(I2PSOCKSTunnel.PROP_PROXY_DEFAULT))
                props.setProperty(I2PSOCKSTunnel.PROP_PROXY_DEFAULT, proxyList);
        }
        if (getPersistentClientKey()) {
            String privKeyFile = getPrivKeyFile();
            _tunnel.runSOCKSIRCTunnel(new String[] { listenPort, "false", privKeyFile }, this);
        } else {
            _tunnel.runSOCKSIRCTunnel(new String[] { listenPort, sharedClient }, this);
        }
    }

    /** <p>Starts a streaming client tunnel. */
    private void startStreamrClient() {
        String targetHost = getTargetHost();
        String targetPort = getListenPort();
        String dest = getTargetDestination();
        _tunnel.runStreamrClient(new String[] { targetHost, targetPort, dest }, this);
    }

    /**
     * <p>Streamr server is a UDP client, use the targetPort field for listenPort.
     */
    private void startStreamrServer() {
        String listenOn = getListenOnInterface();
        if ( (listenOn != null) && (!listenOn.isEmpty()) ) {
            _tunnel.runListenOn(new String[] { listenOn }, this);
        }
        String listenPort = getTargetPort();
        String privKeyFile = getPrivKeyFile();
        _tunnel.runStreamrServer(new String[] { listenPort, privKeyFile }, this);
    }

    /**
     * <p>
     * Note the fact that we are using some sessions, so that they don't get closed by some other tunnels.
     */
    private void acquire() {
        List<I2PSession> sessions = _tunnel.getSessions();
        if (!sessions.isEmpty()) {
            for (int i = 0; i < sessions.size(); i++) {
                I2PSession session = sessions.get(i);
                if (_log.shouldInfo()) {_log.info("Acquiring session " + session);}
                TunnelControllerGroup group = TunnelControllerGroup.getInstance();
                if (group != null) {group.acquire(this, session);}
            }
            _sessions = sessions;
        } else {
            if (_log.shouldInfo()) {
                _log.info("No sessions to acquire for " + getName() + " [Standby mode]");
            }
        }
    }

    /**
     * <p>Note the fact that we are no longer using some sessions, and if
     * no other tunnels are using them, close them.
     *
     * @param sessions the sessions to release, empty for none
     */
    private void release(Collection<I2PSession> sessions) {
        if (!sessions.isEmpty()) {
            for (I2PSession s : sessions) {
                if (_log.shouldInfo()) {_log.info("Releasing session " + s);}
                TunnelControllerGroup group = TunnelControllerGroup.getInstance();
                if (group != null) {
                    String idleTimeout = "";
                    if (getClientOptionProps().getProperty("i2cp.closeIdleTime") != null) {
                        idleTimeout = getClientOptionProps().getProperty("i2cp.closeIdleTime") + "m";
                    }
                    group.release(this, s);
                    if (_log.shouldInfo()) {
                        _log.info("Closing tunnels for: " + getName() + (idleTimeout != null && !idleTimeout.isEmpty() ? " -> No activity detected for " + idleTimeout : ""));
                    }
                }
            }
            // drop references to the now-released sessions; getAllSessions() tolerates null
            _sessions = null;
        } else if (_log.shouldInfo()) {_log.info("No sessions to release for " + getName());}
    }

    /**
     * <p>Get all the sessions we may be using.
     *
     * @return a copy, non-null
     */
    private Collection<I2PSession> getAllSessions() {
        // We use _sessions AND the tunnel sessions as
        // _sessions will be null for delay-open tunnels - see acquire().
        // We want the current sessions.
        Set<I2PSession> sessions = new HashSet<>(_tunnel.getSessions());
        if (_sessions != null) {sessions.addAll(_sessions);}
        return sessions;
    }

    /** <p>Starts a generic client tunnel. */
    private void startClient() {
        setListenOn();
        String listenPort = getListenPort();
        String dest = getTargetDestination();
        String sharedClient = getSharedClient();
        if (getPersistentClientKey()) {
            String privKeyFile = getPrivKeyFile();
            _tunnel.runClient(new String[] { listenPort, dest, sharedClient, privKeyFile }, this);
        } else {_tunnel.runClient(new String[] { listenPort, dest, sharedClient }, this);}
    }

    /** <p>Starts a generic server tunnel. */
    private void startServer() {
        String targetHost = getTargetHost();
        String targetPort = getTargetPort();
        String privKeyFile = getPrivKeyFile();
        _tunnel.runServer(new String[] { targetHost, targetPort, privKeyFile }, this);
    }

    /** <p>Starts an http server tunnel. */
    private void startHttpServer() {
        String targetHost = getTargetHost();
        String targetPort = getTargetPort();
        String spoofedHost = getSpoofedHost();
        String privKeyFile = getPrivKeyFile();
        _tunnel.runHttpServer(new String[] { targetHost, targetPort, spoofedHost, privKeyFile }, this);
    }

    /** <p>Starts a bidirectional http server tunnel. */
    private void startHttpBidirServer() {
        setListenOn();
        String targetHost = getTargetHost();
        String targetPort = getTargetPort();
        String listenPort = getListenPort();
        String spoofedHost = getSpoofedHost();
        String privKeyFile = getPrivKeyFile();
        _tunnel.runHttpBidirServer(new String[] { targetHost, targetPort, listenPort, spoofedHost, privKeyFile }, this);
    }

    /** <p>Starts an IRC server tunnel. */
    private void startIrcServer() {
        String targetHost = getTargetHost();
        String targetPort = getTargetPort();
        String privKeyFile = getPrivKeyFile();
        _tunnel.runIrcServer(new String[] { targetHost, targetPort, privKeyFile }, this);
    }

    /** <p>Sets the local address the tunnel listens on. */
    private void setListenOn() {
        String listenOn = getListenOnInterface();
        if ( (listenOn != null) && (!listenOn.isEmpty()) ) {
            _tunnel.runListenOn(new String[] { listenOn }, this);
        }
    }

    /**
     * <p>These are the ones stored with a prefix of "option."
     * Defaults in config properties are not honored.
     *
     * @return keys with the "option." prefix stripped, non-null
     *         Much better than {@link #getClientOptions()}
     */
    public Properties getClientOptionProps() {
        Properties opts = new Properties();
        for (Map.Entry<Object, Object> e : _config.entrySet()) {
            String key = (String) e.getKey();
            if (key.startsWith(PFX_OPTION)) {
                key = key.substring(PFX_OPTION.length());
                String val = (String) e.getValue();
                opts.setProperty(key, val);
            }
        }
        return opts;
    }

    /** <p>Applies the session-level options to the tunnel. */
    private void setSessionOptions() {
        Properties opts = getClientOptionProps();
        // targetDestination does NOT start with "option.", but we still want
        // to allow a change on the fly, so we pass it through this way,
        // as a "spoofed" option. Since 0.9.9.
        String target = getTargetDestination();
        if (target != null)
            opts.setProperty(PROP_DEST, target);
        // Ditto outproxy list. Since 0.9.12.
        String proxies = getProxyList();
        if (proxies != null)
            opts.setProperty(PROP_PROXIES, proxies);
        // Ditto spoof host. Since 0.9.15.
        String spoofhost = getSpoofedHost();
        if (spoofhost != null)
            opts.setProperty(PROP_SPOOFED_HOST, spoofhost);
        // Ditto target host/port. Since 0.9.15.
        String targethost = getTargetHost();
        if (targethost != null)
            opts.setProperty(PROP_TARGET_HOST, targethost);
        String targetport = getTargetPort();
        if (targetport != null)
            opts.setProperty(PROP_TARGET_PORT, targetport);
        _tunnel.setClientOptions(opts);
    }

    /** <p>Applies the I2CP options from the config to the tunnel. */
    private void setI2CPOptions() {
        String host = getI2CPHost();
        if ( (host != null) && (!host.isEmpty()) )
            _tunnel.host = host;
        // woohah, special casing for people with ipv6/etc
        if ("localhost".equals(_tunnel.host)) {_tunnel.host = "127.0.0.1";}
        String port = getI2CPPort();
        if ( (port != null) && (!port.isEmpty()) ) {
            try {
                int portNum = Integer.parseInt(port);
                _tunnel.port = String.valueOf(portNum);
            } catch (NumberFormatException nfe) {
                _tunnel.port = Integer.toString(I2PClient.DEFAULT_LISTEN_PORT);
            }
        } else {
            _tunnel.port = Integer.toString(I2PClient.DEFAULT_LISTEN_PORT);
        }
    }

    /**
     * <p>May be restarted with {@link #restartTunnel()} or startTunnel() later.
     * This may not release all resources. In particular, the I2PSocketManager remains
     * and it may have timer threads that continue running.
     */
    public void stopTunnel() {
        synchronized (this) {
            if (_state == TunnelState.DELAYED_START_PENDING) {
                _lifecycleGeneration++;
                changeState(TunnelState.STOPPED);
                return;
            }
            if (_state != TunnelState.STARTING && _state != TunnelState.RUNNING) {return;}
            _lifecycleGeneration++;
            changeState(TunnelState.STOPPING);
        }
        if (_pkfc != null) {
            _pkfc.cancel();
            _pkfc = null;
        }
        // I2PTunnel removes the session in close(),
        // so save the sessions to pass to release() and TCG
        Collection<I2PSession> sessions = getAllSessions();
        _tunnel.runClose(new String[] { "forced", "all" }, this);
        release(sessions);
        changeState(TunnelState.STOPPED);
    }

    /**
     * <p>When combined with a greater startupDelayMax, the tunnel will start
     * with a random delay between min and max seconds.
     * @return the minimum startup delay in seconds for server tunnels.
     */
    public int getStartupDelayMin() {
        return getDelay(PROP_STARTUP_DELAY_MIN, DEFAULT_STARTUP_DELAY_MIN);
    }

    /**
     * <p>When combined with a positive startupDelayMin less than this value,
     * the tunnel will start with a random delay between min and max seconds.
     * @return the maximum startup delay in seconds for server tunnels.
     */
    public int getStartupDelayMax() {
        return getDelay(PROP_STARTUP_DELAY_MAX, DEFAULT_STARTUP_DELAY_MAX);
    }

    /**
     * <p>With a shutdownDelayMax above this value, the server is stopped on a delay
     * drawn between the two, counted backwards from the router leaving: the tunnel is
     * already offline that many seconds before the router begins its shutdown.
     * @return the minimum shutdown delay in seconds for server tunnels.
     */
    public int getShutdownDelayMin() {
        return getDelay(PROP_SHUTDOWN_DELAY_MIN, DEFAULT_SHUTDOWN_DELAY_MIN);
    }

     /**
      * <p>With a shutdownDelayMin below this value, the server is stopped on a delay
      * drawn between the two, counted backwards from the router leaving, so a site does
      * not go offline at the same offset of every restart. A server with no range stops
      * with the shutdown itself.
      * @return the maximum shutdown delay in seconds for server tunnels.
      */
     public int getShutdownDelayMax() {
         return getDelay(PROP_SHUTDOWN_DELAY_MAX, DEFAULT_SHUTDOWN_DELAY_MAX);
     }

     /**
      * <p>Read a delay option, clamped to non-negative.
      *
      * @param key the config key
      * @param def the default when unset or unparsable
      * @return the delay in seconds
      */
     private int getDelay(String key, int def) {
         String val = _config.getProperty(key);
         if (val == null) return def;
         try {
             int i = Integer.parseInt(val.trim());
             return Math.max(0, i);
         } catch (NumberFormatException e) {
             return def;
         }
     }

     /**
      * <p>Get the remaining startup delay time for tunnels with delayed startup.
      * @return remaining delay in seconds, or 0 if not in delayed startup state or delay has passed
      */
     public int getRemainingStartupDelay() {
         if (_state != TunnelState.DELAYED_START_PENDING) {
             return 0;
         }
         long remaining = (_startupDelayEndTime - System.currentTimeMillis()) / 1000;
         return (int) Math.max(0, remaining);
     }

     /**
      * <p>
      * Set the startup delay end time. Called by {@link TunnelControllerGroup} when setting up delayed startup.
      * @param delayMs the delay in milliseconds
      */
     void setStartupDelayEndTime(long delayMs) {
         _startupDelayEndTime = System.currentTimeMillis() + delayMs;
     }

     /**
      * <p>May NOT be restarted with restartTunnel() or {@link #startTunnel()} later.
      * This should release all resources.
      */
     public void destroyTunnel() {
        synchronized (this) {
            if (!mayDestroy(_state))
                return;
            _lifecycleGeneration++;
            changeState(TunnelState.DESTROYING);
        }
        if (_pkfc != null) {
            _pkfc.cancel();
            _pkfc = null;
        }
        // I2PTunnel removes the session in close(),
        // so save the sessions to pass to release() and TCG
        Collection<I2PSession> sessions = getAllSessions();
        _tunnel.runClose(new String[] { "destroy", "all" }, this);
        release(sessions);
        changeState(TunnelState.DESTROYED);
    }

    /**
     * <p>Decide whether {@link #destroyTunnel()} may proceed from a given state.
     * Pure decision, no router context. A tunnel that is half-started
     * (START_ON_LOAD, DELAYED_START_PENDING, STARTING) still holds created
     * sessions, tasks and the private-key checker, so destroy must proceed to
     * release them — the old RUNNING-only gate leaked exactly those.
     * STOPPED / STOPPING / DESTROYING / DESTROYED tunnels have nothing left
     * to release (or are mid-teardown), so destroy is a no-op there.
     *
     * @param state the tunnel's current state, non-null
     * @return true if destroy should transition the tunnel to DESTROYING
     * @since 0.9.72+
     */
    static boolean mayDestroy(TunnelState state) {
        return state == TunnelState.START_ON_LOAD ||
               state == TunnelState.DELAYED_START_PENDING ||
               state == TunnelState.STARTING ||
               state == TunnelState.RUNNING;
    }

    /**
     * <p>How long a restart waits after stopping the tunnel before starting it
     * again - long enough for the localhost sockets to close and the old
     * listeners to go away, so the new tunnel can bind the same port. Used by
     * every restart path that does not block waiting for the stop to finish.
     */
    public static final long RESTART_DELAY_MS = 1000;

    /**
     * <p>Stops and restarts the tunnel.
     * <p>
     * This method stops the tunnel if running, waits briefly,
     * then starts the tunnel again. The restart is performed
     * synchronously, blocking until complete - up to the ten second stop
     * deadline plus the whole tunnel build. A caller with a thread it cannot
     * afford to hold, such as a console request, wants
     * {@link #startTunnelBackground(long)} after its own stop instead.
     * </p>
     *
     * @see #startTunnel()
     * @see #stopTunnel()
     */
    public void restartTunnel() {
        TunnelState oldState;
        synchronized (this) {
            oldState = _state;
            if (oldState != TunnelState.STOPPED) {stopTunnel();}
        }
        if (oldState != TunnelState.STOPPED) {
            // Wait up to 10s for tunnel to actually stop (stopTunnel is async)
            synchronized (this) {
                long deadline = System.currentTimeMillis() + 10000;
                while (_state != TunnelState.STOPPED) {
                    long remaining = deadline - System.currentTimeMillis();
                    if (remaining <= 0) {break;}
                    try {wait(remaining);}
                    catch (InterruptedException ie) {Thread.currentThread().interrupt(); break;}
                }
            }
            if (_state != TunnelState.STOPPED && _log.shouldWarn())
                _log.warn("Tunnel [" + getName() + "] didn't stop after 10s -> Forcing restart");
        }
        startTunnel();
    }

    /**
     * <p>Update the options on an existing session.
     *
     * @param config  key=value mapping for all tunnels; only the entries whose
     *                key starts with prefix are taken
     * @param prefix  tunnel's key prefix, stripped from the keys it matched; an
     *                empty prefix takes config as-is
     */
    public void setConfig(Properties config, String prefix) {
        Properties props = filterProperties(config, prefix);
        Properties oldConfig = _config;
        _config = props;

        // save the config file this was loaded from, if passed in
        String cname = _config.getProperty(PROP_CONFIG_FILE);
        if (cname != null && _configFile == null)
            _configFile = new File(cname);

        // Set up some per-type defaults
        // This really isn't the best spot to do this but for servers in particular,
        // it's hard to override settings in the subclass since the session connect
        // is done in the I2PTunnelServer constructor.
        String type = getType();
        if (type != null) {
            setServerDefaults(type);
            setIrcDefaults(type);
            setSignatureDefault(type);
            setConnectionLimitsDefaults(type);
            setClientDefaults(type);
        }

        // tell i2ptunnel, who will tell the TunnelTask, who will tell the SocketManager
        setSessionOptions();

        synchronized (this) {
            if (_state != TunnelState.RUNNING) {
                if (_log.shouldDebug()) {
                    _log.debug("Not running, not updating sessions");
                }
                return;
            }
        }

        if (oldConfig != null &&
            (configChanged(_config, oldConfig, PROP_FILE) ||
             configChanged(_config, oldConfig, OPT_ALT_PKF) ||
             configChanged(_config, oldConfig, OPT_SIG_TYPE))) {
            log("‣ Tunnel must be stopped and restarted for private key file changes to take effect");
        }

        // Running, so check sessions
        Collection<I2PSession> sessions = getAllSessions();
        if (sessions.isEmpty() && _log.shouldDebug())
            _log.debug("Running but no sessions to update");
        for (I2PSession s : sessions) {
            // tell the router via the session
            if (!s.isClosed()) {
                if (_log.shouldDebug())
                    _log.debug("Session is open, updating: " + s);
                s.updateOptions(_tunnel.getClientOptions());
            } else {
                if (_log.shouldDebug())
                    _log.debug("Session is closed, not updating: " + s);
            }
        }
    }

    /**
     * <p>Copy the properties with the given prefix stripped, or return
     * the given properties unchanged if the prefix is empty.
     *
     * @param config the incoming properties
     * @param prefix the key prefix to strip
     * @return the filtered properties
     */
    private static Properties filterProperties(Properties config, String prefix) {
        Properties props;
        if (!prefix.isEmpty()) {
            props = new Properties();
            for (Map.Entry<Object, Object> e : config.entrySet()) {
                String key = (String) e.getKey();
                if (key.startsWith(prefix)) {
                    key = key.substring(prefix.length());
                    String val = (String) e.getValue();
                    props.setProperty(key, val);
                }
            }
        } else {
            props = config;
        }
        return props;
    }

    /**
     * <p>Apply the default options for web server tunnels, including
     * gzip and bundle-reply handling.
     *
     * @param type the tunnel type
     */
    private void setServerDefaults(String type) {
        if (type.equals(TYPE_HTTP_SERVER) && !_config.containsKey(OPT_LIMIT_ACTION))
            _config.setProperty(OPT_LIMIT_ACTION, "http");
        if (type.equals(TYPE_HTTP_SERVER) || type.equals(TYPE_STREAMR_SERVER)) {
            String tgzip = _config.getProperty(PROP_TUN_GZIP);
            // Web server will gzip
            // If web server doesn't gzip, I2PTunnelHTTPServer will.
            // Streaming will force gzip on first packet for header compression,
            // regardless of this setting
            if ((tgzip == null || Boolean.parseBoolean(tgzip)) && !_config.containsKey(OPT_I2CP_GZIP))
                _config.setProperty(OPT_I2CP_GZIP, "false");
            if (!_config.containsKey(OPT_BUNDLE_REPLY))
                _config.setProperty(OPT_BUNDLE_REPLY, "false");
            if (!_config.containsKey(OPT_ENCTYPE))
                _config.setProperty(OPT_ENCTYPE, "6,4");
        } else if (!isClient(type)) {
            // override UI that sets it to false
            _config.setProperty(OPT_BUNDLE_REPLY, "true");
        }
    }

    /**
     * <p>Apply the default session tags, enctype, and priority for IRC
     * and streaming tunnels.
     *
     * @param type the tunnel type
     */
    private void setIrcDefaults(String type) {
        if (type.contains("irc") || type.equals(TYPE_STREAMR_CLIENT)) {
            // maybe a bad idea for ircclient if DCC is enabled
            if (!_config.containsKey(OPT_TAGS_SEND))
                _config.setProperty(OPT_TAGS_SEND, "20");
            if (!_config.containsKey(OPT_LOW_TAGS))
                _config.setProperty(OPT_LOW_TAGS, "14");
            if (!_config.containsKey(OPT_ENCTYPE))
                _config.setProperty(OPT_ENCTYPE, "6,4");
        }
        if ((type.equals(TYPE_IRC_CLIENT) || type.equals(TYPE_STD_CLIENT) ||
             type.equals(TYPE_IRC_SERVER) || type.equals(TYPE_STD_SERVER) ||
             type.equals(TYPE_SOCKS_IRC)) && !_config.containsKey(OPT_PRIORITY))
            _config.setProperty(OPT_PRIORITY, "10");
    }

    /**
     * <p>Apply the default signature type for tunnels that support it,
     * mirroring {@link net.i2p.i2ptunnel.web.EditBean#getSigType} and
     * {@link net.i2p.i2ptunnel.ui.GeneralHelper#getSigType}.
     *
     * @param type the tunnel type
     */
    private void setSignatureDefault(String type) {
        // same default logic as in EditBean.getSigType() and GeneralHelper.getSigType()
        if ((!isClient(type) ||
             type.equals(TYPE_IRC_CLIENT) || type.equals(TYPE_STD_CLIENT) ||
             type.equals(TYPE_SOCKS) || type.equals(TYPE_CONNECT) ||
             type.equals(TYPE_SOCKS_IRC) || type.equals(TYPE_STREAMR_CLIENT) ||
             type.equals(TYPE_HTTP_CLIENT)) && !_config.containsKey(OPT_SIG_TYPE))
            _config.setProperty(OPT_SIG_TYPE, PREFERRED_SIGTYPE.name());
    }

    /**
     * <p>Apply the default connection and post limits, plus the filter
     * definition and profile, for server tunnels.
     *
     * @param type the tunnel type
     */
    private void setConnectionLimitsDefaults(String type) {
        if (!isClient(type)) {
            _tunnel.filterDefinition = _config.getProperty(PROP_FILTER);

            String p1 = _config.getProperty(OPT_MAX_CONNS_MIN, "0");
            String p2 = _config.getProperty(OPT_MAX_CONNS_HOUR, "0");
            String p3 = _config.getProperty(OPT_MAX_CONNS_DAY, "0");
            String p4 = _config.getProperty(OPT_MAX_TOTAL_CONNS_MIN, "0");
            String p5 = _config.getProperty(OPT_MAX_TOTAL_CONNS_HOUR, "0");
            String p6 = _config.getProperty(OPT_MAX_TOTAL_CONNS_DAY, "0");
            String p7 = _config.getProperty(OPT_MAX_STREAMS, "0");
            String p8 = _config.getProperty(OPT_LIMITS_SET, "false");
            if (p1.equals("0") && p2.equals("0") && p3.equals("0") &&
                p4.equals("0") && p5.equals("0") && p6.equals("0") &&
                p7.equals("0") && !p8.equals("true")) {
                // No limits set, let's set some defaults
                _config.setProperty(OPT_MAX_CONNS_MIN, Integer.toString(DEFAULT_MAX_CONNS_MIN));
                _config.setProperty(OPT_MAX_CONNS_HOUR, Integer.toString(DEFAULT_MAX_CONNS_HOUR));
                _config.setProperty(OPT_MAX_CONNS_DAY, Integer.toString(DEFAULT_MAX_CONNS_DAY));
                _config.setProperty(OPT_MAX_TOTAL_CONNS_MIN, Integer.toString(DEFAULT_MAX_TOTAL_CONNS_MIN));
                _config.setProperty(OPT_MAX_TOTAL_CONNS_HOUR, Integer.toString(DEFAULT_MAX_TOTAL_CONNS_HOUR));
                _config.setProperty(OPT_MAX_TOTAL_CONNS_DAY, Integer.toString(DEFAULT_MAX_TOTAL_CONNS_DAY));
                _config.setProperty(OPT_MAX_STREAMS, Integer.toString(DEFAULT_MAX_STREAMS));
            }
            if (type.equals(TYPE_HTTP_SERVER) && !p8.equals("true")) {
                String p9 = _config.getProperty(OPT_POST_MAX, "0");
                String p10 = _config.getProperty(OPT_POST_TOTAL_MAX, "0");
                if (p9.equals("0") && p10.equals("0")) {
                    _config.setProperty(OPT_POST_MAX, Integer.toString(I2PTunnelHTTPServer.DEFAULT_POST_MAX));
                    _config.setProperty(OPT_POST_TOTAL_MAX, Integer.toString(I2PTunnelHTTPServer.DEFAULT_POST_TOTAL_MAX));
                }
            }
            if (!_config.containsKey(I2PSocketOptions.PROP_PROFILE)) {
                _config.setProperty(I2PSocketOptions.PROP_PROFILE, Integer.toString(I2PSocketOptions.PROFILE_BULK));
            }
        }
    }

    /**
     * <p>Apply the default encryption type for HTTP proxy and shared
     * client tunnels.
     *
     * @param type the tunnel type
     */
    private void setClientDefaults(String type) {
        if (isClient(type) &&
            (type.equals(TYPE_HTTP_CLIENT) || Boolean.parseBoolean(_config.getProperty(PROP_SHARED))) &&
            !_config.containsKey(OPT_ENCTYPE)) {
            // migration: HTTP proxy and shared clients default to MLKEM768+ECIES
            _config.setProperty(OPT_ENCTYPE, "6,4");
        }
    }

    /**
     * <p>Is property p different in p1 and p2?
     *
     * @param p1 the old properties
     * @param p2 the new properties
     * @param p the property key to compare
     * @return true if the value changed or was newly set
     */
    private static boolean configChanged(Properties p1, Properties p2, String p) {
        String s1 = p1.getProperty(p);
        String s2 = p2.getProperty(p);
        return (s1 != null && !s1.equals(s2)) ||
               (s1 == null && s2 != null);
    }

    /**
     * <p>The tunnel config, with each key prefixed, or a copy if the prefix is empty.
     * @param prefix  prepended to every key; an empty prefix copies the keys as-is
     * @return a new Properties, never the live config
     */
    public Properties getConfig(String prefix) {
        Properties rv = new Properties();
        if (!prefix.isEmpty()) {
            for (Map.Entry<Object, Object> e : _config.entrySet()) {
                String key = (String) e.getKey();
                String val = (String) e.getValue();
                rv.setProperty(prefix + key, val);
            }
        } else {
            rv.putAll(_config);
        }
        return rv;
    }

    /**
     * <p>The config file as passed into the constructor via the "configFile" property,
     * or as set later.
     * @return the config file, or null
     */
    public File getConfigFile() { return _configFile; }

    /**
     * <p>Set the config file. Only do this if previously null.
     *
     * @param file  where this tunnel's config was loaded from, for saving later
     */
    public void setConfigFile(File file) { _configFile = file; }

    /**
     * <p>Returns the tunnel's type as configured.
     * @return the type name from the config
     */
    public String getType() { return _config.getProperty(PROP_TYPE); }
    /**
     * <p>Returns the tunnel's display name.
     * @return the name from the config
     */
    public String getName() { return _config.getProperty(PROP_NAME); }
    /**
     * <p>Returns the tunnel's description.
     * @return the free-text description from the config
     */
    public String getDescription() { return _config.getProperty(PROP_DESCR); }
    /**
     * <p>The I2CP host the router is on.
     * @return the I2CP host
     */
    public String getI2CPHost() { return _config.getProperty(PROP_I2CP_HOST); }
    /**
     * <p>The I2CP port the router is on.
     * @return the I2CP port
     */
    public String getI2CPPort() { return _config.getProperty(PROP_I2CP_PORT); }

    /**
     * <p>Absolute path to filter definition file.
     *
     * @return the configured filter definition path, or null if no filter is set
     */
    public String getFilter() { return _config.getProperty(PROP_FILTER); }

    /**
     * <p>Whether this tunnel is a client type in the UI and I2P side.
     *
     * @return true if this tunnel is a client type
     */
    public boolean isClient() {
        return isClient(getType());
    }

    /**
     * <p>Whether the given type is a client type in the UI and I2P side.
     * Note that a streamr client is a UI and I2P client but a server on the localhost side.
     * Note that a streamr server is a UI and I2P server but a client on the localhost side.
     *
     * @param type  one of the TYPE_ values, or null when unset
     * @return false if type == null
     */
    public static boolean isClient(String type) {
        return TYPE_STD_CLIENT.equals(type) ||
               TYPE_HTTP_CLIENT.equals(type) ||
               TYPE_SOCKS.equals(type) ||
               TYPE_SOCKS_IRC.equals(type) ||
               TYPE_CONNECT.equals(type) ||
               TYPE_STREAMR_CLIENT.equals(type) ||
               TYPE_IRC_CLIENT.equals(type);
    }

    /**
     * <p>These are the ones with a prefix of "option.".
     *
     * @return one big string of "key=val key=val ..."
     * @deprecated why would you want this? Use {@link #getClientOptionProps()} instead
     */
    @Deprecated
    public String getClientOptions() {
        StringBuilder opts = new StringBuilder(64);
        for (Map.Entry<Object, Object> e : _config.entrySet()) {
            String key = (String) e.getKey();
            if (key.startsWith(PFX_OPTION)) {
                key = key.substring(PFX_OPTION.length());
                String val = (String) e.getValue();
                if (opts.length() > 0) opts.append(' ');
                opts.append(key).append('=').append(val);
            }
        }
        return opts.toString();
    }

    /**
     * <p>The interface the tunnel listens on.
     * @return the listen interface
     */
    public String getListenOnInterface() { return _config.getProperty(PROP_INTFC); }
    /**
     * <p>The hostname or IP address of the target.
     * @return the target host
     */
    public String getTargetHost() { return _config.getProperty(PROP_TARGET_HOST); }
    /**
     * <p>The port number of the target.
     * @return the target port
     */
    public String getTargetPort() { return _config.getProperty(PROP_TARGET_PORT); }
    /**
     * <p>The hostname sent in the HTTP Host header when spoofing is enabled.
     * @return the spoofed host
     */
    public String getSpoofedHost() { return _config.getProperty(PROP_SPOOFED_HOST); }

    /**
     * <p>Probably not absolute. May be null. {@link #getPrivateKeyFile()} recommended.
     * @return the priv key file
     */
    public String getPrivKeyFile() { return _config.getProperty(PROP_FILE); }

    /**
     * <p>The port the tunnel listens on.
     * @return the listen port
     */
    public String getListenPort() { return _config.getProperty(PROP_LISTEN_PORT); }
    /**
     * <p>The base64-encoded target destination.
     * @return the target destination
     */
    public String getTargetDestination() { return _config.getProperty(PROP_DEST); }
    /**
     * <p>The comma-separated list of proxies for the tunnel.
     * @return the proxy list
     */
    public String getProxyList() { return _config.getProperty(PROP_PROXIES); }

    /**
     * <p>Whether this tunnel shares its tunnels with other client tunnels.
     * @return "true" or "false" as a string, never null; server types always
     *         report "false" and a client with the property unset reports "true"
     */
    public String getSharedClient() {
         if (!isClient())
             return "false";
         return _config.getProperty(PROP_SHARED, "true");
    }

    /**
     * <p>Whether this tunnel is configured to start when the router starts.
     * Defaults to true when unset.
     * @return true if this tunnel starts on router startup
     */
    public boolean getStartOnLoad() { return Boolean.parseBoolean(_config.getProperty(PROP_START, "true")); }

    /**
     * <p>Whether a persistent client key is used.
     * @return true if persistent client key is enabled
     */
    public boolean getPersistentClientKey() { return Boolean.parseBoolean(_config.getProperty(OPT_PERSISTENT)); }

    /**
     * <p>Does not necessarily exist.
     * @return absolute path or null if unset
     */
    public File getPrivateKeyFile() {
        return filenameToFile(getPrivKeyFile());
    }

    /**
     * <p>Does not necessarily exist.
     * @return absolute path or null if unset
     */
    public File getAlternatePrivateKeyFile() {
        return filenameToFile(_config.getProperty(OPT_ALT_PKF));
    }

    /**
     * <p>The key file a config value names. A value is a name in the key directory,
     * not a path, so the key directory decides where it lives. An install that
     * still has the file where it used to sit - loose in the data directory, from
     * before the key directory existed - keeps using it, so a name resolves in the
     * key directory first and in the data directory only when that is where the
     * file actually is. A value that is an absolute path is used as given.
     * Public so the console's tunnel page resolves a key name the same way the
     * controller does.
     *
     * @param f relative or absolute path, may be null
     * @return absolute path or null
     */
    public static File filenameToFile(String f) {
        return filenameToFile(I2PAppContext.getGlobalContext(), f);
    }

    /**
     * <p>The key file a config value names, resolved against the key directory of the
     * given context.
     *
     * @param ctx the context whose key directory and data directory are searched
     * @param f relative or absolute path, may be null
     * @return absolute path or null
     * @since 0.9.72+
     */
    static File filenameToFile(I2PAppContext ctx, String f) {
        return ctx.keyFile(f);
    }

    /**
     * <p>Get my destination as a Base64 string.
     * @return Base64 or null
     */
    public String getMyDestination() {
        Destination dest = getDestination();
        if (dest != null)
            return dest.toBase64();
        return null;
    }

    /**
     * <p>Get my destination's base32 address.
     * @return "{52 chars}.b32.i2p" or null
     */
    public String getMyDestHashBase32() {
        Destination dest = getDestination();
        if (dest != null)
            return dest.toBase32();
        return null;
    }

    /**
     * <p>Get the destination from the first session that has one.
     * @return Destination or null
     */
    public Destination getDestination() {
        List<I2PSession> sessions = _tunnel.getSessions();
        for (int i = 0; i < sessions.size(); i++) {
            I2PSession session = sessions.get(i);
            Destination dest = session.getMyDestination();
            if (dest != null)
                return dest;
        }
        return null;
    }

    /**
     * <p>Check whether the primary session uses offline keys.
     * @return true if the primary session has offline keys
     */
    public boolean getIsOfflineKeys() {
        List<I2PSession> sessions = _tunnel.getSessions();
        if (!sessions.isEmpty())
            return sessions.get(0).isOffline();
        return false;
    }

    /**
     * <p>Check whether any session or subsession uses offline keys.
     * @return true if ANY session or subsession has offline keys
     */
    private boolean getIsOfflineKeysAnySession() {
        List<I2PSession> sessions = _tunnel.getSessions();
        for (I2PSession sess : sessions) {
            if (sess.isOffline())
                return true;
            for (I2PSession sub : sess.getSubsessions()) {
                if (sub.isOffline())
                    return true;
            }
        }
        return false;
    }

    /**
     * <p>Checks if the tunnel is currently running.
     *
     * @return true if the tunnel state is RUNNING
     */
    public synchronized boolean getIsRunning() { return _state == TunnelState.RUNNING; }

    /**
     * <p>Checks if the tunnel is starting or starting on load.
     *
     * @return true if the tunnel is in the process of starting
     */
    public boolean getIsStarting() { return _state == TunnelState.START_ON_LOAD || _state == TunnelState.STARTING || _state == TunnelState.DELAYED_START_PENDING; }

    /**
     * <p>The current state of this tunnel.
     *
     * @return the current TunnelState
     */
    public TunnelState getState() { return _state; }

    /**
     * <p>Checks if the tunnel is in standby mode.
     * <p>
     * A tunnel is in standby when it is running but has no open sessions.
     * </p>
     *
     * @return true if the tunnel is running but has no active sessions
     */
    public boolean getIsStandby() {
        synchronized (this) {
            if (_state != TunnelState.RUNNING)
                return false;
        }

        for (I2PSession sess : _tunnel.getSessions()) {
            if (!sess.isClosed())
                return false;
        }
        return true;
    }

        /**
         * <p>Changes the tunnel state and notifies any waiting threads.
         * @param state the new value for {@link #getState}
         */
        public synchronized void changeState(TunnelState state) {
        _state = state;
        notifyAll();
    }

    /**
     * <p>Logs a message unless suppressed, keeping only the most recent 10.
     */
    @Override
    public void log(String s) {
        if (_suppressLog) {return;}
        synchronized (_messages) {
            _messages.add(s);
            if (_messages.size() > 10) {_messages.remove(0);}
        }
        if (_log.shouldInfo())
            _log.info(s);
    }

    /** <p>Suppress log messages during tunnel restart. */
    public void suppressLog() { _suppressLog = true; }

    /** <p>Restore log messages after restart. */
    public void restoreLog() { _suppressLog = false; }

    /**
     * <p>Pull off any messages that the I2PTunnel has produced.
     *
     * @return list of messages pulled off (each is a String, earliest first)
     */
    public List<String> clearMessages() {
        List<String> rv;
        synchronized (_messages) {
            rv = new ArrayList<>(_messages);
            _messages.clear();
        }
        return rv;
    }

    /**
     * <p>The controller's type, its configured display name and its current state,
     * on one line.
     * <p>The tunnel object is deliberately left out. An {@code I2PTunnel} has no
     * {@code toString()} of its own, so the old form put a JVM identity hash in
     * every row that named a controller, and an identity that changes on every
     * boot identifies nothing to a reader skimming the log.
     *
     * @return the type, name and state, never null
     */
    @Override
    public String toString() {
        return "[Tunnel Controller: " + getType() + "] " + getName() + ' ' + _state;
    }

    /**
     * <p>Periodically check for an updated offline-signed private key file.
     * Log if about to expire.
     */
    private class PKFChecker extends SimpleTimer2.TimedEvent {
        /** <p>The private key files to watch. */
        private final List<File> files;
        /** <p>Modification times seen for those files. */
        private final List<Long> stamps;
        /** <p>Whether a check pass has completed. */
        private boolean wasRun;

        /**
         * <p>Monitors the given key files for changes.
         * @param f the primary key file
         * @param f2 may be null
         */
        public PKFChecker(File f, File f2) {
            super(SimpleTimer2.getInstance());
            files = new ArrayList<>(2);
            stamps = new ArrayList<>(2);
            files.add(f);
            stamps.add(Long.valueOf(f.lastModified()));
            if (f2 != null) {
                files.add(f2);
                stamps.add(Long.valueOf(f2.lastModified()));
            }
        }

        /** <p>Check for offline key expiration and stop tunnel if expired. */
        public void timeReached() {
            if (!getIsRunning() && !getIsStarting())
                return;
            List<I2PSession> sessions = _tunnel.getSessions();
            if (getIsOfflineKeysAnySession()) {
                I2PAppContext ctx = _tunnel.getContext();
                long now = ctx.clock().now();
                long delay = 2*24*60*60*1000L;
                for (int i = 0; i < files.size(); i++) {
                    File f = files.get(i);
                    long stamp = stamps.get(i).longValue();
                    if (_log.shouldDebug())
                        _log.debug("PKFC checking: " + f + " stamp: " + DataHelper.formatTime(stamp));
                    if (stamp <= 0)
                        continue;
                    if (f.lastModified() > stamp) {
                        String msg = "Private key file " + f + " with offline signature updated, restarting tunnel";
                        _log.logAlways(Log.WARN, msg);
                        _tunnel.log(msg);
                        restartTunnel();
                        return;
                    }
                    if (sessions.isEmpty())
                        continue;
                    I2PSession sess = sessions.get(0);
                    if (i > 0) {
                        List<I2PSession> subs = sess.getSubsessions();
                        if (subs.isEmpty())
                            continue;
                        sess = subs.get(0);
                    }
                    if (!sess.isOffline())
                        continue;
                    long exp = sess.getOfflineExpiration();
                    long remaining = exp - now;
                    if (remaining <= 11*60*1000) {
                        // can't sign another LS
                        String msg;
                        if (remaining > 0)
                            msg = "Offline signature in private key file " + f + " for tunnel expires " + DataHelper.formatTime(exp) + ", stopping the tunnel!";
                        else
                            msg = "Offline signature in private key file " + f + " for tunnel expired " + DataHelper.formatTime(exp) + ", stopping the tunnel!";
                        _log.log(Log.CRIT, msg);
                        _tunnel.log(msg);
                        stopTunnel();
                        return;
                    }
                    long d;
                    if (remaining < 24*60*60*1000L) {
                        d = Math.min(60*60*1000L, remaining - (11*60*1000));
                    } else if (remaining < 7*24*60*60*1000L) {
                        d = 6*60*60*1000L;
                        if (!wasRun) {
                            d += ctx.random().nextLong(4 * delay);
                            wasRun = true;
                        }
                    } else {
                        d = 24*60*60*1000L;
                        if (!wasRun) {
                            delay += ctx.random().nextLong(delay);
                            wasRun = true;
                        }
                    }
                    if (remaining < 30*24*60*60*1000L) {
                        String msg = "Offline signature in private key file " + f + " for tunnel expires in " + DataHelper.formatDuration(remaining);
                        _log.logAlways(Log.WARN, msg);
                        _tunnel.log("▲ WARNING: " + msg);
                    }
                    if (d < delay)
                        delay = d;
                }
                if (_log.shouldDebug())
                    _log.debug("PKFC sleeping " + DataHelper.formatDuration(delay));
                schedule(delay);
            }
        }
    }
}
