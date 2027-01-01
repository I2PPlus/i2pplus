package net.i2p.addressbook;

import java.io.BufferedInputStream;
import java.io.BufferedOutputStream;
import java.io.BufferedReader;
import java.io.BufferedWriter;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStreamReader;
import java.io.OutputStreamWriter;
import java.lang.reflect.Method;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.nio.file.StandardOpenOption;
import java.text.DateFormat;
import java.text.SimpleDateFormat;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.Date;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Properties;
import java.util.Set;
import java.util.concurrent.Callable;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.ThreadFactory;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.regex.Pattern;
import java.util.concurrent.atomic.AtomicInteger;
import net.i2p.I2PAppContext;
import net.i2p.client.I2PSession;
import net.i2p.client.naming.NamingService;
import net.i2p.client.streaming.I2PSocketManager;
import net.i2p.client.streaming.I2PSocketManagerFactory;
import net.i2p.crypto.EncType;
import net.i2p.data.DatabaseEntry;
import net.i2p.data.DataHelper;
import net.i2p.data.Destination;
import net.i2p.data.Hash;
import net.i2p.data.LeaseSet;
import net.i2p.data.PublicKey;
import net.i2p.router.Job;
import net.i2p.router.JobTiming;
import net.i2p.router.NetworkDatabaseFacade;
import net.i2p.router.networkdb.kademlia.KademliaNetworkDatabaseFacade;
import net.i2p.router.Router;
import net.i2p.router.RouterContext;
import net.i2p.router.tunnel.pool.TunnelPool;
import net.i2p.util.EepGet;
import net.i2p.util.EepHead;
import net.i2p.util.FileUtil;
import net.i2p.util.Log;
import net.i2p.util.PortMapper;
import net.i2p.util.ThreadNames;

/**
 * <p>Ping tester for address book entries.
 * Tests I2P destinations for reachability and stores results.
 *
 * @since 0.9.68+
 */
public class HostChecker {

    /** <p>Sorts ping results by timestamp, oldest first. */
    private static final Comparator<Map.Entry<String, PingResult>> PING_TIMESTAMP_COMPARATOR =
            Comparator.comparingLong((Map.Entry<String, PingResult> e) -> e.getValue().timestamp);

    /** <p>The app context. */
    private final I2PAppContext _context;
    /** <p>Logger for the host checks. */
    private final Log _log;
    /** <p>Naming service holding the hosts to check. */
    private final NamingService _namingService;
    /** <p>Executor running the ping cycles. */
    private final ScheduledExecutorService _scheduler;
    /** <p>Latest ping result by host name. */
    private final Map<String, PingResult> _pingResults;
    /** <p>Java time of the last hosts_check.txt write, 0 before the first one. */
    private volatile long _lastSaveMs;
    /** <p>Category assigned to each host. */
    private Map<String, String> _hostCategories;
    /** <p>True while the checker is running. */
    private final AtomicBoolean _running;
    /** <p>Whether the category list has been downloaded. */
    private final AtomicBoolean _categoriesDownloaded;
    /** <p>Whether the last category download succeeded. */
    private final AtomicBoolean _categoriesDownloadSuccessful;
    /** <p>True while a ping cycle is running. */
    private final AtomicBoolean _cycleInProgress;
    /** <p>File storing the ping results. */
    private final File _hostsCheckFile;
    /** <p>File storing the host categories. */
    private final File _categoriesFile;
    /** <p>File listing hosts never to ping. */
    private final File _blacklistFile;
    /** <p>File holding the checker's settings. */
    private final File _configFile;
    /** <p>Limits how many hosts ping at once. */
    private final DynamicSemaphore _pingSemaphore;
    /** <p>Shared socket manager for the pings. */
    private volatile I2PSocketManager _sharedPingSocketManager;
    /** <p>Hosts excluded from checking. */
    private Set<String> _blacklistedHosts;
    /** <p>Modification time of the blacklist file. */
    private volatile long _blacklistLastModified;
    /** <p>Modification time of the config file. */
    private volatile long _configLastModified;
    /** <p>The scheduled ping task, kept for cancellation. */
    private volatile ScheduledFuture<?> _pingTaskFuture;
    /** <p>Category download attempts so far. */
    private int _categoryRetryCount = 0;

    /** <p>Per-thread date format for the result display. */
    private static final ThreadLocal<DateFormat> _DATE_FORMAT = new ThreadLocal<DateFormat>() {
        @Override
        protected DateFormat initialValue() {
            return new SimpleDateFormat("EEE MMM dd HH:mm:ss z yyyy", Locale.US);
        }
    };

    /** <p>Default interval between ping cycles, four hours. */
    private static final long DEFAULT_PING_INTERVAL = 4 * 60 * 60 * 1000L; // 4 hours
    /** <p>Default timeout for one ping is 60 seconds. */
    private static final long DEFAULT_PING_TIMEOUT = 60 * 1000L; // 60 seconds
    /** <p>Default hosts pinged at once. */
    private static final int DEFAULT_MAX_CONCURRENT = 16;
    /**
     * <p>Whether the periodic check runs at all. A cycle contacts every destination
     * in the subscribed address book from the router's own destination, and the
     * HEAD fallback from the browsing destination of the proxy it is sent
     * through, so it is off until the operator asks for it. The console's "Run
     * HostChecker" button is unaffected - that is an explicit request.
     */
    private static final boolean DEFAULT_ENABLED = false;
    /** <p>Default proxy the HEAD fallback is sent through, the local eepProxy. */
    private static final String DEFAULT_PROXY_HOST = "127.0.0.1";
    /** <p>Default proxy port for the HEAD fallback, the local eepProxy. */
    private static final int DEFAULT_PROXY_PORT = 4444;
    /**
     * <p>Names probed in one cycle. A cycle is serialised by the concurrency
     * limit, and one silent host holds a slot for the ping timeout plus the HEAD
     * fallback, so an unbounded book makes a cycle outlive the interval between
     * cycles, and it also sets how many destinations the router reaches out to
     * on its own. At the default concurrency and timeouts this many names is 13
     * passes of 16, under a fifth of the default four hour interval even with
     * every host silent. A larger book is sampled across cycles rather than
     * truncated, because the names are shuffled first.
     */
    static final int MAX_HOSTS_PER_CYCLE = 200;
    /**
     * <p>Address book the checker probes: the router's own book, the one the
     * subscriptions feed. Naming services select it under different option
     * names, so both are set - <code>list</code> for the blockfile service and
     * <code>file</code> for the hosts-file service - and a service that merges
     * several books cannot widen the probe set to the operator's private or
     * master entries.
     */
    private static final String PROBE_BOOK = "hosts.txt";
    /**
     * <p>Cap on outbound tunnels for the shared ping session; pings are a
     * bonus check, each tunnel costs a network build.
     */
    private static final int MAX_SHARED_PING_TUNNELS = 4;
    /**
     * <p>Least to wait before a LeaseSet fetch that leaves the router, in ms.
     * A cycle runs up to the concurrency limit of these at once and each one is
     * a floodfill query, so the waits are spread at random to keep them off one
     * floodfill.
     */
    static final int MIN_FETCH_DELAY_MS = 2000;
    /** <p>Random extra added to {@link #MIN_FETCH_DELAY_MS}, in ms. */
    static final int FETCH_DELAY_JITTER_MS = 3000;
    /**
     * <p>How long a recorded result may wait for hosts_check.txt, in ms. The
     * writes that end a cycle and that stop the checker are forced, so a crash
     * loses at most this much of one cycle.
     */
    static final long SAVE_COOLDOWN_MS = 30 * 1000L;
    /** <p>A host confirmed up within this window stays up when its LeaseSet can't be fetched this cycle. */
    private static final long KEEP_UP_MS = 24 * 60 * 60 * 1000L;

    /** <p>Config key for the ping cycle interval. */
    private static final String PROP_PING_INTERVAL = "pingInterval";
    /** <p>Config key for the concurrent ping limit. */
    private static final String PROP_MAX_CONCURRENT = "maxConcurrentPings";
    /** <p>Config key for turning the periodic check on. */
    private static final String PROP_ENABLE = "enablePing";
    /** <p>Config key for the proxy the HEAD fallback is sent through. */
    private static final String PROP_PROXY_HOST = "proxy_host";
    /** <p>Config key for the port of that proxy. */
    private static final String PROP_PROXY_PORT = "proxy_port";

    /**
     * <p>Load configuration from addressbook/config.txt file
     * Reads pingInterval and maxConcurrent properties if present.
     */
    private void loadConfiguration() {
        if (!_configFile.exists()) {
            if (_log.shouldInfo()) {
                _log.info("No addressbook config.txt found -> Using default interval and concurrency values");
            }
            return;
        }

        parseConfigFile();
        _configLastModified = _configFile.lastModified();
    }

    /**
     * <p>Parse addressbook/config.txt and update the enable, interval, concurrency
     * and proxy fields. An invalid value leaves the current setting untouched.
     * The enable key is the exception: absent means off, so deleting the line
     * turns the periodic check off again.
     */
    private void parseConfigFile() {
        boolean enabled = DEFAULT_ENABLED;
        String proxyHost = _proxyHost;
        int proxyPort = _proxyPort;
        try (BufferedReader reader = new BufferedReader(new InputStreamReader(new BufferedInputStream(new FileInputStream(_configFile)), StandardCharsets.UTF_8))) {
            String line;
            while ((line = reader.readLine()) != null) {
                line = line.trim();
                if (line.isEmpty() || line.startsWith("#")) {
                    continue;
                }
                int equalsIndex = line.indexOf('=');
                if (equalsIndex > 0) {
                    String key = line.substring(0, equalsIndex).trim();
                    String value = line.substring(equalsIndex + 1).trim();

                    if (PROP_PING_INTERVAL.equals(key)) {
                        try {
                            String rawValue = value;
                            // ROOT: 'm' to 'M' is stable in every locale, but a locale-dependent
                            // fold here is a trap for whoever widens the suffix set later
                            boolean isMinutes = rawValue.toUpperCase(Locale.ROOT).endsWith("M");
                            if (isMinutes) {
                                rawValue = rawValue.substring(0, rawValue.length() - 1).trim();
                            }
                            long intervalValue = Long.parseLong(rawValue);
                            if (isMinutes) {
                                _pingInterval = intervalValue * 60 * 1000L;
                                if (_log.shouldInfo()) {
                                    _log.info("Loaded ping interval from config: " + value + " (" + intervalValue + " minutes)");
                                }
                            } else {
                                _pingInterval = intervalValue * 60 * 60 * 1000L;
                                if (_log.shouldInfo()) {
                                    _log.info("Loaded ping interval from config: " + value + (intervalValue > 1 ? " hours" : " hour"));
                                }
                            }
                        } catch (NumberFormatException e) {
                            if (_log.shouldWarn()) {
                                _log.warn("Invalid ping interval in config: " + value + ", using default " +
                                           (DEFAULT_PING_INTERVAL / (60 * 60 * 1000L)) + " hours");
                            }
                        }
                    } else if (PROP_MAX_CONCURRENT.equals(key)) {
                        try {
                            int concurrentValue = Integer.parseInt(value);
                            if (concurrentValue > 160) {
                                if (_log.shouldWarn())
                                    _log.warn("Configured concurrency " + concurrentValue + " is higher than permitted maximum -> Setting to 160");
                                concurrentValue = 160;
                            }
                            _maxConcurrent = concurrentValue;
                            if (_log.shouldInfo()) {
                                _log.info("Loaded max concurrent from config: " + _maxConcurrent);
                            }
                        } catch (NumberFormatException e) {
                            if (_log.shouldWarn()) {
                                _log.warn("Invalid max concurrent in config: " + value + ", using default " + DEFAULT_MAX_CONCURRENT);
                            }
                        }
                    } else if (PROP_ENABLE.equals(key)) {
                        enabled = parseEnabled(value);
                        if (_log.shouldInfo()) {
                            _log.info("Loaded the periodic host check setting from config: " + value);
                        }
                    } else if (PROP_PROXY_HOST.equals(key)) {
                        if (!value.isEmpty()) {
                            proxyHost = value;
                        }
                    } else if (PROP_PROXY_PORT.equals(key)) {
                        proxyPort = parseProxyPort(value, proxyPort);
                    }
                }
            }
            _enabled = enabled;
            _proxyHost = proxyHost;
            _proxyPort = proxyPort;
        } catch (IOException e) {
            if (_log.shouldWarn()) {
                _log.warn("Reading addressbook config.txt failed" + Log.errorWords(e));
            }
        }
    }

    /**
     * <p>Does this value turn the periodic host check on? Only an affirmative
     * does: anything else, a misspelling included, leaves it off, so a typo
     * cannot start a cycle of probes nobody asked for.
     *
     * @param value the raw value from addressbook/config.txt, already trimmed
     * @return true if the periodic check should run
     * @since 0.9.72+
     */
    static boolean parseEnabled(String value) {
        return "true".equalsIgnoreCase(value) || "yes".equalsIgnoreCase(value) || "1".equals(value);
    }

