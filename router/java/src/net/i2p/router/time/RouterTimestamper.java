package net.i2p.router.time;

import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.StringTokenizer;
import java.util.concurrent.CopyOnWriteArrayList;
import net.i2p.I2PAppContext;
import net.i2p.data.DataHelper;
import net.i2p.time.Timestamper;
import net.i2p.util.Addresses;
import net.i2p.util.I2PThread;
import net.i2p.util.Log;

/**
 * <p>Periodically query a series of NTP servers and update any associated
 * listeners.  It tries the NTP servers in order, contacting them using
 * SNTP (UDP port 123).
 *
 * @since 0.9.1 moved from net.i2p.time
 */
public class RouterTimestamper extends Timestamper {
    /** <p>The app context. */
    private final I2PAppContext _context;
    /** <p>Logger, may be null before the context is ready. */
    private Log _log;
    /** <p>The NTP server names configured. */
    private final List<String> _servers;
    /** <p>NTP servers grouped by priority. */
    private List<List<String>> _priorityServers;
    /** <p>Listeners notified of clock updates. */
    private final List<UpdateListener> _listeners;
    /** <p>Interval between queries, in ms. */
    private int _queryFrequency;
    /** <p>Servers queried per round. */
    private int _concurringServers;
    /** <p>Query rounds failed in a row. */
    private int _consecutiveFails;
    /** <p>True while NTP is disabled. */
    private volatile boolean _disabled;
    /** <p>True to run the thread as a daemon. */
    private final boolean _daemon;
    /** <p>True once the first query succeeded. */
    private volatile boolean _initialized;
    /** <p>True when the clock is well synchronized. */
    private boolean _wellSynced;
    /** <p>True while the timestamper thread runs. */
    private volatile boolean _isRunning;
    /** <p>The thread running the queries. */
    private Thread _timestamperThread;
    /** <p>Zone file for the stratum calculations. */
    private final Zones _zones;

    /** <p>Shortest query interval allowed. */
    private static final int MIN_QUERY_FREQUENCY = 5*60*1000;
    /** <p>Default query interval. */
    private static final int DEFAULT_QUERY_FREQUENCY = 11*60*1000;
    /** <p>Default NTP servers, comma separated. */
    private static final String DEFAULT_SERVER_LIST = "0.pool.ntp.org,1.pool.ntp.org,2.pool.ntp.org";
    /** <p>Default setting, NTP off until enabled. */
    private static final boolean DEFAULT_DISABLED = true;
    /** <p>Number of servers to query when changing the clock. */
    private static final int DEFAULT_CONCURRING_SERVERS = 3;
    /** <p>Failed rounds before slowing down. */
    private static final int MAX_CONSECUTIVE_FAILS = 10;
    /** <p>Default query timeout, in ms. */
    private static final int DEFAULT_TIMEOUT = 10*1000;
    /** <p>Query timeout while well synced, in ms. */
    private static final int SHORT_TIMEOUT = 5*1000;
    /** <p>Time callers wait for the first query. */
    private static final long MAX_WAIT_INITIALIZATION = 45*1000L;

    /**
     * <p>Property key for the milliseconds between time queries.
     */
    public static final String PROP_QUERY_FREQUENCY = "time.queryFrequencyMs";
    /**
     * <p>Property key naming the SNTP servers to query.
     */
    public static final String PROP_SERVER_LIST = "time.sntpServerList";
    /**
     * <p>Property key that turns time synchronization off.
     */
    public static final String PROP_DISABLED = "time.disabled";
    /**
     * <p>Property key for how many SNTP servers are queried at once.
     */
    public static final String PROP_CONCURRING_SERVERS = "time.concurringServers";
    /**
     * <p>Property key holding the country of our last public IP address.
     */
    public static final String PROP_IP_COUNTRY = "i2np.lastCountry";

