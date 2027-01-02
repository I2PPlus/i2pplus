package org.klomp.snark;

import java.io.BufferedReader;
import java.io.BufferedWriter;
import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStreamReader;
import java.io.OutputStreamWriter;
import java.io.PrintWriter;
import java.net.URI;
import java.net.URISyntaxException;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collection;
import java.util.Collections;
import java.util.HashMap;
import java.util.Iterator;
import java.util.List;
import java.util.Map;
import java.util.Properties;
import java.util.Set;
import java.util.regex.Pattern;
import java.util.concurrent.ConcurrentHashMap;
import net.i2p.I2PAppContext;
import net.i2p.I2PException;
import net.i2p.client.I2PClient;
import net.i2p.client.I2PSession;
import net.i2p.client.impl.I2PSessionImpl;
import net.i2p.client.I2PSessionException;
import net.i2p.client.streaming.I2PServerSocket;
import net.i2p.client.streaming.I2PSocket;
import net.i2p.client.streaming.I2PSocketEepGet;
import net.i2p.client.streaming.I2PSocketManager;
import net.i2p.client.streaming.I2PSocketManager.DisconnectListener;
import net.i2p.client.streaming.I2PSocketManagerFactory;
import net.i2p.client.streaming.I2PSocketOptions;
import net.i2p.data.Base32;
import net.i2p.data.LeaseSet;
import net.i2p.data.Base64;
import net.i2p.data.DataFormatException;
import net.i2p.data.DataHelper;
import net.i2p.data.Destination;
import net.i2p.data.Hash;
import net.i2p.util.ConcurrentHashSet;
import net.i2p.util.EepGet;
import net.i2p.util.FileUtil;
import net.i2p.util.Log;
import net.i2p.util.SecureDirectory;
import net.i2p.util.SecureFile;
import net.i2p.util.SecureFileOutputStream;
import net.i2p.util.SimpleTimer2;
import net.i2p.util.SystemVersion;
import net.i2p.util.Translate;
import org.klomp.snark.dht.DHT;
import org.klomp.snark.dht.DestCache;
import org.klomp.snark.dht.InfoHash;
import org.klomp.snark.dht.KRPC;
import org.klomp.snark.dht.TorrentKRPC;

import java.nio.charset.StandardCharsets;
/**
 * <p>I2P-specific utilities and context management for I2PSnark.
 *
 * <p>This class provides I2P network integration and serves as a context object for I2PSnark
 * operations. It handles:
 *
 * <ul>
 * <li>I2P socket management and connection configuration
 * <li>Proxy settings for external tracker communication
 * <li>Peer banlist management
 * <li>Bandwidth and connection limits
 * <li>DHT integration and UDP tracker support
 * <li>File and directory management
 * <li>UI preferences and display options
 * <li>Comments and ratings system configuration
 * </ul>
 *
 * <p>This class acts as a singleton-like context that allows multiple individual Snark instances to
 * run while sharing common I2P configuration and resources. Note that while multiple Snarks can
 * share one I2PSnarkUtil instance, multiple SnarkManagers are not supported due to static
 * resources.
 *
 * @since 0.1.0
 */
public class I2PSnarkUtil implements DisconnectListener, DestCache {
    /** <p>The app context. */
    private final I2PAppContext _context;
    /** <p>Logger for the webapp's operations. */
    private final Log _log;
    /** <p>Webapp name used in config keys. */
    private final String _baseName;
    /** <p>Whether downloads go through the proxy. */
    private boolean _shouldProxy;
    /** <p>Host of the outproxy or proxy. */
    private String _proxyHost;
    /** <p>Port of the outproxy or proxy. */
    private int _proxyPort;
    /** <p>Host of the I2CP router. */
    private String _i2cpHost;
    /** <p>Port of the I2CP router. */
    private int _i2cpPort;
    /** <p>Extra I2CP session options from the config. */
    private final Map<String, String> _opts;
    /**
     * <p>The shared session. Cleared by {@link #disconnect} and {@link #sessionDisconnected},
     * both of which hold the instance monitor, while unsynchronized readers run on request and
     * peer threads: a reader that null-checks the field and then dereferences it again can
     * still see null on the second read. Read it once into a local and use the local.
     */
    private volatile I2PSocketManager _manager;
    /** <p>Whether a session connection is in progress. */
    private volatile boolean _connecting;
    /** <p>Peers banned for bad data. */
    private final Set<Hash> _banlist;
    /** <p>Maximum uploaders per torrent. */
    private int _maxUploaders;
    /** <p>Maximum upload bandwidth in KBps. */
    private int _maxUpBW;
    /** <p>Maximum connections per torrent. */
    private int _maxConnections;
    /** <p>Discard-ratio auto-ban toggle, set by {@link SnarkManager} from config. */
    private volatile boolean _banDiscardRatio;
    /** <p>Discard-ratio auto-ban period in ms, set by SnarkManager from config. */
    private volatile long _banDiscardPeriod;
    /** <p>Directory for temp and torrent files. */
    private final File _tmpDir;
    /** <p>Shortest delay before starting a torrent. */
    private int _startupDelayMin;
    /** <p>Longest delay before starting a torrent. */
    private int _startupDelayMax;
    /** <p>Whether the console panels start collapsed. */
    private boolean _collapsePanels;
    /** <p>Whether the status filter row is shown. */
    private boolean _showStatusFilter;
    /** <p>Whether the lightbox image viewer is on. */
    private boolean _enableLightbox;
    /** <p>Whether the add and create tabs are shown. */
    private boolean _enableAddCreate;
    /** <p>Whether open trackers are used. */
    private boolean _shouldUseOT;
    /** <p>Whether the DHT is used. */
    private boolean _shouldUseDHT;
    /** <p>Whether torrent ratings are enabled. */
    private boolean _enableRatings;
    /** <p>Whether torrent comments are enabled. */
    private boolean _enableComments;
    /** <p>Name used when posting comments. */
    private String _commentsName;
    /** <p>Whether downloaded files are served publicly. */
    private boolean _areFilesPublic;
    /** <p>Whether files are preallocated on add. */
    private boolean _shouldPreallocateFiles = true;
    /** <p>Whether the torrent's file names are kept as-is. */
    private boolean _preserveFileNames;
    /** <p>Whether files are padded against size analysis. */
    private boolean _shouldPadFiles = false;
    /** <p>Whether zzzot metadata lookups are hidden from the torrent list. */
    private boolean _hideLookups = false;
    /** <p>Configured temp directory path. */
    private String _tempDirProp;
    /** <p>Whether inbound hop counts vary per torrent. */
    private boolean _varyInboundHops;
    /** <p>Whether outbound hop counts vary per torrent. */
    private boolean _varyOutboundHops;
    /** <p>The open tracker URLs. */
    private List<String> _openTrackers;
    /** <p>The DHT instance for peer discovery. */
    private DHT _dht;
    /** <p>Whether UDP trackers are enabled. */
    private boolean _enableUDP = ENABLE_UDP_TRACKER;
    /** <p>The UDP tracker client, when enabled. */
    private UDPTrackerClient _udpTracker;
    /**
     * <p>What we remember about the BEP 15 (udp) support of the http trackers,
     * and the probe that finds it out. Set by SnarkManager.
     */
    private volatile TrackerProbe _trackerProbe;
    /** <p>Whether each torrent gets its own destination. */
    private boolean _multiDest;
    /** <p>Maximum shared destinations in multi-dest mode, 0 for one per torrent. */
    private int _maxDest = SnarkManager.DEFAULT_MULTI_DEST_MAX;
    /** <p>Whether a tracker metadata lookup is outstanding; holds the tunnel floor while true. */
    private volatile boolean _lookupPending;
    /** <p>Per-run random salt mixing pool assignments so the grouping is unlearnable. */
    private final int _destSalt;
    /**
     * <p>Client identity spoofing setting. Empty (the default) means random
     * profiles per pool when multi-dest is on and no spoofing otherwise;
     * "random" forces random selection in all modes. "i2psnark" forces the
     * classic identity even in multi-dest mode; a profile name always
     * impersonates that client. Cached profiles are not recomputed when this
     * changes mid-run, so running torrents keep a consistent identity.
     */
    private volatile String _clientIdSetting = "";
    /** <p>Restricted candidate set for random selection, empty for all. */
    private volatile List<ClientID.Profile> _clientIdCandidates = Collections.emptyList();
    /** <p>The profile for the shared destination, when multi-dest is off. */
    private ClientID.Profile _sharedClientId;
    /** <p>Profiles by pool index, so all torrents in a pool share one identity. */
    private final ConcurrentHashMap<Integer, ClientID.Profile> _poolClientIds =
            new ConcurrentHashMap<Integer, ClientID.Profile>();
    /** <p>Profiles by info hash for dedicated destinations in multi-dest mode. */
    private final ConcurrentHashMap<String, ClientID.Profile> _dedicatedClientIds =
            new ConcurrentHashMap<String, ClientID.Profile>();
    /** <p>Sequential pool number for the tunnel nickname, one per pool destination created. */
    private int _nextPoolNum;
    /** <p>Per-torrent destinations by info hash. */
    private final Map<String, TorrentDest> _torrentDests = new ConcurrentHashMap<>();
    /** <p>When the webapp started. */
    private long _startedTime;
    /** <p>Listener for session disconnects. */
    private final DisconnectListener _discon;
    /** <p>Maximum files allowed per torrent. */
    private int _maxFilesPerTorrent = SnarkManager.DEFAULT_MAX_FILES_PER_TORRENT;
    /** <p>Target address for API requests. */
    private String _apiTarget;
    /** <p>API key for remote control requests. */
    private String _apiKey;
    /** <p>The connect timeout for downloads is 75 seconds. */
    private static final int EEPGET_CONNECT_TIMEOUT = 75 * 1000;
    /** <p>The short connect timeout for quick fetches is 30 seconds. */
    private static final int EEPGET_CONNECT_TIMEOUT_SHORT = 30 * 1000;
    /** <p>Default for the collapsible page panels: start them collapsed. */
    public static final boolean DEFAULT_COLLAPSE_PANELS = true;
    /** <p>Default for the torrents-page status filter: hide it. */
    public static final boolean DEFAULT_SHOW_STATUSFILTER = false;
    /** <p>Default for the image lightbox viewer: load it. */
    public static final boolean DEFAULT_ENABLE_LIGHTBOX = true;
    /** <p>Default for the add-torrent and create-torrent forms: show them only on page one. */
    public static final boolean DEFAULT_ENABLE_ADDCREATE = false;
    /** <p>Default for open trackers: announce to them as backups. */
    public static final boolean DEFAULT_USE_OPENTRACKERS = true;
    /** <p>Default for inbound tunnels: a fixed hop count. */
    public static final boolean DEFAULT_VARY_INBOUND_HOPS = false;
    /** <p>Default for outbound tunnels: a fixed hop count. */
    public static final boolean DEFAULT_VARY_OUTBOUND_HOPS = false;
    /** <p>Ceiling on the peers one torrent will hold at once. */
    public static final int MAX_CONNECTIONS = 300; // per torrent

    /** <p>How long a peer dial may take to connect, in ms (5 minutes). */
    static final long CONNECT_TIMEOUT_MS = 300000L;

    /**
     * <p>The cap the streaming layer puts on the connect window, in ms. It has to be at least
     * {@link #CONNECT_TIMEOUT_MS} for that timeout to be reachable: streaming clamps the
     * window to this cap, and its own default is 75 s.
     */
    static final long MAX_CONNECT_TIMEOUT_MS = CONNECT_TIMEOUT_MS;

    /** <p>Idle time before streaming acts on a stream, in ms (3 minutes). */
    static final long STREAMING_INACTIVITY_MS = 180000L;

    /**
     * <p>What streaming does with a stream idle for {@link #STREAMING_INACTIVITY_MS}: 2, send a
     * keepalive. The other values are 0, do nothing, and 1, disconnect. Snark, not the
     * transport, decides when a peer is dropped - see {@link PeerCoordinator#MAX_INACTIVE} -
     * and disconnecting here dropped a non-seed peer at 3 minutes, before that policy could
     * run at 5, discarding the choke flags, the allowed-fast set and the request pipeline
     * with the socket.
     */
    static final int STREAMING_INACTIVITY_ACTION = 2;
    /**
     * <p>Bandwidth throttle property.
     */
    public static final String PROP_MAX_BW = "i2cp.outboundBytesPerSecond";
    /** <p>Default for the DHT: participate in it. */
    public static final boolean DEFAULT_USE_DHT = true;
    /**
     * <p>User agent for eepget requests.
     */
    public static final String EEPGET_USER_AGENT = "I2PSnark";
    /**
     * <p>Client identity spoofing setting: empty (default, identify as I2PSnark),
     * "random" to pick a random known client profile per destination per run,
     * or the name of a known client to always impersonate it.
     *
     * @since 0.9.71+
     */
    public static final String PROP_CLIENT_ID = "i2psnark.clientId";
    /**
     * <p>Optional comma-separated subset of client names to choose from when
     * {@link #PROP_CLIENT_ID} is "random"; unknown names are ignored.
     *
     * @since 0.9.71+
     */
    public static final String PROP_CLIENT_IDS = "i2psnark.clientIds";
    /** <p>Whether UDP tracker support is built in. */
    private static final boolean ENABLE_UDP_TRACKER = true;
    /** <p>The I2CP options not shown on the config page. */
    private static final List<String> HIDDEN_I2CP_OPTS =
            Arrays.asList(
                    new String[] {
                        PROP_MAX_BW,
                        "inbound.length",
                        "outbound.length",
                        "inbound.quantity",
                        "outbound.quantity"
                    });

    /**
     * <p>Create a utility instance bound to the given context, with the default
     * base name and no disconnect listener.
     *
     * @param ctx the I2P context to take logging, randomness and the temp directory from
     */
    public I2PSnarkUtil(I2PAppContext ctx) {
        this(ctx, "i2psnark", null);
    }