    /**
     * <p>Port of the proxy the HEAD fallback is sent through. A value that is not a
     * port a socket can be opened on is not used at all - an EepHead pointed at
     * port 0 or a negative port fails for every host in the book.
     *
     * @param value the raw value from addressbook/config.txt, already trimmed
     * @param current the port in effect, returned if the value is unusable
     * @return the port to use
     * @since 0.9.72+
     */
    static int parseProxyPort(String value, int current) {
        try {
            int port = Integer.parseInt(value);
            if (port < 1 || port > 65535) {return current;}
            return port;
        } catch (NumberFormatException e) {
            return current;
        }
    }

    /**
     * <p>The names one cycle probes out of the whole book. The list is shuffled
     * before it is cut, so a book larger than the limit is sampled over the
     * cycles instead of the same first names being probed every time.
     *
     * @param names the shuffled names from the address book
     * @param limit at most this many names per cycle
     * @return the names to probe, a prefix of the shuffled list
     * @since 0.9.72+
     */
    static List<String> probeSet(List<String> names, int limit) {
        int count = Math.max(0, Math.min(names.size(), limit));
        return names.subList(0, count);
    }

    /**
     * <p>Pure decision: how many of the hosts this cycle probed came back
     * reachable.
     * <p>The results map keeps every host the address book has ever checked - a
     * live install holds 2,619 of them - so counting reachability out of the
     * whole map made the cycle row report more reachable hosts than it probed:
     * one cycle of 182 probes reported 1,014 reachable, and a cycle cut short
     * by a restart reported 1,014 reachable out of 0 probes.
     *
     * @param results the recorded results, by hostname, not modified
     * @param probed the hostnames this cycle sent a probe to
     * @return how many of those probes found the host reachable; a probed host
     *         with no recorded result counts as unreachable, not as a success
     * @since 0.9.72+
     */
    static int countReachable(Map<String, PingResult> results, Set<String> probed) {
        int rv = 0;
        for (String hostname : probed) {
            PingResult result = results.get(hostname);
            if (result != null && result.reachable) {rv++;}
        }
        return rv;
    }

    /**
     * <p>Re-read addressbook/config.txt when it changed and apply the new values
     * live. A new interval reschedules the cycle task (next cycle only); a new
     * concurrency limit takes effect in the in-progress cycle immediately.
     * Turning the check on schedules the cycle from now on, and turning it off
     * cancels the schedule - a cycle already running finishes, since it is
     * bounded by {@link #MAX_HOSTS_PER_CYCLE}.
     */
    private void refreshConfiguration() {
        if (!_configFile.exists()) {
            return;
        }
        long lastModified = _configFile.lastModified();
        if (lastModified == _configLastModified) {
            return;
        }
        long oldInterval = _pingInterval;
        int oldMaxConcurrent = _maxConcurrent;
        boolean wasEnabled = _enabled;
        parseConfigFile();
        _configLastModified = lastModified;
        if (_enabled != wasEnabled) {
            if (_enabled) {
                if (_log.shouldInfo())
                    _log.info("Periodic host check enabled -> Starting the cycle");
                schedulePingTask();
            } else {
                if (_log.shouldInfo())
                    _log.info("Periodic host check disabled -> Cancelling the cycle");
                cancelPingTask();
            }
        }
        // Skip rescheduling until the initial cycle schedule exists; the
        // initial schedule picks up the new interval anyway.
        if (_pingInterval != oldInterval && _pingTaskFuture != null) {
            reschedulePingTask();
        }
        if (_maxConcurrent != oldMaxConcurrent) {
            _pingSemaphore.setMaxPermits(_maxConcurrent);
            if (_log.shouldInfo()) {
                _log.info("Applied new max concurrent from config: " + _maxConcurrent);
            }
        }
    }

    /**
     * <p>Cancel the current cycle schedule and restart it with the current
     * interval. A cycle already in progress keeps running; the single-flight
     * guard skips the next scheduled run if it would overlap.
     */
    private void reschedulePingTask() {
        if (_pingTaskFuture != null) {
            _pingTaskFuture.cancel(false);
        }
        _pingTaskFuture = _scheduler.scheduleAtFixedRate(new PingTask(), _pingInterval, _pingInterval, TimeUnit.MILLISECONDS);
        if (_log.shouldInfo()) {
            _log.info("Rescheduled the HostChecker cycle with a " + DataHelper.formatDuration(_pingInterval) + " interval");
        }
    }

    /** <p>Wait after startup before the first ping cycle. */
    private static final long STARTUP_DELAY_MS = 60 * 1000L; // 1 minute

    /** <p>Wait before downloading the category list. */
    private static final long CATEGORY_DOWNLOAD_DELAY_MS = 90 * 1000L; // 90 seconds

    /** <p>Connect timeout for the category download. */
    private static final int CATEGORY_CONNECT_TIMEOUT = 60 * 1000; // 1 minute
    /** <p>Inactivity timeout for the category download. */
    private static final int CATEGORY_INACTIVITY_TIMEOUT = 60 * 1000; // 1 minute
    /** <p>Total timeout for the category download. */
    private static final int CATEGORY_TOTAL_TIMEOUT = 120 * 1000; // 2 minutes

    /** <p>Wait before retrying a failed category download. */
    private static final long CATEGORY_RETRY_INTERVAL = 10 * 60 * 1000L; // 10 minutes
    /** <p>Splits a category line on commas. */
    private static final Pattern COMMA_SPLIT = Pattern.compile(",");

    /** <p>Limit on one ping cycle before it is cancelled. */
    private static final long PING_TASK_TIMEOUT = 5 * 60 * 1000L; // 5 minutes

    /** <p>Ping cycle interval in effect right now. */
    private volatile long _pingInterval = DEFAULT_PING_INTERVAL;
    /** <p>Timeout for one ping, in effect right now. */
    private long _pingTimeout = DEFAULT_PING_TIMEOUT;
    /** <p>Hosts pinged at once, in effect right now. */
    private volatile int _maxConcurrent = DEFAULT_MAX_CONCURRENT;
    /** <p>Whether the periodic check runs, in effect right now. */
    private volatile boolean _enabled = DEFAULT_ENABLED;
    /** <p>Proxy the HEAD fallback is sent through, in effect right now. */
    private volatile String _proxyHost = DEFAULT_PROXY_HOST;
    /** <p>Port of that proxy, in effect right now. */
    private volatile int _proxyPort = DEFAULT_PROXY_PORT;
    /** <p>Whether a lease set reply counts as a successful ping. */
    private boolean _useLeaseSetCheck = true;

    /**
     * <p>Ping result data structure containing the outcome of a host reachability test.
     * Immutable - all fields are final.
     */
    public static class PingResult {
        /** <p>True if the host was reachable via {@link LeaseSet} lookup, ping, or HTTP HEAD. */
        public final boolean reachable;
        /** <p>Timestamp of when this result was recorded (Java time). */
        public final long timestamp;
        /** <p>Response time in milliseconds, or -1 if not available. */
        public final long responseTime;
        /** <p>The host category from categories.txt, or null. */
        public final String category;
        /** <p>LeaseSet encryption types as a string like "[6,4]", or null. */
        public final String leaseSetTypes;

        /**
         * <p>Create a new PingResult with all fields.
         * @param reachable true if host was reachable
         * @param timestamp time of the test result
         * @param responseTime response time in ms, or -1
         * @param category the host category
         * @param leaseSetTypes the LeaseSet encryption types
         */
        public PingResult(boolean reachable, long timestamp, long responseTime, String category, String leaseSetTypes) {
            this.reachable = reachable;
            this.timestamp = timestamp;
            this.responseTime = responseTime;
            this.category = category;
            this.leaseSetTypes = leaseSetTypes;
        }

        /**
         * <p>Create a new PingResult without LeaseSet types.
         *
         * @param reachable true if the host answered the reachability test
         * @param timestamp when the test ran, in milliseconds since the epoch
         * @param responseTime how long the reply took in milliseconds, or -1 if not measured
         * @param category the host's category from categories.txt, or null if unclassified
         */
        public PingResult(boolean reachable, long timestamp, long responseTime, String category) {
            this(reachable, timestamp, responseTime, category, null);
        }

        /**
         * <p>Create a new PingResult with minimal fields.
         *
         * @param reachable true if the host answered the reachability test
         * @param timestamp when the test ran, in milliseconds since the epoch
         * @param responseTime how long the reply took in milliseconds, or -1 if not measured
         */
        public PingResult(boolean reachable, long timestamp, long responseTime) {
            this(reachable, timestamp, responseTime, null, null);
        }
    }

    /**
     * <p>Semaphore whose permit limit can change at runtime, so concurrency
     * adjustments apply to a cycle already in progress. Raising the limit
     * wakes blocked acquirers; lowering it only affects future acquisitions,
     * never in-flight ones.
     * <p>
     * Package-visible for testing.
     */
    static final class DynamicSemaphore {
        /** <p>Lock guarding the permit counts. */
        private final Object _lock = new Object();
        /** <p>Acquisitions holding a permit right now, never the free count. */
        private int _permits;
        /** <p>Permits allowed after a resize. */
        private volatile int _maxPermits;

        /**
         * <p>Creates a semaphore that can be resized.
         *
         * @param maxPermits the initial permit limit
         */
        DynamicSemaphore(int maxPermits) {
            _maxPermits = maxPermits;
        }

        /**
         * <p>Raise or lower the concurrent acquisition limit.
         *
         * @param maxPermits the new limit
         */
        void setMaxPermits(int maxPermits) {
            synchronized (_lock) {
                _maxPermits = maxPermits;
                _lock.notifyAll();
            }
        }

        /**
         * <p>Block until below the concurrent limit, then count one more acquisition.
         *
         * @throws InterruptedException if the calling thread is interrupted
         *                              while waiting for a permit
         */
        void acquire() throws InterruptedException {
            synchronized (_lock) {
                while (_permits >= _maxPermits) {
                    _lock.wait();
                }
                _permits++;
            }
        }

        /**
         * <p>Release one acquisition and wake a blocked acquirer. Call it once for
         * every {@link #acquire()} that returned - an acquire that threw
         * InterruptedException took nothing, and releasing for it lets one more
         * ping in for the rest of the run.
         */
        void release() {
            synchronized (_lock) {
                _permits--;
                _lock.notifyAll();
            }
        }

        /**
         * <p>How many acquisitions hold a permit right now. Package-visible for
         * testing.
         *
         * @return pings currently inside the limit
         * @since 0.9.72+
         */
        int held() {
            synchronized (_lock) {
                return _permits;
            }
        }
    }

    /**
     * <p>Construct a HostChecker that uses the default naming service
     * This works with the blockfile format (hostsdb.blockfile).
     */
    public HostChecker() {
        this(I2PAppContext.getGlobalContext().namingService());
    }

    /**
     * <p>Construct a HostChecker for given naming service.
     *
     * @param namingService naming service to test entries from
     */
    public HostChecker(NamingService namingService) {
        _context = I2PAppContext.getGlobalContext();
        _log = _context.logManager().getLog(HostChecker.class);
        _namingService = namingService;
        _pingResults = new ConcurrentHashMap<>();
        _running = new AtomicBoolean(false);
        _categoriesDownloaded = new AtomicBoolean(false);
        _categoriesDownloadSuccessful = new AtomicBoolean(false);
        _cycleInProgress = new AtomicBoolean(false);

        // Only enable LeaseSet checking if we have access to the network database
        // This will be true when running inside the router (RouterContext)
        _useLeaseSetCheck = (_context instanceof RouterContext);

        if (_log.shouldInfo()) {
            _log.info("HostChecker initialized with LeaseSet checking " +
                     (_useLeaseSetCheck ? "enabled" : "disabled"));
        }

        // The checker's state files live in the addressbook directory, with the
        // rest of the addressbook's files.
        File addressbookDir = _context.getAddressbookDir();
        _hostsCheckFile = new File(addressbookDir, "hosts_check.txt");
        _categoriesFile = new File(addressbookDir, "categories.txt");
        _blacklistFile = new File(addressbookDir, "blacklist.txt");
        _configFile = new File(addressbookDir, "config.txt");
        _blacklistedHosts = new ConcurrentHashMap<String, String>().keySet();
        loadBlacklist();

        // Load configuration from addressbook/config.txt
        loadConfiguration();

        // Initialize scheduler and semaphore AFTER loading config to use configured values
        ThreadFactory threadFactory = new ThreadFactory() {
            /** <p>The check thread numbers, harvested back when a check thread finishes. */
            private final ThreadNames.Pool _names = new ThreadNames.Pool();
            @Override
            public Thread newThread(Runnable r) {
                return _names.thread(r, "HostChk", true);
            }
        };
        _scheduler = Executors.newScheduledThreadPool(_maxConcurrent + 2, threadFactory);
        _pingSemaphore = new DynamicSemaphore(_maxConcurrent);

        // Load existing categories file first (non-blocking)
        loadCategories();
        loadPingResults();

        // Schedule periodic category retries
        scheduleCategoryRetries();
    }