    /** <p>If different SNTP servers differ by more than 10s, someone is b0rked. */
    private static final int MAX_VARIANCE = 10*1000;

    /**
     * <p>Does not start. Caller MUST call {@link #startTimestamper()}.
     *
     * @param ctx the application context used to read properties and locate the router
     */
    public RouterTimestamper(I2PAppContext ctx) {
        this(ctx, null, true);
    }

    /**
     * <p>Does not start. Caller MUST call startTimestamper().
     *
     * @param ctx the application context used to read properties and locate the router
     * @param lsnr listener notified of each time update, or null to register none yet
     */
    public RouterTimestamper(I2PAppContext ctx, UpdateListener lsnr) {
        this(ctx, lsnr, true);
    }

    /**
     * <p>Does not start. Caller MUST call startTimestamper().
     *
     * @param ctx the application context used to read properties and locate the router
     * @param lsnr listener notified of each time update, or null to register none yet
     * @param daemon true to run the query thread as a daemon the JVM may abandon at shutdown
     */
    public RouterTimestamper(I2PAppContext ctx, UpdateListener lsnr, boolean daemon) {
        super();
        // moved here to prevent problems with synchronized statements.
        _servers = new ArrayList<>(3);
        _listeners = new CopyOnWriteArrayList<>();
        _context = ctx;
        _daemon = daemon;
        // DO NOT initialize _log here, stack overflow via LogManager init loop

        // Don't bother starting a thread if we are disabled.
        // This means we no longer check every 5 minutes to see if we got enabled,
        // so the property must be set at startup.
        // We still need to be instantiated since the router calls clock().getTimestamper().waitForInitialization()
        _disabled = ctx.getProperty(PROP_DISABLED, DEFAULT_DISABLED) ||
                    ctx.getBooleanProperty("i2p.vmCommSystem");
        if (_disabled) {
            _initialized = true;
            _zones = null;
            System.out.println("Warning: NTP is disabled"); // NOSONAR S106 _log not yet available
            return;
        }
        if (lsnr != null)
            _listeners.add(lsnr);
        _zones = new Zones(ctx);
        updateConfig();
    }

    /**
     * <p>Number of NTP servers in the configured list.
     *
     * @return the server count
     */
    public int getServerCount() {
        synchronized (_servers) {
            return _servers.size();
        }
    }
    /**
     * <p>NTP server at the given index in the configured list.
     *
     * @param index zero-based position within the configured server list
     * @return the NTP server address at that position in the configured list
     */
    public String getServer(int index) {
        synchronized (_servers) {
            return _servers.get(index);
        }
    }

    /**
     * <p>How often to query the NTP servers, in ms.
     *
     * @return the query frequency ms
     */
    public int getQueryFrequencyMs() { return _queryFrequency; }

    /**
     * <p>Whether NTP is disabled.
     *
     * @return true when NTP is switched off at startup, either by configuration
     *         or because the VM comm system is in use
     */
    public boolean getIsDisabled() { return _disabled; }

    /**
     * <p>Register a listener to be notified of time updates.
     *
     * @param lsnr the listener to add; adding the same listener twice registers it once
     */
    public void addListener(UpdateListener lsnr) {
            _listeners.add(lsnr);
    }
    /**
     * <p>Unregister a listener from time update notifications.
     *
     * @param lsnr the listener to remove; absent listeners are ignored
     */
    public void removeListener(UpdateListener lsnr) {
            _listeners.remove(lsnr);
    }
    /**
     * <p>Number of registered time update listeners.
     *
     * @return the listener count
     */
    public int getListenerCount() {
            return _listeners.size();
    }
    /**
     * <p>Time update listener at the given index.
     *
     * @param index zero-based position within the registered listener list
     * @return the registered time update listener at that position
     */
    public UpdateListener getListener(int index) {
            return _listeners.get(index);
    }

