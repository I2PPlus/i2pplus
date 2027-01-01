package net.i2p.router;
/*
 * free (adj.): unencumbered; not under the control of others
 * Use at your own risk.
 * zzz 2008-06
 */

import java.io.BufferedInputStream;
import java.io.BufferedReader;
import java.io.File;
import java.io.FileInputStream;
import java.io.IOException;
import java.io.InputStreamReader;
import java.math.BigInteger;
import java.nio.charset.StandardCharsets;
import java.net.UnknownHostException;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.Iterator;
import java.util.List;
import java.util.Map;
import java.util.Set;
import net.i2p.app.ClientAppManager;
import net.i2p.data.Base64;
import net.i2p.data.DataHelper;
import net.i2p.data.Hash;
import net.i2p.data.router.RouterAddress;
import net.i2p.data.router.RouterInfo;
import net.i2p.router.transport.GeoIP;
import net.i2p.router.transport.TransportUtil;
import net.i2p.router.transport.udp.UDPTransport;
import net.i2p.update.UpdateManager;
import net.i2p.update.UpdateType;
import net.i2p.util.Addresses;
import net.i2p.util.FileUtil;
import net.i2p.util.LHMCache;
import net.i2p.util.Log;
import net.i2p.util.SimpleTimer2;
import net.i2p.util.SystemVersion;

/**
 * <p>Manage blocking by IP address, in a manner similar to the Banlist,
 * which blocks by router hash.
 * <p>
 * We also try to keep the two lists in sync: if a router at a given IP is
 * blocked, we will also banlist it "forever" (until the next reboot).
 * <p>
 * While the reverse case (blocking the IP of a router banlisted forever)
 * is not automatic, the transports will call add() below to block the IP,
 * which allows the transports to terminate an inbound connection before
 * the router ident handshake.
 * <p>
 * And the on-disk blocklist can also contain router hashes to be banlisted.
 * <p>
 * So, this class maintains three separate lists:
 * <pre>
 * 1) The list of IP ranges, read in from a file at startup
 * 2) The list of hashes, read in from the same file
 * 3) A list of single IPs, initially empty, added to as needed
 * </pre>
 * <p>
 * Read in the IP blocklist from a file, store it in-memory as efficiently
 * as we can, and perform tests against it as requested.
 * <p>
 * When queried for a peer that is blocklisted but isn't banlisted,
 * banlist it forever, then go back to the file to get the original
 * entry so we can add the reason to the banlist text.
 * <p>
 * On-disk blocklist supports IPv4 only.
 * In-memory supports both IPv4 and IPv6.
 */
public class Blocklist {
    /** <p>Logger for blocklist operations. */
    private final Log _log;
    /** <p>The router context. */
    private final RouterContext _context;
    /** <p>Records why routers were banned. */
    private final BanLogger _banLogger;
    /**
     * <p>One sorted range list together with how many entries of it are filled,
     * published as a single immutable pair.
     * <p>The array and its count used to be separate fields, written under three
     * different monitors and, for the permanent list, read with no monitor at all.
     * The count is the only bound the binary search has - it never tests the array's
     * length - so a reader that paired one reload's count with the previous reload's
     * array walked off the end of it, an ArrayIndexOutOfBoundsException on whichever
     * transport thread asked, and the opposite pairing searched the wrong region and
     * missed a ban. One reference and one volatile read leaves no half to see.
     * <p>Package-visible, with the search that takes it, so the pairing can be
     * tested without a running router.
     *
     * @since 0.9.72+
     */
    static final class Ranges {

        /** <p>The packed ranges, sorted, at least {@link #_size} of them filled. */
        final long[] _data;

        /** <p>Entries filled at the start of {@link #_data}. */
        final int _size;

        /**
         * <p>Publish one reload's ranges.
         *
         * @param data the packed ranges, sorted and de-overlapped
         * @param size how many entries at the start of data are filled
         */
        Ranges(long[] data, int size) {
            _data = data;
            _size = size;
        }
    }

    /** <p>An empty range list - what all three lists start at, and what {@link #disable()} leaves. */
    private static final Ranges NO_RANGES = new Ranges(new long[0], 0);

    /** <p>Blocked network ranges as packed longs, with their count. */
    private volatile Ranges _blocklist = NO_RANGES;
    /** <p>Blocked country ranges as packed longs, with their count. */
    private volatile Ranges _countryBlocklist = NO_RANGES;
    /** <p>Known Tor exit ranges as packed longs, with their count. */
    private volatile Ranges _torBlocklist = NO_RANGES;
    /** <p>Lock guarding the blocklist arrays. */
    private final Object _lock = new Object();
    /** <p>Entry held open while writing a range across lines. */
    private Entry _wrapSave;
    /** <p>Routers whose banlisting is already queued. */
    private final Set<Hash> _inProcess = new HashSet<>(4);
    /** <p>File listing the blocklist feeds to fetch. */
    private final File _blocklistFeedFile;
    /** <p>Whether any IPv6 ranges are blocked. */
    private volatile boolean _haveIPv6;
    /** <p>True once the blocklist has been read in. */
    private volatile boolean _started;
    /**
     * <p>Temporarily banned routers by hash, with reasons. Filled while the blocklist
     * files are read and drained once they are all in; guarded by {@link #_lock}, the
     * same monitor the reload runs under.
     */
    private final Map<Hash, String> _peerBlocklist = new HashMap<>(4);
    /** <p>Whether the blocklist is enabled. */
    private volatile boolean _blocklistEnabled;
    /** <p>Whether the Tor blocklist is enabled. */
    private volatile boolean _blocklistTorEnabled;
    /** <p>Whether the country blocklist is enabled. */
    private volatile boolean _blocklistCountryEnabled;

    /** <p>Config key turning the blocklist on or off. */
    private static final String PROP_BLOCKLIST_ENABLED = "router.blocklist.enable";
    /** <p>Config key turning feed fetching on or off. */
    private static final String PROP_BLOCKLIST_FEEDLIST_ENABLED = "router.blocklistFeed.enable";
    /** <p>Config key turning the Tor blocklist on or off. */
    private static final String PROP_BLOCKLIST_TOR_ENABLED = "router.blocklistTor.enable";
    /** <p>Config key turning the country blocklist on or off. */
    private static final String PROP_BLOCKLIST_COUNTRIES_ENABLED = "router.blocklistCountries.enable";
    /** <p>Config key for the detail level in ban messages. */
    private static final String PROP_BLOCKLIST_DETAIL = "router.blocklist.detail";
    /** <p>Config key for the blocklist file name. */
    private static final String PROP_BLOCKLIST_FILE = "router.blocklist.file";
    /** <p>Config key for how long bans stay in effect. */
    private static final String PROP_BLOCKLIST_EXPIRE_INTERVAL = "router.blocklist.expireInterval";
    /**
     * <p>Default blocklist filename in the installation directory.
     */
    public static final String BLOCKLIST_FILE_DEFAULT = "blocklist.txt";
    /**
     * <p>Tor exit nodes blocklist filename.
     */
    public static final String BLOCKLIST_FILE_TOR_EXITS = "blocklist_tor.txt";
    /**
     * <p>Name of the blocklist the news feed carries, in the feed directory - the file
     * {@code net.i2p.router.update.NewsFetcher} writes.
     */
    private static final String BLOCKLIST_FEED_FILE = "blocklist.txt";
    /**
     * <p>Entries read from the feed blocklist file. The writer of that file caps
     * what a news signer may put in it at the same number, so more entries than
     * this means the file was edited or a line was injected into its header,
     * and the extras would grow the peer blocklist without end.
     *
     * @see "net.i2p.router.news.BlocklistEntries.MAX_ENTRIES"
     */
    static final int MAX_FEED_ENTRIES = 2000;
    /** <p>Country-based blocklist filename.
     * @since 0.9.48
     */
    public static final String BLOCKLIST_COUNTRY_FILE = "blocklist-country.txt";

    /**
     * <p>Limits of transient (in-memory) blocklists.
     * Note that it's impossible to prevent clogging up
     * the tables by a determined attacker, esp. on IPv6.
     */
    private static final int MAX_IPV4_SINGLES = SystemVersion.isSlow() ? 2048 : 8192;
    /** <p>IPv6 addresses held in the singles blocklist. */
    private static final int MAX_IPV6_SINGLES = SystemVersion.isSlow() ? 1024 : 4096;

    /** <p>Singly blocked IPv4 addresses. */
    private final Map<Integer, Object> _singleIPBlocklist = new LHMCache<>(MAX_IPV4_SINGLES);
    /** <p>Singly blocked IPv6 addresses. */
    private final Map<BigInteger, Object> _singleIPv6Blocklist;

    /** <p>Placeholder value in the singles maps. */
    private static final Object DUMMY = Integer.valueOf(0);