    /**
     * <p>Start periodic ping testing. The cycle only runs when the operator has
     * asked for it with the enablePing key; the config file is watched either
     * way, so turning it on takes effect without a restart, and the console's
     * "Run HostChecker" button works while it is off.
     */
    public synchronized void start() {
        if (_running.get()) {
            return;
        }

        _running.set(true);

        // Watch addressbook/config.txt so interval/concurrency changes apply live
        _scheduler.scheduleWithFixedDelay(new Runnable() {
            @Override
            public void run() {
                refreshConfiguration();
            }
        }, 15, 15, TimeUnit.SECONDS);

        if (!_enabled) {
            if (_log.shouldInfo()) {
                _log.info("HostChecker idle -> The periodic host check is disabled by config");
            }
            return;
        }

        if (_log.shouldInfo()) {
            _log.info("Starting HostChecker with a " + DataHelper.formatDuration(_pingInterval) + " interval");
        }

        // Start category download in a separate thread with delay
        Thread categoryDownloader = new Thread("CatDownload") {
            @Override
            public void run() {
                downloadCategories();
            }
        };
        categoryDownloader.setDaemon(true);
        categoryDownloader.start();

        // Wait for categories to be downloaded before starting ping cycle
        Thread categoryWaiter = new Thread("CatDLWaiter") {
            @Override
            public void run() {
                try {
                    // Wait up to 5 minutes for category download to complete
                    for (int i = 0; i < 300; i++) {
                        if (_categoriesDownloaded.get()) {
                            if (_log.shouldInfo())
                                _log.info("Downloaded the host categories -> Starting the ping cycle");
                            schedulePingTask();
                            return;
                        }
                        Thread.sleep(1000); // Wait 1 second
                    }

                    // Timeout reached - start ping cycle anyway
                    if (_log.shouldWarn())
                        _log.warn("Categories were not downloaded within the wait -> Starting the ping cycle anyway");
                    schedulePingTask();
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                    if (_log.shouldWarn()) {
                        _log.warn("Category download waiter interrupted");
                    }
                }
            }
        };
        categoryWaiter.setDaemon(true);
        categoryWaiter.start();
    }

    /**
     * <p>Schedule the periodic cycle, the first one after {@link #STARTUP_DELAY_MS}
     * so the router has its tunnels before anything is probed.
     */
    private void schedulePingTask() {
        _pingTaskFuture = _scheduler.scheduleAtFixedRate(new PingTask(), STARTUP_DELAY_MS, _pingInterval, TimeUnit.MILLISECONDS);
    }

    /**
     * <p>Cancel the scheduled cycle. A cycle already running is left to finish: it
     * is bounded by {@link #MAX_HOSTS_PER_CYCLE}, and stopping it mid-cycle
     * would leave the results file holding a partial pass.
     */
    private void cancelPingTask() {
        ScheduledFuture<?> future = _pingTaskFuture;
        if (future != null) {
            future.cancel(false);
            _pingTaskFuture = null;
        }
    }

    /**
     * <p>Stop periodic ping testing.
     */
    public synchronized void stop() {
        if (!_running.get()) {
            return;
        }

        if (_log.shouldDebug()) {
            _log.debug("Stopping HostChecker");
        }

        _running.set(false);
        // Save ping results before shutting down
        savePingResults(true);
        _scheduler.shutdown();

        try {
            if (!_scheduler.awaitTermination(10, TimeUnit.SECONDS)) {
                _scheduler.shutdownNow();
            }
        } catch (InterruptedException e) {
            _scheduler.shutdownNow();
            Thread.currentThread().interrupt();
        }
    }

    /**
     * <p>Run a host check cycle immediately, unless one is already in progress.
     * The periodic cycle schedule is unaffected, and a cycle runs this way even
     * while the periodic check is disabled: this is an explicit request from the
     * console.
     */
    public void runCheckNow() {
        if (!_running.get()) {
            return;
        }
        try {
            _scheduler.execute(new PingTask());
        } catch (RejectedExecutionException e) {
            if (_log.shouldWarn()) {
                _log.warn("HostChecker cycle not started -> Scheduler shutting down" +
                          Log.errorWords(e));
            }
        }
    }

    /**
     * <p>Whether a host check cycle is currently in progress.
     *
     * @return true if a cycle is running
     */
    public boolean isScanRunning() {
        return _cycleInProgress.get();
    }

    /**
     * <p>Whether the periodic check runs, as addressbook/config.txt has it set with
     * the enablePing key. A cycle started from the console happens regardless.
     *
     * @return true if the periodic check is enabled
     * @since 0.9.72+
     */
    public boolean isEnabled() {
        return _enabled;
    }

    /**
     * <p>Perform LeaseSet lookup as the first check
     * Any cached LeaseSet marks the host up directly — even an expired one
     * proves the host exists. Only when no LeaseSet is cached locally do we
     * trigger a fresh remote fetch. If the lookup fails, responseTime
     * is set to -1 and we skip ping/eephead.
     *
     * @param hostname hostname to test
     * @param destination destination for the hostname
     * @return PingResult; responseTime preserves the existing value on success, -1 if the lookup failed
     */
    private PingResult performLeaseSetLookup(String hostname, Destination destination) {
        long startTime = System.currentTimeMillis();
        String leaseSetTypes = "[]";

        if (!(_context instanceof RouterContext)) {
            if (_log.shouldDebug()) {
                _log.debug("Not running in RouterContext for LeaseSet lookup: " + hostname);
            }
            return createPingResult(false, startTime, -1, hostname, leaseSetTypes);
        }

        RouterContext routerContext = (RouterContext) _context;
        NetworkDatabaseFacade netDb = routerContext.netDb();
        Hash destHash = destination.calculateHash();

        PingResult existing = _pingResults.get(hostname);
        long existingResponseTime = (existing != null && existing.responseTime > -1) ? existing.responseTime : -1;

        try {
            LeaseSet leaseSet = netDb.lookupLeaseSetLocally(destHash);

            if (leaseSet != null) {
                leaseSetTypes = formatLeaseSetTypes(leaseSet);

                // Any LeaseSet presence means the host is up — this is the primary
                // check, no ping needed. An expired LeaseSet still proves the host
                // exists; a remote refetch would likely fail or return the same data.
                PingResult result = createPingResult(true, startTime, existingResponseTime, hostname, leaseSetTypes);
                synchronized (_pingResults) {
                    _pingResults.put(hostname, result);
                }

                if (_log.shouldInfo()) {
                    _log.info("HostChecker LeaseSet [SUCCESS] -> " + leaseSetTypes + " found for " + hostname +
                              (leaseSet.isCurrent(_context.clock().now()) ? "" : " (expired, but present)"));
                }

                savePingResults();
                removeFromClientTracking(destHash);
                return result;
            }

            // Not in local cache — fetch remotely for HostChecker.
            // The fetched LeaseSet is kept in the netdb cache so later cycles
            // hit it locally instead of re-fetching over the network.
            return lookupLeaseSetRemotely(hostname, destHash, startTime, existingResponseTime);        } catch (Exception e) {
            if (_log.shouldWarn()) {
                _log.warn("HostChecker LeaseSet lookup error for " + hostname + " -> " + DataHelper.messageOf(e));
            }

            PingResult result = createPingResult(false, startTime, -1, hostname, leaseSetTypes);
            synchronized (_pingResults) {
                _pingResults.put(hostname, result);
            }

            if (_log.shouldInfo()) {
                _log.info("HostChecker LeaseSet [FAILURE] -> Lookup error for " + hostname);
            }

            savePingResults();
            removeFromClientTracking(destHash);
            return result;
        }
    }

    /**
     * <p>Test a single destination immediately
     * If LeaseSet lookup succeeds, we don't overwrite the result with failed ping/eephead.
     *
     * @param hostname hostname to test
     * @return the result recorded for this host, blacklisted hosts never pinged
     */
    public PingResult testDestination(String hostname) {
        if (isHostBlacklisted(hostname)) {
            if (_log.shouldInfo()) {
                _log.info("Skipping blacklisted host -> Not pinged * Host: " + hostname);
            }
            return createPingResult(false, System.currentTimeMillis(), -1, hostname);
        }

        Destination destination = getDestination(hostname);
        if (destination == null) {
            return createPingResult(false, System.currentTimeMillis(), -1, hostname);
        }

        if (_useLeaseSetCheck) {
            PingResult leaseSetResult = performLeaseSetLookup(hostname, destination);

            if (!leaseSetResult.reachable) {
                return leaseSetResult;
            }

            if (_log.shouldInfo()) {
                _log.info("HostChecker LeaseSet [SUCCESS] -> " + leaseSetResult.leaseSetTypes + " found for " + hostname + ", continuing with ping");
            }

            PingResult pingResult = pingDestination(hostname, destination, leaseSetResult.leaseSetTypes, false);
            if (pingResult.reachable) {
                return pingResult;
            }

            PingResult eepHeadResult = fallbackToEepHead(hostname, pingResult.timestamp, leaseSetResult.leaseSetTypes, false);
            if (eepHeadResult.reachable) {
                return eepHeadResult;
            }
            return leaseSetResult; // don't mark a host as down if it has a valid leaseset but fails ping/eephead tests
        } else {
            PingResult pingResult = pingDestination(hostname, destination);
            if (pingResult.reachable) {
                return pingResult;
            }

            return fallbackToEepHead(hostname, pingResult.timestamp);
        }
    }

    /**
     * <p>Pure decision: how long a probe waits before fetching a LeaseSet over
     * the network.
     * <p>The wait keeps a cycle's concurrent floodfill queries off one
     * floodfill, so it belongs to the fetch and not to the probe. The local
     * cache read that leads every probe costs the router nothing, and every
     * host paid the wait anyway: 200 probes at 3.5s each is 11m 40s of
     * sleeping a cycle, longer than the fetches themselves.
     *
     * @param jitter a uniform value below {@link #FETCH_DELAY_JITTER_MS}
     * @return how long to wait before the fetch, in ms
     * @since 0.9.72+
     */
    static int fetchDelayMs(int jitter) {
        return MIN_FETCH_DELAY_MS + jitter;
    }

