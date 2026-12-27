package net.i2p.router;

import java.io.BufferedReader;
import java.io.BufferedInputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;

import java.io.IOException;
import java.io.InputStreamReader;
import java.io.OutputStreamWriter;
import java.io.PrintWriter;
import java.nio.charset.StandardCharsets;
import java.text.DateFormat;
import java.text.SimpleDateFormat;
import java.util.Arrays;
import java.util.Date;

import java.util.Locale;

import java.util.TimeZone;

import java.util.concurrent.atomic.AtomicInteger;
import java.util.regex.Pattern;
import net.i2p.I2PAppContext;
import net.i2p.data.Hash;
import net.i2p.data.router.RouterInfo;
import net.i2p.router.JobImpl;
import net.i2p.router.networkdb.kademlia.KademliaNetworkDatabaseFacade;
import net.i2p.router.transport.TransportImpl;

import net.i2p.util.Addresses;
import net.i2p.util.Log;

/**
 * <p>Dedicated logger for all ban events.
 * Writes to sessionbans.txt in the router's data directory.
 * <p>
 * This allows analysis of ban patterns without parsing {@code router.log}.
 *
 * @since 0.9.68
 */
public class BanLogger {
    /** <p>The router context. */
    private RouterContext _context;
    /** <p>Logger for the ban messages. */
    private Log _log;
    /** <p>File the ban records are written to. */
    private File _logFile;
    /** <p>Per-thread formatter for the record dates. */
    private final ThreadLocal<DateFormat> _dateFormat = new ThreadLocal<DateFormat>() {
        @Override
        protected DateFormat initialValue() {
            SimpleDateFormat fmt = new SimpleDateFormat("yyyy-MM-dd'T'HH:mm:ss.SSS'Z'", Locale.US);
            fmt.setTimeZone(TimeZone.getTimeZone("UTC"));
            return fmt;
        }
    };
    /** <p>Bans recorded by this instance. */
    private AtomicInteger _banCount;
    /** <p>When this instance started recording. */
    private long _startTime;
    /**
     * <p>Lock for the log writer. Static, like the writer, the initialization flag
     * and the singleton it guards - an instance lock let two BanLogger instances
     * initialize at once, and left shutdown() locking a throwaway monitor whenever
     * no instance had won the initialization yet.
     */
    private static final Object WRITE_LOCK = new Object();
    /** <p>The single instance of the logger, published once its writer is open. */
    private static volatile BanLogger self;

    /** <p>Directory holding the ban logs. */
    private static final String LOG_DIR = "sessionbans";
    /** <p>Name of the current ban log file. */
    private static final String LOG_FILENAME = "sessionbans.txt";
    /** <p>Prefix of the archived ban log names. */
    private static final String ARCHIVE_PREFIX = "sessionbans-";
    /** <p>Config key for the archive count kept. */
    private static final String PROP_MAX_ARCHIVES = "router.banlogger.maxArchives";
    /** <p>Splits a ban record on the pipe separators. */
    private static final Pattern PIPE_SPLIT = Pattern.compile("\\s*\\|\\s*");
    /** <p>Archives kept by default. */
    private static final int DEFAULT_MAX_ARCHIVES = 10;
    /** <p>Writer for the current ban log file. */
    private static volatile PrintWriter writer;
    /** <p>True once the log file was opened. */
    private static volatile boolean initialized = false;
    /** <p>True once the old global log was archived. */
    private static volatile boolean globalArchiveDone = false;
    /** <p>True once the file header was written. */
    private static volatile boolean headerWritten = false;

    /**
     * <p>The ban log file this router writes: <code>sessionbans/sessionbans.txt</code>
     * under the log directory. Public so that the console's ban page reads the one
     * path the logger writes, instead of rebuilding it from its own idea of where
     * the ban logs live.
     *
     * @param context the context whose log directory holds the ban logs
     * @return the path of the current ban log, whether or not it exists yet
     * @since 0.9.72+
     */
    public static File banLogFile(I2PAppContext context) {
        return new File(new File(context.getLogDir(), LOG_DIR), LOG_FILENAME);
    }

    /** <p>No-arg constructor for deferred initialization. */
    public BanLogger() {
        _banCount = new AtomicInteger();
    }

    /**
     * <p>Constructor with context for immediate initialization.
     *
     * @param context the router context
     */
    public BanLogger(RouterContext context) {
        _banCount = new AtomicInteger();
        initialize(context);
    }