    /**
     * <p>For Update Manager.
     *
     * @since 0.9.48
     */
    public static final String ID_FEED = "feed";
    /** <p>System blocklist ID. */
    private static final String ID_SYSTEM = "system";
    /** <p>User-configured blocklist ID. */
    private static final String ID_LOCAL = "local";
    /** <p>Country-based blocklist ID. */
    private static final String ID_COUNTRY = "country";
    /** <p>User-specified blocklist ID. */
    private static final String ID_USER = "user";
    /** <p>Sybil attack blocklist ID. */
    public static final String ID_SYBIL = "sybil";
    /** <p>Tor exit nodes blocklist ID. */
    public static final String ID_TOR = "tor";

    /**
     * <p>Constructor.
     * Router MUST call {@link #startup()}.
     *
     * @param context the router context
     */
    public Blocklist(RouterContext context) {
        _context = context;
        _log = context.logManager().getLog(Blocklist.class);
        _banLogger = BanLogger.get(context);
        _blocklistFeedFile = context.feedFile(BLOCKLIST_FEED_FILE);
        _haveIPv6 = TransportUtil.getIPv6Config(_context, "SSU") != TransportUtil.IPv6Config.IPV6_DISABLED &&
                    Addresses.isConnectedIPv6();
        _singleIPv6Blocklist = _haveIPv6 ? new LHMCache<>(MAX_IPV6_SINGLES) : null;
        initConfig();
    }

    /**
     * <p>Initialize configurable properties.
     *
     * @since 0.9.70
     */
    private void initConfig() {
        _blocklistEnabled = _context.getBooleanPropertyDefaultTrue(PROP_BLOCKLIST_ENABLED);
        _blocklistTorEnabled = _blocklistEnabled && _context.getBooleanPropertyDefaultTrue(PROP_BLOCKLIST_TOR_ENABLED);
        _blocklistCountryEnabled = _blocklistEnabled && _context.getBooleanPropertyDefaultTrue(PROP_BLOCKLIST_COUNTRIES_ENABLED);
    }

    /**
     * <p>Reload configuration from properties.
     * Called when settings are changed in the console.
     *
     * @since 0.9.70
     */
    public void reloadConfig() {
        initConfig();
    }

    /**
     * <p>Clear all blocked IPs and peers.
     * <p>Each map is cleared on the monitor the rest of the class guards it with:
     * the queued peer bans go under {@link #_lock}, the same monitor the reload
     * holds while it fills them, and the single-IP maps under their own, as every
     * other access to them does.
     *
     * @since 0.9.70
     */
    public void clearAll() {
        synchronized (_lock) {
            _peerBlocklist.clear();
        }
        synchronized (_singleIPBlocklist) {
            _singleIPBlocklist.clear();
        }
        if (_singleIPv6Blocklist != null) {
            synchronized (_singleIPv6Blocklist) {
                _singleIPv6Blocklist.clear();
            }
        }
    }

    /**
     * <p>Check if blocklist is enabled.
     *
     * @return true if blocklist is enabled
     * @since 0.9.70
     */
    public boolean isBlocklistEnabled() { return _blocklistEnabled; }

    /**
     * <p>Check if Tor blocklist is enabled.
     *
     * @return true if Tor blocklist is enabled
     * @since 0.9.70
     */
    public boolean isTorBlocklistEnabled() { return _blocklistTorEnabled; }

    /**
     * <p>Check if country blocklist is enabled.
     *
     * @return true if country blocklist is enabled
     * @since 0.9.70
     */
    public boolean isCountryBlocklistEnabled() { return _blocklistCountryEnabled; }

    /** <p>Only for testing with main(). */
    private Blocklist() {
        _context = null;
        _log = new Log(Blocklist.class);
        _banLogger = null; // testing only
        _blocklistFeedFile = new File(BLOCKLIST_FEED_FILE);
        _haveIPv6 = TransportUtil.getIPv6Config(_context, "SSU") != TransportUtil.IPv6Config.IPV6_DISABLED &&
                    Addresses.isConnectedIPv6();
        _singleIPv6Blocklist = _haveIPv6 ? new LHMCache<>(MAX_IPV6_SINGLES) : null;
    }

    /**
     * <p>Get the blocklist expiration interval from configuration.
     *
     * @return the expiration interval in milliseconds, or 0 if disabled
     */
    private int expireInterval() {
        String expireIntervalValue = _context.getProperty(PROP_BLOCKLIST_EXPIRE_INTERVAL, "0");
        try {
            int expireIntervalInt = 0;
            if (expireIntervalValue.endsWith("s")) {
                expireIntervalValue = expireIntervalValue.substring(0, expireIntervalValue.length() - 1);
                expireIntervalInt = Integer.parseInt(expireIntervalValue) * 1000;
            } else if (expireIntervalValue.endsWith("m")) {
                expireIntervalValue = expireIntervalValue.substring(0, expireIntervalValue.length() - 1);
                expireIntervalInt = Integer.parseInt(expireIntervalValue) * 60000;
            } else if (expireIntervalValue.endsWith("h")) {
                expireIntervalValue = expireIntervalValue.substring(0, expireIntervalValue.length() - 1);
                expireIntervalInt = Integer.parseInt(expireIntervalValue) * 3600000;
            } else if (expireIntervalValue.endsWith("d")) {
                expireIntervalValue = expireIntervalValue.substring(0, expireIntervalValue.length() - 1);
                expireIntervalInt = Integer.parseInt(expireIntervalValue) * 86400000;
            } else {
                expireIntervalInt = Integer.parseInt(expireIntervalValue);
            }
            if (expireIntervalInt < 0) {expireIntervalInt = 0;}
            return expireIntervalInt;
        } catch(NumberFormatException nfe) {
            if (_log.shouldLog(_log.ERROR)) {
                _log.error("Format error in " + PROP_BLOCKLIST_EXPIRE_INTERVAL, nfe);
            }
        }
        // if we don't have a valid value in this field, return 0 which is the same as disabling it.
        return 0;
    }

    /**
     * <p>Loads the following files in-order:
     * $I2P/blocklist.txt
     * $I2P/blocklist_tor.txt
     * ~/.i2p/blocklist.txt
     * ~/.i2p/feed/blocklist.txt
     * ~/.i2p/blocklist-countries.txt
     * File if specified with {@code router.blocklist.file}.
     */
    public synchronized void startup() {
        if (_started) {return;}
        _started = true;
        boolean blocklistEnabled = _context.getBooleanPropertyDefaultTrue(PROP_BLOCKLIST_ENABLED);
        boolean blocklistTorEnabled =  blocklistEnabled && _context.getBooleanPropertyDefaultTrue(PROP_BLOCKLIST_TOR_ENABLED);
        boolean blocklistFeedEnabled = blocklistEnabled && _context.getBooleanPropertyDefaultTrue(PROP_BLOCKLIST_FEEDLIST_ENABLED);
        boolean blocklistCountryEnabled = (_context.router().isHidden() && _context.getBooleanPropertyDefaultTrue(PROP_BLOCKLIST_COUNTRIES_ENABLED)) ||
                                          _context.getBooleanProperty(GeoIP.PROP_BLOCK_MY_COUNTRY);

        if (!blocklistEnabled) {
            if (_log.shouldWarn())
                _log.warn("All blocklists disabled -> \'router.blocklist.enable=false\' is configured");
            disable();
            return;
        }

        List<BLFile> files = new ArrayList<>(5);
        File blFile = new File(_context.getBaseDir(), BLOCKLIST_FILE_DEFAULT); // install dir
        files.add(new BLFile(blFile, ID_SYSTEM));

        if (blocklistTorEnabled) {
            blFile = new File(_context.getBaseDir(), BLOCKLIST_FILE_TOR_EXITS);
            files.add(new BLFile(blFile, ID_TOR));
        } else if (_log.shouldWarn()) {
            _log.warn("Tor blocklist disabled -> \'router.blocklistTor.enable=false\' is configured");
        }

        if (blocklistFeedEnabled) {
            files.add(new BLFile(_blocklistFeedFile, ID_FEED));
        } else if (_log.shouldWarn()) {
            _log.warn("Feed blocklist disabled -> \'router.blocklistFeed.enable=false\' is configured");
        }

        if (blocklistCountryEnabled) {
            blFile = new File(_context.getConfigDir(), BLOCKLIST_COUNTRY_FILE);
            files.add(new BLFile(blFile, ID_COUNTRY));
            if (_context.getBooleanProperty(PROP_BLOCKLIST_COUNTRIES_ENABLED)) {
                if (_log.shouldWarn())
                    _log.warn("Countries blocklist enabled -> \'router.blocklistCountries.enable=true\' is configured");
            } else if (_context.router().isHidden()) {
                if (_log.shouldWarn())
                    _log.warn("Countries blocklist enabled -> Router is operating in hidden mode");
            }
        }

        if (blocklistEnabled && !_context.getConfigDir().equals(_context.getBaseDir())) {
            blFile = new File(_context.getConfigDir(), BLOCKLIST_FILE_DEFAULT); // config dir
            files.add(new BLFile(blFile, ID_LOCAL));
        }

        // user specified
        String file = _context.getProperty(PROP_BLOCKLIST_FILE);
        if (blocklistEnabled && file != null && !file.equals(BLOCKLIST_FILE_DEFAULT)) {
            blFile = new File(file);
            if (!blFile.isAbsolute()) {blFile = new File(_context.getConfigDir(), file);}
            files.add(new BLFile(blFile, ID_USER));
        }

        Job job = new ReadinJob(files);
        // Run immediately, so it's initialized before netdb. As this is called by Router.runRouter()
        // before job queue parallel operation, this will block StartupJob, and will complete before
        // netdb initialization. If there is a huge blocklist, it will delay router startup, but it's
        // important to have this initialized before we read in the netdb.
        _context.jobQueue().addJob(job);
        if (expireInterval() > 0) {
            Job cleanupJob = new CleanupJob();
            cleanupJob.getTiming().setStartAfter(_context.clock().now() + expireInterval());
            _context.jobQueue().addJob(cleanupJob);
        }
    }