    /**
     * <p>Perform remote LeaseSet lookup via floodfill network and record the
     * result. A found LeaseSet marks the host up, keeping the previously known
     * response time; a failed lookup retains a recent up-result or records a
     * down-result with response time -1.
     *
     * @param hostname the host being checked, used as the result cache key
     * @param destHash hash of the destination whose LeaseSet is fetched
     * @param startTime test start time in ms, used as the result timestamp
     * @param existingResponseTime last known response time in ms, or -1 if
     *                             never measured
     * @return the recorded PingResult: up if a LeaseSet was found or a recent
     *         up-result retained, down otherwise
     */
    private PingResult lookupLeaseSetRemotely(String hostname,
                                           Hash destHash, long startTime, long existingResponseTime) {
        try {
            RouterContext routerContext = (RouterContext) _context;
            NetworkDatabaseFacade netDb = routerContext.netDb();

            // The throttle sits here because this is the one lookup in a probe
            // that leaves the router - the local read that leads every probe is
            // free, and a cached host used to pay the wait anyway.
            try {
                Thread.sleep(fetchDelayMs(_context.random().nextInt(FETCH_DELAY_JITTER_MS)));
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }

            final boolean[] lookupResult = {false};
            final boolean[] lookupComplete = {false};

            Job onSuccess = new Job() {
                @Override
                public String getName() { return "LeaseSet lookup success"; }
                @Override
                public long getJobId() { return System.currentTimeMillis(); }
                @Override
                public JobTiming getTiming() { return new JobTiming(routerContext); }
                @Override
                public void runJob() {
                    lookupResult[0] = true;
                    lookupComplete[0] = true;
                    synchronized (lookupComplete) {
                        lookupComplete.notifyAll();
                    }
                }
                @Override
                public void dropped() {
                    lookupResult[0] = false;
                    lookupComplete[0] = true;
                    synchronized (lookupComplete) {
                        lookupComplete.notifyAll();
                    }
                }
            };

            Job onFailure = new Job() {
                @Override
                public String getName() { return "LeaseSet lookup failure"; }
                @Override
                public long getJobId() { return System.currentTimeMillis(); }
                @Override
                public JobTiming getTiming() { return new JobTiming(routerContext); }
                @Override
                public void runJob() {
                    lookupResult[0] = false;
                    lookupComplete[0] = true;
                    synchronized (lookupComplete) {
                        lookupComplete.notifyAll();
                    }
                }
                @Override
                public void dropped() {
                    lookupResult[0] = false;
                    lookupComplete[0] = true;
                    synchronized (lookupComplete) {
                        lookupComplete.notifyAll();
                    }
                }
            };

            netDb.lookupLeaseSet(destHash, onSuccess, onFailure, 15000);

            synchronized (lookupComplete) {
                if (!lookupComplete[0]) {
                    lookupComplete.wait(15000);
                }
            }

            String leaseSetTypes = "[]";

            if (lookupResult[0] && lookupComplete[0]) {
                LeaseSet leaseSet = netDb.lookupLeaseSetLocally(destHash);
                if (leaseSet != null) {
                    leaseSetTypes = formatLeaseSetTypes(leaseSet);
                }

                PingResult result = createPingResult(true, startTime, existingResponseTime, hostname, leaseSetTypes);
                synchronized (_pingResults) {
                    _pingResults.put(hostname, result);
                }
                savePingResults();
                removeFromClientTracking(destHash);
                return result;
            } else {
                PingResult retained = retainRecentUp(hostname, startTime);
                if (retained != null) {
                    synchronized (_pingResults) {
                        _pingResults.put(hostname, retained);
                    }
                    savePingResults();
                    removeFromClientTracking(destHash);
                    return retained;
                }

                PingResult result = createPingResult(false, startTime, -1, hostname, leaseSetTypes);
                synchronized (_pingResults) {
                    _pingResults.put(hostname, result);
                }

                if (_log.shouldInfo()) {
                    _log.info("HostChecker LeaseSet [FAILURE] -> Not found for " + hostname);
                }

                savePingResults();
                removeFromClientTracking(destHash);
                return result;
            }

        } catch (Exception e) {
            if (_log.shouldWarn()) {
                _log.warn("HostChecker LeaseSet lookup error for " + hostname + " -> " + DataHelper.messageOf(e));
            }

            PingResult retained = retainRecentUp(hostname, startTime);
            if (retained != null) {
                synchronized (_pingResults) {
                    _pingResults.put(hostname, retained);
                }
                savePingResults();
                removeFromClientTracking(destHash);
                return retained;
            }

            PingResult result = createPingResult(false, startTime, -1, hostname, "[]");
            synchronized (_pingResults) {
                _pingResults.put(hostname, result);
            }

            savePingResults();
            removeFromClientTracking(destHash);
            return result;
        }
    }

    /**
     * <p>If the host was confirmed up within the last 24h, keep it up when the
     * current cycle can't fetch its LeaseSet - an unverifiable host is not a
     * confirmed-down host.
     *
     * @param hostname the host to check
     * @param now current time for the age comparison and result timestamp
     * @return a fresh up-result retaining the last response time and LeaseSet
     *         types, or null when there is nothing to retain
     */
    private PingResult retainRecentUp(String hostname, long now) {
        PingResult existing = _pingResults.get(hostname);
        if (existing != null && existing.reachable && (now - existing.timestamp) < KEEP_UP_MS) {
            if (_log.shouldInfo()) {
                _log.info("HostChecker LeaseSet retained -> " + hostname + " is still up"
                          + "\n* Confirmed " + DataHelper.formatDuration(now - existing.timestamp) + " ago");
            }
            return createPingResult(true, now, existing.responseTime, hostname, existing.leaseSetTypes);
        }
        return null;
    }

    /**
     * <p>Remove LeaseSet from client refresh tracking after HostChecker is done with it.
     * This prevents unnecessary refreshes of LeaseSets that were only looked up for ping checking.
     *
     * @param destHash the destination to untrack; a null value, or a context
     *                 that is not a router context, makes this a no-op
     */
    private void removeFromClientTracking(Hash destHash) {
        if (destHash == null || !(_context instanceof RouterContext)) return;
        try {
            RouterContext routerContext = (RouterContext) _context;
            for (Destination client : routerContext.clientManager().listClients()) {
                NetworkDatabaseFacade clientNetDb = routerContext.clientNetDb(client.calculateHash());
                if (clientNetDb instanceof KademliaNetworkDatabaseFacade) {
                    ((KademliaNetworkDatabaseFacade) clientNetDb).removeLeaseSetFromTracking(destHash);
                }
            }
            NetworkDatabaseFacade netDb = routerContext.netDb();
            if (netDb instanceof KademliaNetworkDatabaseFacade) {
                ((KademliaNetworkDatabaseFacade) netDb).removeLeaseSetFromTracking(destHash);
            }
        } catch (Exception e) {
            if (_log.shouldDebug()) {
                _log.debug("Error removing LeaseSet from client tracking", e);
            }
        }
    }

    /**
     * <p>Build the I2CP options for a HostChecker ping session.
     * Inbound tunnels only carry tiny pong replies; inboundQuantity of 1 is
     * enough, 2 adds redundancy if a tunnel drops. The outbound quantity is
     * caller-controlled since it scales with ping concurrency.
     *
     * @param nickname nickname for the inbound and outbound pools
     * @param inboundQuantity number of inbound tunnels to build
     * @param outboundQuantity number of outbound tunnels to build
     * @return a fresh Properties object holding the I2CP session options,
     *         including the fixed localhost connection and LS3 encryption settings
     */
    private static Properties createPingSessionOptions(String nickname, int inboundQuantity, int outboundQuantity) {
        Properties options = new Properties();
        options.setProperty("i2cp.host", "127.0.0.1");
        options.setProperty("i2cp.port", "7611");
        options.setProperty("inbound.nickname", nickname);
        options.setProperty("outbound.nickname", nickname);
        options.setProperty("inbound.quantity", String.valueOf(inboundQuantity));
        options.setProperty("outbound.quantity", String.valueOf(outboundQuantity));
        options.setProperty("inbound.backupQuantity", "0");
        options.setProperty("outbound.backupQuantity", "0");
        options.setProperty("i2cp.leaseSetType", "3");
        options.setProperty("i2cp.leaseSetEncType", "6,4");
        options.setProperty("i2cp.dontPublishLeaseSet", "true");
        return options;
    }

    /**
     * <p>Ping destination using single tunnel and I2Ping-style retry handling
     * Falls back to EepHead HTTP HEAD request if ping fails, accepts leaseSetTypes parameter.
     *
     * @param hostname the host to ping, used as the result cache key
     * @param destination the destination to ping
     * @return the PingResult from the ping, or from the EepHead fallback if the ping failed
     */
    private PingResult pingDestination(String hostname, Destination destination) {
        return pingDestination(hostname, destination, null);
    }

    /**
     * <p>Ping destination using single tunnel and I2Ping-style retry handling
     * Falls back to EepHead HTTP HEAD request if ping fails, accepts leaseSetTypes parameter.
     *
     * @param hostname the host to ping, used as the result cache key
     * @param destination the destination to ping
     * @param leaseSetTypes LeaseSet types string to carry into the result, or null for "[]"
     * @return the PingResult from the ping, or from the EepHead fallback if the ping failed
     */
    private PingResult pingDestination(String hostname, Destination destination, String leaseSetTypes) {
        return pingDestination(hostname, destination, leaseSetTypes, true);
    }

    /**
     * <p>Ping destination using single tunnel and I2Ping-style retry handling
     * Falls back to EepHead HTTP HEAD request if ping fails, accepts leaseSetTypes parameter.
     *
     * @param hostname the host to ping, used as the result cache key
     * @param destination the destination to ping
     * @param leaseSetTypes LeaseSet types string to carry into the result, or null for "[]"
     * @param saveResult whether to save the result to _pingResults (false when LeaseSet lookup already succeeded)
     * @return the PingResult from the ping, or from the EepHead fallback when
     *         the ping failed and the result was saved
     */
    private PingResult pingDestination(String hostname, Destination destination, String leaseSetTypes, boolean saveResult) {
        long startTime = System.currentTimeMillis();
        I2PSocketManager pingSocketManager = null;
        String displayHostname = hostname;
        if (hostname.length() > 30) {displayHostname = hostname.substring(0,29) + "&hellip;";}
        boolean shared = false;

        if (leaseSetTypes == null) {
            leaseSetTypes = "[]";
        }

        try {
            long tunnelBuildStart = System.currentTimeMillis();

            shared = _sharedPingSocketManager != null && !_sharedPingSocketManager.isDestroyed();
            if (shared) {
                pingSocketManager = _sharedPingSocketManager;
            } else {
                // Shared manager is down — skip per-host sessions to avoid
                // N threads each blocking 20 minutes on tunnel builds.
                if (_log.shouldInfo()) {
                    _log.info("Shared ping socket manager unavailable, skipping ping -> " + displayHostname);
                }
                return createPingResult(false, startTime, System.currentTimeMillis() - startTime, hostname, leaseSetTypes);
            }

            long tunnelBuildTime = System.currentTimeMillis() - tunnelBuildStart;
            if (_log.shouldDebug()) {
                _log.debug("SocketManager ready for HostChecker ping in " + tunnelBuildTime +
                           "ms -> " + displayHostname);
            }

            long tunnelReadyTimeout = System.currentTimeMillis() + 30000;
            while (System.currentTimeMillis() < tunnelReadyTimeout) {
                if (pingSocketManager != null && !pingSocketManager.isDestroyed()) {
                    try {
                        I2PSession session = pingSocketManager.getSession();
                        if (session != null && !session.isClosed()) {
                            if (_useLeaseSetCheck && _context instanceof RouterContext) {
                                RouterContext routerContext = (RouterContext) _context;
                                Hash destHash = destination.calculateHash();
                                LeaseSet ls = routerContext.clientNetDb(destHash).lookupLeaseSetLocally(destHash);
                                if (ls != null && routerContext.tunnelManager().getOutboundClientTunnelCount(destHash) > 0) {
                                    long timeToExpire = ls.getEarliestLeaseDate() - _context.clock().now();
                                    if ((timeToExpire >= 0) && ls.isCurrent(0)) {
                                        break;
                                    }
                                }
                            } else {
                                break;
                            }
                        }
                    } catch (Exception e) { /* ignored */ }
                }
                try {
                    Thread.sleep(2000);
                } catch (InterruptedException ie) {
                    Thread.currentThread().interrupt();
                    break;
                }
            }

            long pingStart = System.currentTimeMillis();
            boolean reachable = pingSocketManager.ping(destination, 0, 0, _pingTimeout);
            long pingTime = System.currentTimeMillis() - pingStart;

            if (reachable) {
                PingResult result = createPingResult(true, startTime, pingTime, hostname, leaseSetTypes);
                if (saveResult && _log.shouldInfo()) {
                    _log.info("HostChecker ping [SUCCESS] -> Received response from " + displayHostname + " " + leaseSetTypes + " in " + pingTime + "ms");
                }
                synchronized (_pingResults) {
                    _pingResults.put(hostname, result);
                }
                savePingResults();
                return result;
            } else {
                PingResult result = createPingResult(false, startTime, -1, hostname, leaseSetTypes);
                if (saveResult) {
                    if (_log.shouldInfo()) {
                        _log.info("HostChecker ping [FAILURE] -> No response from " + displayHostname + " " + leaseSetTypes + ", trying eephead");
                    }
                    synchronized (_pingResults) {
                        _pingResults.put(hostname, result);
                    }
                    savePingResults();
                    return fallbackToEepHead(hostname, startTime, leaseSetTypes, saveResult);
                }
                return result;
            }

        } catch (Exception e) {
            PingResult result = createPingResult(false, startTime, -1, hostname, leaseSetTypes);
            if (saveResult) {
                synchronized (_pingResults) {
                    _pingResults.put(hostname, result);
                }
                savePingResults();
                if (_log.shouldWarn()) {
                    _log.warn("HostChecker ping error for " + displayHostname + " -> " + DataHelper.messageOf(e));
                }
            }
            return result;
        } finally {
            if (pingSocketManager != null && !shared) {
                try {
                    pingSocketManager.destroySocketManager();
                    if (_log.shouldDebug()) {
                        _log.debug("Destroyed SocketManager for HostChecker ping for " + displayHostname);
                    }
                } catch (Exception e) {
                    if (_log.shouldWarn()) {
                        _log.warn("Error destroying SocketManager HostChecker for " + displayHostname + ": " + DataHelper.messageOf(e));
                    }
                }
            }
        }
    }

    /**
     * <p>Fallback method to use {@link EepHead} for HTTP HEAD request testing
     * Marks site as up if any response is received.
     *
     * @param hostname the host to probe, used as the result cache key
     * @param startTime test start time in ms, used as the result timestamp
     * @return the PingResult: up with the HEAD round-trip time if any response
     *         was received, down with response time -1 otherwise
     */
    private PingResult fallbackToEepHead(String hostname, long startTime) {
        return fallbackToEepHead(hostname, startTime, null, true);
    }