    /**
     * <p>Create a utility instance bound to the given context.
     *
     * @param ctx the I2P context to take logging, randomness and the temp directory from
     * @param baseName generally "i2psnark"
     * @param discon notified when the I2CP session drops, or null for no callback
     * @since Jetty 7
     */
    public I2PSnarkUtil(I2PAppContext ctx, String baseName, DisconnectListener discon) {
        _context = ctx;
        _log = _context.logManager().getLog(I2PSnarkUtil.class);
        _baseName = baseName;
        _discon = discon;
        _destSalt = _context.random().nextInt();
        _opts = new HashMap<>();
        setI2CPConfig("127.0.0.1", I2PClient.DEFAULT_LISTEN_PORT, null);
        _banlist = new ConcurrentHashSet<>();
        _maxUploaders = Snark.MAX_TOTAL_UPLOADERS;
        _maxUpBW = SnarkManager.DEFAULT_MAX_UP_BW;
        _maxConnections = MAX_CONNECTIONS;
        _startupDelayMin = SnarkManager.DEFAULT_STARTUP_DELAY_MIN;
        _startupDelayMax = SnarkManager.DEFAULT_STARTUP_DELAY_MAX;
        _shouldUseOT = DEFAULT_USE_OPENTRACKERS;
        _openTrackers = Collections.emptyList();
        _shouldUseDHT = DEFAULT_USE_DHT;
        _collapsePanels = DEFAULT_COLLAPSE_PANELS;
        _showStatusFilter = DEFAULT_SHOW_STATUSFILTER;
        _enableLightbox = DEFAULT_ENABLE_LIGHTBOX;
        _enableAddCreate = DEFAULT_ENABLE_ADDCREATE;
        _enableRatings = _enableComments = true;
        _varyInboundHops = DEFAULT_VARY_INBOUND_HOPS;
        _varyOutboundHops = DEFAULT_VARY_OUTBOUND_HOPS;
        _commentsName = "";
        // This is used for both announce replies and .torrent file downloads, so it must be
        // available
        // even if not connected to I2CP.
        // So much for multiple instances...
        _tmpDir = new SecureDirectory(ctx.getTempDir(), baseName + '-' + ctx.random().nextInt());
        _tmpDir.mkdirs();
    }

    /**
     * <p>The context this utility is bound to.
     *
     * @return the I2PAppContext this utility was constructed with
     * @since 0.9.1
     */
    public I2PAppContext getContext() {
        return _context;
    }

    /**
     * <p>Configure the I2CP connection parameters.
     *
     * @param i2cpHost may be null for no change
     * @param i2cpPort may be 0 for no change
     * @param opts may be null for no change
     */
    @SuppressWarnings({"unchecked", "rawtypes"})
    public void setI2CPConfig(String i2cpHost, int i2cpPort, Map opts) {
        if (i2cpHost != null) {
            _i2cpHost = i2cpHost;
        }
        if (i2cpPort > 0) {
            _i2cpPort = i2cpPort;
        }
        if (getVaryInboundHops()) {
            _opts.put("inbound.tunnelVariance", "1");
        } else {
            _opts.put("inbound.tunnelVariance", "0");
        }
        if (getVaryOutboundHops()) {
            _opts.put("outbound.tunnelVariance", "1");
        } else {
            _opts.put("outbound.tunnelVariance", "0");
        }
        if (opts != null) {
            synchronized (_opts) {
                // removed options...
                for (Iterator<String> iter = _opts.keySet().iterator(); iter.hasNext(); ) {
                    String k = iter.next();
                    if (!HIDDEN_I2CP_OPTS.contains(k) && !opts.containsKey(k)) {
                        iter.remove();
                    }
                }
                _opts.putAll(opts);
            }
        }
        setMaxUpBW(_maxUpBW); // This updates the session options and tells the router
    }

    /**
     * <p>Set the maximum number of uploaders per torrent.
     *
     * @param limit the maximum number of uploaders
     */
    public void setMaxUploaders(int limit) {
        _maxUploaders = limit;
    }

    /**
     * <p>This updates ALL the session options (not just the bw) and tells the router.
     *
     * @param limit maximum upload bandwidth per torrent in KB/s
     */
    public void setMaxUpBW(int limit) {
        _maxUpBW = limit;
        // The bw limiter in I2CPMessageProducer is disabled since we now have
        // good bandwidth limiting here in snark; the additional throttling/drops
        // in I2CP cause streaming issues and make snark/streaming analysis harder.
        I2PSocketManager mgr = _manager;
        if (mgr != null) {
            I2PSession sess = mgr.getSession();
            if (sess != null) {
                Properties newProps = new Properties();
                synchronized (_opts) {
                    newProps.putAll(_opts);
                }
                sess.updateOptions(newProps);
            }
        }
    }

    /**
     * <p>Set the maximum number of connections per torrent.
     *
     * @param limit the maximum number of connections
     */
    public void setMaxConnections(int limit) {
        _maxConnections = limit;
    }

    /**
     * <p>Whether to disconnect peers that cancel most of what they request.
     *
     * @return true if the discard-ratio auto-ban is enabled
     * @since 0.9.71+
     */
    public boolean isBanDiscardRatio() {
        return _banDiscardRatio;
    }

    /**
     * <p>Whether to disconnect peers that cancel most of what they request.
     *
     * @param ban true to enable the discard-ratio auto-ban
     * @since 0.9.71+
     */
    public void setBanDiscardRatio(boolean ban) {
        _banDiscardRatio = ban;
    }

    /**
     * <p>Duration of the ban applied to peers with an excessive discard ratio.
     *
     * @return the ban period in milliseconds
     * @since 0.9.71+
     */
    public long getBanDiscardPeriod() {
        return _banDiscardPeriod;
    }

    /**
     * <p>Set the duration of the ban applied to peers with an excessive discard ratio.
     *
     * @param period the ban period in milliseconds
     * @since 0.9.71+
     */
    public void setBanDiscardPeriod(long period) {
        _banDiscardPeriod = period;
    }

    /**
     * <p>Is the given destination hash banned?
     *
     * @param h destination hash being tested
     * @return true if banned
     * @since 0.9.71+
     */
    public boolean isBanned(Hash h) {
        return _banlist.contains(h);
    }

    /**
     * <p>Ban the given destination hash for the given period.
     * Does not remove any existing ban of the same hash.
     *
     * @param h destination hash to ban
     * @param period the ban period in milliseconds
     * @since 0.9.71+
     */
    public void banPeer(Hash h, long period) {
        _banlist.add(h);
        new Unbanlist(h).schedule(period);
    }

    /**
     * <p>Set the minimum startup delay before auto-starting torrents.
     *
     * @param minutes the minimum startup delay in minutes
     */
    public void setStartupDelayMin(int minutes) {
        _startupDelayMin = minutes;
    }

    /**
     * <p>Set the maximum startup delay before auto-starting torrents.
     *
     * @param minutes the maximum startup delay in minutes
     */
    public void setStartupDelayMax(int minutes) {
        _startupDelayMax = minutes;
    }

    /**
     * <p>The I2CP host configured.
     *
     * @return the i2 c p host
     */
    public String getI2CPHost() {
        return _i2cpHost;
    }

    /**
     * <p>The I2CP port configured.
     *
     * @return the i2 c p port
     */
    public int getI2CPPort() {
        return _i2cpPort;
    }

    /**
     * <p>A copy of the I2CP options.
     *
     * @return a copy of the live option map, safe to modify
     */
    public Map<String, String> getI2CPOptions() {
        synchronized (_opts) {
            return new HashMap<>(_opts);
        }
    }

    /**
     * <p>The EepProxy host configured.
     *
     * @return the eep proxy host
     */
    public String getEepProxyHost() {
        return _proxyHost;
    }

    /**
     * <p>The EepProxy port configured.
     *
     * @return the eep proxy port
     */
    public int getEepProxyPort() {
        return _proxyPort;
    }

    /**
     * <p>Whether an EepProxy is configured.
     *
     * @return the eep proxy set
     */
    public boolean getEepProxySet() {
        return _shouldProxy;
    }

    /**
     * <p>The maximum number of uploaders per torrent.
     *
     * @return the max uploaders
     */
    public int getMaxUploaders() {
        return _maxUploaders;
    }

    /**
     * <p>The maximum upload bandwidth per torrent.
     *
     * @return maximum upload bandwidth per torrent in KB/s
     */
    public int getMaxUpBW() {
        return _maxUpBW;
    }

    /**
     * <p>The maximum number of connections per torrent.
     *
     * @return the max connections
     */
    public int getMaxConnections() {
        return _maxConnections;
    }

    /**
     * <p>The minimum startup delay in minutes.
     *
     * @return the minimum startup delay
     * @since 0.9.71+
     */
    public int getStartupDelayMin() {
        return _startupDelayMin;
    }

    /**
     * <p>The maximum startup delay in minutes.
     *
     * @return the maximum startup delay
     * @since 0.9.71+
     */
    public int getStartupDelayMax() {
        return _startupDelayMax;
    }

    /**
     * <p>Whether files in the data directory are world-readable.
     *
     * @return the files public
     * @since 0.8.9
     */
    public boolean getFilesPublic() {
        return _areFilesPublic;
    }

    /**
     * <p>Whether files in the data directory are world-readable.
     *
     * @param yes true to make data directory files world-readable
     * @since 0.8.9
     */
    public void setFilesPublic(boolean yes) {
        _areFilesPublic = yes;
    }

    /**
     * <p>Whether new torrents preallocate their storage files.
     *
     * @return the preallocate files
     * @since 0.9.66+
     */
    public boolean getPreallocateFiles() {
        return _shouldPreallocateFiles;
    }

    /**
     * <p>Whether new torrents preallocate their storage files.
     *
     * @param yes true to preallocate storage for new torrents
     * @since 0.9.66+
     */
    public void setPreallocateFiles(boolean yes) {
        _shouldPreallocateFiles = yes;
    }

    /**
     * <p>Whether to preserve original torrent file names (true) or remap to
     * a safe charset (false, default).
     *
     * @return true if original file names are preserved
     * @since 0.9.71+
     */
    public boolean getPreserveFileNames() {
        return _preserveFileNames;
    }

    /**
     * <p>Whether to preserve original torrent file names.
     *
     * @param yes true to keep the torrent's own file names, false to remap to a safe charset
     * @since 0.9.71+
     */
    public void setPreserveFileNames(boolean yes) {
        _preserveFileNames = yes;
    }

    /**
     * <p>Whether BEP 47 padding files are added to new torrents created by
     * I2PSnark, so each file except the last ends on a piece boundary.
     * Set by SnarkManager when the config is loaded or re-read; consumed
     * by Storage when creating torrents.
     *
     * @return whether new torrents are padded
     * @since 0.9.71+
     */
    public boolean getShouldPadFiles() {
        return _shouldPadFiles;
    }

    /**
     * <p>Sets whether BEP 47 padding files are added to new torrents.
     *
     * @param yes true to pad new torrents so each file ends on a piece boundary
     * @since 0.9.71+
     */
    public void setShouldPadFiles(boolean yes) {
        _shouldPadFiles = yes;
    }

    /**
     * <p>Whether the transient zzzot metadata lookups are hidden from the torrent
     * list. A lookup probes only for a torrent's name and size, so it is not a
     * download the user started, and with the zzzot hashlist active it appears
     * and disappears in the list on every request. Set by SnarkManager from
     * {@code i2psnark.hideLookups} in i2psnark.config; there is no config-page
     * control for it. Consumed by I2PSnarkServlet when listing and filtering.
     *
     * @return whether zzzot lookups are hidden
     * @since 0.9.72+
     */
    public boolean hideLookups() {
        return _hideLookups;
    }

    /**
     * <p>Sets whether the transient zzzot metadata lookups are hidden.
     *
     * @param yes true to hide zzzot lookups from the torrent list
     * @since 0.9.72+
     */
    public void setHideLookups(boolean yes) {
        _hideLookups = yes;
    }

    /**
     * <p>The staging directory configured via {@code i2psnark.tempDir} in
     * i2psnark.config, or null if the staging feature is disabled. Set by
     * SnarkManager at startup and from the I2PSnark configuration page;
     * consumed by Storage.
     *
     * @return the staging directory, or null
     * @since 0.9.71+
     */
    public String getTempDirProp() {
        return _tempDirProp;
    }

    /**
     * <p>Sets the staging directory (or null to disable the feature). The value
     * should already be trimmed and unquoted.
     *
     * @param tempDir staging directory, already trimmed and unquoted, or null to disable
     * @since 0.9.71+
     */
    public void setTempDirProp(String tempDir) {
        _tempDirProp = tempDir;
    }

    /**
     * <p>The temporary directory used for downloads in progress.
     *
     * @return the temp dir
     * @since 0.9.1
     */
    public File getTempDir() {
        return _tmpDir;
    }

    /**
     * <p>Maximum number of files a torrent may contain.
     *
     * @return the max files per torrent
     * @since 0.9.58
     */
    public int getMaxFilesPerTorrent() {
        return _maxFilesPerTorrent;
    }

    /**
     * <p>Maximum number of files a torrent may contain.
     *
     * @param max the maximum number of files, raised to 1 if less
     * @since 0.9.58
     */
    public void setMaxFilesPerTorrent(int max) {
        _maxFilesPerTorrent = Math.max(max, 1);
    }

    /**
     * <p>The API target base path.
     *
     * @return the a p i target
     * @since 0.9.67
     */
    public String getAPITarget() {
        return _apiTarget;
    }

    /**
     * <p>The API key, or null if not set.
     *
     * @return the a p i key
     * @since 0.9.67
     */
    public String getAPIKey() {
        return _apiKey;
    }

    /**
     * <p>Configure the API target and key.
     *
     * @param target the API target base path
     * @param key the API key
     * @since 0.9.67
     */
    public void setAPI(String target, String key) {
        _apiTarget = target;
        _apiKey = key;
    }

    /**
     * <p>Whether both an API target and key are configured.
     *
     * @return whether a p i key is present
     * @since 0.9.67
     */
    public boolean hasAPIKey() {
        return _apiTarget != null
                && !_apiTarget.isEmpty()
                && _apiKey != null
                && !_apiKey.isEmpty();
    }

    /**
     * <p>Whether hops are randomly varied for inbound torrent tunnels.
     *
     * @return the vary inbound hops
     * @since 0.9.64+
     */
    public boolean getVaryInboundHops() {
        return _varyInboundHops;
    }