    /**
     * <p>A blocklist file and its parsed contents.
     *
     * @since 0.9.48
     */
    private static class BLFile {
        /** <p>The blocklist file. */
        public final File file;
        /** <p>Identifier for the feed this file came from. */
        public final String id;
        /** <p>Version read from the file header. */
        public long version;
        /**
         * <p>Names one blocklist file.
         *
         * @param f the blocklist file
         * @param s the feed identifier
         */
        public BLFile(File f, String s) {file = f; id = s;}
    }

    /**
     * <p>Delay telling update manager until it's there.
     *
     * @since 0.9.48
     */
    private class VersionNotifier extends SimpleTimer2.TimedEvent {
        /** <p>The blocklist files to check. */
        public final List<BLFile> blfs;

        /**
         * <p>Prepares to notify on blocklist version changes.
         *
         * @param bf the blocklist files
         */
        public VersionNotifier(List<BLFile> bf) {
            super(_context.simpleTimer2(), 2*60*1000L);
            blfs = bf;
        }

        public void timeReached() {
            ClientAppManager cmgr = _context.clientAppManager();
            if (cmgr != null) {
                UpdateManager umgr = (UpdateManager) cmgr.getRegisteredApp(UpdateManager.APP_NAME);
                if (umgr != null) {
                    for (BLFile blf : blfs) {
                        if (blf.version > 0) {
                            umgr.notifyInstalled(UpdateType.BLOCKLIST, blf.id, Long.toString(blf.version));
                        }
                    }
                } else if (_log.shouldWarn()) {
                    _log.warn("No update manager");
                }
            }
        }
    }

    /** <p>Periodically removes expired blocklist entries. */
    private class CleanupJob extends JobImpl {
        /** <p>Schedules the cleanup pass. */
        public CleanupJob() {super(_context);}
        public String getName() {
            if (expireInterval() > 0) {
                String expiry = expireInterval() >= 600000 ? (expireInterval() / 60 / 1000) + "m" : (expireInterval() / 1000 + "s");
                return "Expire blocklist at user-defined interval of " + expiry;
            } else {return "Expire blocklist";}
        }
        public void runJob() {
            clear();
            if (_log.shouldDebug()) {
                _log.debug("Expired the blocklist entries -> Next pass in " + DataHelper.formatDuration(expireInterval()));
            }
            super.requeue(expireInterval()); // schedule the next one
        }
    }

    /** <p>Empties all the blocklists and their caches. */
    private void clear() {
        synchronized(_singleIPBlocklist) {_singleIPBlocklist.clear();}
        if (_singleIPv6Blocklist != null) {
            synchronized(_singleIPv6Blocklist) {_singleIPv6Blocklist.clear();}
        }
    }

    /** <p>Reads the blocklist files into memory. */
    private class ReadinJob extends JobImpl {
        /** <p>The files to read in. */
        private final List<BLFile> _files;

        /**
         * <p>Creates the job that reads blocklist files at startup.
         *
         * @param files not necessarily existing, but avoid dups
         */
        public ReadinJob (List<BLFile> files) {
            super(_context);
            _files = files;
        }

        public String getName() {return "Read Blocklist";}

        public void runJob() {
            synchronized (_lock) {
                long[] blocks = allocate(_files);
                if (blocks == null) {return;}
                int ccount = process(blocks);
                if (ccount <= 0) {disable(); return;}
                // One reference, one volatile write - the array and its count reach
                // the readers as the pair they were built as.
                _blocklist = new Ranges(blocks, merge(blocks, ccount));
                // we're done with _peerBlocklist, but leave it in case we need it for a later readin
            }
            new VersionNotifier(_files); // schedules itself
        }

        /**
         * <p>Reads the blocklist files and counts the entries. Caller must hold
         * {@link #_lock} - it publishes the ranges it builds and drains the queued
         * peer bans, both guarded by that monitor.
         *
         * @param blocks the array to read the permanent ranges into, sized by
         *               {@link #allocate(List)} for {@link #_files}
         * @return the number of entries read
         */
        private int process(long[] blocks) {
            int count = 0;
            int torCount = 0;
            long[] torArr = null;
                try {
                    for (BLFile blf : _files) {
                        if (blf.id.equals(ID_TOR)) {
                            if (torArr == null) {
                                torArr = allocate(Collections.singletonList(blf));
                                if (torArr == null) {return 0;}
                            }
                            torCount = readBlocklistFile(blf, torArr, torCount);
                        } else {
                            count = readBlocklistFile(blf, blocks, count);
                        }
                    }
                } catch (OutOfMemoryError oom) {
                    _log.log(Log.CRIT, "OOM processing the blocklist");
                    disable();
                    return 0;
                }
            if (torCount > 0) {
                int size = merge(torArr, torCount);
                _torBlocklist = new Ranges(torArr, size);
            }
            for (Hash peer : _peerBlocklist.keySet()) {
                String comment = _peerBlocklist.get(peer);
                // The cause names the rule that banned the peer, never the peer.
                // A cause carrying the peer's own hash gives the ban tally one key
                // per peer - 112 restored entries came out as 112 causes, three of
                // them named and the rest collapsed into a count - which is a list
                // of peers wearing a tally's clothes. The comment column already
                // carries the detail this used to repeat.
                String reason = _x("Banned by Router Hash");
                banlistRouter(peer, reason, comment);
            }
            _peerBlocklist.clear();
            return count;
        }
    }

    /**
     * <p>Queues a ban for a router by hash.
     *
     * @param peer the router hash
     * @param reason the ban category
     * @param comment extra detail for the log
     */
    private void banlistRouter(Hash peer, String reason, String comment) {
        banlistRouter(peer, reason, comment, expireInterval());
    }

    /**
     * <p>Queues a ban for a router with its info and address.
     *
     * @param peer the router hash
     * @param reason the ban category
     * @param comment extra detail for the log
     * @param ri the router info, may be null
     * @param ip the offending IP address, may be null
     */
    private void banlistRouterWithRI(Hash peer, String reason, String comment, RouterInfo ri, String ip) {
        long duration = expireInterval();
        if (duration > 0) {
            if (_banLogger != null) {
                if (ri != null && ip != null)
                    _banLogger.logBan(peer, ip, reason, duration, ri);
                else
                    _banLogger.logBan(peer, _context, reason, duration);
            }
            _context.banlist().banlistRouter(peer, reason, comment, null, duration);
        } else {
            if (_banLogger != null) {
                if (ri != null && ip != null)
                    _banLogger.logBanForever(peer, ip, reason, ri);
                else
                    _banLogger.logBanForever(peer, _context, reason);
            }
            _context.banlist().banlistRouterForever(peer, reason, comment);
        }
    }

    /**
     * <p>Queues a ban for a router given its info.
     *
     * @param peer the router hash
     * @param reason the ban category
     * @param comment extra detail for the log
     * @param ri the router info, may be null
     */
    private void banlistRouter(Hash peer, String reason, String comment, RouterInfo ri) {
        String ip = null;
        if (ri != null) {
            List<byte[]> addrs = getAddresses(ri);
            if (!addrs.isEmpty())
                ip = Addresses.toString(addrs.get(0));
        }
        banlistRouterWithRI(peer, reason, comment, ri, ip);
    }