    /**
     * <p>Fallback method to use EepHead for HTTP HEAD request testing
     * Marks site as up if any response is received. The request goes through the
     * proxy addressbook/config.txt names with proxy_host and proxy_port, so it
     * leaves from that proxy's client destination, not the checker's own.
     *
     * @param hostname the host to probe, used as the result cache key
     * @param startTime test start time in ms, used as the result timestamp
     * @param leaseSetTypes LeaseSet types string to carry into the result, or null for "[]"
     * @param saveResult whether to save the result to _pingResults (false when LeaseSet lookup already succeeded)
     * @return the PingResult: up with the HEAD round-trip time if any response
     *         was received, down with response time -1 otherwise
     */
    private PingResult fallbackToEepHead(String hostname, long startTime, String leaseSetTypes, boolean saveResult) {
        try {
            String url = "http://" + hostname;
            EepHead eepHead = new EepHead(_context, _proxyHost, _proxyPort, 1, url);

            if (leaseSetTypes == null) {
                leaseSetTypes = "[]";
            }

            int eepHeadTimeout = 30000;
            // Wait up to 2 minutes for the HTTP proxy to register and get at least one
            // outbound tunnel before sending EepHead requests.
            long poolReadyTimeout = System.currentTimeMillis() + 120000;
            boolean poolsReady = false;
            int sleepMs = 2000;
            while (System.currentTimeMillis() < poolReadyTimeout && !poolsReady) {
                if (!_running.get()) {break;}
                if (_useLeaseSetCheck && _context instanceof RouterContext) {
                    try {
                        RouterContext routerContext = (RouterContext) _context;
                        // Check the HTTP proxy port is registered (confirms proxy process is running)
                        if (routerContext.portMapper().isRegistered(PortMapper.SVC_HTTP_PROXY)) {
                            // Then check any outbound client pool has both inbound and
                            // outbound tunnels, otherwise the pool isn't functional.
                            Map<Hash, TunnelPool> outPools = routerContext.tunnelManager().getOutboundClientPools();
                            if (outPools != null) {
                                for (Hash dest : outPools.keySet()) {
                                    if (routerContext.tunnelManager().getOutboundClientTunnelCount(dest) > 0 &&
                                        routerContext.tunnelManager().getInboundClientTunnelCount(dest) > 0) {
                                        poolsReady = true;
                                        break;
                                    }
                                }
                            }
                        }
                    } catch (Exception e) { /* ignored */ }
                } else {
                    poolsReady = true;
                }
                if (!poolsReady) {
                    try {
                        Thread.sleep(sleepMs);
                        if (sleepMs < 15000) {sleepMs = Math.min(sleepMs * 2, 15000);}
                    } catch (InterruptedException ie) {
                        Thread.currentThread().interrupt();
                        break;
                    }
                }
            }

            if (!poolsReady) {
                PingResult result = createPingResult(false, startTime, -1, hostname, leaseSetTypes);
                if (saveResult) {
                    synchronized (_pingResults) {
                        _pingResults.put(hostname, result);
                    }
                    if (_log.shouldWarn()) {
                        _log.warn("HostChecker head [DEFERRED] -> Proxy or pool not ready for " + hostname + ", will retry at next cycle");
                    }
                    savePingResults();
                }
                return result;
            }

            long eepHeadStart = System.currentTimeMillis();
            boolean success = eepHead.fetch(eepHeadTimeout, -1, eepHeadTimeout);
            long responseTime = success ? System.currentTimeMillis() - eepHeadStart : -1;

            PingResult result = createPingResult(success, startTime, responseTime, hostname, leaseSetTypes);
            if (saveResult || success) {
                synchronized (_pingResults) {
                    _pingResults.put(hostname, result);
                }

                if (_log.shouldInfo()) {
                    if (success) {
                        _log.info("HostChecker head [SUCCESS] -> Received response from " + hostname + " " + leaseSetTypes + " in " + responseTime + "ms");
                    } else {
                        _log.info("HostChecker head [FAILURE] -> No response from " + hostname + " " + leaseSetTypes);
                    }
                }

                savePingResults();
            }
            return result;

        } catch (Exception e) {
            if (_log.shouldInfo()) {
                _log.info("HostChecker eephead probe error for " + hostname + " -> " + DataHelper.messageOf(e));
            }

            PingResult result = createPingResult(false, startTime, -1, hostname, leaseSetTypes != null ? leaseSetTypes : "[]");
            if (saveResult) {
                synchronized (_pingResults) {
                    _pingResults.put(hostname, result);
                }

                savePingResults();
            }
            return result;
        }
    }

    /**
     * <p>Get ping result for a hostname.
     *
     * @param hostname the hostname whose stored ping result is wanted
     * @return ping result, or null if no test has been performed
     */
    public PingResult getPingResult(String hostname) {
        return _pingResults.get(hostname);
    }

    /**
     * <p>Get all ping results.
     *
     * @return map of hostname to ping result
     */
    public Map<String, PingResult> getAllPingResults() {
        return new ConcurrentHashMap<>(_pingResults);
    }

    /**
     * <p>Set whether to use LeaseSet checking.
     *
     * @param useLeaseSetCheck true to use LeaseSet lookup first
     */
    public void setUseLeaseSetCheck(boolean useLeaseSetCheck) {
        _useLeaseSetCheck = useLeaseSetCheck;
    }

    /**
     * <p>Get whether to use LeaseSet checking.
     *
     * @return true if LeaseSet checking is enabled
     */
    public boolean getUseLeaseSetCheck() {
        return _useLeaseSetCheck;
    }

    /**
     * <p>Check if ping tester is running.
     *
     * @return true if running
     */
    public boolean isRunning() {
        return _running.get();
    }

    /**
     * <p>Load ping results from hosts_check.txt file.
     */
    private void loadPingResults() {
        if (!_hostsCheckFile.exists()) {
            return;
        }

        // Read all lines first and identify valid ones
        List<String> validLines = new ArrayList<>();
        boolean hasInvalidLines = false;

        try (BufferedReader reader = new BufferedReader(new InputStreamReader(new BufferedInputStream(new FileInputStream(_hostsCheckFile)), StandardCharsets.UTF_8))) {
            String line;
            while ((line = reader.readLine()) != null) {
                line = line.trim();
                if (line.isEmpty() || line.startsWith("#")) {
                    validLines.add(line);
                    continue;
                }

                String[] parts = COMMA_SPLIT.split(line, 6);
                boolean isValid = false;

                if (parts.length >= 3 && parts[0] != null && !parts[0].isEmpty()) {
                    try {
                        long timestamp = Long.parseLong(parts[0]);
                        String hostname = parts[1];
                        boolean reachable = "y".equals(parts[2]);
                        String category = parts.length > 3 ? parts[3] : null;
                        long responseTime = parts.length > 4 ? Long.parseLong(parts[4]) : -1;
                        String leaseSetTypes = parts.length > 5 ? parts[5] : null;
                        PingResult result = new PingResult(reachable, timestamp, responseTime, category, leaseSetTypes);
                        _pingResults.put(hostname, result);
                        isValid = true;
                    } catch (NumberFormatException e) {
                        // Invalid timestamp or responseTime - mark for removal
                    }
                }

                if (isValid) {
                    validLines.add(line);
                } else {
                    hasInvalidLines = true;
                    if (_log.shouldWarn()) {
                        _log.warn("Removing malformed line from hosts_check.txt: " + line);
                    }
                }
            }

            // Clean up the file if we found invalid lines
            if (hasInvalidLines) {
                try {
                    writeCleanHostsCheckFile(validLines);
                    if (_log.shouldInfo()) {
                        _log.info("Cleaned up malformed entries from hosts_check.txt");
                    }
                } catch (Exception e) {
                    if (_log.shouldWarn()) {
                        _log.warn("Cleaning malformed entries from hosts_check.txt failed" +
                                  Log.errorWords(e));
                    }
                }
            }

            if (_log.shouldInfo()) {
                _log.info("Loaded " + _pingResults.size() + " HostChecker results from " + _hostsCheckFile.getName());
            }

            // Clean up stale hosts after loading to remove entries no longer in the address book
            cleanupStaleHosts();

            // Save the cleaned-up results back to file immediately to remove stale entries from hosts_check.txt
            savePingResults(true);
        } catch (Exception e) {
            if (_log.shouldWarn()) {
                _log.warn("Reading HostChecker results from " + _hostsCheckFile.getName() +
                          " failed" + Log.errorWords(e));
            }
        }
    }

    /**
     * <p>Pure decision: may the results file be rewritten now?
     * <p>Every probe asks for the file on each path it can end on, and the file
     * holds every host the address book has ever checked, so the asks are
     * coalesced: one write per {@link #SAVE_COOLDOWN_MS} while a cycle runs,
     * plus the forced ones that end it. A clock that moved backwards writes
     * rather than waits out the difference.
     *
     * @param lastSaveMs Java time of the previous write, 0 if there was none
     * @param now the current Java time
     * @param forced true when the caller needs the file on disk before it
     *               returns - the cycle end, a shutdown, a category update
     * @return true when the file should be written now
     * @since 0.9.72+
     */
    static boolean saveNow(long lastSaveMs, long now, boolean forced) {
        return forced || now < lastSaveMs || now - lastSaveMs >= SAVE_COOLDOWN_MS;
    }

    /**
     * <p>Save the recorded results to hosts_check.txt, coalescing the requests
     * one probe cycle makes.
     */
    private void savePingResults() {
        savePingResults(false);
    }

    /**
     * <p>Save the recorded results to hosts_check.txt.
     * <p>A probe asks for the file on every path it can end on - local hit,
     * remote fetch, ping, and the two HEAD fallbacks - so a 200-host cycle
     * rewrote the whole file between 200 and 1,000 times. The file is 120KB on
     * a live install and one rewrite costs 0.4ms of CPU, so the cost is the
     * bytes, not the time: 22MB per 200 rewrites measured, up to 2.6GB a day of
     * writing the same file on a router that checks hourly.
     *
     * @param forced write the file even if it was written moments ago - the
     *               cycle end, a shutdown, and a category update all do
     */
    private void savePingResults(boolean forced) {
        long now = System.currentTimeMillis();
        if (!saveNow(_lastSaveMs, now, forced)) {
            return;
        }
        _lastSaveMs = now;
        try {
            // Clean up stale hosts before saving to ensure we don't persist entries for deleted hosts
            cleanupStaleHosts();

            // Ensure we have absolute path and directory exists
            String absolutePath = _hostsCheckFile.getAbsolutePath();

            // Ensure parent directory exists
            File parentDir = _hostsCheckFile.getParentFile();
            if (!parentDir.exists()) {
                parentDir.mkdirs();
            }

            // Write file with explicit error handling
            StringBuilder content = new StringBuilder();
            content.append("# I2P+ Address Book Host Check\n");
            content.append("# Format: timestamp,host,reachable,category,responseTime,leaseSetTypes\n");
            content.append("# Generated: ").append(new Date()).append("\n\n");

            List<Map.Entry<String, PingResult>> sortedEntries = new ArrayList<>(_pingResults.entrySet());
            sortedEntries.sort(PING_TIMESTAMP_COMPARATOR);

            for (Map.Entry<String, PingResult> entry : sortedEntries) {
                String hostname = entry.getKey();
                PingResult result = entry.getValue();
                content.append(result.timestamp).append(",").append(hostname)
                       .append(",").append(result.reachable ? "y" : "n")
                       .append(",").append(result.category != null ? result.category : "unknown")
                       .append(",").append(result.responseTime)
                       .append(",").append(result.leaseSetTypes != null ? result.leaseSetTypes : "[]")
                       .append("\n");
            }

            // Write using Files.write with explicit options
            Path path = Paths.get(absolutePath);
            Files.write(path, content.toString().getBytes(StandardCharsets.UTF_8),
                StandardOpenOption.CREATE,
                StandardOpenOption.TRUNCATE_EXISTING,
                StandardOpenOption.WRITE);

        } catch (IOException e) {
            if (_log.shouldError()) {
                _log.error("Cannot save the HostChecker results -> The file is not written" +
                           "\n* Reason: " + DataHelper.messageOf(e) + " * File: " + FileUtil.displayPath(_hostsCheckFile));
            }
        } catch (Exception e) {
            if (_log.shouldError())
                _log.error("Cannot save the HostChecker results -> The file is not written" +
                           "\n* Reason: " + DataHelper.messageOf(e), e);
        }
    }

    /**
     * <p>Write cleaned hosts_check.txt file with only valid entries.
     *
     * @param validLines the cleaned lines to write, in order, headers included
     * @throws IOException if the hosts_check.txt file cannot be opened or written
     */
    private void writeCleanHostsCheckFile(List<String> validLines) throws IOException {
        try (BufferedWriter writer = new BufferedWriter(new OutputStreamWriter(new BufferedOutputStream(new FileOutputStream(_hostsCheckFile)), StandardCharsets.UTF_8))) {
            for (String line : validLines) {
                writer.write(line);
                writer.newLine();
            }
        }
    }