    /**
     * <p>Whether hops are randomly varied for outbound torrent tunnels.
     *
     * @return the vary outbound hops
     * @since 0.9.64+
     */
    public boolean getVaryOutboundHops() {
        return _varyOutboundHops;
    }

    /**
     * <p>Whether hops are randomly varied for inbound torrent tunnels.
     *
     * @param yes true to randomize the hop count of inbound torrent tunnels
     * @since 0.9.64+
     */
    public void setVaryInboundHops(boolean yes) {
        _varyInboundHops = yes;
    }

    /**
     * <p>Whether hops are randomly varied for outbound torrent tunnels.
     *
     * @param yes true to randomize the hop count of outbound torrent tunnels
     * @since 0.9.64+
     */
    public void setVaryOutboundHops(boolean yes) {
        _varyOutboundHops = yes;
    }

    /**
     * <p>Connect to the router, if we aren't already.
     *
     * @return true if connected
     */
    public synchronized boolean connect() {
        if (_manager == null) {
            _connecting = true;
            if (_log.shouldDebug()) {
                _log.debug("Connecting to the I2P router");
            }
            Properties opts = buildOpts(null, true);
            _manager = I2PSocketManagerFactory.createManager(_i2cpHost, _i2cpPort, opts);
            if (_manager != null) {
                _startedTime = _context.clock().now();
                if (_discon != null) {
                    _manager.addDisconnectListener(this);
                }
            }
            _connecting = false;
        }
        if (_shouldUseDHT && _manager != null && _dht == null) {
            _dht = new KRPC(_context, _baseName, _manager.getSession(), this);
        }
        updateDHTServing();
        if (_enableUDP && _manager != null) {
            if (_udpTracker == null) {
                _udpTracker = new UDPTrackerClient(_context, _manager.getSession(), this);
            }
            _udpTracker.start();
        }
        return (_manager != null);
    }

    /**
     * <p>Build the session properties for a new I2PSocketManager.
     *
     * @param nickname the tunnel nickname to assign, or null to leave the configured nickname
     * @param capTunnels whether to cap the tunnel quantities at two, used for the shared session
     *                   which IdleChecker ramps up and down as necessary
     * @return a fresh {@link Properties} holding the merged context and session properties,
     *         with the context's own values behind it as defaults; safe for the caller to
     *         modify, and to pass on as it is - a {@code putAll()} copy of it would keep only
     *         the own entries and drop everything inherited from the context
     */
    Properties buildOpts(String nickname, boolean capTunnels) {
        // getProperties() hands back a fresh Properties each call, with the context's merged
        // system and override values behind it as defaults, so the writes below land on a
        // throwaway object and cannot leak into the router. Keep that shape: a caller that
        // copies this with putAll() copies only the own entries and drops every value that
        // reaches us through the defaults chain. Package-private for the tests.
        Properties opts = _context.getProperties();
        synchronized (_opts) {
            opts.putAll(_opts);
        }
        if (capTunnels) {
            // override preference and start with two tunnels. IdleChecker will ramp up/down as
            // necessary
            String sin = opts.getProperty("inbound.quantity");
            String sout = opts.getProperty("outbound.quantity");
            if (sin != null) {
                int in;
                try {
                    in = Integer.parseInt(sin);
                } catch (NumberFormatException nfe) {
                    in = 3;
                }
                if (in > 2) {
                    opts.setProperty("inbound.quantity", "2");
                }
            }
            if (sout != null) {
                int out;
                try {
                    out = Integer.parseInt(sout);
                } catch (NumberFormatException nfe) {
                    out = 3;
                }
                if (out > 2) {
                    opts.setProperty("outbound.quantity", "2");
                }
            }
            if (opts.containsKey("inbound.backupQuantity")) {
                opts.setProperty("inbound.backupQuantity", "0");
            }
            if (opts.containsKey("outbound.backupQuantity")) {
                opts.setProperty("outbound.backupQuantity", "0");
            }
        }
        if (nickname != null) {
            opts.setProperty("inbound.nickname", nickname);
            opts.setProperty("outbound.nickname", nickname);
        } else {
            if (opts.getProperty("inbound.nickname") == null) {
                opts.setProperty("inbound.nickname", _baseName.replace("i2psnark", "I2PSnark"));
            }
            if (opts.getProperty("outbound.nickname") == null) {
                opts.setProperty("outbound.nickname", _baseName.replace("i2psnark", "I2PSnark"));
            }
        }
        if (opts.getProperty("inbound.lengthVariance") == null || !getVaryInboundHops()) {
            opts.setProperty("inbound.lengthVariance", "0");
        } else if (getVaryInboundHops()) {
            opts.setProperty("inbound.lengthVariance", "1");
        }
        if (opts.getProperty("outbound.lengthVariance") == null || !getVaryOutboundHops()) {
            opts.setProperty("outbound.lengthVariance", "0");
        } else if (getVaryOutboundHops()) {
            opts.setProperty("outbound.lengthVariance", "1");
        }
        if (opts.getProperty(I2PSocketOptions.PROP_CONNECT_TIMEOUT) == null) {
            opts.setProperty(I2PSocketOptions.PROP_CONNECT_TIMEOUT,
                             Long.toString(CONNECT_TIMEOUT_MS));
        }
        // The streaming layer clamps the connect window to this cap, and its own default
        // is 75 s, so without raising it alongside the value above the 5 minutes is never
        // reached and an unreachable peer is given 75 s, not the 300 s asked for.
        if (opts.getProperty(I2PSocketOptions.PROP_MAX_CONNECT_TIMEOUT) == null) {
            opts.setProperty(I2PSocketOptions.PROP_MAX_CONNECT_TIMEOUT,
                             Long.toString(MAX_CONNECT_TIMEOUT_MS));
        }
        if (opts.getProperty("i2p.streaming.inactivityTimeout") == null) {
            opts.setProperty("i2p.streaming.inactivityTimeout",
                             Long.toString(STREAMING_INACTIVITY_MS));
        }
        if (opts.getProperty("i2p.streaming.inactivityAction") == null) {
            opts.setProperty("i2p.streaming.inactivityAction",
                             Integer.toString(STREAMING_INACTIVITY_ACTION));
        }
        // No session-level defaults for i2p.streaming.initialWindowSize or
        // i2p.streaming.slowStartGrowthRateFactor. The router tunes both
        // globally (Tuner.InitialWindowSizeParam / Tuner.SlowStartGrowthParam,
        // which adjust the streaming-side defaults); pinning them here would
        // hold every snark stream at a fixed window and growth factor for the
        // life of the session and quietly undo that tuning, and snark is most
        // of what a router pushes. An explicit operator value in router.config
        // still wins, since it is inherited above.
        if (opts.getProperty("i2p.streaming.maxConnsPerMinute") == null) {
            opts.setProperty("i2p.streaming.maxConnsPerMinute", "32");
        } // per peer max incoming connections
        if (opts.getProperty("i2p.streaming.maxTotalConnsPerMinute") == null) {
            opts.setProperty("i2p.streaming.maxTotalConnsPerMinute", "1024");
        } // total incoming connections
        if (opts.getProperty("i2p.streaming.maxConnsPerHour") == null) {
            opts.setProperty("i2p.streaming.maxConnsPerHour", "384");
        } // per peer max incoming connections
        if (opts.getProperty("i2p.streaming.disableRejectLogging") == null) {
            opts.setProperty("i2p.streaming.disableRejectLogging", "false");
        }
        if (opts.getProperty("i2p.streaming.answerPings") == null) {
            opts.setProperty("i2p.streaming.answerPings", "false");
        }
        if (opts.getProperty(I2PSocketOptions.PROP_PROFILE) == null) {
            opts.setProperty(
                    I2PSocketOptions.PROP_PROFILE,
                    Integer.toString(I2PSocketOptions.PROFILE_BULK));
        }
        if (opts.getProperty(I2PClient.PROP_SIGTYPE) == null) {
            opts.setProperty(I2PClient.PROP_SIGTYPE, "EdDSA_SHA512_Ed25519");
        }
        if (opts.getProperty("i2cp.leaseSetEncType") == null) {
            opts.setProperty("i2cp.leaseSetEncType", "6,4");
        }
        if (opts.getProperty(I2PClient.PROP_GZIP) == null) {
            opts.setProperty(I2PClient.PROP_GZIP, "false");
        } // assume compressed content
        return opts;
    }

    /**
     * <p>Whether each torrent runs on its own destination.
     *
     * @return true if each torrent has its own destination
     * @since 0.9.71+
     */
    public boolean getMultiDest() {
        return _multiDest;
    }

    /**
     * <p>Whether a metadata lookup requested by a tracker such as zzzot is outstanding.
     *
     * <p>Set by {@link SnarkManager} as lookups are submitted and cleared as they resolve or are
     * swept. Consulted by {@link IdleChecker} to hold the tunnel floor: trackers use these
     * lookups to resolve infohashes to torrent names, and they are answered over the same session
     * the torrents use, so the tunnels have to stay up for as long as one is outstanding. Without
     * it a lookup's arrival and expiry could time a reduction into a pool that a torrent is
     * about to need.
     *
     * @return whether a lookup is outstanding
     * @since 0.9.71+
     */
    public boolean isLookupPending() {
        return _lookupPending;
    }

    /**
     * <p>Record whether any tracker lookup is outstanding.
     *
     * @param pending true while at least one lookup is in flight
     * @since 0.9.71+
     */
    public void setLookupPending(boolean pending) {
        _lookupPending = pending;
    }

    /**
     * <p>The number of shared pool slots, so a caller can bucket torrents by pool without
     * recomputing {@link #getPoolIndex(byte[])} per torrent per peer.
     *
     * @return the configured pool count, 0 when pooling is off
     * @since 0.9.71+
     */
    public int getPoolCount() {
        return _maxDest;
    }

    /**
     * <p>Whether each torrent runs on its own destination. Also reapplies the DHT
     * serving mode, which in multi-dest mode answers no tracker queries.
     *
     * @param multiDest true to give each torrent a destination of its own
     * @since 0.9.71+
     */
    public void setMultiDest(boolean multiDest) {
        _multiDest = multiDest;
        updateDHTServing();
    }

    /**
     * <p>The maximum number of per-torrent destinations in multi-dest mode, 0 for one
     * destination per torrent.
     *
     * @return the maximum number of per-torrent destinations
     * @since 0.9.71+
     */
    public int getMaxDest() {
        return _maxDest;
    }

    /**
     * <p>Configure the maximum number of per-torrent destinations, 0-1000; zero is unlimited.
     *
     * @param maxDest the maximum number of destinations, 0-1000; zero is unlimited
     * @since 0.9.71+
     */
    public void setMaxDest(int maxDest) {
        _maxDest = maxDest;
    }

    /**
     * <p>Client identity spoofing. Empty (default): random known client profiles
     * per pool in multi-dest mode, classic I2PSnark identity otherwise.
     * "random": random profiles in all modes. "i2psnark": classic identity
     * even in multi-dest mode. Any other value: the name of a known client to
     * always impersonate, as accepted by {@link ClientID#getByName}.
     *
     * @param setting the i2psnark.clientId value
     * @since 0.9.71+
     */
    public void setClientId(String setting) {
        _clientIdSetting = setting != null ? setting.trim() : "";
    }

    /**
     * <p>Restrict the candidate set for random client selection. Unknown names
     * are dropped; an empty list selects from all known clients.
     *
     * @param candidates the parsed candidate list, may be empty
     * @since 0.9.71+
     */
    public void setClientIdCandidates(List<ClientID.Profile> candidates) {
        _clientIdCandidates =
                candidates != null ? candidates : Collections.<ClientID.Profile>emptyList();
    }

    /**
     * <p>The spoofed client identity for the torrent's destination, or null when
     * identifying as I2PSnark. All torrents sharing a destination share one
     * identity: a single profile per run when multi-dest is off, one profile
     * per pool index otherwise, and one profile per torrent for dedicated
     * destinations. With no i2psnark.clientId configured, multi-dest pools get
     * random profiles by default and single-dest mode keeps the classic
     * I2PSnark identity.
     *
     * @param ih the torrent's info hash, or null
     * @return the profile, or null for no spoofing
     * @since 0.9.71+
     */
    public ClientID.Profile getClientID(byte[] ih) {
        String setting = _clientIdSetting;
        if (!_multiDest || ih == null) {
            // Unset stays unspoofed outside multi-dest mode
            if (setting.isEmpty()) {
                return null;
            }
            return getSharedClientId();
        }
        int poolIndex = getPoolIndex(ih);
        if (poolIndex >= 0) {
            return _poolClientIds.computeIfAbsent(poolIndex, k -> pickClientId());
        }
        return _dedicatedClientIds.computeIfAbsent(Base64.encode(ih), k -> pickClientId());
    }

    /**
     * <p>The HTTP User-Agent to send for the torrent's requests: the spoofed
     * profile's UA when spoofing is on, else the default I2PSnark UA.
     *
     * @param ih the torrent's info hash, or null
     * @return the User-Agent string, never null
     * @since 0.9.71+
     */
    public String getUserAgent(byte[] ih) {
        ClientID.Profile p = getClientID(ih);
        return p != null ? p.getUserAgent() : EEPGET_USER_AGENT;
    }

    /**
     * <p>The lazily-resolved profile for the shared destination; synchronized so
     * concurrent first uses cannot pick different profiles.
     *
     * @return the profile, or null if the setting names no known client
     */
    private synchronized ClientID.Profile getSharedClientId() {
        if (_sharedClientId == null) {
            _sharedClientId = pickClientId();
        }
        return _sharedClientId;
    }

    /**
     * <p>Resolve the configured setting to a profile: unset or "random" picks
     * randomly from the candidate set, "i2psnark" explicitly keeps the classic
     * identity, and a client name selects that profile. Unknown names log a
     * warning and disable spoofing rather than sending inconsistent strings.
     *
     * @return the profile, or null for no spoofing
     */
    private ClientID.Profile pickClientId() {
        String setting = _clientIdSetting;
        if (setting.isEmpty() || "random".equalsIgnoreCase(setting)) {
            return ClientID.getRandomProfile(_context.random(), _clientIdCandidates);
        }
        if ("i2psnark".equalsIgnoreCase(setting)) {
            return null;
        }
        ClientID.Profile p = ClientID.getByName(setting);
        if (p == null && _log.shouldWarn()) {
            _log.warn("Unknown " + PROP_CLIENT_ID + " -> Identifying as I2PSnark" +
                       " * Value: " + setting);
        }
        return p;
    }