    /**
     * <p>Initialize the logger. Safe to call multiple times.
     *
     * @param context the router context
     */
    public void initialize(RouterContext context) {
        if (context == null) {return;}
        if (initialized) {return;}
        synchronized (WRITE_LOCK) {
            if (initialized) {return;}
            _context = context;
            _log = context.logManager().getLog(BanLogger.class);
            File dataDir = context.getLogDir();
            File logDir = new File(dataDir, LOG_DIR);
            if (!logDir.exists() && !logDir.mkdirs()) {
                if (_log.shouldLog(Log.WARN))
                    _log.warn("Failed to create ban log directory: " + logDir);
                return;
            }
            _logFile = new File(logDir, LOG_FILENAME);
            _startTime = System.currentTimeMillis();
            if (!globalArchiveDone) {
                archiveExisting();
                globalArchiveDone = true;
            }
            openWriter();
            if (!headerWritten) {
                logStartTime();
                headerWritten = true;
            }
            initialized = true;
            self = this;
        }
    }

    /**
     * <p>Check if an IP already has an active ban in sessionbans.txt.
     *
     * @param ip the address to search for, without a port; null is never banned
     * @return true if a hash-less ban line for this IP has not expired yet
     */
    private boolean hasActiveBan(String ip) {
        if (_logFile == null || !_logFile.exists() || ip == null) {
            return false;
        }
        long now = System.currentTimeMillis();
        try (BufferedReader reader = new BufferedReader(new InputStreamReader(new BufferedInputStream(new FileInputStream(_logFile)), StandardCharsets.UTF_8))) {
            String line;
            while ((line = reader.readLine()) != null) {
                if (line.startsWith("#")) continue;
                String[] parts = PIPE_SPLIT.split(line);
                if (parts.length >= 5) {
                    String hash = parts[1].trim();
                    String loggedIP = parts[2].trim();
                    String durationStr = parts[4].trim();
                    if ("UNKNOWN".equals(hash) && ip.equals(loggedIP)) {
                        long expires = parseDuration(durationStr, now);
                        if (expires > now) {
                            return true;
                        }
                    }
                }
            }
        } catch (IOException e) {
            if (_log.shouldWarn())
                _log.warn("Reading ban log failed -> Treating address as not banned" +
                          " * Address: " + ip + Log.errorWords(e));
        }
        return false;
    }

    /**
     * <p>Check if the logger is initialized.
     *
     * @return true if initialized
     */
    public static boolean isInitialized() {
        return initialized;
    }

    /**
     * <p>The singleton instance of BanLogger.
     * May return null if not initialized yet.
     *
     * @return the singleton instance, or null if not initialized
     */
    public static BanLogger getInstance() {
        return initialized ? self : null;
    }

    /**
     * <p>The ban logger to record a ban with, created and initialized once per router.
     * <p>Not {@code new BanLogger()} followed by {@code initialize()}: the
     * initialization flag, the file writer and the singleton are static, so only
     * the instance that wins the first initialization gets a context and a log
     * file. Every later instance returns from {@code initialize()} with neither,
     * and the records it writes lose the country, the reverse name and the
     * deferred RouterInfo fetch that would have filled them in - and the guard
     * that drops a record for a peer already banlisted, which needs the context.
     * Twenty-seven subsystems built their own, and one NTCP state class never
     * called {@code initialize()} at all, so which records came out whole, and
     * whether a repeat of the same ban was written a second time, depended on the
     * order the constructors happened to run in. Measured on a live router: 9,701
     * of 31,723 records in 2h22m repeat a hash already recorded, 200 of them one
     * peer.
     * <p>If initialization fails (no log directory), the failed instance is
     * returned and the next call tries again, so a transient failure does not
     * disable ban logging for the run.
     *
     * @param context the context whose log directory holds the ban logs, non-null
     * @return the one logger, never null
     * @since 0.9.72+
     */
    public static BanLogger get(RouterContext context) {
        BanLogger rv = self;
        if (rv == null) {
            synchronized (INIT_LOCK) {
                rv = self;
                if (rv == null) {
                    rv = new BanLogger();
                    rv.initialize(context);
                    // initialize() publishes the instance only when it opened the
                    // writer; if another thread won the race, record through it.
                    BanLogger winner = self;
                    if (winner != null) {rv = winner;}
                }
            }
        }
        return rv;
    }