    /**
     * <p>The blocklist-country.txt file was created or updated.
     * Read it in. Not required normally, as the country file
     * is read by startup().
     *
     * @since 0.9.48
     */
    public synchronized void addCountryFile() {
        File blFile = new File(_context.getConfigDir(), BLOCKLIST_COUNTRY_FILE);
        BLFile blf = new BLFile(blFile, ID_COUNTRY);
        List<BLFile> c = Collections.singletonList(blf);
        long[] cb = allocate(c);
        if (cb == null) {return;}
        int count = readBlocklistFile(blf, cb, 0);
        if (count <= 0) {return;}
        ClientAppManager cmgr = _context.clientAppManager();
        if (cmgr != null) {
            UpdateManager umgr = (UpdateManager) cmgr.getRegisteredApp(UpdateManager.APP_NAME);
            if (umgr != null) {
                umgr.notifyInstalled(UpdateType.BLOCKLIST, ID_COUNTRY, Long.toString(blFile.lastModified()));
            }
        }
        count = merge(cb, count);
        _countryBlocklist = new Ranges(cb, count);
    }

    /**
     * <p>Disable the blocklist and clear all entries.
     */
    public void disable() {
        // hmm better block out any checks in process
        synchronized (_lock) {
            _blocklist = NO_RANGES;
        }
    }

    /**
     * <p>Allocate an array for blocklist entries.
     *
     * @param files the list of blocklist files to read
     * @return the allocated array, or null on out of memory error
     * @since 0.9.18 split out from {@link #readBlocklistFile(BLFile, long[], int)}
     */
    private long[] allocate(List<BLFile> files) {
        int maxSize = 0;
        for (BLFile blf : files) {maxSize += getSize(blf.file);}
        try {return new long[maxSize + files.size()];} // extra for wrapsave
        catch (OutOfMemoryError oom) {
            _log.log(Log.CRIT, "OOM creating the blocklist");
            return null;
        }
    }

    /**
     * <p>True for the blocklist the packager installs beside the router, as
     * opposed to one a feed, a country code, the user, or the router itself
     * supplies. Only the packager's own file is worth blaming the packager for.
     *
     * @param id the identifier of the list being read, one of the ID_ constants
     * @return true if the packager ships this list
     * @since 0.9.72+
     */
    static boolean isPackagerList(String id) {
        return ID_SYSTEM.equals(id);
    }

   /**
    * <p>Read in and parse the blocklist.
    * The blocklist need not be sorted, and may contain overlapping entries.
    * <p>
    * Acceptable formats (IPV4 only):
    * #comment (# must be in column 1)
    * comment:IP-IP
    * comment:morecomments:IP-IP
    * IP-IP
    * (comments also allowed before any of the following)
    * IP/masklength
    * IP
    * hostname (DNS looked up at list readin time, not dynamically, so may not be much use)
    * 44-byte Base64 router hash
    * <p>
    * Acceptable formats (IPV6 only):
    * comment:IPv6 (must replace : with ; e.g. abcd;1234;0;12;;ff)
    * IPv6 (must replace : with ; e.g. abcd;1234;0;12;;ff)
    * <p>
    * No whitespace allowed after the last ':'.
    * <p>
    * For further information and downloads:
    * <a href="https://www.iblocklist.com/support">IBlockList support</a>
    * <a href="https://www.team-cymru.com/bogon-reference-http">Cymru bogon reference</a>
    * <p>
    * Must call {@link #allocate(List)} before and merge() after.
    *
    * @param blf the file to read, its id and its version; blf.version is set to
    *            the file's last-modified time when at least one entry was read
    * @param blocklist out parameter, entries stored here
    * @param count current number of entries
    * @return new number of entries
    */
    private int readBlocklistFile(BLFile blf, long[] blocklist, int count) {
        File blFile = blf.file;
        if (blFile == null || (!blFile.exists()) || blFile.length() <= 0) {
            // The packager installs the system list next to the router, so a
            // missing one is their defect, not the user's, and it is reported
            // ungated so a quiet log level cannot hide it.
            if (isPackagerList(blf.id)) {
                _log.logAlways(Log.WARN, "System blocklist missing or empty -> Contact the packager" +
                                         " * File: " + FileUtil.displayPath(blFile));
            } else if (_log.shouldWarn()) {
                _log.warn("Blocklist file missing or empty -> Nothing loaded" +
                          " * File: " + FileUtil.displayPath(blFile));
            }
            return count;
        }

        long start = _context.clock().now();
        int oldcount = count;
        int badcount = 0;
        int peercount = 0;
        int feedcount = 0;
        boolean truncated = false;
        long ipcount = 0;
        final boolean isFeedFile = blFile.equals(_blocklistFeedFile);
        try (BufferedReader br = new BufferedReader(new InputStreamReader(new BufferedInputStream(new FileInputStream(blFile)), StandardCharsets.UTF_8))) {
            String source = blFile.toString();
            String buf = null;
            while ((buf = br.readLine()) != null) {
                if (isFeedFile && feedcount >= MAX_FEED_ENTRIES) {
                    truncated = true;
                    break;
                }
                Entry e = parse(buf, true);
                if (e == null) {
                    badcount++;
                    continue;
                }
                if (e.peer != null) {
                    // _lock, not this method's caller: runJob() holds it across the
                    // whole read-in, addCountryFile() does not, and the map is a
                    // plain HashMap being filled from both.
                    synchronized (_lock) {_peerBlocklist.put(e.peer, e.comment);}
                    peercount++;
                    if (isFeedFile) {feedcount++;}
                    continue;
                }
                byte[] ip1 = e.ip1;
                if (ip1.length == 4) {
                    byte[] ip2 = e.ip2;
                    store(ip1, ip2, blocklist, count++);
                    ipcount += 1 + toInt(ip2) - toInt(ip1); // includes dups, oh well
                } else {add(ip1, source);} // IPv6
                if (isFeedFile) {feedcount++;}
            }
        } catch (IOException ioe) {
            if (_log.shouldError()) {_log.error("Loading the blocklist file failed", ioe);}
            return count;
        } catch (OutOfMemoryError oom) {
            disable();
            _log.log(Log.CRIT, "OOM reading the blocklist");
            return 0;
        }

        if (_wrapSave != null) {
            // the extra record generated in parse() by a line that
            // wrapped around 128.0.0.0
            store(_wrapSave.ip1, _wrapSave.ip2, blocklist, count++);
            ipcount += 1 + toInt(_wrapSave.ip2) - toInt(_wrapSave.ip1);
            _wrapSave = null;
        }
        int read = isFeedFile ? feedcount : (count - oldcount);
        // save to tell the update manager
        if (read > 0) {blf.version = blFile.lastModified();}
        if (_log.shouldWarn()) {
            _log.warn(blocklistReadRow(read, ipcount, peercount, blf.id,
                                       FileUtil.displayPath(blFile), badcount,
                                       _context.clock().now() - start));
        }
        if (truncated) {
            _log.logAlways(Log.WARN, Log.packRow("Stopped reading the blocklist feed -> Entry cap reached",
                                                 "Entries: " + MAX_FEED_ENTRIES,
                                                 "File: " + FileUtil.displayPath(blFile)));
        }
        return count;
    }

    /**
     * <p>The row for one blocklist file that was read: what it contributed, what it
     * blocks, which file it was, and what was thrown away on the way.
     * <p>The file used to be named by its absolute path, so the install directory
     * and the account owning it went into a log the reader pastes for help, and
     * those thirty-five columns bought a third line for a row that fits on two. The
     * list is named as well as its file, because once the paths are shortened the
     * installed list and the reader's own list are the same word - a live router
     * read {@code /home/i2p/i2p/blocklist.txt} and {@code /home/i2p/.i2p/blocklist.txt}
     * as two rows that would both have said {@code blocklist.txt}.
     *
     * @param read entries the file contributed
     * @param ipcount addresses covered by its IPv4 entries, with the ranges summed
     *                and overlaps counted twice
     * @param peercount router hashes the file added
     * @param listId which list this is, one of the {@code ID_*} names
     * @param location the file, as {@link FileUtil#displayPath(File)} renders it
     * @param badcount lines that were comments or did not parse
     * @param elapsedMs how long the read took
     * @return the row, on two lines for the lists a live router reads, never null
     * @since 0.9.72+
     */
    static String blocklistReadRow(int read, long ipcount, int peercount, String listId,
                                   String location, int badcount, long elapsedMs) {
        return Log.packRow("Read " + read + " valid entries -> Blocking " + ipcount +
                           " IPs and " + peercount + " router hashes",
                           "List: " + listId,
                           "File: " + location,
                           "Comments or bad lines: " + badcount,
                           "Elapsed: " + DataHelper.formatDuration(elapsedMs));
    }

