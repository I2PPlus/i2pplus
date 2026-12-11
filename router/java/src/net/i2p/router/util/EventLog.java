package net.i2p.router.util;

import java.io.BufferedReader;
import java.io.BufferedInputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.IOException;
import java.io.InputStreamReader;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.util.Collections;
import java.util.HashMap;
import java.util.Map;
import java.util.SortedMap;
import java.util.TreeMap;
import net.i2p.I2PAppContext;
import net.i2p.data.DataHelper;
import net.i2p.util.SecureFileOutputStream;
import net.i2p.util.SystemVersion;

/**
 * <p>Event logging utility with caching and file-based persistence.
 * <p>
 * Provides simple event logging for occasional router events
 * with efficient caching for read operations and file-based
 * persistence. Does not maintain open file handles to
 * avoid resource leaks.
 * <p>
 * Supports event categorization and timestamp tracking with
 * configurable caching behavior. Optimized for low-frequency
 * logging scenarios where performance is more important than
 * comprehensive event tracking.
 * <p>
 * Includes predefined event types for router lifecycle events,
 * network changes, and critical system events. Provides
 * both append-only and read-write access patterns with proper
 * synchronization for thread safety.
 *
 * @since 0.9.3
 */
public class EventLog {

    /** <p>The router context the log belongs to. */
    private final I2PAppContext _context;
    /** <p>File the events are appended to. */
    private final File _file;
    /** <p>Event to cached map. */
    private final Map<String, SortedMap<Long, String>> _cache;
    /** <p>Event to starting time of cached map. */
    private final Map<String, Long> _cacheTime;

    /** <p>Max entries per cache type. */
    private static final int MAX_CACHE_ENTRIES = 32;

    /** <p>For convenience, not required. */
    public static final String ABORTED = "aborted";
    /**
     * <p>Event recorded when floodfill is enabled on this router.
     */
    public static final String BECAME_FLOODFILL = "becameFloodfill";
    /**
     * <p>Event recorded when the externally visible IP address changed.
     */
    public static final String CHANGE_IP = "changeIP";
    /**
     * <p>Event recorded when the externally visible port changed.
     */
    public static final String CHANGE_PORT = "changePort";
    /**
     * <p>Event recorded when the clock moved by over a minute, with the offset in ms.
     */
    public static final String CLOCK_SHIFT = "clockShift";
    /**
     * <p>Event recorded when the previous run ended in a crash.
     */
    public static final String CRASHED = "crashed";
    /**
     * <p>Event recorded for a critical router error.
     */
    public static final String CRITICAL = "critical";
    /**
     * <p>Event recorded when the deadlock detector finds blocked threads.
     */
    public static final String DEADLOCK = "deadlock";
    /**
     * <p>Event recorded when a new router version is installed.
     */
    public static final String INSTALLED = "installed";
    /**
     * <p>Event recorded when an update install attempt fails.
     */
    public static final String INSTALL_FAILED = "installFailed";
    /**
     * <p>Event recorded when the router gains or loses connectivity to the network.
     */
    public static final String NETWORK = "network";
    /**
     * <p>Event recorded when a new router identity is created.
     */
    public static final String NEW_IDENT = "newIdent";
    /**
     * <p>Event recorded when floodfill is disabled on this router.
     */
    public static final String NOT_FLOODFILL = "disabledFloodfill";
    /**
     * <p>Event recorded when the JVM runs out of memory.
     */
    public static final String OOM = "oom";
    /**
     * <p>Event recorded when reachability changes, as old then new status.
     */
    public static final String REACHABILITY = "reachability";
    /**
     * <p>Event recorded when the router identity is rekeyed, with its new hash.
     */
    public static final String REKEYED = "rekeyed";
    /**
     * <p>Event recorded when reseeding acquires router infos, with the count.
     */
    public static final String RESEED = "reseed";
    /**
     * <p>Event recorded when the router performs a soft restart.
     */
    public static final String SOFT_RESTART = "softRestart";
    /**
     * <p>Event recorded at startup with the running version.
     */
    public static final String STARTED = "started";
    /**
     * <p>Event recorded at shutdown with the exit reason.
     */
    public static final String STOPPED = "stopped";
    /**
     * <p>Event recorded at startup when the version differs from the last run.
     */
    public static final String UPDATED = "updated";
    /**
     * <p>Event recorded when the watchdog warns of a stall.
     */
    public static final String WATCHDOG = "watchdog";

    /**
     * <p>Evict oldest entries if cache exceeds limit.
     */
    private synchronized void evictIfNeeded() {
        if (_cache.size() <= MAX_CACHE_ENTRIES)
            return;
        long oldestTime = Long.MAX_VALUE;
        String oldestKey = null;
        for (Map.Entry<String, Long> e : _cacheTime.entrySet()) {
            long t = e.getValue();
            if (t < oldestTime) {
                oldestTime = t;
                oldestKey = e.getKey();
            }
        }
        if (oldestKey != null) {
            _cache.remove(oldestKey);
            _cacheTime.remove(oldestKey);
        }
    }

    /**
     * <p>Event log for the given file, which should be absolute.
     *
     * @param ctx router context, supplying the clock used to timestamp each event
     * @param file should be absolute
     */
    public EventLog(I2PAppContext ctx, File file) {
        _context = ctx;
        _file = file;
        _cache = new HashMap<>(4);
        _cacheTime = new HashMap<>(4);
    }