    /** <p>Guard for creating the one BanLogger instance. */
    private static final Object INIT_LOCK = new Object();

    /**
     * <p>Archive an existing log file from a previous session.
     * Called during initialization before opening a new writer.
     */
    private void archiveExisting() {
        if (!_logFile.exists()) {return;}
        long mtime = _logFile.lastModified();
        if (mtime <= 0) {mtime = System.currentTimeMillis();}
        String timestamp = _dateFormat.get().format(new Date(mtime));
        String safeTimestamp = timestamp.replace(':', '-').replace('T', '_');
        String archiveName = ARCHIVE_PREFIX + safeTimestamp + ".txt";
        File archiveFile = new File(_logFile.getParentFile(), archiveName);
        if (_logFile.renameTo(archiveFile)) {
            cleanupOldArchives();
            if (_log != null && _log.shouldLog(Log.INFO))
                _log.info("Archived previous ban log: " + archiveFile.getName());
        } else {
            if (_log != null && _log.shouldLog(Log.WARN))
                _log.warn("Failed to archive previous ban log");
        }
    }

    /**
     * <p>Archive the current log when closing.
     * Uses the router start time to timestamp the archive.
     */
    public void archiveIfNeeded() {
        if (!_logFile.exists()) {return;}
        if (_banCount.get() <= 0) {return;}
        String timestamp = _dateFormat.get().format(new Date(_startTime));
        String safeTimestamp = timestamp.replace(':', '-').replace('T', '_');
        String archiveName = ARCHIVE_PREFIX + safeTimestamp + ".txt";
        File archiveFile = new File(_logFile.getParentFile(), archiveName);
        if (_logFile.renameTo(archiveFile)) {
            _banCount.set(0);
            cleanupOldArchives();
            if (_log != null && _log.shouldLog(Log.INFO))
                _log.info("Archived ban log: " + archiveFile.getName());
        } else {
            if (_log != null && _log.shouldLog(Log.WARN))
                _log.warn("Failed to archive ban log");
        }
    }

    /**
     * <p>Clean up old archives, keeping only the configured maximum.
     */
    private void cleanupOldArchives() {
        if (_context == null || _logFile == null) {return;}
        File logDir = _logFile.getParentFile();
        if (logDir == null) {return;}

        int maxArchives = DEFAULT_MAX_ARCHIVES;
        try {
            String prop = _context.getProperty(PROP_MAX_ARCHIVES);
            if (prop != null) {
                maxArchives = Integer.parseInt(prop);
                if (maxArchives < 0) {maxArchives = DEFAULT_MAX_ARCHIVES;}
            }
        } catch (NumberFormatException e) {
            maxArchives = DEFAULT_MAX_ARCHIVES;
        }

        File[] archives = logDir.listFiles((dir, name) -> name.startsWith(ARCHIVE_PREFIX) && name.endsWith(".txt"));
        if (archives == null || archives.length <= maxArchives) {return;}

        Arrays.sort(archives, (a, b) -> Long.compare(b.lastModified(), a.lastModified()));

        StringBuilder sb = new StringBuilder();
        for (int i = maxArchives; i < archives.length; i++) {
            if (!archives[i].delete()) {
                if (_log != null && _log.shouldLog(Log.WARN)) {
                    sb.setLength(0);
                    _log.warn(sb.append("Failed to delete old ban log archive: ").append(archives[i].getName()).toString());
                }
            } else {
                if (_log != null && _log.shouldLog(Log.DEBUG)) {
                    sb.setLength(0);
                    _log.debug(sb.append("Deleted old ban log archive: ").append(archives[i].getName()).toString());
                }
            }
        }
    }

    /**
     * <p>Log the router start time.
     */
    private void logStartTime() {
        if (writer == null) {return;}
        writer.println();
        writer.println("############################################################");
        writer.println("# Router started: " + _dateFormat.get().format(new Date(_startTime)));
        writer.println("############################################################");
        writer.println();
        writer.println("# Ban event log");
        writer.println("# Format: TIMESTAMP | HASH | IP:PORT | REASON | DURATION | CAPS | VERSION | COUNTRY | HOST");
        writer.println("# TIMESTAMP: ISO 8601 UTC");
        writer.println("# HASH: Router hash (base64) or UNKNOWN");
        writer.println("# IP:PORT: IP address and port or UNKNOWN");
        writer.println("# REASON: Reason for ban");
        writer.println("# DURATION: Duration (e.g., 8h, 24h, FOREVER)");
        writer.println("# CAPS: Router capabilities (optional, may be empty)");
        writer.println("# VERSION: Router version string (optional, may be empty)");
        writer.println("# COUNTRY: GeoIP country code (optional, may be empty)");
        writer.println("# HOST: Hostname or ASN org name (optional, may be empty)");
        writer.println();
    }