    /**
     * <p>Apply the multi-dest serving mode to the main DHT instance: in multi-dest mode it
     * answers no tracker queries, keeping it a routing-table-only node so probing the
     * primary destination never reveals torrents hosted on per-torrent destinations.
     */
    private void updateDHTServing() {
        if (_dht instanceof KRPC) {
            ((KRPC) _dht).setServeAll(!_multiDest);
        }
    }

    /**
     * <p>The tunnel nickname for a torrent's destination, "I2PSnark - &lt;name&gt;" with the
     * name reduced to just the content title, truncated to {@link #MAX_NAME_LENGTH} characters
     * plus an ellipsis. Parentheses and brackets with anything inside them (year, resolution,
     * release group), a metadata tail after the first dash, file extensions and common quality
     * tokens (resolution, codec, source) are removed, so the nickname is shorter and the title
     * stands out on the console's tunnels page. Local only; not shared with trackers or the DHT.
     *
     * @param name the torrent name
     * @return the derived nickname, never null
     * @since 0.9.71+
     */
    static String getNickname(String name) {
        String nick = name != null ? name : "";
        // Remove parenthesized and bracketed segments, e.g. "(2026)", "[WEBRip]"
        nick = PAREN_SEGMENTS.matcher(nick).replaceAll("");
        // Remove common quality tokens (resolution, codec, source) wherever they appear
        nick = QUALITY_TOKENS.matcher(nick).replaceAll("");
        // Remove a trailing file extension
        nick = TRAILING_EXTENSION.matcher(nick).replaceAll("");
        // Cut a release tag after a dash like "-xRip" or "-NeoNoir"; keep all-caps acronyms
        // like "Pony-FIM" and multi-word tails ("Show - Season 2") that are part of the title
        int dash = nick.indexOf('-');
        if (dash > 0) {
            String tail = nick.substring(dash + 1).trim();
            boolean releaseTag = !tail.isEmpty() && ALPHANUMERIC.matcher(tail).matches() && !ALLCAPS.matcher(tail).matches();
            // Cut a release tag like "-xRip" or a long descriptive tail like
            // "- The Most Influential Images..."; keep short multi-word tails
            // ("Show - Season 2") and all-caps acronyms ("Pony-FIM")
            if (tail.length() > 25 || releaseTag) {
                nick = nick.substring(0, dash);
            }
        }
        nick = MULTIPLE_DOTS.matcher(nick).replaceAll(".");
        nick = WHITESPACE.matcher(nick).replaceAll(" ").trim();
        nick = LEADING_TRAILING.matcher(nick).replaceAll("");
        if (nick.length() > MAX_NAME_LENGTH) {
            nick = nick.substring(0, MAX_NAME_LENGTH) + "...";
        }
        return "I2PSnark - " + nick;
    }

    /** <p>Longest torrent name accepted. */
    private static final int MAX_NAME_LENGTH = 64;

    /** <p>Parenthesized and bracketed segments, e.g. "(2026)", "[WEBRip]". */
    private static final Pattern PAREN_SEGMENTS = Pattern.compile("\\([^()]*\\)|\\[[^\\[\\]]*\\]");
    /** <p>Common quality tokens (resolution, codec, source). */
    private static final Pattern QUALITY_TOKENS = Pattern.compile(
            "(?i)(?<=[.\\-_ ]|^)(?:1080p|2160p|720p|480p|4k|8k|x264|x265|h264|h265|hevc" +
            "|xvid|divx|web-dl|webdl|webrip|hdtv|pdtv|bluray|bdrip|brrip|dvdrip|remux" +
            "|proper|repack|internal|10bit|12bit|8bit|aac|ac3|eac3|dts|ddp5\\.1|dd5\\.1|5\\.1" +
            "|7\\.1|atmos|hdr10|hdr)(?=[.\\-_ ]|$)");
    /** <p>A trailing file extension. */
    private static final Pattern TRAILING_EXTENSION = Pattern.compile(
            "(?i)\\.(?:mkv|mp4|avi|wmv|flv|webm|m4v|mov|mpg|mpeg|ts|m2ts|mp3|flac|m4a|ogg|opus|wav|wma|aac|ac3|dts|zip|rar|7z|tar|iso|torrent|srt|sub|nfo|txt|jpg|jpeg|png|gif|bmp|webp)$");
    /** <p>Any alphanumeric run (release-tag check). */
    private static final Pattern ALPHANUMERIC = Pattern.compile("[A-Za-z0-9]+");
    /** <p>All-caps acronym check. */
    private static final Pattern ALLCAPS = Pattern.compile("[A-Z0-9]+");
    /** <p>Runs of two or more dots. */
    private static final Pattern MULTIPLE_DOTS = Pattern.compile("\\.{2,}");
    /** <p>Runs of whitespace. */
    private static final Pattern WHITESPACE = Pattern.compile("\\s+");
    /** <p>Leading or trailing dots and dashes. */
    private static final Pattern LEADING_TRAILING = Pattern.compile("^[.\\-]+|[.\\-]+$");

    /**
     * <p>The destination for a torrent, creating the destination and session on first use,
     * or assigning the torrent to a shared pool when the configured maximum number of
     * destinations is exceeded. Only used when multi-dest is enabled.
     *
     * @param key Base64 encoding of the torrent's info hash
     * @param name torrent name, used in the tunnel nickname
     * @return the destination, or null if the session could not be created
     * @since 0.9.71+
     */
    public synchronized TorrentDest getOrCreateTorrentDest(String key, String name) {
        TorrentDest td = _torrentDests.get(key);
        if (td == null) {
            int poolIndex = (_maxDest > 0) ? poolIndexFor(key) : -1;
            if (poolIndex >= 0) {
                // Reuse an existing pool, so torrents stably share destinations within a
                // run; the salted index makes the grouping unlearnable from the publicly
                // known info hashes and yields variable pool sizes.
                for (TorrentDest pool : _torrentDests.values()) {
                    if (pool.getPoolIndex() == poolIndex) {
                        td = pool;
                        break;
                    }
                }
            }
            if (td == null) {
                // Cap at minimal tunnels; IdleChecker ramps them up with usage.
                // Give the initial tunnel builds an hour before giving up; a per-torrent
                // session failure is retried by Snark. buildOpts() returns a fresh object
                // with the context's values behind it as defaults, so this session's
                // overrides go on that object directly.
                // Pools start out named after their first torrent; TorrentDest renames
                // them to "I2PSnark - Pool <n>" when a second torrent joins.
                int poolNum = poolIndex >= 0 ? ++_nextPoolNum : -1;
                String nickname = getNickname(name);
                Properties opts = buildOpts(nickname, true);
                opts.setProperty(I2PClient.PROP_TUNNEL_BUILD_TIMEOUT, "60");
                if (poolIndex >= 0 && name != null) {
                    // Prefixes are required: the router only stores session options
                    // under inbound./outbound. in the pool settings, which the console
                    // reads for the pool tooltip.
                    opts.setProperty("inbound." + TorrentDest.PROP_POOL_MEMBERS, name.replace("|", " "));
                    opts.setProperty("outbound." + TorrentDest.PROP_POOL_MEMBERS, name.replace("|", " "));
                }
                I2PSocketManager mgr =
                        I2PSocketManagerFactory.createManager(_i2cpHost, _i2cpPort, opts);
                if (mgr == null) {
                    return null;
                }
                td = new TorrentDest(_context, key, poolIndex, poolNum, mgr, mgr.getServerSocket());
            }
            td.assign(key, new InfoHash(Base64.decode(key)), name);
            _torrentDests.put(key, td);
        }
        return td;
    }

    /**
     * <p>Tunnel nickname for a shared pool, "I2PSnark - Pool &lt;n&gt;", with the pool's member
     * names carried in the i2psnark.poolMembers session property for the pool tooltip.
     * Single-torrent pools keep their torrent's nickname instead. This is applied by
     * TorrentDest only when a second torrent joins the pool.
     *
     * @param poolNum the sequential pool number, assigned when the pool destination was created
     * @return the pool nickname, never null
     */
    static String getPoolNickname(int poolNum) {
        return "I2PSnark - Pool " + poolNum;
    }

    /**
     * <p>Pool index that would be assigned to the torrent, -1 when pooling is off.
     * Deterministic within a run, so batch starts can compute pool membership up
     * front; matches the assignment in {@link #getOrCreateTorrentDest}.
     *
     * @param ih the torrent's info hash, or null
     * @return the pool index in [0, _maxDest), or -1 for a dedicated destination
     * @since 0.9.71+
     */
    public int getPoolIndex(byte[] ih) {
        if (_maxDest <= 0 || ih == null) {
            return -1;
        }
        return poolIndexFor(Base64.encode(ih));
    }

    /**
     * <p>Pool index for a torrent: the info hash mixed with a per-run random salt, so torrents
     * share destinations stably within a run but the grouping cannot be predicted or
     * verified from the publicly known info hashes.
     *
     * @param key Base64 encoding of the torrent's info hash
     * @return a pool index in [0, _maxDest)
     */
    private int poolIndexFor(String key) {
        return Math.floorMod(DataHelper.hashCode(Base64.decode(key)) ^ _destSalt, _maxDest);
    }

    /**
     * <p>Remove and destroy the destination for a torrent, destroying a pooled destination
     * only when its last torrent is removed.
     *
     * @param key Base64 encoding of the torrent's info hash
     * @since 0.9.71+
     */
    public void removeTorrentDest(String key) {
        synchronized (this) {
            TorrentDest td = _torrentDests.remove(key);
            if (td != null && td.unassign(key)) {
                if (_log.shouldInfo()) {
                    _log.info("Unassigned torrent destination -> Destroying it * Infohash: "
                              + SnarkLogFormatter.infoHashKey(key));
                }
                td.destroy();
            }
        }
    }

    /**
     * <p>All active transient destinations, for the tunnel quantity ramp in the IdleChecker.
     *
     * @return all active transient destinations, never null
     * @since 0.9.71+
     */
    public Collection<TorrentDest> getTorrentDests() {
        return _torrentDests.values();
    }

    /**
     * <p>The inbound and outbound tunnel counts allocated to our sessions, summed
     * over the primary session and all per-torrent destinations, so both grow
     * with the number of sessions in multi-dest mode. Inbound tunnels are
     * counted exactly as the number of leases in each session's current lease
     * set, one lease per allocated inbound tunnel. Outbound tunnels are not
     * visible to an I2CP client, so the count is the effective outbound.quantity
     * configured for each session, which this application assigns dynamically
     * (build options and the IdleChecker ramp) and the router maintains as the
     * session's outbound pool. Counts are zero before the sessions are connected.
     *
     * @return int[] of {inbound, outbound}, never null
     * @since 0.9.71+
     */
    public int[] getTunnelCounts() {
        int in = 0;
        int out = 0;
        List<I2PSession> sessions = new ArrayList<I2PSession>(_torrentDests.size() + 1);
        I2PSocketManager mgr = _manager;
        if (mgr != null) {
            sessions.add(mgr.getSession());
        }
        for (TorrentDest td : _torrentDests.values()) {
            sessions.add(td.getSocketManager().getSession());
        }
        for (I2PSession s : sessions) {
            if (!(s instanceof I2PSessionImpl)) {
                continue;
            }
            I2PSessionImpl impl = (I2PSessionImpl) s;
            LeaseSet ls = impl.getLeaseSet();
            if (ls != null) {
                in += ls.getLeaseCount();
            }
            String q = impl.getOptions().getProperty("outbound.quantity");
            if (q != null) {
                try {
                    out += Integer.parseInt(q);
                } catch (NumberFormatException nfe) {
                    out += DEFAULT_OUTBOUND_QUANTITY;
                }
            } else {
                out += DEFAULT_OUTBOUND_QUANTITY;
            }
        }
        return new int[] {in, out};
    }

    /** <p>Router default for outbound.quantity when a session sets none. */
    private static final int DEFAULT_OUTBOUND_QUANTITY = 2;

    /**
     * <p>Destroy all transient destinations. Called on shutdown.
     *
     * @since 0.9.71+
     */
    public void removeAllTorrentDests() {
        for (TorrentDest td : _torrentDests.values()) {
            td.destroy();
        }
        _torrentDests.clear();
    }

    /**
     * <p>The transient destination for the torrent, or null if none.
     *
     * @param ih the torrent's info hash, or null
     * @return the transient destination for the torrent, or null
     */
    private TorrentDest getTorrentDest(byte[] ih) {
        if (ih == null) {
            return null;
        }
        return _torrentDests.get(Base64.encode(ih));
    }

    /**
     * <p>The socket manager for the torrent's destination, or the shared manager when
     * multi-dest is disabled or the torrent has no destination.
     *
     * @param ih the torrent's info hash
     * @return the socket manager
     * @since 0.9.71+
     */
    public I2PSocketManager getSocketManager(byte[] ih) {
        TorrentDest td = getTorrentDest(ih);
        if (td != null) {
            return td.getSocketManager();
        }
        return _manager;
    }

    /**
     * <p>The server socket for the torrent's destination, or the shared server socket
     * when multi-dest is disabled or the torrent has no destination.
     *
     * @param ih the torrent's info hash
     * @return the server socket
     * @since 0.9.71+
     */
    public I2PServerSocket getServerSocket(byte[] ih) {
        TorrentDest td = getTorrentDest(ih);
        if (td != null) {
            return td.getServerSocket();
        }
        return getServerSocket();
    }

    /**
     * <p>The destination for the torrent, or the shared destination when multi-dest
     * is disabled or the torrent has no destination.
     *
     * @param ih the torrent's info hash
     * @return the torrent's own destination, or the shared one
     * @since 0.9.71+
     */
    Destination getMyDestination(byte[] ih) {
        TorrentDest td = getTorrentDest(ih);
        if (td != null) {
            return td.getMyDestination();
        }
        return getMyDestination();
    }