    /**
     * <p>Append an event. Fails silently.
     *
     * @param event no spaces, e.g. "started"
     * @throws IllegalArgumentException if event contains a space or newline
     */
    public void addEvent(String event) {
        addEvent(event, null);
    }

    /**
     * <p>Append an event. Fails silently.
     *
     * @param event no spaces or newlines, e.g. "started"
     * @param info no newlines, may be blank or null
     * @throws IllegalArgumentException if event contains a space or either contains a newline
     */
    public synchronized void addEvent(String event, String info) {
        if (event.contains(" ") || event.contains("\n") ||
            (info != null && info.contains("\n")))
            throw new IllegalArgumentException();
        _cache.remove(event);
        _cacheTime.remove(event);
        try (OutputStream out = new SecureFileOutputStream(_file, true)) {
            StringBuilder buf = new StringBuilder(128);
            buf.append(_context.clock().now()).append(' ').append(event);
            if (info != null && !info.isEmpty())
                buf.append(' ').append(info);
            if (SystemVersion.isWindows())
                buf.append('\r');
            buf.append('\n');
            out.write(buf.toString().getBytes(StandardCharsets.UTF_8));
        } catch (IOException ioe) { /* ignored */ }
    }

    /**
     * <p>Caches.
     * Fails silently.
     *
     * @param event matching this event only, case sensitive
     * @param since since this time, 0 for all
     * @return non-null, Map of times to (possibly empty) info strings, sorted, earliest first, unmodifiable
     */
    public synchronized SortedMap<Long, String> getEvents(String event, long since) {
        SortedMap<Long, String> rv = _cache.get(event);
        if (rv != null) {
            Long cacheTime = _cacheTime.get(event);
            if (cacheTime != null && since >= cacheTime.longValue())
                return rv.tailMap(Long.valueOf(since));
        }
        rv = new TreeMap<>();
        try (BufferedReader br = new BufferedReader(new InputStreamReader(
                    new BufferedInputStream(new FileInputStream(_file)), StandardCharsets.UTF_8))) {
            String line = null;
            while ( (line = br.readLine()) != null) {
                try {
                    String[] s = DataHelper.split(line.trim(), " ", 3);
                    if (!s[1].equals(event))
                        continue;
                    long time = Long.parseLong(s[0]);
                    if (time <= since)
                        continue;
                    Long ltime = Long.valueOf(time);
                    String info = s.length > 2 ? s[2] : "";
                    rv.put(ltime, info);
                } catch (IndexOutOfBoundsException ioobe) { /* ignored */ } catch (NumberFormatException nfe) { /* ignored */ }
            }
            rv = Collections.unmodifiableSortedMap(rv);
            _cache.put(event, rv);
            _cacheTime.put(event, Long.valueOf(since));
            evictIfNeeded();
        } catch (IOException ioe) { /* ignored */ }
        return rv;
    }

    /**
     * <p>All events since a given time.
     * Does not cache. Fails silently.
     * Values in the returned map have the format "event[ info]".
     * Events do not contain spaces.
     *
     * @param since since this time, 0 for all
     * @return non-null, Map of times to info strings, sorted, earliest first, unmodifiable
     * @since 0.9.14
     */
    public synchronized SortedMap<Long, String> getEvents(long since) {
        SortedMap<Long, String> rv = new TreeMap<>();
        try (BufferedReader br = new BufferedReader(new InputStreamReader(
                    new BufferedInputStream(new FileInputStream(_file)), StandardCharsets.UTF_8))) {
            String line = null;
            while ( (line = br.readLine()) != null) {
                try {
                    String[] s = DataHelper.split(line.trim(), " ", 2);
                    if (s.length < 2)
                        continue;
                    long time = Long.parseLong(s[0]);
                    if (time <= since)
                        continue;
                    Long ltime = Long.valueOf(time);
                    rv.put(ltime, s[1]);
                } catch (IndexOutOfBoundsException ioobe) { /* ignored */ } catch (NumberFormatException nfe) { /* ignored */ }
            }
            rv = Collections.unmodifiableSortedMap(rv);
        } catch (IOException ioe) { /* ignored */ }
        return rv;
    }

    /**
     * <p>Timestamp of last event.
     *
     * @param event matching this event, case sensitive
     * @param since since this time, 0 for all
     * @return last event time, or 0 for none
     * @since 0.9.47
     */
    public synchronized long getLastEvent(String event, long since) {
        long rv = 0;
        try (BufferedReader br = new BufferedReader(new InputStreamReader(
                    new BufferedInputStream(new FileInputStream(_file)), StandardCharsets.UTF_8))) {
            String line = null;
            while ( (line = br.readLine()) != null) {
                try {
                    String[] s = DataHelper.split(line.trim(), " ", 3);
                    if (s.length < 2)
                        continue;
                    if (!s[1].equals(event))
                        continue;
                    long time = Long.parseLong(s[0]);
                    if (time <= since)
                        continue;
                    rv = time;
                } catch (NumberFormatException nfe) { /* ignored */ }
            }
        } catch (IOException ioe) { /* ignored */ }
        return rv;
    }
}