    /**
     * <p>Initialize the log file writer.
     */
    private void openWriter() {
        synchronized (WRITE_LOCK) {
            try {
                writer = new PrintWriter(new OutputStreamWriter(new FileOutputStream(_logFile, true), StandardCharsets.UTF_8), true);
            } catch (IOException e) {
                if (_log != null && _log.shouldWarn())
                    _log.warn("Opening ban log file failed -> Bans are not logged" +
                              " * File: " + _logFile + Log.errorWords(e));
            }
        }
    }

    /**
     * <p>Log a ban by hash with IP address.
     *
     * @param hash Router hash (may be null)
     * @param ip IP address with port (format: "1.2.3.4:5678" or "ipv6:port")
     * @param reason Reason for the ban
     * @param durationMs Ban duration in milliseconds, or 0 for permanent
     */
    public void logBan(Hash hash, String ip, String reason, long durationMs) {
        String hashStr = hash != null ? hash.toBase64() : "UNKNOWN";
        String durationStr = formatDuration(durationMs);
        String caps = hash != null ? getCaps(hash) : "";
        String version = hash != null ? getVersion(hash) : "";
        writeLog(hashStr, ip, reason, durationStr, caps, version, getCountry(ip), getHost(ip));
        if (hash != null && (caps.isEmpty() || version.isEmpty() || "UNKNOWN".equals(ip)) &&
            _context != null && !_context.banlist().isBanlisted(hash)) {
            fetchRouterInfo(hash, reason, durationMs);
        }
    }

    /**
     * <p>Log a ban with {@link RouterInfo} for direct caps extraction.
     * Prefer this when the RouterInfo is available at the callsite,
     * to avoid a NetDB lookup that may fail if the RI was never stored.
     * <p>When the caller has no address, the record takes it from the RouterInfo
     * it supplied - see {@link #resolveIP(String, RouterInfo)}.
     *
     * @param hash Router hash (may be null)
     * @param ip IP address with port (format: "1.2.3.4:5678" or "ipv6:port")
     * @param reason Reason for the ban
     * @param durationMs Ban duration in milliseconds, or 0 for permanent
     * @param ri RouterInfo to extract capabilities from (may be null)
     * @since 0.9.70+
     */
    public void logBan(Hash hash, String ip, String reason, long durationMs, RouterInfo ri) {
        String hashStr = hash != null ? hash.toBase64() : "UNKNOWN";
        String durationStr = formatDuration(durationMs);
        String caps = "";
        String version = "";
        if (ri != null) {
            caps = ri.getCapabilities();
            if (caps == null) caps = "";
            version = ri.getVersion();
            if (version == null) version = "";
        } else if (hash != null) {
            caps = getCaps(hash);
            version = getVersion(hash);
        }
        String addr = resolveIP(ip, ri);
        writeLog(hashStr, addr, reason, durationStr, caps, version, getCountry(addr), getHost(addr));
        if (ri == null && hash != null && "UNKNOWN".equals(addr) &&
            _context != null && !_context.banlist().isBanlisted(hash)) {
            // No RouterInfo and no address: the same follow-up the hash-only
            // entry points schedule, so the record is not left without one.
            fetchRouterInfo(hash, reason, durationMs);
        }
    }

/**
 * <p>Log a ban by IP only (ignores hash).
 *
 * @param ip IP address with port (format: "1.2.3.4:5678" or "ipv6:port")
 * @param reason Reason for the ban
 * @param durationMs Ban duration in milliseconds, or 0 for permanent
 */
    public void logBan(String ip, String reason, long durationMs) {
        logBan(null, ip, reason, durationMs);
    }

    /**
     * <p>Log a ban by IP only (no router hash available).
     * Uses "UNKNOWN" for the hash column.
     *
     * @param ip IP address with port (format: "1.2.3.4:5678" or "ipv6:port")
     * @param reason Reason for the ban
     * @param durationMs Ban duration in milliseconds, or 0 for permanent
     */
    public void logBanIPOnly(String ip, String reason, long durationMs) {
        String durationStr = formatDuration(durationMs);
        writeLog("UNKNOWN", ip, reason, durationStr, "", "", getCountry(ip), getHost(ip));
    }