    /**
     * <p>Merge a new blocklist into the existing one, returning the new entry count.
     *
     * @param blocklist the entries read so far, sorted and de-overlapped in place
     * @param count valid entries in blocklist before merge
     * @return count valid entries in blocklist after merge
     * @since 0.9.18 split out from readBlocklistFile()
     */
    private int merge(long[] blocklist, int count) {
        long start = _context.clock().now();
        // This is a standard signed sort, so the entries will be ordered
        // 128.0.0.0 ... 255.255.255.255 0.0.0.0 .... 127.255.255.255
        // But that's ok.
        int removed = 0;
        try {
            Arrays.sort(blocklist, 0, count);
            removed = removeOverlap(blocklist, count);
            if (removed > 0) {
                // Sort again to remove the dups that were "zeroed" out as 127.255.255.255-255.255.255.255
                Arrays.sort(blocklist, 0, count);
                // sorry, no realloc to save memory, don't want to blow up now
            }
        } catch (OutOfMemoryError oom) {
            disable();
            _log.log(Log.CRIT, "OOM sorting the blocklist");
            return 0;
        }
        int blocklistSize = count - removed;
        if (_log.shouldInfo()) {
            _log.info("Merged the blocklists -> " + blocklistSize + " entries from " + count + " read" +
                      "\n* Overlapping entries removed: " + removed +
                      " * Elapsed: " + (_context.clock().now() - start) + "ms");
        }
        return blocklistSize;
    }

    /**
     * <p>The result of parsing one line.
     */
    private static class Entry {
        /** <p>The comment extracted from the line. */
        final String comment;
        /** <p>The starting IP address. */
        final byte[] ip1;
        /** <p>The ending IP address. */
        final byte[] ip2;
        /** <p>The router hash, if this is a hash entry. */
        final Hash peer;

        /**
         * <p>Creates an entry from its fields.
         *
         * @param c the free-text note carried over into the ban reason, may be null
         * @param h the router hash (may be null)
         * @param i1 the starting IP
         * @param i2 the ending IP
         */
        public Entry(String c, Hash h, byte[] i1, byte[] i2) {
             comment = c;
             peer = h;
             ip1 = i1;
             ip2 = i2;
        }
    }

    /**
     * <p>Parse one line, returning a temp data structure with the result.
     *
     * @param buf the line to parse, without the line terminator
     * @param shouldLog true to log a format-error warning for an unparseable line
     * @return the parsed entry, or null if the line is blank, a comment, or not a
     *         valid IP, range, CIDR block or router hash
     */
    private Entry parse(String buf, boolean shouldLog) { // NOSONAR S3012: called from readBlocklistFile() and banlistRouter()
        byte[] ip1;
        byte[] ip2;
        int start1 = 0;
        int end1 = buf.length();
        if (end1 <= 0) {return null;}  // blank
        int start2 = -1;
        int mask = -1;
        String comment = null;
        int index = buf.indexOf('#');
        if (index == 0) {return null;} // comment
        index = buf.lastIndexOf(':');
        if (index >= 0) {
            comment = buf.substring(0, index);
            start1 = index + 1;
        }
        if (end1 - start1 == 44 && buf.substring(start1).indexOf('.') < 0) {
            byte[] b = Base64.decode(buf.substring(start1));
            if (b != null) {return new Entry(comment, Hash.create(b), null, null);}
        }
        index = buf.indexOf('-', start1);
        if (index >= 0) {
            end1 = index;
            start2 = index + 1;
        } else {
            index = buf.indexOf('/', start1);
            if (index >= 0) {
                end1 = index;
                mask = index + 1;
            }
        }
        if (end1 - start1 <= 0) {return null;} // blank
        try {
            String sip = buf.substring(start1, end1);
            sip = sip.replace(';', ':'); // IPv6
            // IP or hostname - DNS lookup may leak IP for hostnames. User's choice.
            ip1 = Addresses.getIPOnly(sip);
            if (ip1 == null) return null;
            if (start2 >= 0) {
                ip2 = Addresses.getIPOnly(buf.substring(start2));
                if (ip2 == null) return null;
                if (ip2.length != 4) {throw new UnknownHostException();}
                if ((ip1[0] & 0xff) < 0x80 && (ip2[0] & 0xff) >= 0x80) {
                    if (_wrapSave == null) {
                        // don't cross the boundary 127.255.255.255 - 128.0.0.0 because we are sorting using signed arithmetic
                        _wrapSave = new Entry(comment, null, new byte[] {(byte)0x80,0,0,0}, new byte[] {ip2[0], ip2[1], ip2[2], ip2[3]});
                        ip2 = new byte[] {127, (byte)0xff, (byte)0xff, (byte)0xff};
                    } else {throw new NumberFormatException();} // We only save one entry crossing the boundary, throw the rest out

                }
                for (int i = 0; i < 4; i++) {
                     if ((ip2[i] & 0xff) > (ip1[i] & 0xff)) {break;}
                     if ((ip2[i] & 0xff) < (ip1[i] & 0xff)) {throw new NumberFormatException();} // backwards
                }
            } else if (mask >= 0) {
                int m = Integer.parseInt(buf.substring(mask));
                if (m < 3 || m > 32) {throw new NumberFormatException();}
                ip2 = new byte[4];
                // ick
                for (int i = 0; i < 4; i++) {ip2[i] = ip1[i];}
                for (int i = 0; i < 32-m; i++) {ip2[(31-i)/8] |= (0x01 << (i%8));}
            } else {ip2 = ip1;}
        } catch (UnknownHostException uhe) {
            if (shouldLog) {_log.logAlways(Log.WARN, "Format error in the blocklist file: " + buf);}
            return null;
        } catch (NumberFormatException nfe) {
            if (shouldLog) {_log.logAlways(Log.WARN, "Format error in the blocklist file: " + buf);}
            return null;
        } catch (IndexOutOfBoundsException ioobe) {
            if (shouldLog) {_log.logAlways(Log.WARN, "Format error in the blocklist file: " + buf);}
            return null;
        }
        return new Entry(comment, null, ip1, ip2);
    }

    /**
     * <p>Count the number of entries in a blocklist file.
     *
     * @param blFile the blocklist file to count
     * @return the number of non-comment, non-blank lines
     */
    private int getSize(File blFile) {
        if ( (!blFile.exists()) || (blFile.length() <= 0) ) return 0;
        int lines = 0;
        try (BufferedReader br = new BufferedReader(new InputStreamReader(new BufferedInputStream(new FileInputStream(blFile)), StandardCharsets.ISO_8859_1))) {
            String s;
            while ((s = br.readLine()) != null) {
                if (!s.isEmpty() && !s.startsWith("#")) {lines++;}
            }
        } catch (IOException ioe) {
            if (_log.shouldWarn()) {_log.warn("Counting blocklist file lines failed -> Reporting none" +
                                  " * File: " + blFile + Log.errorWords(ioe));}
            return 0;
        }
        return lines;
    }

    /**
     * <p>Merge and remove overlapping entries from a sorted list.
     * Caller must re-sort if return code is &gt; 0.
     *
     * @param blist the sorted blocklist array
     * @param count the number of valid entries in the array
     * @return the number of overlapping entries removed
     */
    private int removeOverlap(long[] blist, int count) {
        if (count <= 0) {return 0;}
        int lines = 0;
        for (int i = 0; i < count - 1; ) {
            int removed = 0;
            int to = getTo(blist[i]);
            for (int next = i + 1; next < count; next++) {
                if (to < getFrom(blist[next])) {break;}
                if (_log.shouldInfo()) {
                    _log.info("Combining entries " + toStr(blist[i]) + " and " + toStr(blist[next]));
                }
                int nextTo = getTo(blist[next]);
                if (nextTo > to) {store(getFrom(blist[i]), nextTo, blist, i);} // else entry next is totally inside entry i
                blist[next] = Long.MAX_VALUE; // to be removed with another sort
                lines++;
                removed++;
            }
            i += removed + 1;
        }
        return lines;
    }

    /**
     * <p>Maintain a simple in-memory single-IP blocklist
     * This is used for new additions, NOT for the main list
     * of IP ranges read in from the file.
     *
     * @param ip IPv4 or IPv6
     */
    public void add(String ip) {
        if (!_haveIPv6 && ip.indexOf(':') >= 0) {return;}
        byte[] pib = Addresses.getIPOnly(ip);
        if (pib == null) {return;}
        add(pib, null);
    }

    /**
     * <p>Maintain a simple in-memory single-IP blocklist
     * This is used for new additions, NOT for the main list
     * of IP ranges read in from the file.
     *
     * @param ip IPv4 or IPv6
     * @param source for logging only, may be null
     * @since 0.9.57
     */
    public void add(String ip, String source) {
        if (!_haveIPv6 && ip.indexOf(':') >= 0) {return;}
        byte[] pib = Addresses.getIPOnly(ip);
        if (pib == null) {return;}
        add(pib, source);
    }