    /**
     * <p>Full Base64 of the destination for the torrent.
     *
     * @param ih the torrent's info hash, or null for the shared destination
     * @return the destination string, or the shared destination string
     * @since 0.9.71+
     */
    public String getOurIPString(byte[] ih) {
        Destination dest = getMyDestination(ih);
        if (dest != null) {
            return dest.toBase64();
        }
        return "unknown";
    }

    /**
     * <p>The DHT instance for the torrent, on the torrent's own destination, or the
     * shared DHT instance when multi-dest is disabled or the DHT is disabled.
     *
     * @param ih the torrent's info hash
     * @return the DHT instance
     * @since 0.9.71+
     */
    public DHT getDHTForTorrent(byte[] ih) {
        TorrentDest td = getTorrentDest(ih);
        if (td != null) {
            TorrentKRPC dht = td.getDHT(getKRPC());
            if (dht != null) {
                return dht;
            }
        }
        return _dht;
    }

    /**
     * <p>The main DHT instance, or null if disabled.
     *
     * @return the instance when the DHT is a KRPC, else null
     */
    private KRPC getKRPC() {
        if (_dht instanceof KRPC) {
            return (KRPC) _dht;
        }
        return null;
    }

    /**
     * <p>The UDP tracker client for the torrent's destination, or the shared client
     * when the torrent has no destination.
     *
     * @param ih the torrent's info hash
     * @return the UDP tracker client
     * @since 0.9.71+
     */
    public UDPTrackerClient getUDPTrackerClient(byte[] ih) {
        TorrentDest td = getTorrentDest(ih);
        if (td != null) {
            return td.getUDPTracker(this);
        }
        return _udpTracker;
    }

    /**
     * <p>Handle the I2CP session being disconnected, dropping the manager reference.
     */
    @Override
    public void sessionDisconnected() {
        synchronized (this) {
            _manager = null;
            _connecting = false;
            if (_dht != null) {
                _dht.stop();
                _dht = null;
            }
        }
        if (_discon != null) {
            _discon.sessionDisconnected();
        }
    }

    /**
     * <p>The main DHT instance, or null if disabled or not started.
     *
     * @return null if disabled or not started
     * @since 0.8.4
     */
    public DHT getDHT() {
        return _dht;
    }

    /**
     * <p>The shared UDP tracker client, or null if disabled or not started.
     *
     * @return null if disabled or not started
     * @since 0.9.14
     */
    public UDPTrackerClient getUDPTrackerClient() {
        return _udpTracker;
    }

    /**
     * <p>What we remember about the BEP 15 (udp) support of the trackers we
     * announce to over http, and the probe that finds it out. Set by
     * SnarkManager, which owns the config file the verdicts are kept in;
     * consumed by TrackerClient while building a torrent's announce set.
     *
     * @return the probe, null only before the manager has built it
     * @since 0.9.72+
     */
    TrackerProbe getTrackerProbe() {
        return _trackerProbe;
    }

    /**
     * <p>Sets the BEP 15 support cache and prober.
     *
     * @param probe the probe, not null
     * @since 0.9.72+
     */
    void setTrackerProbe(TrackerProbe probe) {
        _trackerProbe = probe;
    }

    /**
     * <p>Whether the shared I2CP session is up.
     *
     * @return true if a session manager has been created for the shared session
     */
    public boolean connected() {
        return _manager != null;
    }

    /**
     * <p>Whether an I2CP connection attempt is in progress.
     *
     * @return true if no manager exists yet but a connection attempt is underway
     * @since 0.9.1
     */
    public boolean isConnecting() {
        return _manager == null && _connecting;
    }

    /**
     * <p>For FetchAndAdd.
     *
     * @return null if not connected
     * @since 0.9.1
     */
    public I2PSocketManager getSocketManager() {
        return _manager;
    }

    /**
     * <p>Tear down the shared session and every per-torrent destination.
     *
     * <p>The manager is taken into a local and the field cleared before it is destroyed, so
     * that a reader which gets there after this point sees no manager at all rather than one
     * that is being torn down. Readers that were already using a manager keep their local
     * reference and must tolerate the I2CP connection going away under them.
     */
    public synchronized void disconnect() {
        if (_dht != null) {
            _dht.stop();
            _dht = null;
        }
        if (_udpTracker != null) {
            _udpTracker.stop();
            _udpTracker = null;
        }
        removeAllTorrentDests();
        _startedTime = 0;
        I2PSocketManager mgr = _manager;
        _manager = null;
        _banlist.clear();
        if (mgr != null) {
            if (_log.shouldDebug()) {
                _log.debug("Disconnecting from the I2P router");
            }
            mgr.destroySocketManager();
        }
        FileUtil.rmdir(
                _tmpDir,
                false); // this will delete a .torrent file d/l in progress so don't do that...
        _tmpDir.mkdirs(); // in case the user will d/l a .torrent file next...
    }

    /**
     * <p>When did we connect to the network? For RPC.
     *
     * @return 0 if not connected
     * @since 0.9.30
     */
    public long getStartedTime() {
        return _startedTime;
    }

    /**
     * <p>Connect to the given peer over the shared destination.
     *
     * @param peer the peer to dial, whose destination must not be ours or banlisted
     * @return the connected socket, or null if the connection could not be established
     * @throws IOException if the socket manager is missing, or the peer is us, banlisted,
     *                     or unreachable
     */
    I2PSocket connect(PeerID peer) throws IOException {
        return connect(peer, _manager, getMyDestination());
    }

    /**
     * <p>Connect to the given destination through the torrent's own destination, or the shared
     * destination if multi-dest is disabled or the torrent has no destination yet.
     *
     * @param peer the peer to dial, whose destination must not be ours or banlisted
     * @param ih the torrent's info hash
     * @return the connected socket, or null if the connection could not be established
     * @throws IOException if the socket manager is missing, or the peer is us, banlisted,
     *                     or unreachable
     * @since 0.9.71+
     */
    I2PSocket connect(PeerID peer, byte[] ih) throws IOException {
        if (_multiDest) {
            TorrentDest td = getTorrentDest(ih);
            if (td != null) {
                return connect(peer, td.getSocketManager(), td.getMyDestination());
            }
        }
        return connect(peer, _manager, getMyDestination());
    }

    /**
     * <p>Connect to the given destination via the given socket manager.
     *
     * @param peer the peer to connect to, its address must be known
     * @param mgr the socket manager to connect with, null throws
     * @param myDest our own destination, a connection to it is refused
     * @return the connected socket, or null if the manager returned none
     * @throws IOException if the manager is missing, the peer has no address,
     *                     the peer is us or is banlisted, or the connection
     *                     fails, in which case the peer is banlisted
     */
    private I2PSocket connect(PeerID peer, I2PSocketManager mgr, Destination myDest)
            throws IOException {
        if (mgr == null) {
            throw new IOException("No socket manager");
        }
        Destination addr = peer.getAddress();
        if (addr == null) {
            throw new IOException("Null address");
        }
        if (addr.equals(myDest)) {
            throw new IOException("Attempt to connect to myself");
        }
        Hash dest = addr.calculateHash();
        if (_banlist.contains(dest)) {
            throw new IOException(
                    "Not trying to contact banlisted peer ["
                            + dest.toShortBase64()
                            + "]");
        }
        try {
            // TODO opts.setPort(xxx); connect(addr, opts)
            // DHT moved above 6881 in 0.9.9
            I2PSocket rv = mgr.connect(addr);
            if (rv != null) {
                _banlist.remove(dest);
            } else {
                // No socket and no exception: the answer we handed the manager did not
                // get a stream open, so drop it rather than dial the same destination
                // again on the next attempt.
                invalidateDest(dest);
            }
            return rv;
        } catch (I2PException ie) {
            invalidateDest(dest);
            _banlist.add(dest);
            new Unbanlist(dest).schedule(15 * (long) 60 * 1000);
            IOException ioe = new IOException("Unable to reach peer "
                                              + SnarkLogFormatter.peer(peer));
            ioe.initCause(ie);
            throw ioe;
        }
    }

    /** <p>Unbans a peer after a delay. */
    private class Unbanlist extends SimpleTimer2.TimedEvent {
        /** <p>The peer to unban. */
        private Hash _dest;

        /**
         * <p>Prepares to unban a peer later. The pool is given here because a
         * TimedEvent with no pool is never queued at all - schedule() warns and
         * drops the event, so the peer would stay banned.
         *
         * @param dest the peer to unban
         */
        public Unbanlist(Hash dest) {
            super(_context.simpleTimer2());
            _dest = dest;
        }

        public void timeReached() {
            _banlist.remove(_dest);
        }
    }

    /**
     * <p>Fetch the given URL, returning the file it is stored in, or null on error. No retries.
     *
     * @param url the URL to fetch
     * @return the file it is stored in, or null on error
     */
    public File get(String url) {
        return get(url, true, 0);
    }

    /**
     * <p>Fetch the given URL to a file.
     *
     * @param url the URL to fetch
     * @param rewrite if true, convert http://KEY.i2p/foo/announce to http://i2p/KEY/foo/announce
     * @return the file it is stored in, or null on error
     */
    public File get(String url, boolean rewrite) {
        return get(url, rewrite, 0);
    }

    /**
     * <p>Fetch the given URL to a file.
     *
     * @param url the URL to fetch
     * @param retries if &gt; 0, set timeout to a few seconds
     * @return the file it is stored in, or null on error
     */
    public File get(String url, int retries) {
        return get(url, true, retries);
    }

    /**
     * <p>Fetch the given URL through the torrent's own destination, which must
     * already exist or nothing is fetched.
     *
     * @param url the URL to fetch
     * @param rewrite if true, convert http://KEY.i2p/foo/announce to http://i2p/KEY/foo/announce
     * @param retries if &gt; 0, set timeout to a few seconds
     * @param ih the torrent's info hash
     * @return the file it is stored in, or null on error
     * @since 0.9.71+
     */
    public File get(String url, boolean rewrite, int retries, byte[] ih) {
        TorrentDest td = getTorrentDest(ih);
        if (td == null) {
            return null;
        }
        return get(url, rewrite, retries, td.getSocketManager());
    }

    /**
     * <p>Fetch the given URL to a file.
     *
     * @param url the URL to fetch
     * @param rewrite if true, convert http://KEY.i2p/foo/announce to http://i2p/KEY/foo/announce
     * @param retries if &gt; 0, set timeout to a few seconds
     * @return the file it is stored in, or null on error
     */
    public File get(String url, boolean rewrite, int retries) {
        return get(url, rewrite, retries, _manager);
    }

    /**
     * <p>Fetch and log the result, naming the tracker and the torrent in the short
     * forms every other snark log uses.
     *
     * @param get the eepget to fetch
     * @param url the original request URL
     * @param timeout the connect timeout in ms
     * @param size the response size, for the log message
     * @return true on success
     * @since 0.9.4
     */
    private boolean fetchAndLog(EepGet get, String url, int timeout, long size) {
        if (get.fetch(timeout)) {
            // an announce answers with a few hundred bytes and a scrape with a
            // few dozen, so a zero-length body is the normal case, not a finding
            if (_log.shouldDebug())
                _log.debug("Fetch successful" + (size > 0 ? " (" + size + " bytes)" : "")
                           + " -> " + fetchTarget(url));
            return true;
        } else {
            if (_log.shouldInfo())
                _log.info(Log.packRow("Fetch ended without success" +
                                      " -> The fetcher's own row names the reason",
                                      "Budget: " + DataHelper.formatDuration(timeout),
                                      fetchTarget(url)));
            return false;
        }
    }

    /**
     * <p>The standard tail of every fetch log line: the tracker the URL names and the
     * torrent it asks about, both in the short forms the rest of the snark logs
     * use. An announce URL is a host plus 40 characters of percent-encoded query,
     * and none of that is greppable or comparable by eye.
     *
     * @param url the request URL, may be null
     * @return {@code "Tracker: h * Infohash: xxxxxxxx"}; the {@code Infohash} segment
     *         is left out when the URL is not a query about a torrent
     * @since 0.9.72+
     */
    static String fetchTarget(String url) {
        String ih = fetchInfoHash(url);
        return "Tracker: " + trackerHost(url) + (ih != null ? " * Infohash: " + ih : "");
    }

    /**
     * <p>The tracker a fetch URL names, host only - the scheme and path are the same
     * on every request to a given tracker, and the query is the part that varies
     * without meaning anything to a reader.
     *
     * @param url the request URL, may be null
     * @return the host, or {@code none} if there is no URL to name
     * @since 0.9.72+
     */
    static String trackerHost(String url) {
        if (url == null) {
            return SnarkLogFormatter.NONE;
        }
        String display = trackerB32ToHostname(url);
        int at = display.indexOf("//");
        if (at >= 0) {
            display = display.substring(at + 2);
        }
        int cut = display.length();
        for (char c : new char[] {'/', '?', '&'}) {
            int i = display.indexOf(c);
            if (i >= 0 && i < cut) {
                cut = i;
            }
        }
        // a base32 host stays a base32 host when the local name table does not know
        // it, and 60 characters of it is not comparable by eye
        return cut > 0 ? SnarkLogFormatter.host(display.substring(0, cut))
                       : SnarkLogFormatter.NONE;
    }

    /**
     * <p>The torrent a fetch URL asks about, from its {@code info_hash} query
     * parameter, in the eight hex characters the rest of the snark logs use for an
     * info hash. The parameter is percent-encoded raw bytes, so the URL itself
     * shows forty characters of {@code %b1%d2…} that no reader can compare.
     *
     * @param url the request URL, may be null
     * @return the short info hash, or null if the URL carries none or it is
     *         malformed
     * @since 0.9.72+
     */
    static String fetchInfoHash(String url) {
        if (url == null) {
            return null;
        }
        int start = url.indexOf("info_hash=");
        if (start < 0) {
            return null;
        }
        start += "info_hash=".length();
        int end = start;
        while (end < url.length() && url.charAt(end) != '&' && url.charAt(end) != '#') {
            end++;
        }
        byte[] buf = new byte[end - start];
        int at = 0;
        for (int i = start; i < end; i++) {
            char c = url.charAt(i);
            if (c == '%' && i + 2 < end) {
                int hi = Character.digit(url.charAt(i + 1), 16);
                int lo = Character.digit(url.charAt(i + 2), 16);
                if (hi < 0 || lo < 0) {
                    return null;
                }
                buf[at++] = (byte) ((hi << 4) + lo);
                i += 2;
            } else if (c == '+') {
                buf[at++] = ' ';
            } else if (c > 0x7f) {
                return null;
            } else {
                buf[at++] = (byte) c;
            }
        }
        return at >= 4 ? SnarkLogFormatter.infoHash(Arrays.copyOf(buf, at)) : null;
    }