    /**
     * <p>Log a permanent ban (forever).
     *
     * @param hash Router hash (may be null)
     * @param ip IP address with port (format: "1.2.3.4:5678" or "ipv6:port")
     * @param reason Reason for the ban
     */
    public void logBanForever(Hash hash, String ip, String reason) {
        String hashStr = hash != null ? hash.toBase64() : "UNKNOWN";
        String caps = hash != null ? getCaps(hash) : "";
        String version = hash != null ? getVersion(hash) : "";
        writeLog(hashStr, ip, reason, "FOREVER", caps, version, getCountry(ip), getHost(ip));
        if (hash != null && (caps.isEmpty() || version.isEmpty() || "UNKNOWN".equals(ip)) &&
            _context != null && !_context.banlist().isBanlisted(hash)) {
            fetchRouterInfo(hash, reason, 0L);
        }
    }

    /**
     * <p>Log a permanent ban with RouterInfo for direct caps extraction.
     *
     * @param hash Router hash (may be null)
     * @param ip IP address with port (format: "1.2.3.4:5678" or "ipv6:port")
     * @param reason Reason for the ban
     * @param ri RouterInfo to extract capabilities from (may be null)
     * @since 0.9.70+
     */
    public void logBanForever(Hash hash, String ip, String reason, RouterInfo ri) {
        String hashStr = hash != null ? hash.toBase64() : "UNKNOWN";
        String caps = "";
        String version = "";
        if (ri != null) {
            caps = ri.getCapabilities();
            if (caps == null) caps = "";
            version = ri.getVersion();
            if (version == null) version = "";
        } else if (hash != null) {
            caps = getCaps(hash);
            version = getVersion(hash);
        }
        String addr = resolveIP(ip, ri);
        writeLog(hashStr, addr, reason, "FOREVER", caps, version, getCountry(addr), getHost(addr));
        if (ri == null && hash != null && "UNKNOWN".equals(addr) &&
            _context != null && !_context.banlist().isBanlisted(hash)) {
            fetchRouterInfo(hash, reason, 0L);
        }
    }

    /**
     * <p>Log a permanent ban by IP only.
     *
     * @param ip IP address with port (format: "1.2.3.4:5678" or "ipv6:port")
     * @param reason Reason for the ban
     */
    public void logBanForever(String ip, String reason) {
        logBanForever(null, ip, reason);
    }

    /**
     * <p>Log a ban by hash with {@link RouterContext} (IP will be looked up from banlist).
     *
     * @param hash Router hash (may be null)
     * @param context Router context for IP lookup
     * @param reason Reason for the ban
     * @param durationMs Ban duration in milliseconds, or 0 for permanent
     */
    public void logBan(Hash hash, RouterContext context, String reason, long durationMs) {
        String ip = getIPFromContext(hash, context);
        logBan(hash, ip, reason, durationMs);
    }

    /**
     * <p>Log a permanent ban with RouterContext.
     *
     * @param hash Router hash (may be null)
     * @param context Router context for IP lookup
     * @param reason Reason for the ban
     */
    public void logBanForever(Hash hash, RouterContext context, String reason) {
        String ip = getIPFromContext(hash, context);
        logBanForever(hash, ip, reason);
    }

    /**
     * <p>Capabilities string from RouterInfo for the given hash.
     *
     * @param hash the router to look up in the local NetDb, null yields an empty string
     * @return caps string or empty string
     */
    private String getCaps(Hash hash) {
        if (hash == null || _context == null) return "";
        try {
            RouterInfo ri = _context.netDb().lookupRouterInfoLocally(hash);
            if (ri != null) {
                String caps = ri.getCapabilities();
                return caps != null ? caps : "";
            }
        } catch (Exception e) { /* ignore */ }
        return "";
    }

    /**
     * <p>Version string from RouterInfo for the given hash.
     *
     * @param hash the router whose version is looked up in the local NetDb, null yields an
     *             empty string
     * @return version string or empty string
     */
    private String getVersion(Hash hash) {
        if (hash == null || _context == null) return "";
        try {
            RouterInfo ri = _context.netDb().lookupRouterInfoLocally(hash);
            if (ri != null) {
                String version = ri.getVersion();
                return version != null ? version : "";
            }
        } catch (Exception e) { /* ignore */ }
        return "";
    }