    /**
     * <p>Maintain a simple in-memory single-IP blocklist
     * This is used for new additions, NOT for the main list
     * of IP ranges read in from the file.
     *
     * @param ip IPv4 or IPv6
     */
    public void add(byte[] ip) {add(ip, null);}

    /**
     * <p>Maintain a simple in-memory single-IP blocklist
     * This is used for new additions, NOT for the main list
     * of IP ranges read in from the file.
     *
     * @param ip IPv4 or IPv6
     * @param source for logging only, may be null
     * @since 0.9.57
     */
    public void add(byte[] ip, String source) {
        boolean rv;
        if (ip.length == 4) {
            // don't ever block ourselves
            String us = _context.getProperty(UDPTransport.PROP_IP);
            if (us != null) {
                byte[] usb = Addresses.getIP(us);
                if (usb != null && DataHelper.eq(usb, ip)) {
                    if (_log.shouldWarn()) {_log.warn("Not adding our own IP to the blocklist: " + us);}
                    return;
                }
            }
            rv = add(toInt(ip));
            if (rv) {_context.commSystem().removeExemption(Addresses.toString(ip));}
        } else if (ip.length == 16) {
            if (!_haveIPv6) {return;}
            String us = _context.getProperty(UDPTransport.PROP_IPV6);
            if (us != null) { // don't ever block ourselves
                byte[] usb = Addresses.getIP(us);
                if (usb != null && DataHelper.eq(usb, ip)) {
                    if (_log.shouldWarn()) {_log.warn("Not adding our own IP to the blocklist: " + us);}
                    return;
                }
            }
            rv = add(new BigInteger(1, ip));
            if (rv) {_context.commSystem().removeExemption(Addresses.toCanonicalString(ip));}
        } else {return;}

        if (rv && _log.shouldInfo()) {
            // lower log level at startup when initializing from blocklist files
            if (source == null) {
                _log.info("Banning " + Addresses.toString(ip) + " for duration of session -> Blocklist entry");
            } else {
                _log.info("Banning " + Addresses.toString(ip) + " for duration of session -> " + source);
            }
        }
    }

    /**
     * <p>Remove from the in-memory single-IP blocklist.
     * This is only works to undo add()s, NOT for the main list
     * of IP ranges read in from the file.
     *
     * @param ip IPv4 or IPv6
     * @since 0.9.28
     */
    public void remove(byte[] ip) {
        if (ip.length == 4) {remove(toInt(ip));}
        else if (ip.length == 16) {
            if (!_haveIPv6) {return;}
            remove(new BigInteger(1, ip));
        }
    }

    /**
     * <p>Add a single IPv4 address to the blocklist.
     *
     * @param ip the IPv4 address packed into an int, network byte order
     *           (negative for addresses above 127.255.255.255)
     * @return true if it was NOT previously on the list
     */
    private boolean add(int ip) {
        // save space, don't put in both
        if (isPermanentlyBlocklisted(ip)) {return false;}
        Integer iip = Integer.valueOf(ip);
        synchronized(_singleIPBlocklist) {return _singleIPBlocklist.put(iip, DUMMY) == null;}
    }

    /**
     * <p>Remove an IP from the in-memory blocklist.
     *
     * @param ip the IPv4 address packed into an int, network byte order
     * @since 0.9.28
     */
    private void remove(int ip) {
        Integer iip = Integer.valueOf(ip);
        synchronized(_singleIPBlocklist) {_singleIPBlocklist.remove(iip);}
    }

    /**
     * <p>Checks whether an IPv4 address is singly blocked.
     *
     * @param ip the address as an int
     * @return true if the address is blocked
     */
    private boolean isOnSingleList(int ip) {
        Integer iip = Integer.valueOf(ip);
        synchronized(_singleIPBlocklist) {return _singleIPBlocklist.get(iip) != null;}
    }

    /**
     * <p>Add an IPv6 address to the blocklist.
     *
     * @param ip IPv6 non-negative
     * @return true if it was NOT previously on the list
     */
    private boolean add(BigInteger ip) {
        if (_singleIPv6Blocklist != null) {
            synchronized(_singleIPv6Blocklist) {return _singleIPv6Blocklist.put(ip, DUMMY) == null;}
        }
        return false;
    }

    /**
     * <p>Remove an IPv6 address from the blocklist.
     *
     * @param ip IPv6 non-negative
     * @since 0.9.28
     */
    private void remove(BigInteger ip) {
        if (_singleIPv6Blocklist != null) {
            synchronized(_singleIPv6Blocklist) {_singleIPv6Blocklist.remove(ip);}
        }
    }

    /**
     * <p>Check whether an IPv6 address is on the single IP blocklist.
     *
     * @param ip IPv6 non-negative
     * @return whether on single list
     */
    private boolean isOnSingleList(BigInteger ip) {
        if (_singleIPv6Blocklist != null) {
            synchronized(_singleIPv6Blocklist) {return _singleIPv6Blocklist.get(ip) != null;}
        }
        return false;
    }

    /**
     * <p>Will not contain duplicates.
     *
     * @param peer the router whose published addresses are wanted
     * @return the peer's IP addresses with duplicates removed, empty if the
     *         RouterInfo is not held locally
     */
    private List<byte[]> getAddresses(Hash peer) {
        RouterInfo pinfo = _context.netDb().lookupRouterInfoLocally(peer);
        if (pinfo == null) {return Collections.emptyList();}
        return getAddresses(pinfo);
    }

    /**
     * <p>Will not contain duplicates.
     *
     * @param pinfo the router info whose published addresses are collected
     * @return the addresses published in the RouterInfo, IPv6 ones only when
     *         this router has IPv6 enabled, with duplicates removed
     * @since 0.9.29
     */
    private List<byte[]> getAddresses(RouterInfo pinfo) {
        List<byte[]> rv = new ArrayList<>(4);
        for (RouterAddress pa : pinfo.getAddresses()) { // for each peer address
            byte[] pib = pa.getIP();
            if (pib == null) continue;
            if (!_haveIPv6 && pib.length == 16) {continue;}
            // O(n**2)
            boolean dup = false;
            for (int i = 0; i < rv.size(); i++) {
                if (DataHelper.eq(rv.get(i), pib)) {dup = true; break;}
            }
            if (!dup) {rv.add(pib);}
         }
         return rv;
    }

    /**
     * <p>Check if a peer is blocklisted by IP address.
     * If so, and it isn't banlisted, banlist it forever or for the configured override period.
     *
     * @param peer the router hash to check
     * @return true if the peer's IP is in the blocklist
     * @since 0.9.29
     */
    public boolean isBlocklisted(Hash peer) {
        List<byte[]> ips = getAddresses(peer);
        if (ips.isEmpty()) {return false;}
        for (byte[] ip : ips) {
            if (isBlocklisted(ip)) {
                if (!_context.banlist().isBanlisted(peer)) {banlist(peer, ip);} // nice knowing you...
                return true;
            }
        }
        return false;
    }

    /**
     * <p>Check if a peer is blocklisted by IP address.
     * If so, and it isn't banlisted, banlist it forever or for the configured override period.
     *
     * @param pinfo the router info to check
     * @return true if the peer's IP is in the blocklist
     * @since 0.9.29
     */
    public boolean isBlocklisted(RouterInfo pinfo) {
        List<byte[]> ips = getAddresses(pinfo);
        if (ips.isEmpty()) {return false;}
        for (byte[] ip : ips) {
            if (isBlocklisted(ip)) {
                Hash peer = pinfo.getHash();
                if (!_context.banlist().isBanlisted(peer)) {banlist(peer, ip, pinfo);} // nice knowing you...
                return true;
            }
        }
        return false;
    }

    /**
     * <p>Which of a peer's addresses put it on the blocklist, if any.
     * <p>The check that bans the peer finds the address and throws it away, so a row
     * about a blocklisted peer can only name the peer - and the address is the half an
     * operator can act on, because it is the entry in the blocklist file that matched.
     * <p>No side effect: unlike {@link #isBlocklisted(RouterInfo)} this does not ban the
     * peer, so a caller that has already done that check can name the address without
     * banning twice.
     *
     * @param pinfo the router info to check, non-null
     * @return the matching address in string form, null when none of its addresses is
     *         blocklisted
     * @since 0.9.72+
     */
    public String blocklistedAddress(RouterInfo pinfo) {
        List<byte[]> ips = getAddresses(pinfo);
        for (byte[] ip : ips) {
            if (isBlocklisted(ip)) {return Addresses.toString(ip);}
        }
        return null;
    }