    /**
     * <p>Start the SNTP query thread, unless disabled or already initialized.
     */
    public void startTimestamper() {
        if (_disabled || _initialized)
            return;
        _timestamperThread = new I2PThread(this, "Timestamper", _daemon);
        _timestamperThread.setPriority(Thread.MIN_PRIORITY);
        _isRunning = true;
        _timestamperThread.start();
        _context.addShutdownTask(new Shutdown());
    }

    /**
     * <p>Wait until the initial time synchronization completes, or the timeout is reached.
     * <p>
     * The wait is a loop, not a single conditional call: a spurious wakeup, or a
     * {@code notifyAll()} from another path through this class, used to release the
     * caller while the clock was still unsynced, and router startup went on to sign
     * and verify with the wrong date. The budget is measured on a monotonic clock,
     * because the very sync being waited for moves the wall clock.
     */
    @Override
    public void waitForInitialization() {
        try {
            synchronized (this) {
                long startedOn = System.nanoTime();
                while (!_initialized) {
                    long left = initializationWaitNanos(startedOn, System.nanoTime());
                    if (left <= 0) {break;}
                    wait(left / 1000000L, (int) (left % 1000000L));
                }
            }
        } catch (InterruptedException ie) {
            Thread.currentThread().interrupt();
        }
    }

    /**
     * <p>Nanoseconds left before the initialization wait gives up.
     * <p>
     * Package-visible for testing.
     *
     * @param startedOn when the wait began, from {@link System#nanoTime()}
     * @param now the current moment from the same clock
     * @return how much longer to wait, zero or less once the budget is spent
     * @since 0.9.72+
     */
    static long initializationWaitNanos(long startedOn, long now) {
        return MAX_WAIT_INITIALIZATION * 1000000L - (now - startedOn);
    }

    /**
     * <p>Update the time immediately.
     *
     * @since 0.8.8
     */
    @Override
    public void timestampNow() {
         if (_initialized && _isRunning && (!_disabled) && _timestamperThread != null)
             _timestamperThread.interrupt();
    }

    /**
     * <p>Flushes timestamp data when the router shuts down.
     *
     * @since 0.8.8
     */
    private class Shutdown implements Runnable {
        /** <p>Stops the timestamper when the JVM exits. */
        private Shutdown() {}

        /**
         * <p>Stop the timestamper and interrupt the query thread.
         */
        public void run() {
             _isRunning = false;
             if (_timestamperThread != null)
                 _timestamperThread.interrupt();
        }
    }