    /**
     * <p>Extract the bare IP (strip port) from an "ip:port" or "[ipv6]:port" string.
     * <p>Only one colon is ever a port separator. An IPv6 host carries colons of its
     * own, and this router brackets one whenever a port follows it - see
     * {@link TransportImpl#formatIPPort} - so an unbracketed address with more than
     * one colon has no port on it, and cutting at the last colon took a group off
     * the address itself: "2001:db8::1" became "2001:db8:", which no lookup
     * resolves, and the country and host columns went blank for every row naming a
     * peer that way.
     *
     * @param ipPort the address and port as stored in the ban log
     * @return the address without its port, or null for null, empty or "UNKNOWN" input
     */
    static String stripPort(String ipPort) {
        if (ipPort == null || ipPort.isEmpty() || "UNKNOWN".equals(ipPort))
            return null;
        if (ipPort.startsWith("[")) {
            int end = ipPort.indexOf(']');
            if (end > 0)
                return ipPort.substring(1, end);
        } else {
            int colon = ipPort.lastIndexOf(':');
            // one colon only - two or more means an unbracketed IPv6 address, whose
            // last group is part of the address and not a port
            if (colon > 0 && colon == ipPort.indexOf(':')) {
                String bare = ipPort.substring(0, colon);
                if (Addresses.isIPAddress(bare)) {return bare;}
            }
        }
        return ipPort;
    }

    /**
     * <p>Country code from IP using GeoIP.
     *
     * @param ipPort the banned address with port; the port is stripped before the lookup
     * @return country code or empty string
     */
    private String getCountry(String ipPort) {
        if (_context == null)
            return "";
        String ip = stripPort(ipPort);
        if (ip == null)
            return "";
        try {
            String c = _context.commSystem().getCountry(ip);
            return c != null ? c : "";
        } catch (Exception e) {
            return "";
        }
    }

    /**
     * <p>Hostname or ASN org name from IP using the local ASN database.
     * Non-blocking — uses cached results or fast local MMDB lookup.
     *
     * @param ipPort the banned address with port; the port is stripped before the lookup
     * @return hostname/ASN or empty string
     */
    private String getHost(String ipPort) {
        if (_context == null)
            return "";
        String ip = stripPort(ipPort);
        if (ip == null)
            return "";
        try {
            String h = _context.commSystem().getLocalHostName(ip);
            return (h != null && !h.equals(ip)) ? h : "";
        } catch (Exception e) {
            return "";
        }
    }

    /**
     * <p>IP address from banlist for the given hash.
     *
     * @param hash the router to look up, null yields "UNKNOWN"
     * @param context the context whose NetDb is searched, unused when the hash is null
     * @return the router's address with port, or "UNKNOWN" if the hash is null or the router is
     *         not cached locally
     */
    private String getIPFromContext(Hash hash, RouterContext context) {
        if (hash == null) {return "UNKNOWN";}
        try {
            RouterInfo ri = context.netDb().lookupRouterInfoLocally(hash);
            if (ri != null) {
                String ipPort = TransportImpl.getRouterIPPort(ri);
                if (!"UNKNOWN".equals(ipPort)) {
                    return ipPort;
                }
            }
        } catch (Exception e) {
            // Ignore lookup errors
        }
        return "UNKNOWN";
    }

    /**
     * <p>The address to record for a ban, preferring what the caller knew.
     * <p>Handing over a RouterInfo without an address is the common shape - the
     * transports and the netdb ban a router with its RouterInfo in scope and the
     * address they reached it on not - and those calls then wrote the literal
     * UNKNOWN while the address sat in the object they were given. The record
     * loses its address column, the country and ASN columns stay blank because
     * there is nothing to look up, and the console shows a ban with no address
     * to inspect. Measured on a live router over one session: 12,550 of 37,200
     * records carried no address, and 12,335 of those came from a call holding
     * the RouterInfo. Reading it costs no lookup and no network.
     * <p>An address is only taken from the RouterInfo when it is a literal one -
     * see {@link TransportImpl#formatAnnouncedIPPort(RouterInfo)} for why a
     * host name a peer chose for itself is not put in this column.
     *
     * @param ipPort the address the caller knew, "UNKNOWN", empty or null when
     *               it did not
     * @param ri the RouterInfo the caller supplied, may be null
     * @return the address with its port, or "UNKNOWN" when neither source has one
     * @since 0.9.72+
     */
    static String resolveIP(String ipPort, RouterInfo ri) {
        if (hasAddress(ipPort)) {return ipPort;}
        if (ri != null) {
            String announced = TransportImpl.getRouterIPPort(ri);
            if (hasAddress(announced)) {return announced;}
        }
        return "UNKNOWN";
    }