    /**
     * <p>Get destination for a hostname from naming service.
     *
     * @param hostname the host name to look up
     * @return the destination, or null if the naming service has no entry
     */
    private Destination getDestination(String hostname) {
        return _namingService.lookup(hostname);
    }

    /**
     * <p>Get all hostnames from the naming service, from the address book the
     * checker probes. The book is named in the options so a naming service that
     * merges several books - the hosts-file service does - cannot widen the
     * probe set to the operator's private or master entries.
     *
     * @return the all hostnames
     */
    private Set<String> getAllHostnames() {
        Set<String> hostnames = new HashSet<>();

        // Use NamingService.getNames() to get all hostnames
        Properties options = new Properties();
        options.setProperty("list", PROBE_BOOK);
        options.setProperty("file", PROBE_BOOK);
        Set<String> names = _namingService.getNames(options);
        if (names != null) {
            hostnames.addAll(names);
        }
        return hostnames;
    }

    /**
     * <p>Remove hosts from _pingResults that are no longer in the address book
     * This prevents stale entries from accumulating in hosts_check.txt.
     */
    private void cleanupStaleHosts() {
        try {
            Set<String> currentHostnames = getAllHostnames();
            Set<String> cachedHostnames = new HashSet<>(_pingResults.keySet());

            // Safety check: only run cleanup if we have current hosts from the naming service
            // This prevents removing all hosts during startup when naming service might not be ready
            if (currentHostnames.isEmpty() && !cachedHostnames.isEmpty()) {
                if (_log.shouldDebug()) {
                    _log.debug("HostChecker cleanup skipped: no current hosts available");
                }
                return;
            }

            // Remove hosts from cache that are no longer in the address book
            int removedCount = 0;
            for (String cachedHostname : cachedHostnames) {
                if (!currentHostnames.contains(cachedHostname)) {
                    _pingResults.remove(cachedHostname);
                    removedCount++;

                    if (_log.shouldDebug()) {
                        _log.debug("Removed stale host from HostChecker cache: " + cachedHostname);
                    }
                }
            }

            if (removedCount > 0 && _log.shouldInfo()) {
                _log.info("HostChecker cleanup -> Removed " + removedCount + " stale hosts from hosts_check.txt");
            }
        } catch (Exception e) {
            if (_log.shouldWarn()) {
                _log.warn("Removing stale hosts from hosts_check.txt failed" +
                          Log.errorWords(e));
            }
        }
    }

    /**
     * <p>Download categories file from notbob.i2p
     * Falls back to existing stale categories.txt if download fails.
     */
    private void downloadCategories() {
        boolean downloadSuccess = false;
        boolean hadExistingFile = _categoriesFile.exists();
        long existingSize = hadExistingFile ? _categoriesFile.length() : 0;

        // Download to a temporary file first for better control
        File tempFile = new File(_categoriesFile.getAbsolutePath() + ".tmp");

        try {
            String categoryUrl = "http://notbob.i2p/graphs/cats.txt";

            // Wait for HTTP proxy to be ready
            if (_log.shouldInfo()) {
                _log.info("Waiting " + (CATEGORY_DOWNLOAD_DELAY_MS/1000) + "s before downloading categories from " + categoryUrl);
            }
            Thread.sleep(CATEGORY_DOWNLOAD_DELAY_MS);

            if (_log.shouldInfo()) {
                _log.info("Downloading categories from " + categoryUrl + " to temp file");
            }

            // Delete any existing temp file
            if (tempFile.exists()) {
                tempFile.delete();
            }

            EepGet get = new EepGet(_context, "127.0.0.1", 4444, 3, tempFile.getAbsolutePath(), categoryUrl);
            get.addHeader("User-Agent", "I2P+ HostChecker");
            boolean fetchSuccess = get.fetch(CATEGORY_CONNECT_TIMEOUT, CATEGORY_TOTAL_TIMEOUT, CATEGORY_INACTIVITY_TIMEOUT);

            if (fetchSuccess && tempFile.exists() && tempFile.length() > 0) {
                if (_log.shouldInfo()) {
                    _log.info("Downloaded categories to temp file: " + tempFile.length() + " bytes");
                }

                // Read the downloaded content to verify it's valid
                List<String> downloadedLines = new ArrayList<>();
                int dataLineCount = 0;
                try (BufferedReader reader = new BufferedReader(new InputStreamReader(new BufferedInputStream(new FileInputStream(tempFile)), StandardCharsets.UTF_8))) {
                    String line;
                    while ((line = reader.readLine()) != null) {
                        downloadedLines.add(line);
                        if (!line.trim().isEmpty() && !line.startsWith("#")) {
                            dataLineCount++;
                        }
                    }
                }

                if (dataLineCount > 0) {
                    if (_log.shouldInfo()) {
                        _log.info("Downloaded " + dataLineCount + " entries from notbob.i2p");
                    }

                    // Now write to the final file with header
                    try (BufferedWriter writer = new BufferedWriter(new OutputStreamWriter(new BufferedOutputStream(new FileOutputStream(_categoriesFile)), StandardCharsets.UTF_8))) {
                        writer.write("# I2P+ Address Book Host Categories");
                        writer.newLine();
                        writer.write("# Format: hostname,category");
                        writer.newLine();
                        writer.write("# Source: http://notbob.i2p/graphs/cats.txt");
                        writer.newLine();
                        writer.write("# Generated: " + _DATE_FORMAT.get().format(new Date()));
                        writer.newLine();
                        writer.newLine();

                        // Write all downloaded data lines (skipping any existing headers in the download)
                        for (String line : downloadedLines) {
                            if (!line.trim().isEmpty() && !line.startsWith("#")) {
                                writer.write(line);
                                writer.newLine();
                            }
                        }
                    }

                    // Delete temp file
                    tempFile.delete();

                    // Reload categories into memory
                    loadCategories();

                    // Update hosts_check.txt with new categories and add new hosts
                    updateHostsWithCategories();

                    downloadSuccess = true;

                    if (_log.shouldInfo()) {
                        _log.info("Successfully downloaded categories to " + FileUtil.displayPath(_categoriesFile) +
                                 " (" + _categoriesFile.length() + " bytes, was " + existingSize + " bytes)");
                    }
                } else {
                    if (_log.shouldWarn()) {
                        _log.warn("Downloaded categories file has no valid entries");
                    }
                }
            } else {
                if (_log.shouldWarn()) {
                    _log.warn("Failed to download categories from notbob.i2p -> Retrying");
                }
            }
        } catch (Exception e) {
            if (_log.shouldWarn()) {
                _log.warn("Downloading the categories from notbob.i2p failed" +
                          Log.errorWords(e));
            }
        } finally {
            // Clean up temp file
            if (tempFile.exists()) {
                tempFile.delete();
            }
        }

        // If download failed but we have an existing stale file, continue with that
        if (!downloadSuccess && hadExistingFile) {
            if (_log.shouldInfo()) {
                _log.info("Using stale categories.txt file at " + FileUtil.displayPath(_categoriesFile));
            }
            // Still update hosts_check.txt with existing categories
            updateHostsWithCategories();
        }

        // Mark category download as complete and track success
        _categoriesDownloaded.set(true);
        _categoriesDownloadSuccessful.set(downloadSuccess);
    }

    /**
     * <p>Write cleaned categories.txt file with only valid entries (no empty lines).
     *
     * @param validLines the cleaned lines to write, in order, headers included
     * @throws IOException if the categories.txt file cannot be opened or written
     */
    private void writeCleanCategoriesFile(List<String> validLines) throws IOException {
        try (BufferedWriter writer = new BufferedWriter(new OutputStreamWriter(new BufferedOutputStream(new FileOutputStream(_categoriesFile)), StandardCharsets.UTF_8))) {
            for (String line : validLines) {
                writer.write(line);
                writer.newLine();
            }
        }
    }

    /**
     * <p>Load categories from categories.txt file.
     */
    private void loadCategories() {
        if (_hostCategories == null) {
            _hostCategories = new ConcurrentHashMap<>();
        }

        if (!_categoriesFile.exists()) {
            if (_log.shouldInfo()) {
                _log.info("Categories file not found at " + FileUtil.displayPath(_categoriesFile));
            }
            return;
        }

        List<String> validLines = new ArrayList<>();
        boolean hasEmptyLines = false;

        try (BufferedReader reader = new BufferedReader(new InputStreamReader(new BufferedInputStream(new FileInputStream(_categoriesFile)), StandardCharsets.UTF_8))) {
            String line;
            int lineCount = 0;
            int entryCount = 0;
            while ((line = reader.readLine()) != null) {
                String trimmedLine = line.trim();
                if (trimmedLine.isEmpty()) {
                    hasEmptyLines = true;
                    continue;
                }
                if (trimmedLine.startsWith("#")) {
                    validLines.add(line);
                    continue;
                }

                // Format: hostname,category
                String[] parts = COMMA_SPLIT.split(trimmedLine, 2);
                if (parts.length == 2) {
                    String hostname = parts[0].trim();
                    String category = parts[1].trim().toLowerCase(Locale.US);
                    _hostCategories.put(hostname, category);
                    validLines.add(line);
                    entryCount++;
                }
                lineCount++;
            }

            if (_log.shouldInfo()) {
                _log.info("Loaded " + entryCount + " host categories from " + _categoriesFile.getName() + " (total lines: " + lineCount + ")");
            }

            // Clean up the file if we found empty lines
            if (hasEmptyLines) {
                if (_log.shouldInfo()) {
                    _log.info("Cleaning up " + validLines.size() + " lines from categories.txt (removing empty lines)");
                }
                try {
                    writeCleanCategoriesFile(validLines);
                    if (_log.shouldInfo()) {
                        _log.info("Cleaned up empty lines from categories.txt");
                    }
                } catch (Exception e) {
                    if (_log.shouldWarn()) {
                        _log.warn("Cleaning empty lines from categories.txt failed" +
                                  Log.errorWords(e));
                    }
                }
            }
        } catch (Exception e) {
            if (_log.shouldWarn()) {
                _log.warn("Reading the categories from " + _categoriesFile.getName() +
                          " failed" + Log.errorWords(e));
            }
        }
    }

    /**
     * <p>Get category for a hostname.
     * @param hostname the host to look up, as spelled in the categories file
     * @return the category name, or null if the host is uncategorized
     */
    public String getCategory(String hostname) {
        return _hostCategories.get(hostname);
    }

    /**
     * <p>Get description for a category.
     * @param category the category name
     * @return the category description, or the category itself if unknown
     */
    public String getCategoryDescription(String category) {
        if (category == null || category.isEmpty()) {
            category = "unknown";
        }
        switch (category) {
            case "cryptocoin": return _t("Cryptocurrency related services");
            case "drugs": return _t("Controlled substances marketplaces");
            case "ebook": return _t("E-book libraries and publishing");
            case "filehost": return _t("File hosting and storage services");
            case "fileshare": return _t("Peer-to-peer file sharing");
            case "forum": return _t("Discussion forums and message boards");
            case "gallery": return _t("Image galleries and photo sharing");
            case "game": return _t("Gaming servers and communities");
            case "git": return _t("Git repositories and code hosting");
            case "help": return _t("Help and support resources");
            case "humanrights": return _t("Human rights and civil liberties");
            case "i2p": return _t("Official I2P infrastructure services");
            case "news": return _t("News and media outlets");
            case "pastebin": return _t("Text/code paste services");
            case "personal": return _t("Personal websites and blogs");
            case "radio": return _t("Internet radio and streaming");
            case "search": return _t("Search engines and directories");
            case "software": return _t("Software repositories and downloads");
            case "stats": return _t("Statistics and analytics");
            case "tool": return _t("Utilities and web tools");
            case "tracker": return _t("Torrent and content trackers");
            case "uhoh": return _t("Conspiracy / Religious content");
            case "unknown": return _t("Unclassified or pending review");
            case "untested": return _t("Not yet categorized");
            case "video": return _t("Video streaming and media");
            case "wiki": return _t("Wiki and collaborative documentation");
            case "wip": return _t("Work in progress / development");
            default: return category;
        }
    }

    /**
     * <p>Helper method to create PingResult with category.
     *
     * @param reachable true if the host was found reachable
     * @param timestamp time the result was recorded, in Java ms
     * @param responseTime round-trip time in ms, or -1 when not measured
     * @param hostname used to look up the category from _hostCategories
     * @return PingResult with category (or null if unknown) and no leaseSetTypes
     */
    private PingResult createPingResult(boolean reachable, long timestamp, long responseTime, String hostname) {
        String category = _hostCategories.get(hostname);
        return new PingResult(reachable, timestamp, responseTime, category, null);
    }