    /**
     * <p>Run the main SNTP query loop, updating the time periodically.
     */
    @Override
    public void run() {
        boolean lastFailed = false;
        try {
            while (_isRunning) {
                // NOTE: _log is null the first time through, to prevent problems and stack overflows
                updateConfig();
                boolean preferIPv6 = Addresses.isConnectedIPv6();
                if (!_disabled) {
                    // first the servers for our country and continent, we know what country we're in...
                    if (_priorityServers != null) {
                        for (List<String> servers : _priorityServers) {
                            if (_log != null && _log.shouldDebug())
                                _log.debug("Querying servers " + servers);
                            try {
                                lastFailed = !queryTime(servers.toArray(new String[servers.size()]), SHORT_TIMEOUT, preferIPv6);
                            } catch (IllegalArgumentException iae) {
                                if (!lastFailed && _log != null && _log.shouldWarn())
                                    _log.warn("Unable to reach any regional NTP servers: " + servers);
                                lastFailed = true;
                            }
                            if (!lastFailed)
                                break;
                        }
                    }
                    // ... and then the global list, if that failed
                    if (_priorityServers == null || lastFailed) {
                        if (_log != null && _log.shouldDebug())
                            _log.debug("Querying servers " + _servers);
                        try {
                            // If we failed, maybe it's because IPv6 is blocked, so try IPv4 only
                            // also first time through, and randomly
                            boolean prefIPv6 = preferIPv6 && !lastFailed && _log != null && _context.random().nextInt(4) != 0;
                            lastFailed = !queryTime(_servers.toArray(new String[_servers.size()]), DEFAULT_TIMEOUT, prefIPv6);
                        } catch (IllegalArgumentException iae) {
                            lastFailed = true;
                        }
                    }
                }

                boolean wasInitialized;
                synchronized (this) {
                    wasInitialized = _initialized;
                    if (!wasInitialized)
                        _initialized = true;
                    notifyAll();
                }
                if (!wasInitialized) {
                    // let the log manager get initialized
                    try { Thread.sleep(10*1000L); } catch (InterruptedException ie) { Thread.currentThread().interrupt(); }
                    // NOW we set up logging
                    _log = _context.logManager().getLog(RouterTimestamper.class);
                    if (lastFailed) {
                        List<String> all = new ArrayList<>(9);
                        if (_priorityServers != null) {
                            for (List<String> servers : _priorityServers) {
                                all.addAll(servers);
                            }
                        }
                        all.addAll(_servers);
                        String msg = "Unable to reach any of the NTP servers " + all +
                                     " - network disconnected? Or set time.sntpServerList=myserver1.com,myserver2.com in advanced configuration.";
                        _log.logAlways(Log.WARN, msg);
                    } else if (_log.shouldDebug()) {
                        _log.debug("NTP initialization successful");
                        int i = 1;
                        if (_priorityServers != null) {
                            for (List<String> servers : _priorityServers) {
                                _log.debug("NTP Server list " + (i++) + ": " + servers);
                            }
                        }
                        _log.debug("NTP Server list " + i + ": " + _servers);
                    }
                }
                long sleepTime;
                if (lastFailed) {
                    if (++_consecutiveFails >= MAX_CONSECUTIVE_FAILS)
                        sleepTime = 30*60*1000L;
                    else
                        sleepTime = 30*1000L;
                } else {
                    _consecutiveFails = 0;
                    sleepTime = _context.random().nextInt(_queryFrequency / 2) + _queryFrequency;
                    if (_wellSynced)
                        sleepTime *= 3;
                }
                try { Thread.sleep(sleepTime); } catch (InterruptedException ie) { Thread.currentThread().interrupt(); }
            }
        } catch (Throwable t) { // NOSONAR top-level thread handler
            synchronized (this) { notifyAll(); }
            if (_log != null)
                _log.log(Log.CRIT, "Timestamper thread died", t);
        }
    }

    /**
     * <p>Query the NTP servers, compare the results, and stamp the time if they agree.
     *
     * @param serverList the NTP servers to query, tried in random order
     * @param perServerTimeout how long to wait for each server's reply, in milliseconds
     * @param preferIPv6 true to query the server's IPv6 address first
     * @return true if the time was stamped, false if the queries did not agree
     * @throws IllegalArgumentException if none of the servers are reachable
     */
    private boolean queryTime(String[] serverList, int perServerTimeout, boolean preferIPv6) throws IllegalArgumentException {
        long[] found = new long[_concurringServers];
        long now = -1;
        int stratum = -1;
        long expectedDelta = 0;
        _wellSynced = false;
        for (int i = 0; i < _concurringServers; i++) {
            //    // this delays startup when net is disconnected or the timeserver list is bad, don't make it too long
            //    try { Thread.sleep(2*1000); } catch (InterruptedException ie) {}
            long[] timeAndStratum = NtpClient.currentTimeAndStratum(serverList, perServerTimeout, preferIPv6, _log);
            now = timeAndStratum[0];
            stratum = (int) timeAndStratum[1];
            long delta = now - _context.clock().now();
            found[i] = delta;
            if (i == 0) {
                if (Math.abs(delta) < MAX_VARIANCE) {
                    if (_log != null && _log.shouldInfo())
                        _log.info("A single SNTP query was within the tolerance (" + delta + "ms)");
                    // If less than a half second on the first try, we're in good shape
                    _wellSynced = Math.abs(delta) < 500;
                    break;
                } else {
                    // outside the tolerance, lets iterate across the concurring queries
                    expectedDelta = delta;
                }
            } else {
                if (Math.abs(delta - expectedDelta) > MAX_VARIANCE) {
                    if (_log != null && _log.shouldError()) {
                        StringBuilder err = new StringBuilder(96);
                        err.append("SNTP client variance exceeded at query ").append(i);
                        err.append(".  expected = ");
                        err.append(expectedDelta);
                        err.append(", found = ");
                        err.append(delta);
                        err.append(" all deltas: ");
                        for (int j = 0; j < found.length; j++)
                            err.append(found[j]).append(' ');
                        _log.error(err.toString());
                    }
                    return false;
                }
            }
        }
        stampTime(now, stratum);
        if (_log != null && _log.shouldDebug()) {
            StringBuilder buf = new StringBuilder(64);
            buf.append("Deltas: ");
            for (int i = 0; i < found.length; i++)
                buf.append(found[i]).append(' ');
            _log.debug(buf.toString());
        }
        return true;
    }