    /**
     * <p>Whether an address column names an address rather than the placeholder.
     *
     * @param ipPort the address with port, possibly null or empty
     * @return true if there is an address to record and to look up
     * @since 0.9.72+
     */
    private static boolean hasAddress(String ipPort) {
        return ipPort != null && !ipPort.isEmpty() && !"UNKNOWN".equals(ipPort);
    }

    /**
     * <p>Schedule an async network lookup for a RouterInfo that was not locally
     * cached when the ban was logged. When the lookup completes, write a second
     * line to sessionbans.txt with the actual IP, caps, and version, then evict
     * the RouterInfo from the netdb (we only fetched it for logging).
     * <p>
     * This is a best-effort operation: silently keep the basic entry on failure.
     *
     * @param hash Router hash (non-null)
     * @param reason reason from the ban
     * @param durationMs ban length in milliseconds; zero or less logs it as FOREVER
     * @since 0.9.70+
     */
    private void fetchRouterInfo(Hash hash, String reason, long durationMs) {
        if (_context == null || hash == null) return;
        try {
            final KademliaNetworkDatabaseFacade facade = (KademliaNetworkDatabaseFacade) _context.netDb();
            facade.lookupRouterInfoRemote(hash,
                new JobImpl(_context) {
                    @Override
                    public void runJob() {
                        RouterInfo ri = _context.netDb().lookupRouterInfoLocally(hash);
                        if (ri == null) return;
                        String caps = ri.getCapabilities();
                        if (caps == null) caps = "";
                        String ver = ri.getVersion();
                        if (ver == null) ver = "";
                        String ip = TransportImpl.getRouterIPPort(ri);
                        String dur = formatDuration(durationMs);
                        String ts = _dateFormat.get().format(new Date());
                        String entry = String.format("%s | %s | %s | %s | %s | %s | %s | %s | %s",
                            ts, hash.toBase64(), ip, reason, dur,
                            caps, ver, getCountry(ip), getHost(ip));
                        synchronized (WRITE_LOCK) {
                            if (writer != null) {
                                writer.println(entry);
                                writer.flush();
                                _banCount.incrementAndGet();
                            }
                        }
                        facade.removeRouterInfo(hash);
                    }
                    @Override
                    public String getName() { return "BanLogger lookup"; }
                },
                new JobImpl(_context) {
                    @Override
                    public void runJob() { /* lookup failed */ }
                    @Override
                    public String getName() { return "BanLogger lookup timeout"; }
                },
                12L * 1000
            );
        } catch (ClassCastException e) {
            if (_log.shouldWarn())
                _log.warn("Cannot schedule ban log lookup -> NetDb is not a KademliaNetworkDatabaseFacade" +
                          Log.errorWords(e));
        }
    }

    /**
     * <p>Internal method to write the log entry.
     * Skips logging if this IP already has an active ban in sessionbans.txt,
     * or if this hash is already banlisted.
     *
     * @param hashStr the router's base64 hash, or "UNKNOWN" for an IP-only ban
     * @param ip the banned address with port, "UNKNOWN" when it is not known
     * @param reason the ban reason as shown in the console, collapsed onto one line
     * @param durationStr the ban duration already formatted, "FOREVER" for a permanent ban
     * @param caps the router's capabilities string, null or empty leaves the field blank
     * @param version the router's version string, null or empty leaves the field blank
     * @param country the two-letter country code of the IP, null or empty leaves it blank
     * @param host the hostname or ASN organisation of the IP, null or empty leaves it blank
     */
    private void writeLog(String hashStr, String ip, String reason, String durationStr,
                          String caps, String version, String country, String host) {
        // Collapse the reason onto one line for the plain text log file - see
        // Banlist.banCauseWords()
        if (reason != null) {
            reason = Banlist.banCauseWords(reason);
        }
        // Skip if this hash is already banlisted
        if (_context != null && !"UNKNOWN".equals(hashStr)) {
            try {
                Hash hash = new Hash();
                hash.fromBase64(hashStr);
                if (_context.banlist().isBanlisted(hash)) {
                    return;
                }
            } catch (Exception e) {
                // Ignore hash parsing errors
            }
        }
        // Skip if this IP already has an active ban in the file
        if ("UNKNOWN".equals(hashStr) && hasActiveBan(ip)) {
            return;
        }

        String timestamp = _dateFormat.get().format(new Date());
        String capsStr = (caps != null && !caps.isEmpty()) ? caps : "";
        String verStr = (version != null && !version.isEmpty()) ? version : "";
        String countryStr = (country != null && !country.isEmpty()) ? country : "";
        String hostStr = (host != null && !host.isEmpty()) ? host : "";
        String entry = String.format("%s | %s | %s | %s | %s | %s | %s | %s | %s",
                                     timestamp, hashStr, ip, reason, durationStr,
                                     capsStr, verStr, countryStr, hostStr);

        synchronized (WRITE_LOCK) {
            if (writer != null) {
                writer.println(entry);
                writer.flush();
                _banCount.incrementAndGet();
            }
        }

        if (_log != null && _log.shouldLog(Log.DEBUG))
            _log.debug("Ban logged: " + entry);
    }