    /**
     * <p>Fetch the given URL to a temporary file through the given socket manager.
     *
     * @param url the URL to fetch
     * @param rewrite if true, convert http://KEY.i2p/foo/announce to http://i2p/KEY/foo/announce
     * @param retries if &gt; 0, set timeout to a few seconds
     * @param mgr the socket manager to fetch through, may be null to use the shared manager
     * @return the file the response was stored in, or null on error
     */
    private File get(String url, boolean rewrite, int retries, I2PSocketManager mgr) {
        if (_log.shouldDebug()) {
            _log.debug("Fetch to a file -> " + fetchTarget(url)
                       + (_shouldProxy ? " * Proxy: " + _proxyHost + ":" + _proxyPort : ""));
        }
        File out = null;
        try {
            // We could use the system tmp dir but deleteOnExit() doesn't seem to work on all
            // platforms...
            out = SecureFile.createTempFile("i2psnark", null, _tmpDir);
        } catch (IOException ioe) {
            _log.error("Temp file error", ioe);
            return null;
        }
        out.deleteOnExit();
        String fetchURL = url;
        if (rewrite) {
            fetchURL = rewriteAnnounce(url);
        }
        // Use our tunnel for announces and .torrent fetches too! Make sure we're connected first...
        int timeout;
        if (retries < 0) {
            if (mgr == null) {
                out.delete();
                return null;
            }
            timeout = EEPGET_CONNECT_TIMEOUT_SHORT;
            retries = 10;
        } else {
            timeout = EEPGET_CONNECT_TIMEOUT;
            if (mgr == null && !connect()) {
                out.delete();
                return null;
            }
            if (mgr == null) {
                mgr = _manager;
            }
        }
        EepGet get =
                new I2PSocketEepGet(_context, mgr, retries, out.getAbsolutePath(), fetchURL);
        get.addHeader("User-Agent", EEPGET_USER_AGENT);
        if (fetchAndLog(get, url, timeout, out.length())) {
            return out;
        } else {
            out.delete();
            return null;
        }
    }

    /**
     * <p>Fetch to memory.
     *
     * @param url the URL to fetch
     * @param rewrite if true, convert http://KEY.i2p/foo/announce to http://i2p/KEY/foo/announce
     * @param retries if &lt; 0, set timeout to a few seconds
     * @param initialSize initial capacity of the output buffer, in bytes
     * @param maxSize fails if greater
     * @return null on error
     * @since 0.9.4
     */
    public byte[] get(String url, boolean rewrite, int retries, int initialSize, int maxSize) {
        if (_log.shouldDebug()) {
            _log.debug("Fetch to memory -> " + fetchTarget(url));
        }
        return getToMemory(url, rewrite, retries, initialSize, maxSize);
    }

    /**
     * <p>The shared-session memory fetch, with no log line, for the caller that has
     * already written its own - the per-torrent get() names the session it chose
     * and why, and logging one fetch twice only costs a line.
     *
     * @param url the URL to fetch
     * @param rewrite if true, convert http://KEY.i2p/foo/announce to http://i2p/KEY/foo/announce
     * @param retries if &lt; 0, set timeout to a few seconds
     * @param initialSize initial capacity of the output buffer, in bytes
     * @param maxSize fails if greater
     * @return null on error
     */
    private byte[] getToMemory(String url, boolean rewrite, int retries, int initialSize,
                               int maxSize) {
        String fetchURL = url;
        if (rewrite) {
            fetchURL = rewriteAnnounce(url);
        }
        int timeout;
        if (retries < 0) {
            if (!connected()) {
                return null;
            }
            timeout = EEPGET_CONNECT_TIMEOUT_SHORT;
            retries = 0;
        } else {
            timeout = EEPGET_CONNECT_TIMEOUT;
            if (!connected() && !connect()) {
                return null;
            }
        }
        ByteArrayOutputStream out = new ByteArrayOutputStream(initialSize);
        EepGet get =
                new I2PSocketEepGet(_context, _manager, retries, -1, maxSize, null, out, fetchURL);
        get.addHeader("User-Agent", EEPGET_USER_AGENT);
        if (fetchAndLog(get, url, timeout, out.size())) {
            byte[] rv = out.toByteArray();
            BandwidthGraph.httpTransferred(url.length(), rv.length);
            return rv;
        } else {
            return null;
        }
    }

    /**
     * <p>Fetch to memory through the torrent's own destination.
     *
     * @param url the URL to fetch
     * @param rewrite if true, convert http://KEY.i2p/foo/announce to http://i2p/KEY/foo/announce
     * @param retries if &lt; 0, set timeout to a few seconds
     * @param initialSize initial capacity of the output buffer, in bytes
     * @param maxSize fails if greater
     * @param ih the torrent's info hash
     * <p>When the torrent has no destination of its own - which is every torrent while
     * {@link #getMultiDest} is off, the default - the fetch goes over the shared
     * session instead. Returning null here is what silently disabled every HTTP tracker
     * announce: all of the default open trackers are http, and each one failed
     * immediately with "No response from", leaving a magnet with no working peer source
     * at all. Fetching over the shared session is exactly what the single-destination
     * configuration already means.
     *
     * @return null on error
     * @since 0.9.71+
     */
    public byte[] get(
            String url, boolean rewrite, int retries, int initialSize, int maxSize, byte[] ih) {
        TorrentDest td = getTorrentDest(ih);
        if (td == null) {
            if (_log.shouldDebug()) {
                _log.debug("No dedicated destination -> Using the shared session * "
                           + fetchTarget(url));
            }
            return getToMemory(url, rewrite, retries, initialSize, maxSize);
        }
        I2PSocketManager mgr = td.getSocketManager();
        if (_log.shouldDebug()) {
            _log.debug("Fetch to memory over a dedicated destination -> " + fetchTarget(url));
        }
        String fetchURL = url;
        if (rewrite) {
            fetchURL = rewriteAnnounce(url);
        }
        int timeout;
        if (retries < 0) {
            if (mgr == null) {
                return null;
            }
            timeout = EEPGET_CONNECT_TIMEOUT_SHORT;
            retries = 0;
        } else {
            timeout = EEPGET_CONNECT_TIMEOUT;
        }
        ByteArrayOutputStream out = new ByteArrayOutputStream(initialSize);
        EepGet get =
                new I2PSocketEepGet(_context, mgr, retries, -1, maxSize, null, out, fetchURL);
        get.addHeader("User-Agent", getUserAgent(ih));
        if (fetchAndLog(get, url, timeout, out.size())) {
            byte[] rv = out.toByteArray();
            BandwidthGraph.httpTransferred(url.length(), rv.length);
            return rv;
        } else {
            return null;
        }
    }

    /**
     * <p>The shared server socket.
     *
     * @return the server socket
     */
    public I2PServerSocket getServerSocket() {
        I2PSocketManager mgr = _manager;
        if (mgr != null) {
            return mgr.getServerSocket();
        } else {
            return null;
        }
    }

    /**
     * <p>Full Base64 of the Destination.
     *
     * @return the our IP string
     */
    public String getOurIPString() {
        Destination dest = getMyDestination();
        if (dest != null) {
            return dest.toBase64();
        }
        return "unknown";
    }

    /**
     * <p>The shared destination.
     *
     * @return dest or null
     * @since 0.8.4
     */
    Destination getMyDestination() {
        I2PSocketManager mgr = _manager;
        if (mgr == null) {
            return null;
        }
        I2PSession sess = mgr.getSession();
        if (sess != null) {
            return sess.getMyDestination();
        }
        return null;
    }

    /**
     * <p>Resolves a base64-encoded destination string. Does not use naming service.
     *
     * @param ip destination string, with or without .i2p suffix
     * @return the Destination, or null if parsing fails
     */
    static Destination getDestinationFromBase64(String ip) {
        if (ip == null) {
            return null;
        }
        if (ip.endsWith(".i2p")) {
            if (ip.length() < 520) {
                return null;
            }
            try {
                return new Destination(ip.substring(0, ip.length() - 4));
            } // sans .i2p
            catch (DataFormatException dfe) {
                return null;
            }
        } else {
            try {
                return new Destination(ip);
            } catch (DataFormatException dfe) {
                return null;
            }
        }
    }

    /** <p>Length of a base32 hash without the suffix. */
    private static final int BASE32_HASH_LENGTH = 52; // 1 + Hash.HASH_LENGTH * 8 / 5

    /**
     * <p>How long one <code>.b32.i2p</code> lookup waits for the router's answer, in millis. The
     * wait is also the deadline of the router's own search - <code>lookupDest()</code> passes it
     * through as the search's expiration - and a search allows each floodfill it asks eight
     * seconds, shortened to whatever is left of the deadline with a two-second floor. Ten
     * seconds therefore bought one floodfill query and a two-second scrap for the rest, so a
     * destination published on a later floodfill came back missing and the retry cycle started
     * over. Sixty seconds covers a round of three floodfills with room to spare. Measured on
     * this router over 111 lookups, the router answered in 1-5 s, and in 2-3 ms when it already
     * held the answer, so the longer budget is only paid while a search is still running - the
     * one moment at which giving up throws away the answer it is about to bring back.
     *
     * @since 0.9.72+
     */
    static final long DEST_LOOKUP_TIMEOUT_MS = 60 * 1000L;

    /**
     * <p>How long a destination resolved for a <code>.b32.i2p</code> hash is reused, in millis.
     * A running destination keeps its key, and the tracker, the DHT and PEX all keep
     * re-advertising the same peers for the life of a torrent, so without a cache every dial
     * to a hash-only peer id pays for the same lookup again - up to a minute of a connection
     * thread each time.
     * <p>Capped at the 10-minute lease-set lifetime, the spec value the router publishes its
     * leases for ({@code i2p.tunnel.leaseMaxDuration} defaults to it). The key survives that
     * long, but the leases the destination carries do not: measured over 9 hours, 113 of 128
     * cached peers were re-dialled more than 30 minutes after the lookup, mean gap 254 minutes,
     * so a six-hour entry had snark dialling peers whose lease sets the router had itself lost
     * - which routes the connect into the lookup path instead of saving it.
     *
     * @since 0.9.72+
     */
    static final long DEST_CACHE_POSITIVE_MS = 10 * 60 * 1000L;

    /**
     * <p>The first wait before asking again about a hash that did not resolve. Each later wait
     * doubles, so the four attempts land at 0, 30, 90 and 210 seconds: a peer whose destination
     * is published a moment after we first ask becomes dialable inside that window, while a peer
     * that has simply gone away is not asked about five times a minute for the life of the
     * torrent.
     *
     * @since 0.9.72+
     */
    static final long DEST_RETRY_BASE_MS = 30 * 1000L;

    /**
     * <p>How many times a hash is asked about before it is left alone.
     *
     * @since 0.9.72+
     */
    static final int DEST_RETRY_ATTEMPTS = 4;

    /**
     * <p>How long a hash is left alone once its attempts are used up, in millis. A peer that has
     * just stopped running is still advertised by the swarm for a while, so the answer is kept;
     * briefly, so a peer that comes back under a new destination is dialable again.
     *
     * @since 0.9.72+
     */
    static final long DEST_CACHE_NEGATIVE_MS = 5 * 60 * 1000L;

    /**
     * <p>Fewest answers {@link #_destCache} keeps before sweeping the expired ones, the floor of
     * the heap-scaled figure from {@link #destCacheMax(long)}.
     *
     * @since 0.9.72+
     */
    static final int DEST_CACHE_MIN = 512;

    /**
     * <p>Most answers {@link #_destCache} keeps, however much heap the router has. This is the
     * OOM guard: at {@link #DEST_CACHE_ENTRY_BYTES} an entry, the ceiling is 16 MB of
     * destinations no matter how large the heap is.
     *
     * @since 0.9.72+
     */
    static final int DEST_CACHE_LIMIT = 16384;

    /**
     * <p>What one cache entry costs, on the worst assumption that it holds a resolved destination
     * rather than a miss: the 256-byte key, the signing key and certificate structure, and the
     * hash key and expiry alongside it.
     */
    private static final int DEST_CACHE_ENTRY_BYTES = 1024;

    /**
     * <p>Share of the maximum heap the destination cache may hold, as a denominator - a two
     * hundredth of it. The cache is a lookup-time saving, not a store worth arguing heap with
     * the tunnel pools or the transit buffers over.
     */
    private static final int DEST_CACHE_HEAP_DIVISOR = 200;

    /**
     * <p>How many answers the destination cache holds before the expired ones are swept, scaled
     * from the heap rather than fixed. A fixed 512 was sized for a handful of torrents: two
     * thousand torrents with a swarm of a dozen-odd peers each name some 25,000 distinct
     * destinations, so the map sits at the cap with every entry still fresh, and every hash
     * that does not fit pays for a router lookup all over again - which is the load the cache
     * exists to prevent. Scaling it from the heap keeps that true at any torrent count without
     * ever risking the heap.
     *
     * @param maxHeapBytes the JVM's maximum heap, from {@link SystemVersion#getMaxMemory()}
     * @return entries to hold, between {@link #DEST_CACHE_MIN} and {@link #DEST_CACHE_LIMIT}
     * @since 0.9.72+
     */
    static int destCacheMax(long maxHeapBytes) {
        if (maxHeapBytes <= 0) {
            return DEST_CACHE_MIN;
        }
        long entries = maxHeapBytes / DEST_CACHE_HEAP_DIVISOR / DEST_CACHE_ENTRY_BYTES;
        return entries < DEST_CACHE_MIN ? DEST_CACHE_MIN
                                        : entries > DEST_CACHE_LIMIT ? DEST_CACHE_LIMIT
                                                                     : (int) entries;
    }