    /**
     * <p>Notify the listeners.
     *
     * @param now the current internet time in milliseconds
     * @param stratum 1-15, 1 being the best
     * @since stratum param added in 0.7.12
     */
    private void stampTime(long now, int stratum) {
        long before = _context.clock().now();
        for (UpdateListener lsnr : _listeners) {
             lsnr.setNow(now, stratum);
        }
        long delta = now - before;
        if (_log != null && _log.shouldDebug())
            _log.debug("Stamped the router time -> Moved the clock " +
                       (delta >= 0 ? "forward " : "back ") +
                       DataHelper.formatDuration(Math.abs(delta)) +
                       " (Stratum: " + stratum + ")");
    }

    /**
     * <p>Reload all the config elements from the appContext.
     * No logging allowed here.
     */
    private void updateConfig() {
        String serverList = _context.getProperty(PROP_SERVER_LIST);
        if ( (serverList == null) || (serverList.trim().length() <= 0) ) {
            serverList = DEFAULT_SERVER_LIST;
            String country = _context.getProperty(PROP_IP_COUNTRY);
            if (country == null) {
                country = Locale.getDefault().getCountry();
                if (country != null)
                    country = country.toLowerCase(Locale.US);
            }
            if (country != null &&  !country.isEmpty() &&
                !country.equals("a1") && !country.equals("a2")) {
                _priorityServers = new ArrayList<>(2);
                List<String> p1 = new ArrayList<>(3);
                for (int i = 0; i < 3; i++) {
                     p1.add(i + "." + country + ".pool.ntp.org");
                }
                _priorityServers.add(p1);
                String zone = _zones.getZone(country);
                if (zone != null) {
                    List<String> p2 = new ArrayList<>(3);
                    for (int i = 0; i < 3; i++) {
                        p2.add(i + "." + zone + ".pool.ntp.org");
                    }
                    _priorityServers.add(p2);
                }
            } else {
                _priorityServers = null;
            }
        } else {
            _priorityServers = null;
        }
        _servers.clear();
        StringTokenizer tok = new StringTokenizer(serverList, ", ");
        while (tok.hasMoreTokens()) {
            String val = tok.nextToken();
            val = val.trim();
            if (!val.isEmpty())
                _servers.add(val);
        }

        _queryFrequency = Math.max(MIN_QUERY_FREQUENCY,
                                   _context.getProperty(PROP_QUERY_FREQUENCY, DEFAULT_QUERY_FREQUENCY));

        _disabled = _context.getProperty(PROP_DISABLED, DEFAULT_DISABLED);

        _concurringServers = Math.min(4, Math.max(1,
                              _context.getProperty(PROP_CONCURRING_SERVERS, DEFAULT_CONCURRING_SERVERS)));
    }

}