    /**
     * <p>Check if an IP address is blocklisted.
     * Calling this externally won't banlist the peer, this is just an IP check.
     *
     * @param ip the IP address as a string (IPv4 or IPv6)
     * @return true if the IP is blocklisted
     */
    public boolean isBlocklisted(String ip) {
        if (!_haveIPv6 && ip.indexOf(':') >= 0) {return false;}
        byte[] pib = Addresses.getIPOnly(ip);
        if (pib == null) {return false;}
        return isBlocklisted(pib);
    }

    /**
     * <p>Check if an IP address is blocklisted.
     * Calling this externally won't banlist the peer, this is just an IP check.
     *
     * @param ip the IP address as a byte array (IPv4 or IPv6)
     * @return true if the IP is blocklisted
     */
    public boolean isBlocklisted(byte[] ip) {
        if (ip.length == 4) {return isBlocklisted(toInt(ip));}
        if (ip.length == 16) {
            if (!_haveIPv6) {return false;}
            return isOnSingleList(new BigInteger(1, ip));
        }
        return false;
    }

    /**
     * <p>
     * First check the single-IP list. Then do a binary search through the in-memory range list which
     * is a sorted array of longs. The array is sorted in signed order, but we don't care.
     * Each long is ((from &lt;&lt; 32) | to).
     *
     * @param ip the IPv4 address packed into an int, network byte order
     * @return true if the IP is on a single-IP, country, permanent or Tor list
     */
    private synchronized boolean isBlocklisted(int ip) {
        if (isOnSingleList(ip)) {return true;}
        if (isPermanentlyBlocklisted(ip, _countryBlocklist)) {return true;}
        if (isPermanentlyBlocklisted(ip)) {return true;}
        return isPermanentlyBlocklisted(ip, _torBlocklist);
    }

    /**
     * <p>Check if an IP is permanently blocklisted using binary search.
     * Public for console only, not a public API.
     *
     * @param ip the IPv4 address as an integer
     * @return true if the IP is in the permanent blocklist
     * @since 0.9.45 split out from above, public since 0.9.48 for console
     */
    public boolean isPermanentlyBlocklisted(int ip) {
        return isPermanentlyBlocklisted(ip, _blocklist);
    }

    /**
     * <p>Binary-search one published range list. Reading the array and its count
     * from one snapshot is what keeps the search inside the array it was sized for.
     *
     * @param ip the IPv4 address packed into an int, network byte order
     * @param ranges the ranges to search, empty if the list is disabled
     * @return whether the address is in one of the ranges
     * @since 0.9.72+
     */
    static boolean isPermanentlyBlocklisted(int ip, Ranges ranges) {
        return isPermanentlyBlocklisted(ip, ranges._data, ranges._size);
    }

    /**
     * <p>Do a binary search through the in-memory range list which is a sorted array of longs.
     * The array is sorted in signed order, but we don't care.
     * Each long is ((from &lt;&lt; 32) | to).
     *
     * @param ip the IPv4 address packed into an int, network byte order
     * @param blocklist the sorted range entries, only the first blocklistSize are used
     * @param blocklistSize how many entries at the start of blocklist are valid
     * @return whether permanently blocklisted
     * @since 0.9.48 split out from above
     */
    private static boolean isPermanentlyBlocklisted(int ip, long[] blocklist, int blocklistSize) {
        int hi = blocklistSize - 1;
        // only an empty list answers without a search - a list of one range is
        // still a range, and skipping it left a single-entry blocklist blocking
        // nothing at all
        if (hi < 0) {return false;}
        int lo = 0;
        int cur = hi / 2;

        while  (!match(ip, blocklist[cur])) {
            if (isHigher(ip, blocklist[cur])) {lo = cur;}
            else {hi = cur;}
            if (hi - lo <= 1) { // make sure we get the last one
                if (lo == cur) {cur = hi;}
                else {cur = lo;}
                break;
            } else {cur = lo + ((hi - lo) / 2);}
        }
        return match(ip, blocklist[cur]);
    }

    /**
     * <p>Check if an IP is included in a compressed blocklist entry.
     *
     * @param ip the IP to check
     * @param entry the compressed blocklist entry
     * @return true if the IP is within the entry's range
     */
    private static boolean match(int ip, long entry) {
        if (getFrom(entry) > ip) {return false;}
        return (ip <= getTo(entry));
    }

    /**
     * <p>Check if an IP is higher than the entry's starting IP.
     *
     * @param ip the IP to check
     * @param entry the compressed blocklist entry
     * @return true if the IP is higher than the entry's starting IP
     */
    private static boolean isHigher(int ip, long entry) {return ip > getFrom(entry);}


    /**
     * <p>Extract the starting IP from a compressed blocklist entry.
     * Public for console only, not a public API.
     *
     * @param entry the compressed blocklist entry
     * @return the starting IP as an integer
     */
    public static int getFrom(long entry) {return (int) ((entry >> 32) & 0xffffffff);}

    /**
     * <p>Extract the ending IP from a compressed blocklist entry.
     * Public for console only, not a public API.
     *
     * @param entry the compressed blocklist entry
     * @return the ending IP as an integer
     */
    public static int getTo(long entry) {return (int) (entry & 0xffffffff);}

    /**
     * <p>The in-memory blocklist is an array of longs, with the format
     * ((from IP) &lt;&lt; 32) | (to IP).
     * The array is sorted with a signed sort, so the high addresses come first.
     * <p>
     * So the size is (cough) almost 2MB for the 240,000 line splist.txt.
     *
     * @param ip1 the starting IP of the range, 4 bytes
     * @param ip2 the ending IP of the range, 4 bytes
     * @return the range as one entry, ip1 in the high 32 bits and ip2 in the low
     *         32 bits
     */
    private static long toEntry(byte[] ip1, byte[] ip2) {
        long entry = 0;
        for (int i = 0; i < 4; i++) {entry |= ((long) (ip2[i] & 0xff)) << ((3-i)*8);}
        for (int i = 0; i < 4; i++) {entry |= ((long) (ip1[i] & 0xff)) << (32 + ((3-i)*8));}
        return entry;
    }

    /**
     * <p>Store an IPv4 range as a compressed entry in the blocklist array.
     *
     * @param ip1 the starting IP as a byte array
     * @param ip2 the ending IP as a byte array
     * @param blocklist the array to write the compressed entry into
     * @param idx the index to store at
     */
    private static void store(byte[] ip1, byte[] ip2, long[] blocklist, int idx) {
        blocklist[idx] = toEntry(ip1, ip2);
    }

    /**
     * <p>Store an IPv4 range as a compressed entry in the blocklist array.
     *
     * @param ip1 the starting IP as an integer
     * @param ip2 the ending IP as an integer
     * @param blocklist the array to write the compressed entry into
     * @param idx the index to store at
     */
    private static void store(int ip1, int ip2, long[] blocklist, int idx) {
        long entry = ((long) ip1) << 32;
        entry |= ((long)ip2) & 0xffffffff;
        blocklist[idx] = entry;
    }

    /**
     * <p>Convert an IPv4 address from byte array to integer.
     *
     * @param ip the IP address as a byte array
     * @return the IP address as an integer
     */
    private static int toInt(byte[] ip) {
        int rv = 0;
        for (int i = 0; i < 4; i++) {rv |= (ip[i] & 0xff) << ((3-i)*8);}
        return rv;
    }

    /**
     * <p>Convert a compressed blocklist entry to a string representation.
     *
     * @param entry the compressed blocklist entry
     * @return the string representation (e.g., "127.0.0.1-127.0.0.255")
     */
    private static String toStr(long entry) {
        StringBuilder buf = new StringBuilder(32);
        for (int i = 7; i >= 0; i--) {
            buf.append((entry >> (8*i)) & 0xff);
            if (i == 4) {buf.append('-');}
            else if (i > 0) {buf.append('.');}
        }
        return buf.toString();
    }

    /**
     * <p>Convert an IPv4 address to a string representation.
     * Public for console only, not a public API.
     *
     * @param ip the IPv4 address as an integer
     * @return the string representation (e.g., "192.168.1.1")
     */
    public static String toStr(int ip) {
        StringBuilder buf = new StringBuilder(16);
        for (int i = 3; i >= 0; i--) {
            buf.append((ip >> (8*i)) & 0xff);
            if (i > 0) {buf.append('.');}
        }
        return buf.toString();
    }

    /**
     * <p>
     * We don't keep the comment field in-memory, so we have to go back out to the file to find it.
     * <p>
     * Put this in a job because we're looking for the actual line in the blocklist file, this could take a while.
     *
     * @param peer the router to ban
     * @param ip the blocklisted address to look up, IPv4 or IPv6
     */
    private void banlist(Hash peer, byte[] ip) {
        banlist(peer, ip, null);
    }