    /**
     * <p>Entries {@link #_destCache} holds before the expired ones are swept, so a torrent shown
     * a long tail of dead peers cannot grow the map for the life of the router.
     */
    private final int _destCacheMax = destCacheMax(SystemVersion.getMaxMemory());

    /**
     * <p>Hash to the answer of a previous <code>.b32.i2p</code> lookup and the time that answer
     * stops being reused. Never persisted: a router restart is a fair chance to ask again.
     */
    private final Map<Hash, CachedDest> _destCache = new ConcurrentHashMap<>(16);

    /**
     * <p>One <code>.b32.i2p</code> lookup answer, kept in {@link #_destCache}.
     */
    private static class CachedDest {

        /** <p>The destination that was resolved, null if the hash did not resolve. */
        final Destination dest;

        /** <p>When this answer stops being reused, in millis. */
        final long expires;

        /**
         * <p>How many attempts the next one is, counted from 0, so the backoff continues across
         * the waits; 0 again once the attempts are used up and the quiet period starts over.
         */
        final int attempts;

        /**
         * <p>Records one lookup answer, when it stops being reused, and the attempt number
         * the next lookup continues from.
         *
         * @param dest the destination that was resolved, or null if the hash did not resolve
         * @param expires the time this answer stops being reused, in millis
         * @param attempts how many attempts the next lookup is, from 0
         */
        CachedDest(Destination dest, long expires, int attempts) {
            this.dest = dest;
            this.expires = expires;
            this.attempts = attempts;
        }
    }

    /**
     * <p>How long one lookup answer stays reusable: hours for a destination we resolved, and for a
     * hash that did not resolve, the wait before the next attempt - doubling until the attempts
     * are used up, then the quiet period. A peer that is gone may come back with a new key while
     * a destination we dialled does not change underneath us.
     *
     * @param dest the destination from the lookup, null if it did not resolve
     * @param attempts how many attempts this one is, counted from 0
     * @return the lifetime of the answer, in millis
     * @since 0.9.72+
     */
    static long destCacheTtl(Destination dest, int attempts) {
        if (dest != null) {
            return DEST_CACHE_POSITIVE_MS;
        }
        return attempts + 1 >= DEST_RETRY_ATTEMPTS ? DEST_CACHE_NEGATIVE_MS
                                                   : DEST_RETRY_BASE_MS << attempts;
    }

    /**
     * <p>The attempt number the next lookup about this hash is, so the backoff continues across
     * the waits instead of restarting. It goes back to 0 once the attempts are used up and the
     * quiet period starts over.
     *
     * @param attempts how many attempts this one is, counted from 0
     * @return the attempt number to record for the next lookup
     * @since 0.9.72+
     */
    static int destCacheAttempts(int attempts) {
        return attempts + 1 >= DEST_RETRY_ATTEMPTS ? 0 : attempts + 1;
    }

    /**
     * <p>Whether a cached answer is still used.
     *
     * @param expires the time the answer stops being reused, in millis
     * @param now the current time, in millis
     * @return true if the answer has not expired
     * @since 0.9.72+
     */
    static boolean destCacheFresh(long expires, long now) {
        return now < expires;
    }

    /**
     * <p>Remembers what one <code>.b32.i2p</code> lookup returned, including "nothing", and keeps
     * the map bounded by dropping the answers that have already expired once it is over the
     * cap. An entry that is still fresh is never dropped, so the map may sit at the cap.
     *
     * @param h the hash that was looked up
     * @param dest the destination that was resolved, or null
     * @param now the current time, in millis
     * @param attempts how many attempts this lookup was, counted from 0
     */
    void cacheDestination(Hash h, Destination dest, long now, int attempts) {
        _destCache.put(h, new CachedDest(dest, now + destCacheTtl(dest, attempts),
                                         dest == null ? destCacheAttempts(attempts) : 0));
        if (_destCache.size() > _destCacheMax) {
            _destCache.values().removeIf(c -> now >= c.expires);
        }
    }

    /**
     * <p>Entries held by the destination cache, for the tests.
     *
     * @return the number of cached answers
     */
    int destCacheSize() {
        return _destCache.size();
    }

    /**
     * <p>The cap the destination cache is working to, for the tests.
     *
     * @return entries before the expired ones are swept
     */
    int destCacheMax() {
        return _destCacheMax;
    }

    /**
     * <p>The attempt number the next lookup about this hash is recorded as, so a test can see the
     * backoff continuing across the waits instead of restarting.
     *
     * @param h the hash to read the entry for
     * @return the recorded attempt number from 0, or -1 when nothing is cached for the hash
     */
    int destCacheAttemptsFor(Hash h) {
        CachedDest c = _destCache.get(h);
        return c != null ? c.attempts : -1;
    }

    /**
     * <p>How long a peer with this destination hash is still held as unresolvable. The tracker, PEX
     * and the DHT keep re-advertising the same peers for the life of a torrent, so this is what
     * tells the dial path to leave one alone instead of starting another connection that dies on
     * the cached answer. A hash we resolved, or one we have not asked about yet, is dialable now.
     *
     * @param h the destination hash of the peer, or null if there is none
     * @return the millis left before it is worth asking again, 0 to try now
     * @since 0.9.72+
     */
    @Override
    public long destLookupQuiet(Hash h) {
        if (h == null) {
            return 0;
        }
        CachedDest c = _destCache.get(h);
        if (c == null || c.dest != null) {
            return 0;
        }
        long now = _context.clock().now();
        return destCacheFresh(c.expires, now) ? c.expires - now : 0;
    }

    /**
     * <p>The destination this hash resolved earlier, as long as that answer is still fresh.
     * A hash that was asked about and did not resolve has no destination to hand back, so
     * this returns null for it and {@link #destLookupQuiet(Hash)} is what says the answer
     * was "nothing" and how long to hold that answer.
     *
     * @param h the destination hash, null tolerated
     * @return the destination, or null if nothing resolved is cached or the answer has aged out
     * @since 0.9.72+
     */
    @Override
    public Destination cachedDest(Hash h) {
        if (h == null) {
            return null;
        }
        CachedDest c = _destCache.get(h);
        if (c == null || !destCacheFresh(c.expires, _context.clock().now())) {
            return null;
        }
        return c.dest;
    }

    /**
     * <p>Drops a cached destination after a connect to it failed.
     * <p>A failed connect is evidence the answer we are holding no longer works, and the
     * lease set behind it expires in ten minutes regardless. Keeping the entry makes every
     * later dial reuse a destination the router has itself lost, which routes the connect into
     * the router's LeaseSet lookup path instead of saving the lookup the cache exists to save.
     * The negative-cache ladder is deliberately not touched: this hash did resolve once, so the
     * next dial re-asks rather than inheriting a backoff meant for a hash that never resolved.
     *
     * @param h the destination hash whose answer is no longer trusted, null tolerated
     * @since 0.9.72+
     */
    void invalidateDest(Hash h) {
        if (h == null) {
            return;
        }
        _destCache.remove(h);
    }

    /**
     * <p>Records what a lookup about this hash answered, continuing the backoff ladder from
     * any answer already held. Both the dial path and the DHT call this, so one dead peer
     * costs one search and one wait, not one per subsystem.
     *
     * <p>An inbound handshake is a third caller, through
     * {@link ConnectionAcceptor}: the peer's own destination arrives there whether or not we
     * dialled it, and it is fresher than anything a lookup returned.
     *
     * @param h the hash that was asked about, null tolerated
     * @param dest the destination that was resolved, null if it did not resolve
     * @since 0.9.72+
     */
    @Override
    public void noteDest(Hash h, Destination dest) {
        if (h == null) {
            return;
        }
        long now = _context.clock().now();
        int held = destCacheAttemptsFor(h);
        cacheDestination(h, dest, now, held < 0 ? 0 : held);
    }

    /**
     * <p>The hash a <code>.b32.i2p</code> address names, or null if this is not one or the
     * address does not decode.
     *
     * @param ip the address to read, an <code>.i2p</code> name
     * @return the hash it names, or null
     */
    static Hash b32Hash(String ip) {
        if (ip.length() != BASE32_HASH_LENGTH + 8 || !ip.endsWith(".b32.i2p")) {
            return null;
        }
        byte[] b = Base32.decode(ip.substring(0, BASE32_HASH_LENGTH));
        return b != null ? Hash.create(b) : null;
    }

    /**
     * <p>Base64 Hash or Hash.i2p or name.i2p using naming service. A <code>.b32.i2p</code>
     * answer, including "nothing", is cached and reused while it is fresh.
     *
     * @param ip destination string: base64, a .b32.i2p address, or a name.i2p hostname
     * resolved through the naming service
     * @return the Destination, or null if it cannot be parsed or the name does not resolve
     */
    Destination getDestination(String ip) {
        if (ip == null) return null;
        if (ip.endsWith(".i2p")) {
            if (ip.length() < 520) { // key + ".i2p"
                // A .b32.i2p address is only a hash, so it has to be resolved, and the
                // wait for it is up to a minute of whatever thread asked. The same peers
                // are re-advertised by the tracker, the DHT and PEX for the life of a
                // torrent, so the answer - including "nothing" - is kept and reused, and a
                // "nothing" is asked about four times on a backoff before it is left alone.
                Hash h = b32Hash(ip);
                long now = _context.clock().now();
                int attempts = 0;
                if (h != null) {
                    CachedDest hit = _destCache.get(h);
                    if (hit != null && destCacheFresh(hit.expires, now)) {
                        if (_log.shouldDebug()) {
                            if (hit.dest != null) {
                                _log.debug("Reusing a cached destination for "
                                           + SnarkLogFormatter.dest(h) + " -> Dialable");
                            } else {
                                _log.debug("Skipping a destination lookup for "
                                           + SnarkLogFormatter.dest(h)
                                           + " -> Held as unresolvable"
                                           + " * Retry in: "
                                           + DataHelper.formatDuration(hit.expires - now));
                            }
                        }
                        return hit.dest;
                    }
                    if (hit != null) {
                        // the wait ran out: this attempt continues the backoff it started
                        attempts = hit.attempts;
                    }
                }
                I2PSocketManager mgr = _manager;
                I2PSession sess = mgr != null ? mgr.getSession() : null;
                if (h != null && sess != null) {
                    if (_log.shouldDebug()) {
                        _log.debug("Asking the router for the destination of "
                                   + SnarkLogFormatter.dest(h)
                                   + " -> Using the existing session");
                    }
                    Destination dest = null;
                    try {
                        dest = sess.lookupDest(h, DEST_LOOKUP_TIMEOUT_MS);
                    } catch (I2PSessionException ise) { /* ignored */ }
                    if (_log.shouldDebug() && dest == null) {
                        _log.debug("Resolved no destination for " + SnarkLogFormatter.dest(h)
                                   + " -> Retrying in "
                                   + DataHelper.formatDuration(destCacheTtl(null, attempts))
                                   + " * Attempt: " + (attempts + 1) + " of "
                                   + DEST_RETRY_ATTEMPTS);
                    }
                    cacheDestination(h, dest, now, attempts);
                    return dest;
                }
                if (_log.shouldDebug()) {
                    _log.debug("Using naming service for lookup of " + ip);
                }
                Destination dest = _context.namingService().lookup(ip);
                if (h != null) {
                    cacheDestination(h, dest, now, attempts);
                }
                return dest;
            }
            if (_log.shouldDebug()) {
                _log.debug("Creating Destination for " + ip);
            }
            try {
                return new Destination(ip.substring(0, ip.length() - 4));
            } // sans .i2p
            catch (DataFormatException dfe) {
                return null;
            }
        } else {
            if (_log.shouldDebug()) {
                _log.debug("Creating Destination for " + ip);
            }
            try {
                return new Destination(ip);
            } catch (DataFormatException dfe) {
                return null;
            }
        }
    }

    /**
     * <p>Look up a destination by name. Uses naming service for .i2p names, raw base64 otherwise.
     *
     * @param name hostname or base64 destination
     * @return the base64-encoded destination, or null if not found
     */
    public String lookup(String name) {
        Destination dest = getDestination(name);
        if (dest == null) {
            return null;
        }
        return dest.toBase64();
    }

    /**
     * <p>Given http://KEY.i2p/foo/announce turn it into http://i2p/KEY/foo/announce Given
     * http://tracker.blah.i2p/foo/announce leave it alone.
     *
     * @param origAnnounce the tracker's announce URL, expected to begin with "http://"
     * @return the URL with the key moved into the path, or the input unchanged when the
     * host is too short to be a full destination key
     */
    String rewriteAnnounce(String origAnnounce) {
        int destStart = "http://".length();
        int destEnd = origAnnounce.indexOf(".i2p");
        if (destEnd < destStart + 516) {
            return origAnnounce;
        }
        int pathStart = origAnnounce.indexOf('/', destEnd);
        String rv =
                "http://i2p/"
                        + origAnnounce.substring(destStart, destEnd)
                        + origAnnounce.substring(pathStart);
        return rv;
    }

    /**
     * <p>Replace a known tracker host with its symbolic name and strip the leading
     * scheme, for display purposes. The name table lives in
     * {@link SnarkLogFormatter#trackerName(String)}, shared with the log lines so a
     * tracker is named the same way in the console and in the log.
     *
     * @param url may be null
     * @return the converted hostname, or null if url is null
     * @since 0.9.71+
     */
    public static String trackerB32ToHostname(String url) {
        if (url == null) {
            return null;
        }
        String result = url.replace("http://", "");
        // The table is keyed by the host alone, so take the host out of the URL
        // and put the rest of it back: the path and query of an announce URL
        // never name a tracker.
        int end = result.length();
        for (char c : new char[] {'/', '?'}) {
            int i = result.indexOf(c);
            if (i >= 0 && i < end) {
                end = i;
            }
        }
        return SnarkLogFormatter.trackerName(result.substring(0, end)) + result.substring(end);
    }

    /**
     * <p>Configure the open tracker announce URLs to use as backups.
     *
     * @param ot non-null list of announce URLs
     */
    public void setOpenTrackers(List<String> ot) {
        _openTrackers = ot;
    }

    /**
     * <p>List of open tracker announce URLs to use as backups.
     *
     * @return non-null, possibly unmodifiable, empty if disabled
     */
    public List<String> getOpenTrackers() {
        if (!shouldUseOpenTrackers()) {
            return Collections.emptyList();
        }
        return _openTrackers;
    }