    /**
     * <p>Helper method to create PingResult with category and leaseSetTypes.
     * An existing non-empty leaseSetTypes string is kept when the new lookup
     * brings nothing or the same value, so a transient failure cannot erase
     * known-good types.
     *
     * @param reachable true if the host was found reachable
     * @param timestamp time the result was recorded, in Java ms
     * @param responseTime round-trip time in ms, or -1 when not measured
     * @param hostname used to look up the category from _hostCategories
     * @param leaseSetTypes LeaseSet types string like "[6,4]", or null or "[]"
     *                      to keep any previously recorded value
     * @return a new PingResult with the category (or null if unknown) and the
     *         effective leaseSetTypes
     */
    private PingResult createPingResult(boolean reachable, long timestamp, long responseTime, String hostname, String leaseSetTypes) {
        String category = _hostCategories.get(hostname);

        PingResult existing = _pingResults.get(hostname);
        // Preserve existing leaseSetTypes when current lookup returns nothing
        // or returns the same value — avoids replacing a known-good types string
        // with "[]" from a transient lookup failure. Only overwrite when the new
        // lookup returns a genuinely different non-empty set.
        if (existing != null && existing.leaseSetTypes != null && !existing.leaseSetTypes.equals("[]") &&
            (leaseSetTypes == null || leaseSetTypes.equals("[]") || existing.leaseSetTypes.equals(leaseSetTypes))) {
            leaseSetTypes = existing.leaseSetTypes;
        }

        return new PingResult(reachable, timestamp, responseTime, category, leaseSetTypes);
    }

    /**
     * <p>Get all host categories.
     * @return the all categories
     */
    public Map<String, String> getAllCategories() {
        return new HashMap<>(_hostCategories);
    }

    /**
     * <p>Schedule periodic category download retries.
     */
    private void scheduleCategoryRetries() {
        _scheduler.scheduleWithFixedDelay(new CategoryRetryTask(),
            CATEGORY_RETRY_INTERVAL, CATEGORY_RETRY_INTERVAL, TimeUnit.MILLISECONDS);
    }

    /**
     * <p>Task to retry category downloads if they initially failed.
     */
    private class CategoryRetryTask implements Runnable {
        /** <p>Retries the subscriptions of one category later. */
        private CategoryRetryTask() {}
        @Override
        public void run() {
            Thread.currentThread().setName("CatRetry");

            if (!_running.get()) {
                return;
            }

            // Only retry if categories download was not successful
            if (!_categoriesDownloadSuccessful.get()) {
                _categoryRetryCount++;
                if (_log.shouldInfo()) {
                    _log.info("Retrying category download (attempt " + _categoryRetryCount + ")");
                }

                boolean retrySuccess = attemptCategoryDownload();

                if (retrySuccess) {
                    _categoriesDownloadSuccessful.set(true);

                    // Reload categories after successful download
                    loadCategories();

                    // Update hosts_check.txt with new category information
                    updateHostsWithCategories();

                    if (_log.shouldInfo()) {
                        _log.info("Category download successful on retry " + _categoryRetryCount +
                                 ", updated hosts_check.txt with categories");
                    }
                } else {
                    if (_log.shouldInfo()) {
                        _log.info("Category download retry " + _categoryRetryCount + " failed");
                    }
                }
            } else {
                if (_log.shouldDebug()) {
                    _log.debug("Categories already successfully downloaded, no retry needed");
                }
            }
        }
    }

    /**
     * <p>Attempt to download categories file
     * Returns true if successful, false otherwise.
     *
     * @return true if the fetch produced at least one data line and the
     *         categories file was rewritten with it, false on any fetch,
     *         validation, or write failure
     */
    private boolean attemptCategoryDownload() {
        // Download to a temporary file first for better control
        File tempFile = new File(_categoriesFile.getAbsolutePath() + ".tmp");

        try {
            String categoryUrl = "http://notbob.i2p/graphs/cats.txt";

            // Delete any existing temp file
            if (tempFile.exists()) {
                tempFile.delete();
            }

            EepGet get = new EepGet(_context, "127.0.0.1", 4444, 3, tempFile.getAbsolutePath(), categoryUrl);
            get.addHeader("User-Agent", "I2P+ HostChecker");
            boolean fetchSuccess = get.fetch(CATEGORY_CONNECT_TIMEOUT, CATEGORY_TOTAL_TIMEOUT, CATEGORY_INACTIVITY_TIMEOUT);

            if (fetchSuccess && tempFile.exists() && tempFile.length() > 0) {
                // Read the downloaded content to verify it's valid
                List<String> downloadedLines = new ArrayList<>();
                int dataLineCount = 0;
                try (BufferedReader reader = new BufferedReader(new InputStreamReader(new BufferedInputStream(new FileInputStream(tempFile)), StandardCharsets.UTF_8))) {
                    String line;
                    while ((line = reader.readLine()) != null) {
                        downloadedLines.add(line);
                        if (!line.trim().isEmpty() && !line.startsWith("#")) {
                            dataLineCount++;
                        }
                    }
                }

                if (dataLineCount > 0) {
                    // Now write to the final file with header
                    try (BufferedWriter writer = new BufferedWriter(new OutputStreamWriter(new BufferedOutputStream(new FileOutputStream(_categoriesFile)), StandardCharsets.UTF_8))) {
                        writer.write("# I2P+ Address Book Host Categories");
                        writer.newLine();
                        writer.write("# Format: hostname,category");
                        writer.newLine();
                        writer.write("# Source: http://notbob.i2p/graphs/cats.txt");
                        writer.newLine();
                        writer.write("# Generated: " + _DATE_FORMAT.get().format(new Date()));
                        writer.newLine();
                        writer.newLine();

                        // Write all downloaded data lines (skipping any existing headers in the download)
                        for (String line : downloadedLines) {
                            if (!line.trim().isEmpty() && !line.startsWith("#")) {
                                writer.write(line);
                                writer.newLine();
                            }
                        }
                    }

                    // Delete temp file
                    tempFile.delete();

                    if (_log.shouldInfo()) {
                        _log.info("Successfully downloaded categories on retry to " + _categoriesFile.getAbsolutePath() +
                                 " (" + dataLineCount + " entries)");
                    }
                    return true;
                } else {
                    if (_log.shouldWarn()) {
                        _log.warn("Downloaded categories file on retry has no valid entries");
                    }
                    return false;
                }
            } else {
                if (_log.shouldWarn()) {
                    _log.warn("Failed to download categories on retry, result: " + fetchSuccess);
                }
                return false;
            }
        } catch (Exception e) {
            if (_log.shouldWarn()) {
                _log.warn("Retrying the category download failed" + Log.errorWords(e));
            }
            return false;
        } finally {
            // Clean up temp file
            if (tempFile.exists()) {
                tempFile.delete();
            }
        }
    }

    /**
     * <p>Refresh categories at the start of each HostChecker cycle
     * Attempts to download fresh categories from notbob.i2p, falls back to existing file.
     */
    private void refreshCategories() {
        boolean downloadSuccess = false;
        boolean hadExistingFile = _categoriesFile.exists();

        // Download to a temporary file first for better control
        File tempFile = new File(_categoriesFile.getAbsolutePath() + ".tmp");

        try {
            String categoryUrl = "http://notbob.i2p/graphs/cats.txt";

            if (_log.shouldInfo()) {
                _log.info("Refreshing categories from " + categoryUrl);
            }

            // Delete any existing temp file
            if (tempFile.exists()) {
                tempFile.delete();
            }

            EepGet get = new EepGet(_context, "127.0.0.1", 4444, 1, tempFile.getAbsolutePath(), categoryUrl);
            get.addHeader("User-Agent", "I2P+ HostChecker");
            boolean fetchSuccess = get.fetch(CATEGORY_CONNECT_TIMEOUT, CATEGORY_TOTAL_TIMEOUT, CATEGORY_INACTIVITY_TIMEOUT);

            if (fetchSuccess && tempFile.exists() && tempFile.length() > 0) {
                // Read the downloaded content to verify it's valid
                List<String> downloadedLines = new ArrayList<>();
                int dataLineCount = 0;
                try (BufferedReader reader = new BufferedReader(new InputStreamReader(new BufferedInputStream(new FileInputStream(tempFile)), StandardCharsets.UTF_8))) {
                    String line;
                    while ((line = reader.readLine()) != null) {
                        downloadedLines.add(line);
                        if (!line.trim().isEmpty() && !line.startsWith("#")) {
                            dataLineCount++;
                        }
                    }
                }

                if (dataLineCount > 0) {
                    // Now write to the final file with header
                    try (BufferedWriter writer = new BufferedWriter(new OutputStreamWriter(new BufferedOutputStream(new FileOutputStream(_categoriesFile)), StandardCharsets.UTF_8))) {
                        writer.write("# I2P+ Address Book Host Categories");
                        writer.newLine();
                        writer.write("# Format: hostname,category");
                        writer.newLine();
                        writer.write("# Source: http://notbob.i2p/graphs/cats.txt");
                        writer.newLine();
                        writer.write("# Generated: " + _DATE_FORMAT.get().format(new Date()));
                        writer.newLine();
                        writer.newLine();

                        // Write all downloaded data lines (skipping any existing headers in the download)
                        for (String line : downloadedLines) {
                            if (!line.trim().isEmpty() && !line.startsWith("#")) {
                                writer.write(line);
                                writer.newLine();
                            }
                        }
                    }

                    // Delete temp file
                    tempFile.delete();

                    downloadSuccess = true;
                    if (_log.shouldInfo()) {
                        _log.info("Successfully refreshed categories from notbob.i2p (" + dataLineCount + " entries)");
                    }
                } else {
                    if (_log.shouldInfo()) {
                        _log.info("Downloaded categories file has no valid entries, using existing");
                    }
                }
            } else {
                if (_log.shouldInfo()) {
                    _log.info("Failed to refresh categories from notbob.i2p, using existing categories.txt");
                }
            }
        } catch (Exception e) {
            if (_log.shouldWarn()) {
                _log.warn("Refreshing the categories failed" + Log.errorWords(e));
            }
        } finally {
            // Clean up temp file
            if (tempFile.exists()) {
                tempFile.delete();
            }
        }

        // Always reload categories into memory (either from new download or existing file)
        if (downloadSuccess || hadExistingFile) {
            loadCategories();
            updateHostsWithCategories();
        }
    }

    /**
     * <p>Update hosts_check.txt with category information after successful category download.
     */
    private void updateHostsWithCategories() {
        try {
            int updatedCount = 0;
            int addedCount = 0;

            for (Map.Entry<String, PingResult> entry : _pingResults.entrySet()) {
                String hostname = entry.getKey();
                PingResult existingResult = entry.getValue();
                String category = _hostCategories.get(hostname);

                if (category != null && !category.equals(existingResult.category)) {
                    PingResult updatedResult = new PingResult(existingResult.reachable,
                                                           existingResult.timestamp,
                                                           existingResult.responseTime,
                                                           category,
                                                           existingResult.leaseSetTypes);
                    _pingResults.put(hostname, updatedResult);
                    updatedCount++;

                    if (_log.shouldDebug()) {
                        _log.debug("Updated category for " + hostname + ": " + category);
                    }
                }
            }

            for (Map.Entry<String, String> entry : _hostCategories.entrySet()) {
                String hostname = entry.getKey();
                if (!_pingResults.containsKey(hostname)) {
                    String category = entry.getValue();
                    long timestamp = System.currentTimeMillis();
                    PingResult newResult = new PingResult(false, timestamp, -1, category);
                    _pingResults.put(hostname, newResult);
                    addedCount++;

                    if (_log.shouldDebug()) {
                        _log.debug("Added new host with category: " + hostname + " -> " + category);
                    }
                }
            }

            if (updatedCount > 0 || addedCount > 0) {
                savePingResults(true);

                if (_log.shouldInfo()) {
                    String msg = "Updated categories for " + updatedCount + " hosts";
                    if (addedCount > 0) {
                        msg += ", added " + addedCount + " new hosts from categories.txt";
                    }
                    _log.info(msg);
                }
            } else {
                if (_log.shouldInfo()) {
                    _log.info("No host categories needed updating in hosts_check.txt");
                }
            }

        } catch (Exception e) {
            if (_log.shouldWarn()) {
                _log.warn("Updating the hosts with the new categories failed" +
                          Log.errorWords(e));
            }
        }
    }