    /**
     * <p>Queues a ban for a peer matching a blocklist entry.
     *
     * @param peer the router hash
     * @param ip the offending address
     * @param ri the router info, may be null
     */
    private void banlist(Hash peer, byte[] ip, RouterInfo ri) {
        if (ip == null) {return;}
        if (!_haveIPv6 && ip.length == 16) {return;} // Don't bother unless we have IPv6
        String sip = Addresses.toString(ip); // Temporary reason, until the job finishes
        String reason;
        if (ip.length == 4 && isPermanentlyBlocklisted(toInt(ip), _torBlocklist))
            {reason = "" + _x("Tor Exit");}
        else
            {reason = "" + _x("Blocklist") + ": " + sip;}
        if (sip != null && (sip.startsWith("127.") || "0:0:0:0:0:0:0:1".equals(sip) ||
            sip.startsWith("192.168.") || sip.startsWith("10.") ||
            (ip != null && ip.length == 4 && (ip[0] * 0xff) == 172 && ip[1] >= 16 && ip[1] <= 31))) {
            // i2pd bug, possibly at startup, don't ban forever
            if (_banLogger != null) {
                if (ri != null)
                    _banLogger.logBan(peer, sip, reason, Banlist.BANLIST_DURATION_PRIVATE, ri);
                else
                    _banLogger.logBan(peer, _context, reason, Banlist.BANLIST_DURATION_PRIVATE);
            }
            _context.banlist().banlistRouter(peer, reason, sip, null, _context.clock().now() + Banlist.BANLIST_DURATION_PRIVATE);
            return;
        }
        if (ri != null)
            {banlistRouter(peer, reason, sip, ri);}
        else
            {banlistRouter(peer, reason, sip);}
        if (!_context.getBooleanPropertyDefaultTrue(PROP_BLOCKLIST_DETAIL)) {return;}
        boolean shouldRunJob;
        int number;
        synchronized (_inProcess) {
            number = _inProcess.size();
            shouldRunJob = _inProcess.add(peer);
        }
        if (!shouldRunJob) {return;}
        // Get the IPs now because it won't be in the netdb by the time the job runs
        Job job = new BanlistJob(peer, getAddresses(peer));
        if (number > 0) {job.getTiming().setStartAfter(_context.clock().now() + (30*1000L * number));}
        _context.jobQueue().addJob(job);
    }

    /** <p>Bans a peer for a set of its IP addresses. */
    private class BanlistJob extends JobImpl {
        /** <p>The router to ban. */
        private final Hash _peer;
        /** <p>The offending addresses. */
        private final List<byte[]> _ips;
        /**
         * <p>Prepares to ban one router.
         *
         * @param p the router hash
         * @param ips the offending addresses
         */
        public BanlistJob (Hash p, List<byte[]> ips) {
            super(_context);
            _peer = p;
            _ips = ips;
        }
        public String getName() {return "Enforce Blocklist IP Ban";}
        public void runJob() {
            banlistRouter(_peer, _ips, expireInterval());
            synchronized (_inProcess) {_inProcess.remove(_peer);}
        }
    }

    /**
     * <p>Look up the original record so we can record the reason in the banlist.
     * That's the only reason to do this.
     * Only synchronize to cut down on the I/O load.
     * Additional jobs can wait.
     * Although could this clog up the job queue runners? Yes.
     * So we also stagger these jobs.
     *
     * @param peer the router to ban
     * @param reason the text recorded in the banlist as the reason for the ban
     * @param reasonCode the blocklisted IP string stored alongside the reason
     * @param duration positive to ban for expireInterval() ms, 0 or less to ban
     *                 forever
     */
    private void banlistRouter( Hash peer, String reason, String reasonCode, long duration) {
        if (duration > 0) {
            if (_banLogger != null) _banLogger.logBan(peer, _context, reason, expireInterval());
            _context.banlist().banlistRouter(peer, reason, reasonCode, null, System.currentTimeMillis() + expireInterval());
        } else {
            if (_banLogger != null) _banLogger.logBanForever(peer, _context, reason);
            _context.banlist().banlistRouterForever(peer, reason, reasonCode);
        }
    }

    /**
     * <p>Bans a router and its addresses for a duration.
     *
     * @param peer the router hash
     * @param ips the offending addresses
     * @param duration how long the ban lasts
     */
    private synchronized void banlistRouter(Hash peer, List<byte[]> ips, long duration) {
        // This only checks one file for now, pick the best one
        File blFile = null; // user specified
        String file = _context.getProperty(PROP_BLOCKLIST_FILE);
        if (file != null) {
            blFile = new File(file);
            if (!blFile.isAbsolute()) {blFile = new File(_context.getConfigDir(), file);}
            if (!blFile.exists()) {blFile = null;}
        }
        if (blFile == null) {blFile = new File(_context.getBaseDir(), BLOCKLIST_FILE_DEFAULT);}  // install dir

        if ((!blFile.exists()) || blFile.length() <= 0) {
            // just ban it and be done
            if (_log.shouldWarn()) {
                _log.warn("Banning [" + peer.toShortBase64() + "] for duration of session -> Blocklist entry");
            }
            banlistRouter(peer, "Banned", "Banned", expireInterval());
            return;
        }

        // Look through the file for each address to find which one was the cause
        for (Iterator<byte[]> iter = ips.iterator(); iter.hasNext();) {
            byte[] ip = iter.next();
            int ipint = toInt(ip);
            String sip = Addresses.toString(ip);
            try (BufferedReader br = new BufferedReader(new InputStreamReader(new BufferedInputStream(new FileInputStream(blFile)), StandardCharsets.UTF_8))) {
                String buf = null;
                // Assume the file is unsorted, so go through the whole thing
                while ((buf = br.readLine()) != null) {
                    Entry e = parse(buf, false);
                    if (e == null || e.peer != null) {continue;}
                    if (match(ipint, toEntry(e.ip1, e.ip2))) {
                        String reason = "" + _x("Blocklist") + ": " + sip;
                        if (_log.shouldWarn()) {
                            _log.warn("Banning [" + peer.toShortBase64() + "] for duration of session -> Blocklist entry");
                        }
                        banlistRouter(peer, reason, buf, expireInterval());
                        return;
                    }
                }
            } catch (IOException ioe) {
                if (_log.shouldWarn())
                    _log.warn("Scanning blocklist file failed -> Keeping ban already set" +
                              " * File: " + blFile + Log.errorWords(ioe));
            }
        }
        // We already banlisted in banlist(peer), that's good enough
    }

    /**
     * <p>Single IPs blocked until restart. Unsorted.
     * <p>
     * Public for console only, not a public API
     * As of 0.9.57, will not contain IPs permanently banned,
     * except for ones banned permanently after being added to the transient list.
     *
     * @return a copy, unsorted
     * @since 0.9.48
     */
    public List<Integer> getTransientIPv4Blocks() {
        synchronized(_singleIPBlocklist) {
            return new ArrayList<>(_singleIPBlocklist.keySet());
        }
    }

    /**
     * <p>Single IPs blocked until restart. Unsorted.
     * <p>
     * Public for console only, not a public API.
     *
     * @return a copy, unsorted
     * @since 0.9.48
     */
    public List<BigInteger> getTransientIPv6Blocks() {
        if (!_haveIPv6) {return Collections.<BigInteger>emptyList();}
        if (_singleIPv6Blocklist != null) {
            synchronized(_singleIPv6Blocklist) {return new ArrayList<>(_singleIPv6Blocklist.keySet());}
        }
        return Collections.<BigInteger>emptyList();
    }

    /**
     * <p>IP ranges blocked until restart. Sorted, but as signed longs, so 128-255 are first
     * <p>
     * Public for console only, not a public API.
     *
     * @param max maximum entries to return
     * @return a copy, sorted
     * @since 0.9.48
     */
    public synchronized long[] getPermanentBlocks(int max) {
        Ranges blocks = _blocklist;
        int size = blocks._size;
        long[] rv;
        if (size <= max) {
            rv = new long[size];
            System.arraycopy(blocks._data, 0, rv, 0, size);
        } else {
            // skip ahead to the positive entries
            int i = 0;
            for (; i < size; i++) {
                int from = Blocklist.getFrom(blocks._data[i]);
                if (from >= 0) {break;}
            }
            int sz = Math.min(size - i, max);
            rv = new long[sz];
            System.arraycopy(blocks._data, i, rv, 0, sz);
        }
        return rv;
    }

    /**
     * <p>Get the size of the permanent blocklist.
     * Public for console only, not a public API.
     *
     * @return the number of entries in the permanent blocklist
     * @since 0.9.48
     */
    public synchronized int getBlocklistSize() {return _blocklist._size;}

    /**
     * <p>Mark a string for extraction by xgettext and translation.
     * Use this only in static initializers. It does not translate!
     *
     * @param s the literal to record for translation
     * @return the string unchanged; marking it is what lets xgettext find it
     */
    private static final String _x(String s) {return s;}

}