    /**
     * <p>Format duration in milliseconds to human-readable string.
     *
     * @param durationMs the ban length in milliseconds, 0 or less means permanent
     * @return the length with a unit suffix of ms, m, h or d, or "FOREVER" for a permanent ban
     */
    private static String formatDuration(long durationMs) {
        if (durationMs <= 0) {
            return "FOREVER";
        }
        if (durationMs < 60 * 1000) {
            return durationMs + "ms";
        } else if (durationMs < 60 * 60 * 1000) {
            return (durationMs / (60 * 1000)) + "m";
        } else if (durationMs < 24 * 60 * 60 * 1000) {
            return (durationMs / (60 * 60 * 1000)) + "h";
        } else {
            return (durationMs / (24 * 60 * 60 * 1000)) + "d";
        }
    }

    /**
     * <p>Parse duration string to expiration timestamp.
     *
     * @param durationStr the duration as written in the log: "FOREVER", or a number with an
     *                    optional ms, m, h or d suffix; null or empty means already expired
     * @param now the current time in milliseconds, added to the parsed length
     * @return the expiry time in milliseconds, Long.MAX_VALUE for a permanent ban, or now when
     *         the string is empty or cannot be parsed
     */
    private static long parseDuration(String durationStr, long now) {
        if (durationStr == null || durationStr.isEmpty()) {
            return now;
        }
        durationStr = durationStr.trim().toUpperCase(Locale.US);
        if ("FOREVER".equals(durationStr)) {
            return Long.MAX_VALUE;
        }
        long multiplier = 1;
        if (durationStr.endsWith("D")) {
            multiplier = 24L * 60 * 60 * 1000;
            durationStr = durationStr.substring(0, durationStr.length() - 1);
        } else if (durationStr.endsWith("H")) {
            multiplier = 60L * 60 * 1000;
            durationStr = durationStr.substring(0, durationStr.length() - 1);
        } else if (durationStr.endsWith("M")) {
            multiplier = 60L * 1000;
            durationStr = durationStr.substring(0, durationStr.length() - 1);
        } else if (durationStr.endsWith("MS")) {
            durationStr = durationStr.substring(0, durationStr.length() - 2);
        }
        try {
            return now + (Long.parseLong(durationStr) * multiplier);
        } catch (NumberFormatException e) {
            return now;
        }
    }

    /**
     * <p>The log file path.
     *
     * @return the log file
     */
    public File getLogFile() {
        return _logFile;
    }

    /**
     * <p>Shutdown the ban logger — close the writer and release resources.
     * Safe to call multiple times.
     * @since 0.9.70+
     */
    public static void shutdown() {
        if (writer == null && !initialized)
            return;
        PrintWriter writerToClose;
        synchronized (WRITE_LOCK) {
            writerToClose = writer;
            writer = null;
        }
        if (writerToClose != null) {
            writerToClose.close();
        }
        initialized = false;
        self = null;
    }

    /**
     * <p>Flush the log writer.
     */
    public void flush() {
        synchronized (WRITE_LOCK) {
            if (writer != null) {
                writer.flush();
            }
        }
    }

    /**
     * <p>Close the log writer and archive if there are entries.
     */
    public void close() {
        synchronized (WRITE_LOCK) {
            if (writer != null) {
                writer.close();
                writer = null;
            }
        }
        archiveIfNeeded();
    }
}