    /**
     * <p>Is this announce URL probably for an open tracker?
     *
     * @param url announce URL, whose host is matched against the known open trackers
     * @return whether known open tracker
     * @since 0.9.17
     */
    public boolean isKnownOpenTracker(String url) {
        try {
            URI u = new URI(url);
            String host = u.getHost();
            return host != null && SnarkManager.KNOWN_OPENTRACKERS.contains(host);
        } catch (URISyntaxException use) {
            return false;
        }
    }

    /**
     * <p>List of open tracker announce URLs to use as backups even if disabled.
     *
     * @return non-null
     * @since 0.9.4
     */
    public List<String> getBackupTrackers() {
        return _openTrackers;
    }

    /**
     * <p>Whether open trackers are used as backups.
     *
     * @param yes true to announce to the open trackers as backups
     */
    public void setUseOpenTrackers(boolean yes) {
        _shouldUseOT = yes;
    }

    /**
     * <p>Whether open trackers are used as backups.
     *
     * @return whether use open trackers
     */
    public boolean shouldUseOpenTrackers() {
        return _shouldUseOT;
    }

    /**
     * <p>Enable or disable the DHT, starting it against the shared session when it is enabled
     * for the first time.
     *
     * @param yes true to use the DHT
     */
    public synchronized void setUseDHT(boolean yes) {
        _shouldUseDHT = yes;
        I2PSocketManager mgr = _manager;
        if (yes && mgr != null && _dht == null) {
            _dht = new KRPC(_context, _baseName, mgr.getSession(), this);
        } else if (!yes && _dht != null) {
            _dht.stop();
            _dht = null;
        }
        updateDHTServing();
    }

    /**
     * <p>Whether the DHT is used.
     *
     * @return whether use DHT
     */
    public boolean shouldUseDHT() {
        return _shouldUseDHT;
    }

    /**
     * <p>Whether to announce to UDP trackers, and to run the UDP tracker client.
     *
     * @param yes true to use UDP trackers
     * @since 0.9.67
     */
    public void setUDPEnabled(boolean yes) {
        _enableUDP = yes;
    }

    /**
     * <p>Whether UDP trackers are used.
     *
     * @return whether udp trackers are enabled
     * @since 0.9.67
     */
    public boolean udpEnabled() {
        return _enableUDP;
    }

    /**
     * <p>Whether to collect and show peer ratings.
     *
     * @param yes true to collect ratings
     * @since 0.9.31
     */
    public void setRatingsEnabled(boolean yes) {
        _enableRatings = yes;
    }

    /**
     * <p>Whether peer ratings are collected and shown.
     *
     * @return whether ratings are enabled
     * @since 0.9.31
     */
    public boolean ratingsEnabled() {
        return _enableRatings;
    }

    /**
     * <p>Whether to fetch and show peer comments.
     *
     * @param yes true to fetch comments
     * @since 0.9.31
     */
    public void setCommentsEnabled(boolean yes) {
        _enableComments = yes;
    }

    /**
     * <p>Whether peer comments are fetched and shown.
     *
     * @return whether comments are enabled
     * @since 0.9.31
     */
    public boolean commentsEnabled() {
        return _enableComments;
    }

    /**
     * <p>Set the name to post comments and ratings under.
     *
     * @param name the author name shown on our own comments and ratings
     * @since 0.9.31
     */
    public void setCommentsName(String name) {
        _commentsName = name;
    }

    /**
     * <p>The comments file name.
     *
     * @return non-null, "" if none
     * @since 0.9.31
     */
    public String getCommentsName() {
        return _commentsName == null ? "" : _commentsName;
    }

    /**
     * <p>Whether any peer-supplied data is fetched, that is comments or ratings.
     *
     * @return whether comments or ratings are enabled
     * @since 0.9.31
     */
    public boolean utCommentsEnabled() {
        return _enableRatings || _enableComments;
    }

    /**
     * <p>Whether the page panels start collapsed.
     *
     * @return whether panels start collapsed
     * @since 0.9.32
     */
    public boolean collapsePanels() {
        return _collapsePanels;
    }

    /**
     * <p>Whether the page panels start collapsed.
     *
     * @param yes true to start the panels collapsed
     * @since 0.9.32
     */
    public void setCollapsePanels(boolean yes) {
        _collapsePanels = yes;
    }

    /**
     * <p>Whether the torrents-page status filter is shown.
     *
     * @return whether the status filter is shown
     * @since 0.9.34+
     */
    public boolean showStatusFilter() {
        return _showStatusFilter;
    }

    /**
     * <p>Whether the torrents-page status filter is shown.
     *
     * @param yes true to show the status filter
     * @since 0.9.34+
     */
    public void setShowStatusFilter(boolean yes) {
        _showStatusFilter = yes;
    }

    /**
     * <p>Whether the image lightbox viewer is loaded.
     *
     * @return whether the lightbox is enabled
     * @since 0.9.34+
     */
    public boolean enableLightbox() {
        return _enableLightbox;
    }

    /**
     * <p>Whether the image lightbox viewer is loaded.
     *
     * @param yes true to load the lightbox viewer
     * @since 0.9.34
     */
    public void setEnableLightbox(boolean yes) {
        _enableLightbox = yes;
    }

    /**
     * <p>Whether the add-torrent and create-torrent forms show past page one.
     *
     * @return whether the add/create forms are enabled
     * @since 0.9.38+
     */
    public boolean enableAddCreate() {
        return _enableAddCreate;
    }

    /**
     * <p>Whether the add-torrent and create-torrent forms show past page one.
     *
     * @param yes true to keep the add/create forms on every page
     * @since 0.9.38+
     */
    public void setEnableAddCreate(boolean yes) {
        _enableAddCreate = yes;
    }

    /**
     * <p>Whether the hop count of inbound torrent tunnels is randomized.
     *
     * @return whether inbound hop counts vary
     * @since 0.9.64+
     */
    public boolean enableVaryInboundHops() {
        return _varyInboundHops;
    }

    /**
     * <p>Whether the hop count of outbound torrent tunnels is randomized.
     *
     * @return whether outbound hop counts vary
     * @since 0.9.64+
     */
    public boolean enableVaryOutboundHops() {
        return _varyOutboundHops;
    }

    /**
     * <p>Whether the hop count of inbound torrent tunnels is randomized.
     *
     * @param yes true to randomize the inbound hop count
     * @since 0.9.64+
     */
    public void setEnableVaryInboundHops(boolean yes) {
        _varyInboundHops = yes;
    }

    /**
     * <p>Whether the hop count of outbound torrent tunnels is randomized.
     *
     * @param yes true to randomize the outbound hop count
     * @since 0.9.64+
     */
    public void setEnableVaryOutboundHops(boolean yes) {
        _varyOutboundHops = yes;
    }

    /**
     * <p>Lower-case hex, two chars per byte, leading zero bytes preserved.
     *
     * <p>Delegates to {@link DataHelper#toString(byte[])}, which is the canonical
     * formatter and differs from {@link DataHelper#toHexString(byte[])} in exactly
     * the way info hashes need: it emits the zero bytes that a BigInteger-backed
     * conversion drops, so the output length is always {@code 2 * b.length}.
     *
     * @param b non-null bytes to render
     * @return hex string of length 2 * b.length
     * @since 0.8.4
     */
    public static String toHex(byte[] b) {
        return DataHelper.toString(b);
    }

    /**
     * <p>Parse an int, returning the default on null or parse failure.
     *
     * @param s may be null
     * @param dflt returned on failure
     * @return the parsed value, or dflt if s is null or not an int
     * @since 0.9.71+
     */
    public static int parseInt(String s, int dflt) {
        if (s == null) {return dflt;}
        try {return Integer.parseInt(s);}
        catch (NumberFormatException nfe) {return dflt;}
    }

    /**
     * <p>Parse a long, returning the default on null or parse failure.
     *
     * @param s may be null
     * @param dflt returned on failure
     * @return the parsed value, or dflt if s is null or not a long
     * @since 0.9.71+
     */
    public static long parseLong(String s, long dflt) {
        if (s == null) {return dflt;}
        try {return Long.parseLong(s);}
        catch (NumberFormatException nfe) {return dflt;}
    }

    /** <p>Bundle holding the webapp's translated strings. */
    private static final String BUNDLE_NAME = "org.klomp.snark.web.messages";

    /**
     * <p>A translated string for the given key.
     *
     * @param key the message bundle key to look up
     * @return the translated string, in the {@code routerconsole.lang} property if set,
     * else the current locale
     */
    public String getString(String key) {
        return Translate.getString(key, _context, BUNDLE_NAME);
    }

    /**
     * <p>
     * Translate a string with a parameter This is a lot more expensive than getString(s, ctx), so
     * use sparingly.
     *
     * @param s string to be translated containing {0} The {0} will be replaced by the parameter.
     *          Single quotes must be doubled, i.e. ' -&gt; '' in the string.
     * @param o parameter, not translated. To translate parameter also, use _t("foo {0} bar",
     *          _t("baz")) Do not double the single quotes in the parameter. Use autoboxing to call with
     *          ints, longs, floats, etc.
     * @return the translated string, with {0} replaced by o
     */
    public String getString(String s, Object o) {
        return Translate.getString(s, o, _context, BUNDLE_NAME);
    }

    /**
     * <p>Translate a string with two parameters. Like the single-parameter form
     * this is a lot more expensive than getString(s, ctx), so use sparingly.
     *
     * @param s string to be translated containing {0} and {1} Single quotes
     *          must be doubled, i.e. ' -&gt; '' in the string.
     * @param o first parameter, not translated
     * @param o2 second parameter, not translated
     * @return the translated string, with {0} and {1} replaced by o and o2
     */
    public String getString(String s, Object o, Object o2) {
        return Translate.getString(s, o, o2, _context, BUNDLE_NAME);
    }

    /**
     * <p>A translated plural string for the given count.
     *
     * @param n the count, selects singular or plural form
     * @param s the singular form
     * @param p the plural form
     * @return the translated string
     * @since 0.7.14
     */
    public String getString(int n, String s, String p) {
        return Translate.getString(n, s, p, _context, BUNDLE_NAME);
    }

    /** <p>True to sync data to disk, off on android and arm. */
    private static final boolean SHOULD_SYNC =
            !(SystemVersion.isAndroid() || SystemVersion.isARM());
    /** <p>Characters not allowed in a config key. */
    private static final Pattern ILLEGAL_KEY = Pattern.compile("[#=\\r\\n;]");
    /** <p>Characters not allowed in a config value. */
    private static final Pattern ILLEGAL_VALUE = Pattern.compile("[\\r\\n]");

    /**
     * <p>Load a properties file written by {@link #storeProps}: UTF-8, "key=value" per line.
     * Blank lines, lines starting with '#' or ';', and lines with no '=' are ignored; for
     * the rest, everything after the first '=' is the value.
     *
     * <p>Same as {@link net.i2p.data.DataHelper#loadProps} but allows '#' in values, so we can have filenames
     * with '#' in them in property files. '#' must be in column 1 for a comment.
     *
     * @param props the properties to fill
     * @param f the file to read
     * @throws IOException on read failure
     * @since 0.9.58
     */
    static void loadProps(Properties props, File f) throws IOException {
        try (BufferedReader in = new BufferedReader(new InputStreamReader(new FileInputStream(f), StandardCharsets.UTF_8), 1024)) {
            String line = null;
            while ((line = in.readLine()) != null) {
                if (line.trim().length() <= 0) {
                    continue;
                }
                if (line.charAt(0) == '#') {
                    continue;
                }
                if (line.charAt(0) == ';') {
                    continue;
                }
                int split = line.indexOf('=');
                if (split <= 0) {
                    continue;
                }
                String key = line.substring(0, split);
                String val = line.substring(split + 1).trim();
                props.setProperty(key, val);
            }
        }
    }

    /**
     * <p>Write the properties to a file, in the format {@link #loadProps} reads: UTF-8, one
     * "key=value" per line, with a two-line header. Entries whose key contains one of
     * "#;=\r\n" or whose value contains CR or LF are skipped, and the first such key is
     * reported in the IOException thrown after the rest of the file has been written.
     *
     * <p>Writes to a ".tmp" file next to the target and renames it into place, so a reader
     * never sees a half-written file.
     *
     * @param props the properties to write
     * @param file the file to write to
     * @throws IOException on write or rename failure, or if an entry had to be skipped
     * @since 0.9.58
     */
    static void storeProps(Properties props, File file) throws IOException {
        IOException ioe = null;
        File tmpFile = new File(file.getPath() + ".tmp");
        try (FileOutputStream fos = new SecureFileOutputStream(tmpFile);
             PrintWriter out = new PrintWriter(new BufferedWriter(new OutputStreamWriter(fos, StandardCharsets.UTF_8)))) {
            out.println("# NOTE: This property file must use UTF-8 encoding");
            out.println("# Last saved: " + DataHelper.formatTime(System.currentTimeMillis()));
            for (Map.Entry<Object, Object> entry : props.entrySet()) {
                String name = (String) entry.getKey();
                String val = (String) entry.getValue();
                if (ILLEGAL_KEY.matcher(name).find()) {
                    if (ioe == null) {
                        ioe =
                                new IOException(
                                        "Invalid character (one of \"#;=\\r\\n\") in key: \""
                                                + name
                                                + "\" = \""
                                                + val
                                                + '\"');
                    }
                    continue;
                }
                if (ILLEGAL_VALUE.matcher(val).find()) {
                    if (ioe == null) {
                        ioe =
                                new IOException(
                                        "Invalid character (one of \"\\r\\n\") in value: \""
                                                + name
                                                + "\" = \""
                                                + val
                                                + '\"');
                    }
                    continue;
                }
                out.println(name + "=" + val);
            }
            if (SHOULD_SYNC) {
                out.flush();
                fos.getFD().sync();
            }
            out.close();
            if (out.checkError()) {
                tmpFile.delete();
                throw new IOException("Failed to write properties to " + tmpFile);
            }
            if (!FileUtil.rename(tmpFile, file))
                throw new IOException("Failed rename from " + tmpFile + " to " + file);
        }
        if (ioe != null) {
            throw ioe;
        }
    }
}