    /**
     * <p>Task to ping all destinations in address book.
     */
    private class PingTask implements Runnable {
        /** <p>Pings one host to check it is still up. */
        private PingTask() {}
        @Override
        public void run() {
            // Set custom thread name for better debugging
            Thread.currentThread().setName("HostChecker");

            if (!_running.get()) {
                return;
            }

            // Skip if previous cycle is still in progress
            if (!_cycleInProgress.compareAndSet(false, true)) {
                if (_log.shouldInfo()) {
                    _log.info("Skipping HostChecker cycle - previous cycle still in progress");
                }
                return;
            }

            // Refresh categories from notbob.i2p at the start of each cycle
            refreshCategories();

            // Get all hostnames and randomize order
            Set<String> allHostnamesSet = getAllHostnames();
            List<String> shuffled = new ArrayList<>(allHostnamesSet);
            Collections.shuffle(shuffled, _context.random());
            int addressBookSize = shuffled.size();
            List<String> allHostnames = probeSet(shuffled, MAX_HOSTS_PER_CYCLE);
            int probed = allHostnames.size();

            // Wait for socket manager to be fully ready
            try {
                Thread.sleep(5000);
                if (_log.shouldInfo()) {
                    _log.info("Starting HostChecker cycle for address book with " + addressBookSize + " entries"
                              + (probed < addressBookSize ? " -> Probing " + probed + " of them" : ""));
                }
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                if (_log.shouldWarn()) {
                    _log.warn("HostChecker startup delay interrupted" + Log.errorWords(e));
                }
                _cycleInProgress.set(false);
                return;
            }

            long cycleStartTime = System.currentTimeMillis();

            try {
                int total = 0;
                int success = 0;
                int skipped = 0;

                // Create shared socket manager for all pings in this cycle.
                // Scale outbound tunnels to the concurrency limit but cap at
                // MAX_SHARED_PING_TUNNELS — pings are a bonus check (never
                // downgrade an LS-up host), and each tunnel costs a network
                // build on an already busy router.
                if (_sharedPingSocketManager == null || _sharedPingSocketManager.isDestroyed()) {
                    _sharedPingSocketManager = I2PSocketManagerFactory.createManager(
                        createPingSessionOptions("HostChecker", 2, Math.min(_maxConcurrent, MAX_SHARED_PING_TUNNELS)));
                }

                // Create a list of ping tasks to run concurrently
                List<Future<Void>> futures = new ArrayList<>();
                // The hosts this cycle sent a probe to. The results map holds
                // every host the address book has ever checked, so the cycle's
                // own reachability has to be counted out of this set.
                Set<String> checked = new HashSet<>(probed);

                for (String hostname : allHostnames) {
                    if (!_running.get()) {
                        break;
                    }

                    // Check if router is shutting down or restarting
                    if (_context instanceof RouterContext) {
                        RouterContext routerContext = (RouterContext) _context;
                        Router router = routerContext.router();
                        boolean isShuttingDown = router.gracefulShutdownInProgress() || router.isFinalShutdownInProgress();
                        boolean isRestarting = router.isRestarting();

                        // Check for graceful shutdown in progress
                        if (isShuttingDown || isRestarting) {
                            if (_log.shouldInfo()) {
                                _log.info("HostChecker stopping -> Router is " + (isShuttingDown ? "shutting down" : "restarting"));
                            }
                            break;
                        }
                    }

                    Destination dest = getDestination(hostname);
                    boolean isBlacklisted = isHostBlacklisted(hostname);

                    if (dest != null && !isBlacklisted) {
                        total++;
                        checked.add(hostname);

                        // Submit ping task for concurrent execution with semaphore limit
                        Future<Void> future = _scheduler.submit(new Callable<Void>() {
                            @Override
                            public Void call() throws Exception {
                                // Limit concurrent pings. The acquire sits outside the
                                // try that releases: an interrupted wait takes nothing,
                                // and the finally decremented anyway, so every aborted
                                // ping left the cap one wider for the life of the
                                // addressbook.
                                _pingSemaphore.acquire();
                                try {
                                    if (_log.shouldInfo()) {
                                        _log.info("Starting HostChecker for " + hostname);
                                    }
                                    testDestination(hostname);
                                    return null;
                                } finally {
                                    _pingSemaphore.release();
                                }
                            }
                        });
                        futures.add(future);
                    } else {
                        skipped++;
                        if (_log.shouldInfo()) {
                            if (dest == null) {
                                _log.info("Skipping entry with empty destination: " + hostname);
                            } else {
                                _log.info("Skipping blacklisted host: " + hostname);
                            }
                        }
                    }
                }

                // Wait for all pings to complete
                for (Future<Void> future : futures) {
                    try {
                        future.get(PING_TASK_TIMEOUT, TimeUnit.MILLISECONDS);
                    } catch (TimeoutException te) {
                        future.cancel(true);
                        if (_log.shouldWarn()) {
                            _log.warn("Timed out waiting for HostChecker task after " +
                                      PING_TASK_TIMEOUT + "ms");
                        }
                    } catch (Exception e) {
                        if (_log.shouldWarn()) {
                            _log.warn("Waiting for the HostChecker task failed" +
                                      Log.errorWords(e));
                        }
                    }
                }

                // Count successful probes of this cycle only - the results map
                // also holds every host an earlier cycle checked.
                success = countReachable(_pingResults, checked);

                // Calculate cycle duration
                long cycleDuration = System.currentTimeMillis() - cycleStartTime;
                long cycleDurationMinutes = cycleDuration / 60000;
                long cycleDurationSeconds = (cycleDuration / 1000) % 60;

                if (_log.shouldInfo()) {
                    String durationStr = cycleDurationMinutes > 0
                        ? cycleDurationMinutes + "m " + cycleDurationSeconds + "s"
                        : cycleDurationSeconds + "s";
                    _log.info("HostChecker cycle completed in " + durationStr + " -> Reachable: " +
                              success + " * Probed: " + total + " * Skipped: " + skipped);
                }

                // Adjust interval if cycle takes too long
                long configuredIntervalMinutes = _pingInterval / 60000;
                long bufferMinutes = 3;

                if (cycleDurationMinutes > 0 && configuredIntervalMinutes > 0 && cycleDurationMinutes > configuredIntervalMinutes) {
                    long newInterval = cycleDuration + (bufferMinutes * 60000);
                    if (_log.shouldWarn()) {
                        _log.warn("HostChecker cycle took " + DataHelper.formatDuration(cycleDuration) +
                                  " -> Exceeds the configured interval of " +
                                  DataHelper.formatDuration(_pingInterval) +
                                  "\n* Adjusting the interval to " + DataHelper.formatDuration(newInterval));
                    }
                    _pingInterval = newInterval;
                    reschedulePingTask();
                }

                // Save ping results to file after each cycle
                savePingResults(true);
            } catch (Exception e) {
                if (_log.shouldWarn()) {
                    _log.warn("HostChecker cycle failed" + Log.errorWords(e));
                }
            } finally {
                if (_sharedPingSocketManager != null && !_sharedPingSocketManager.isDestroyed()) {
                    try {
                        _sharedPingSocketManager.destroySocketManager();
                        if (_log.shouldDebug()) {
                            _log.debug("Destroyed shared HostChecker SocketManager");
                        }
                    } catch (Exception e) {
                        if (_log.shouldWarn()) {
                            _log.warn("Destroying the shared HostChecker SocketManager failed" +
                                      Log.errorWords(e));
                        }
                    }
                    _sharedPingSocketManager = null;
                }
                _cycleInProgress.set(false);
            }
        }
    }

    /**
     * <p>The form a host is stored and looked up in the blacklist with: trimmed and
     * case-folded with ROOT rather than the JVM's default locale. The loader and
     * the lookup must both use this - under tr and az an ASCII 'I' folds to a
     * dotless ı, so a host stored with one fold and searched for with the other
     * simply would not be found, and a host the operator excluded would get
     * pinged anyway. Package-visible so the fold can be pinned by test.
     *
     * @param host the host as read from the blacklist file or from a check request
     * @return the blacklist key for that host
     * @since 0.9.72+
     */
    static String blacklistKey(String host) {
        return host.trim().toLowerCase(Locale.ROOT);
    }

    /** <p>Reads the blacklisted hosts from the file. */
    private void loadBlacklist() {
        try {
            if (!_blacklistFile.exists()) {
                _blacklistedHosts.clear();
                _blacklistLastModified = 0;
                return;
            }

            long lastModified = _blacklistFile.lastModified();
            if (lastModified == _blacklistLastModified) {
                return;
            }

            Set<String> newBlacklist = new HashSet<>();
            List<String> lines = Files.readAllLines(_blacklistFile.toPath());
            for (String line : lines) {
                line = blacklistKey(line);
                if (!line.isEmpty() && !line.startsWith("#")) {
                    newBlacklist.add(line);
                }
            }

            synchronized (this) {
                _blacklistedHosts = newBlacklist;
                _blacklistLastModified = lastModified;
            }

            if (_log.shouldInfo()) {
                _log.info("Loaded " + _blacklistedHosts.size() + " blacklisted hosts from " + _blacklistFile.getName());
            }
        } catch (Exception e) {
            if (_log.shouldWarn()) {
                _log.warn("Reading the blacklist from " + _blacklistFile.getName() +
                          " failed" + Log.errorWords(e));
            }
        }
    }

    /**
     * <p>Checks whether a host is excluded from checking.
     *
     * @param hostname the host to check
     * @return true if the host is blacklisted
     */
    private boolean isHostBlacklisted(String hostname) {
        try {
            loadBlacklist();
            synchronized (this) {
                return _blacklistedHosts.contains(blacklistKey(hostname));
            }
        } catch (Exception e) {
            if (_log.shouldDebug()) {
                _log.debug("Error checking blacklist for " + hostname + ": " + DataHelper.messageOf(e));
            }
            return false;
        }
    }

    /**
     * <p>Format LeaseSet encryption types as a string like "[0]" or "[4,0]".
     *
     * @param leaseSet the LeaseSet to inspect, v1 or v2; a null value, or one
     *                 whose encryption keys cannot be read, yields "[]"
     * @return the encryption type codes joined without spaces inside square
     *         brackets, or "[]" when no types were found
     */
    private static String formatLeaseSetTypes(LeaseSet leaseSet) {
        if (leaseSet == null) {
            return "[]";
        }

        List<Integer> types = new ArrayList<>();

        // Check for LeaseSet2 type (multiple encryption keys)
        if (leaseSet.getType() == DatabaseEntry.KEY_TYPE_LS2) {
            // LeaseSet2 supports multiple encryption keys
            try {
                Method getEncryptionKeys = leaseSet.getClass().getMethod("getEncryptionKeys");
                @SuppressWarnings("unchecked")
                List<PublicKey> keys = (List<PublicKey>) getEncryptionKeys.invoke(leaseSet);

                if (keys != null && !keys.isEmpty()) {
                    for (PublicKey key : keys) {
                        try {
                            Method getType = key.getClass().getMethod("getType");
                            EncType encType = (EncType) getType.invoke(key);
                            if (encType != null) {
                                types.add(encType.getCode());
                            }
                        } catch (Exception e) {
                            // Ignore errors getting encryption type
                        }
                    }
                }
            } catch (Exception e) {
                // Ignore reflection errors
            }
        } else {
            // LeaseSet type 1 - single encryption key
            try {
                Method getEncryptionKey = leaseSet.getClass().getMethod("getEncryptionKey");
                PublicKey key = (PublicKey) getEncryptionKey.invoke(leaseSet);
                if (key != null) {
                    try {
                        Method getType = key.getClass().getMethod("getType");
                        EncType encType = (EncType) getType.invoke(key);
                        if (encType != null) {
                            types.add(encType.getCode());
                        }
                    } catch (Exception e) {
                        // Ignore errors getting encryption type
                    }
                }
            } catch (Exception e) {
                // Ignore reflection errors
            }
        }

        if (types.isEmpty()) {
            return "[]";
        }

        // Join without spaces to match format [6,4] not [6, 4]
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < types.size(); i++) {
            if (i > 0) sb.append(",");
            sb.append(types.get(i));
        }
        return "[" + sb.toString() + "]";
    }

    /**
     * <p>Looks up a localized string in the message bundle.
     *
     * @param s the message key in the addressbook bundle
     * @return the translated string, or s itself if no translation exists
     */
    private static String _t(String s) {return Messages.getString(s);}

    /**
     * <p>Test method.
     *
     * @param args command line arguments, unused
     * @throws Exception if the test run cannot be started or stopped
     */
    public static void main(String[] args) throws Exception {
        // Use default naming service (blockfile format)
        HostChecker tester = new HostChecker();

        tester.start();
        // Run for 5 minutes for testing
        Thread.sleep(5 * (long) 60 * 1000);
        tester.stop();

        // Use I2P's logger for output
        I2PAppContext ctx = I2PAppContext.getGlobalContext();
        Log log = ctx.logManager().getLog(HostChecker.class);

        if (log.shouldInfo())
            log.info("HostChecker results:");
        for (Map.Entry<String, PingResult> entry : tester.getAllPingResults().entrySet()) {
            PingResult result = entry.getValue();
            if (log.shouldInfo())
                log.info(entry.getKey() + ": " + result + (result.reachable ? " (" + result.responseTime + "ms)" : ""));
        }
    }

}
