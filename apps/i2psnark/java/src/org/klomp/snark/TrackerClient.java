/* TrackerClient - Class that informs a tracker and gets new peers.
   Copyright (C) 2003 Mark J. Wielaard
   This file is part of Snark.
   Licensed under the GPL version 2 or later.
*/

package org.klomp.snark;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.net.URI;
import java.net.URISyntaxException;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Collections;
import java.util.Comparator;
import java.util.HashSet;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Random;
import java.util.Set;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.Semaphore;
import java.util.concurrent.SynchronousQueue;
import java.util.concurrent.ThreadFactory;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import net.i2p.data.DataHelper;
import net.i2p.data.Hash;
import net.i2p.util.ConvertToHash;
import net.i2p.util.Log;
import net.i2p.util.SimpleTimer2;
import net.i2p.util.ThreadNames;
import org.klomp.snark.bencode.BDecoder;
import org.klomp.snark.bencode.BEValue;
import org.klomp.snark.bencode.InvalidBEncodingException;
import org.klomp.snark.dht.DHT;

/**
 * <p>Handles communication with BitTorrent trackers and DHT to discover new peers.
 *
 * <p>This class manages tracker announcements and peer discovery by:
 *
 * <ul>
 *   <li>Announcing torrent status to HTTP/HTTPS trackers
 * <li>Processing tracker responses and extracting peer information
 * <li>Managing UDP tracker communication
 * <li>Integrating with DHT for trackerless peer discovery
 * <li>Handling Peer Exchange (PEX) when available
 * <li>Managing announcement intervals and retry logic
 * <li>Processing various tracker events (started, completed, stopped)
 * </ul>
 *
 * <p><strong>Threading Model:</strong> The {@link #start()} method creates a thread that runs one complete
 * announcement cycle through all trackers, PEX, and DHT, then queues a new timed event and exits.
 * This approach prevents thread accumulation while ensuring regular announcements.
 *
 * <p>The client can be restarted after {@link #halt} and handles various tracker responses including
 * registration failures and error conditions.
 * @since 0.1.0
 */
public class TrackerClient implements Runnable {
    /** <p>Logger for this torrent's tracker traffic. */
    private final Log _log;
    /** <p>Event value when no event is being reported. */
    private static final String NO_EVENT = "";
    /** <p>Event sent when the torrent starts downloading. */
    private static final String STARTED_EVENT = "started";
    /** <p>Event sent when the download finishes. */
    private static final String COMPLETED_EVENT = "completed";
    /** <p>Event sent when the torrent stops. */
    private static final String STOPPED_EVENT = "stopped";
    /** <p>Event sent when the torrent is paused. */
    private static final String PAUSED_EVENT = "paused";
    /** <p>Tracker error for an unregistered torrent, from ByteMonsoon. */
    private static final String NOT_REGISTERED = "torrent not registered"; // bytemonsoon
    /** <p>Tracker error for an unregistered torrent, from DifTracker. */
    private static final String NOT_REGISTERED_2 = "torrent not found"; // diftracker
    /** <p>Tracker error for an unregistered torrent, from Vuze. */
    private static final String NOT_REGISTERED_3 = "torrent unauthorised"; // vuze
    /** <p>Error when the tracker returns an HTML page instead of data. */
    private static final String ERROR_GOT_HTML = "received html (invalid response)"; // fake return
    /**
     * <p>Error for an announce or scrape whose fetch returned nothing. The fetcher
     * logs why a fetch failed, so this is the one announce failure that is already
     * in the log - see {@link #reportedByFetcher(IOException)}.
     */
    static final String ERROR_NO_RESPONSE = "No response from ";

    /** <p>BEP 48 scrape path segment. */
    private static final String SCRAPE = "scrape";

    /**
     * <p>Milliseconds an announce round may take before it is worth a line. A round
     * that contacts a tracker over I2P normally finishes in tens of milliseconds,
     * and the per-tracker announce lines already report what it did, so only a
     * round that blocked long enough to be a problem is logged.
     */
    private static final long SLOW_ROUND_MS = 30 * 1000L;

    /**
     * <p>Wall-clock budget one announce round spends starting tracker exchanges. An
     * announce is a blocking fetch that EepGet retries, and a BEP 15/48 scrape is a
     * second one behind it, so a tracker that is not answering costs minutes rather
     * than seconds: measured rounds ran 5 to 17 minutes on a tracker list of half a
     * dozen, on a torrent whose fastest announce cadence is {@link #INITIAL_SLEEP}, so
     * the round outlasted the interval it schedules and the torrent spent its whole
     * life in tracker I/O with its peer discovery that far out of date. The budget is
     * that cadence: a round that cannot finish its trackers in the time before the
     * next one is due has already fallen behind. It bounds the exchange the budget
     * check starts, never one already under way, so the worst a round can now run is
     * the budget plus one tracker's announce and scrape.
     *
     * @since 0.9.72+
     */
    static final long ROUND_BUDGET_MS = 90 * 1000L;

    /**
     * <p>Minutes between tracker status checks. Package-visible so the cadence contract in
     * {@link #roundCadence(int)} can be pinned by test.
     */
    static final int SLEEP = 5; // 5 minutes.
    /** <p>Threads draining the unannounce queue. */
    private static final int UNANNOUNCE_THREADS = 32;
    /** <p>Unannounce requests held before they are dropped. */
    private static final int UNANNOUNCE_QUEUE = 16384;
    /** <p>An unannounce thread exits after 1 minute idle. */
    private static final long UNANNOUNCE_KEEPALIVE = 60 * 1000;
    /** <p>One wave of unannounces, latency-bound, through an established tunnel. */
    private static final long UNANNOUNCE_WAVE = 3 * 1000;
    /** <p>When the queue is this many waves deep, only the primary tracker per torrent gets a slot. */
    private static final int UNANNOUNCE_PRIMARY_THRESHOLD = UNANNOUNCE_THREADS * 2;
    /**
     * <p>Dispatch window is scaled to the batch, clamped between these.
     * Package-visible so the bounds contract can be pinned by test.
     */
    static final long UNANNOUNCE_MIN_WAIT = UNANNOUNCE_WAVE;
    /** <p>An unannounce waits at most 10 seconds for a session. */
    static final long UNANNOUNCE_MAX_WAIT = 10 * 1000;

    /**
     * <p>Unannounces are sent from a shared, bounded pool instead of one thread
     * per tracker, so stopping thousands of torrents cannot exhaust threads.
     * Threads exist only while unannounces are pending and die back after
     * UNANNOUNCE_KEEPALIVE of idle time; the pool is capped at
     * UNANNOUNCE_THREADS, sized to saturate the I2P tunnel: requests are
     * latency-bound, so a few dozen workers drain a burst as fast as the
     * network allows. The bounded queue absorbs the burst; only when the
     * queue and pool are full is the unannounce skipped and the tracker
     * reset, the same degradation as the previous OutOfMemoryError fallback.
     * Threads are daemons, so they never hold up router shutdown.
     *
     * @since 0.9.71+
     */
    private static final ThreadPoolExecutor _unannouncers =
            new ThreadPoolExecutor(
                    UNANNOUNCE_THREADS,
                    UNANNOUNCE_THREADS,
                    UNANNOUNCE_KEEPALIVE,
                    TimeUnit.MILLISECONDS,
                    new ArrayBlockingQueue<Runnable>(UNANNOUNCE_QUEUE),
                    new ThreadFactory() {
                        private final AtomicInteger _n = new AtomicInteger();

                        public Thread newThread(Runnable r) {
                            Thread t = new Thread(r, "SnarkUnn" + ThreadNames.seq(_n.incrementAndGet()));
                            t.setDaemon(true);
                            return t;
                        }
                    });

    static {
        _unannouncers.allowCoreThreadTimeOut(true);
    }

    /** <p>Core workers of the shared announce pool (announce rounds and DHT fetches). */
    static final int ANNOUNCE_THREADS = 8;
    /** <p>Ceiling the announce pool grows to when the burst queue is full. */
    static final int MAX_ANNOUNCE_THREADS = 32;
    /** <p>Burst queue in front of the announce pool before extra workers spawn. */
    static final int ANNOUNCE_QUEUE = 32;
    /**
     * <p>Retry delay when a client's previous round still holds its slot, in
     * milliseconds - the unit {@link #queueLoop(long)} and the shared timer use.
     * A seconds value here waits a thousand times too short, which turns the
     * retry into a loop against the timer.
     */
    static final int ROUND_RETRY_MS = 30 * 1000;

    /**
     * <p>The shared announce pool. Each announce round and each DHT fetch runs
     * on this pool instead of a dedicated per-torrent thread: with one thread
     * per torrent per round the router carried hundreds of mostly-parked
     * threads (every thread is a GC root and pins its streaming connection),
     * and each round paid full thread setup and teardown. The pool bounds the
     * workers; the per-client slot guards below keep the queue at most one
     * entry deep per client. Threads are daemons, mirroring _unannouncers.
     *
     * @since 0.9.72+
     */
    private static final ThreadPoolExecutor _announcers =
            new ThreadPoolExecutor(
                    ANNOUNCE_THREADS,
                    MAX_ANNOUNCE_THREADS,
                    UNANNOUNCE_KEEPALIVE,
                    TimeUnit.MILLISECONDS,
                    new ArrayBlockingQueue<Runnable>(ANNOUNCE_QUEUE),
                    new ThreadFactory() {
                        /** <p>Sequence number for the pool thread names. */
                        private final AtomicInteger _n = new AtomicInteger();

                        /**
                         * <p>Make the pool worker: named for the console's thread
                         * list, daemon so it never keeps the JVM up.
                         *
                         * @param r the task to run
                         * @return the unstarted thread
                         */
                        public Thread newThread(Runnable r) {
                            Thread t = new Thread(r, "SnarkAnn" + ThreadNames.seq(_n.incrementAndGet()));
                            t.setDaemon(true);
                            return t;
                        }
                    });

    static {
        _announcers.allowCoreThreadTimeOut(true);
    }

    /**
     * <p>Most DHT peer fetches started per minute across all torrents, when every torrent wants
     * one. A torrent asks no sooner than {@link #MIN_DHT_ANNOUNCE_INTERVAL} plus jitter after
     * its last fetch, about every 17 minutes, so 2000 torrents want roughly 110 fetches a
     * minute and the ceiling, not the cadence, is what bounds the load. Forty a minute gives a
     * torrent that missed its round its turn inside two announce rounds while leaving the
     * router's own network-database searches the bulk of their capacity; the floodfills a
     * fetch's walk reaches are spread by the router's own distance ordering and its 60-second
     * per-floodfill cooldown, so the rate is the only knob snark has for that load.
     *
     * @since 0.9.72+
     */
    static final int DHT_FETCH_RATE_MAX = 40;

    /**
     * <p>Fewest fetches allowed to run at once, however little is wanted and however busy things
     * are. A torrent that wants peers must be able to start its walk, and a DHT that is still
     * bootstrapping is served by one walk at a time but not by none.
     *
     * @since 0.9.72+
     */
    static final int DHT_FETCH_MIN_SLOTS = 2;

    /**
     * <p>Most fetches allowed to run at once. This is the thread ceiling, and it is what protects
     * the router when the DHT is deaf: a fetch blocks in getPeersAndAnnounce for up to eight
     * minutes, so 32 running fetches is the most network-database work any number of torrents
     * can have in flight, and it holds the {@link #DHT_FETCH_RATE_MAX} start rate for any fetch
     * that finishes inside 48 seconds - see {@link #dhtFetchSlots}.
     *
     * @since 0.9.72+
     */
    static final int DHT_FETCH_MAX_SLOTS = 32;

    /**
     * <p>Clients with a DHT fetch queued or running - the demand the start rate is scaled by, so
     * two torrents do not get forty slots a minute and 2000 do not get four.
     */
    private static final AtomicInteger _dhtFetchDemand = new AtomicInteger();

    /** <p>Fetches running right now, compared against the slots from {@link #dhtFetchSlots}. */
    private static final AtomicInteger _dhtFetchRunning = new AtomicInteger();

    /**
     * <p>Exponentially weighted mean of how long a fetch takes, in millis, 0 until the first one
     * finishes. This is the wait time that turns the start rate into the number of slots.
     */
    private static final AtomicLong _dhtFetchAvgMs = new AtomicLong();

    /**
     * <p>Earliest time the next fetch may start, in millis - the token bucket that spreads the
     * start rate over the minute instead of letting a round of torrents fire together.
     */
    private static final AtomicLong _dhtFetchNext = new AtomicLong();

    /**
     * <p>Torrents waiting for a fetch slot, in the order they asked. One line for every torrent,
     * and a passed-over fetch goes back at its end, so the torrents take turns and their peers
     * arrive in parallel rather than the same few torrents going first every round.
     */
    private static final ConcurrentLinkedQueue<TrackerClient> _dhtFetchQueue =
            new ConcurrentLinkedQueue<>();

    /** <p>Set while a drain task is handing out slots, so only one hands out at a time. */
    private static final AtomicBoolean _dhtDraining = new AtomicBoolean();

    /**
     * <p>Pool the DHT fetches run on, deliberately not {@link #_announcers}. A fetch blocks for
     * minutes, so on the announce pool it both holds a worker away from the torrent announces
     * that share it and gets skipped when that pool is full. A bounded cached pool: a fetch
     * with no idle worker gets a new thread until DHT_FETCH_MAX_SLOTS exist, and past that it
     * is rejected, which is the skip that the next announce round retries.
     *
     * @since 0.9.72+
     */
    private static final ThreadPoolExecutor _dhtFetchers =
            new ThreadPoolExecutor(
                    0,
                    DHT_FETCH_MAX_SLOTS,
                    UNANNOUNCE_KEEPALIVE,
                    TimeUnit.MILLISECONDS,
                    new SynchronousQueue<Runnable>(),
                    new ThreadFactory() {
                        /** <p>Sequence number for the pool thread names. */
                        private final AtomicInteger _n = new AtomicInteger();

                        /**
                         * <p>Make the pool worker: named for the console's thread
                         * list, daemon so it never keeps the JVM up.
                         *
                         * @param r the task to run
                         * @return the unstarted thread
                         */
                        public Thread newThread(Runnable r) {
                            Thread t = new Thread(r, "SnarkDHT" + ThreadNames.seq(_n.incrementAndGet()));
                            t.setDaemon(true);
                            return t;
                        }
                    });

    static {
        // every worker is borrowed for one fetch, so all of them may die when idle
        _dhtFetchers.allowCoreThreadTimeOut(true);
    }

    /** <p>Released when this client's last unannounce dispatch finishes; awaited by halt() callers. */
    private volatile CountDownLatch _unannounceLatch;

    /**
     * <p>How long a stop should keep its sessions open for unannounces to
     * dispatch: one wave per 32-tracker batch, so small swarms wait ~3s and
     * bigger swarms scale up to UNANNOUNCE_MAX_WAIT.
     *
     * @return the wait in milliseconds, never below UNANNOUNCE_MIN_WAIT and never
     *         above UNANNOUNCE_MAX_WAIT
     */
    static long unannounceDispatchWait() {
        int pending = _unannouncers.getActiveCount() + _unannouncers.getQueue().size();
        long window = ((pending / UNANNOUNCE_THREADS) + 1) * UNANNOUNCE_WAVE;
        return Math.max(UNANNOUNCE_MIN_WAIT, Math.min(UNANNOUNCE_MAX_WAIT, window));
    }
    /** <p>Tracker requests are spaced at least 2 seconds apart. */
    private static final int DELAY_MIN = 2000; // 2 secs.
    /** <p>Random delay added to the minimum, up to 6 seconds. */
    private static final int DELAY_RAND = 6 * 1000;
    /** <p>Failed registrations before giving up on a tracker. */
    private static final int MAX_REGISTER_FAILS = 15; // * INITIAL_SLEEP = 15m to register
    /**
     * <p>A failed registration is retried after 90 seconds. Package-visible, and it carries
     * no jitter, so the cadence contract in {@link #roundCadence(int)} can be pinned by
     * test against this exact value.
     */
    static final int INITIAL_SLEEP = 90 * 1000;

    /**
     * <p>First-announce delay for a torrent with no metainfo, a magnet
     * including every zzzot name lookup. Short enough that a lookup budget
     * is not spent asleep, long enough that a batch of magnets added at
     * once still does not announce in lockstep.
     */
    static final int MAGNET_INITIAL_SLEEP = 3 * 1000;
    /**
     * <p>Tracker requests slow down after this many consecutive failures. Package-visible so
     * the cadence contract in {@link #nextRoundDelay} can be pinned by test.
     */
    static final int MAX_CONSEC_FAILS = 10; // slow down after this
    /**
     * <p>Global cap on tracker HTTP requests in flight across ALL torrents, so
     * simultaneous announce/scrape rounds cannot stampede a tracker, or our
     * own netdb lookup path, when many TrackerClient threads wake together.
     * Requests beyond the cap queue on the permit; the fetch timeout clock
     * only starts once the permit is held.
     * Increased from 3 to 10 to allow parallel DHT metadata lookups
     * (e.g. zzzot hashlist) while per-tracker throttle below prevents
     * hammering any single tracker.
     */
    private static final Semaphore ANNOUNCE_PERMITS = new Semaphore(10);

    /**
     * <p>Per-tracker throttle: max requests per tracker host per window.
     * Shared across all torrents to cap load on popular trackers, e.g.
     * postman and torrfreedom, even when many torrents use the same tracker.
     * Package-visible so the cap can be pinned by test.
     *
     * @since 0.9.72+
     */
    static final int MAX_PER_TRACKER_PER_MINUTE = 20;
    /**
     * <p>Requests to one tracker host are spaced across this window. Package-visible
     * so the window rule can be pinned by test.
     */
    static final long TRACKER_THROTTLE_WINDOW_MS = 60_000L;
    /**
     * <p>How long one announce waits for the per-host throttle before the tracker
     * is skipped for this round. At the 20/min cap a slot frees every three
     * seconds, so this covers a queue one or two deep while bounding what a
     * pool worker can be parked for to a fraction of the window.
     *
     * @since 0.9.72+
     */
    static final long TRACKER_THROTTLE_WAIT_MS = 5 * 1000L;
    /** <p>Recent request times per tracker, for spacing requests. */
    private static final Map<String, java.util.Deque<Long>> _trackerRequestTimes = new java.util.concurrent.ConcurrentHashMap<>();
    /** <p>When the stale entries of _trackerRequestTimes were last pruned. */
    private static volatile long _lastThrottlePrune;

    /**
     * <p>Remove per-host queues that have been idle for more than a throttle
     * window, so the static map does not keep an entry for every tracker
     * host ever contacted.
     *
     * @param now current time in ms
     * @since 0.9.72+
     */
    private static void pruneThrottleMap(long now) {
        for (Map.Entry<String, java.util.Deque<Long>> e : _trackerRequestTimes.entrySet()) {
            java.util.Deque<Long> q = e.getValue();
            synchronized (q) {
                if (q.isEmpty() || now - q.peekLast() >= TRACKER_THROTTLE_WINDOW_MS) {
                    _trackerRequestTimes.remove(e.getKey(), q);
                }
            }
        }
    }

    /**
     * <p>Drop the request times that have aged out of the throttle window and
     * report whether the host has room for one more request. Package-visible
     * and takes the queue so the window rule can be pinned by test.
     *
     * @param times the host's request times in millis, oldest first, modified in place
     * @param now the current time, in millis
     * @return true if fewer than {@link #MAX_PER_TRACKER_PER_MINUTE} requests
     *         remain inside the window
     * @since 0.9.72+
     */
    static boolean hasThrottleCapacity(java.util.Deque<Long> times, long now) {
        while (!times.isEmpty() && now - times.peekFirst() >= TRACKER_THROTTLE_WINDOW_MS)
            times.pollFirst();
        return times.size() < MAX_PER_TRACKER_PER_MINUTE;
    }

    /**
     * <p>The instant an announce stops waiting for the per-host throttle. Pure so
     * the bound can be pinned by test - it is what keeps a pool worker from
     * being parked for the whole throttle window.
     *
     * @param start the time the wait began, in millis
     * @return the time to give up waiting, in millis
     * @since 0.9.72+
     */
    static long throttleGiveUpAt(long start) {
        return start + TRACKER_THROTTLE_WAIT_MS;
    }

    /**
     * <p>Take a slot under the 20/min per-host throttle, waiting at most
     * {@link #TRACKER_THROTTLE_WAIT_MS} for one to free up.
     * Must be called before acquiring ANNOUNCE_PERMITS so queued threads
     * don't hold global permits while waiting for per-tracker quota.
     *
     * <p>False means the caller should skip this tracker for this round and try
     * again once its own interval has passed - the same thing a round that ran
     * out of time already does. Waiting out the window instead is what parked
     * every worker of the shared announce pool when more than 20 torrents
     * announced to one host, delaying every other torrent's round as well.
     *
     * @param host tracker host (from TCTracker.host), nullable
     * @return true if a slot was taken and the announce may go ahead
     * @since 0.9.72+
     */
    private static boolean tryThrottleForTracker(String host) {
        if (host == null)
            return true;
        long giveUpAt = throttleGiveUpAt(System.currentTimeMillis());
        while (true) {
            long now = System.currentTimeMillis();
            // periodic housekeeping for the static map, at most once a window
            if (now - _lastThrottlePrune > TRACKER_THROTTLE_WINDOW_MS) {
                _lastThrottlePrune = now;
                pruneThrottleMap(now);
            }
            java.util.Deque<Long> q = _trackerRequestTimes.computeIfAbsent(host, k -> new java.util.ArrayDeque<>());
            long sleepMs;
            synchronized (q) {
                if (hasThrottleCapacity(q, now)) {
                    q.addLast(now);
                    return true;
                }
                sleepMs = (q.peekFirst() + TRACKER_THROTTLE_WINDOW_MS) - now;
                if (sleepMs <= 0) {
                    q.pollFirst();
                    continue;
                }
            }
            if (now >= giveUpAt) {
                // Leave the queue untouched - we did not make a request, so
                // recording one would charge the host for an announce that
                // never happened.
                return false;
            }
            // Sleep outside the lock so other hosts aren't blocked
            try { Thread.sleep(Math.min(sleepMs, 1000) + 50); } catch (InterruptedException ie) { Thread.currentThread().interrupt(); return true; }
        }
    }
    /**
     * <p>Sleep after lots of fails — shortened from 10m so post-recovery
     * tracker retries fire within ~2m instead of waiting a full cycle.
     */
    private static final int LONG_SLEEP = 2 * 60 * 1000;
    /**
     * <p>Max random spread added to the LONG_SLEEP failure floor so torrents
     * that failed together don't re-announce in lockstep.
     *
     * @since 0.9.72+
     */
    private static final int LONG_SLEEP_JITTER = 30 * 1000;

    /**
     * <p>Failure backoff for a tracker that just hit MAX_CONSEC_FAILS: floor the
     * announce interval at LONG_SLEEP and add up to LONG_SLEEP_JITTER of
     * randomness so many torrents failing together don't re-announce in
     * lockstep every 2 minutes.  Intervals already at or above the floor and
     * out-of-range random values are handled: the jitter is clamped to
     * [0, LONG_SLEEP_JITTER] and only applied when the floor was raised.
     *
     * @param currentInterval tracker's current announce interval in ms
     * @param randomJitter raw random jitter in ms, before clamping
     * @return the new announce interval in ms
     * @since 0.9.71+
     */
    static long longSleepWithJitter(long currentInterval, long randomJitter) {
        if (currentInterval >= LONG_SLEEP)
            return currentInterval;
        long jitter = Math.min(Math.max(randomJitter, 0), LONG_SLEEP_JITTER);
        return LONG_SLEEP + jitter;
    }
    /** <p>Shortest interval between HTTP tracker announces, in milliseconds. */
    private static final long MIN_TRACKER_ANNOUNCE_INTERVAL = 10 * (long) 60 * 1000;

    /** <p>Shortest interval between DHT tracker announces, in milliseconds. */
    private static final long MIN_DHT_ANNOUNCE_INTERVAL = 15 * (long) 60 * 1000;

    /**
     * <p>Random jitter added to {@link #MIN_DHT_ANNOUNCE_INTERVAL} so DHT
     * announces from many torrents do not fire in lockstep; the effective
     * threshold is 15m..19m.
     */
    private static final int DHT_ANNOUNCE_JITTER = 4 * 60 * 1000;

    /**
     * <p>Periodic scrape interval: refresh the swarm size (seeds + leeches) between
     * announces (BEP 15/48). The announce loop wakes every 5m, so this fires on
     * every other wake per active torrent.
     */
    private static final long SCRAPE_INTERVAL = 10 * (long) 60 * 1000;

    /** <p>After a scrape with a non-zero swarm size, defer the next scrape this long. */
    private static final long SCRAPE_GOOD_DEFER = 20 * (long) 60 * 1000;

    /**
     * <p>Random jitter added to each scheduled scrape so scrapes from many
     * torrents to a shared tracker spread out instead of firing in lockstep.
     */
    private static final int SCRAPE_JITTER = 5 * 60 * 1000;

    /** <p>No guidance in BEP 5; standard practice is K (=8). */
    private static final int DHT_ANNOUNCE_PEERS = 8;

    /** <p>How long one DHT get_peers round may take. */
    private static final long DHT_LOOKUP_WAIT = 5 * (long) 60 * 1000;

    /** <p>How long the announces that follow a successful get_peers may take in total. */
    private static final long DHT_ANNOUNCE_WAIT = 3 * (long) 60 * 1000;

    /**
     * <p>A DHT with fewer than this many known nodes is still bootstrapping and
     * unreliable, so a seeding trackerless torrent falls back to its backup
     * trackers to find peers.
     */
    private static final int DHT_BOOTSTRAP_NODES = 16;

    /**
     * <p>Default BitTorrent tracker port.
     */
    public static final int PORT = 6881;
    /** <p>UDP tracker port used when none is given. */
    static final int DEFAULT_UDP_TRACKER_PORT = 6969;
    /** <p>Trackers used per torrent at most. */
    private static final int MAX_TRACKERS = 32;
    /** <p>Util providing the session and proxy settings. */
    private final I2PSnarkUtil _util;
    /**
     * <p>The torrent's metadata, reassigned by reinitialize() and by gotMetaInfo()
     * when a magnet resolves it. Volatile: written on a peer thread, read on the
     * announce thread and on the DHT fetch pool.
     */
    private volatile MetaInfo meta;
    /** <p>Hex info hash identifying the torrent. */
    private final String infoHash;
    /**
     * <p>
     * First eight hex characters of the info hash, the same form every other snark log uses. The full hash
     * names the torrent, so it stays out of the log file.
     *
     * @since 0.9.72+
     */
    private final String shortInfoHash;
    /** <p>Random peer id sent to the trackers. */
    private final String peerID;
    /** <p>Extra tracker from the user's config, may be null. */
    private final String additionalTrackerURL;
    /** <p>Coordinator sharing peers with other torrents. */
    private final PeerCoordinator coordinator;
    /** <p>The snark downloading this torrent. */
    private final Snark snark;
    /** <p>Listen port advertised to the trackers. */
    private final int port;

    /** <p>Set to stop the tracker loop. */
    private volatile boolean stop = true;
    /** <p>Set once the started event has been sent. */
    private volatile boolean started;
    /** <p>Set once the trackers are registered. */
    private volatile boolean _initialized;
    /**
     * <p>Announce rounds actually dispatched so far, the run the failure backoff
     * counts against {@link #MAX_CONSEC_FAILS}. Atomic because three threads
     * touch it: the bump happens on the shared SimpleTimer2 thread when a round
     * is handed to the announce pool, while the two resets run on a
     * {@code SnarkAnn} worker (a successful announce) and a {@code SnarkDHT}
     * worker (a DHT announce). The per-round {@code _roundQueued} CAS serialises
     * rounds, not those pool paths, so a {@code volatile int} read-modify-write
     * can read past a reset and put a working torrent back on the failure
     * cadence - or swallow a failure and park one for an hour.
     */
    private final AtomicInteger _runCount = new AtomicInteger();
    /** <p>The running tracker thread, kept for interrupts. */
    private volatile Thread _thread;
    /** <p>True from the moment a round is queued until it finishes; keeps at
     *  most one announce round per client queued on the shared pool. */
    private final AtomicBoolean _roundQueued = new AtomicBoolean();
    /** <p>The running DHT fetch thread, kept for interrupts. */
    private volatile Thread _dhtThread;
    /** <p>True from the moment a DHT fetch is queued until it finishes; keeps at
     *  most one fetch per client in the shared line. */
    private final AtomicBoolean _dhtQueued = new AtomicBoolean();
    /** <p>The DHT this client is waiting on in {@link #_dhtFetchQueue}, null once it is served. */
    private volatile DHT _pendingDHT;
    /** <p>Peers seen in the last DHT fetch, updated by that thread. */
    private volatile int _dhtPeersSeen;
    /** <p>The queued timer event, kept for cancellation. */
    private volatile SimpleTimer2.TimedEvent _event;
    /** <p>Set while the loop body is running. */
    private volatile boolean runStarted;
    /**
     * <p>Consecutive failed announce rounds for this client.
     * <p>One writer at a time: {@code loop()} and the tracker walk it calls are
     * the only sites that increment it, and they run on the announce round's own
     * thread, while {@code start()} zeroes it only on the {@code stop} path, when
     * no round is in flight. The {@code volatile} is for the readers on the
     * console and manager threads, not to make the increment atomic.
     */
    private volatile int consecutiveFails;
    /**
     * <p>The cadence the last requeue line named - retry, steady or seeding. Null until the
     * first round is requeued; the line is printed only when the cadence moves, because
     * the wait itself is jittered and every round would otherwise print one.
     */
    private volatile String _lastRoundCadence;
    /** <p>Whether the last response carried fresh metadata. */
    private volatile boolean lastHadMeta;
    /** <p>Whether the torrent is complete, not necessarily seeding, as files may be skipped. */
    private boolean completed;
    /** <p>Set to unannounce from the trackers early. */
    private volatile boolean _fastUnannounce;
    /** <p>When the last DHT announce ran, written by the fetch thread. */
    private volatile long lastDHTAnnounce;
    /** <p>The active trackers for this torrent. */
    private final List<TCTracker> trackers;
    /** <p>Backup trackers used when the others fail. */
    private final List<TCTracker> backupTrackers;
    /** <p>When this client was started. */
    private long _startedOn;

    /**
     * <p>Call start() to start it.
     *
     * @param util the I2PSnarkUtil instance shared with the rest of the client
     * @param meta null if in magnet mode
     * @param additionalTrackerURL may be null, from the ?tr= param in magnet mode, otherwise
     *                             ignored
     * @param coordinator the peer coordinator supplying completion state and
     *                    requesting outbound peers
     * @param snark the Snark for this torrent, supplying the info hash and peer ID
     */
    public TrackerClient(
            I2PSnarkUtil util,
            MetaInfo meta,
            String additionalTrackerURL,
            PeerCoordinator coordinator,
            Snark snark) {
        super();
        byte[] hash = snark.getInfoHash();
        _util = util;
        _log = util.getContext().logManager().getLog(TrackerClient.class);
        this.meta = meta;
        this.additionalTrackerURL = additionalTrackerURL;
        this.coordinator = coordinator;
        this.snark = snark;

        this.port = PORT; // (port == -1) ? 9 : port;
        this.infoHash = urlencode(hash);
        this.shortInfoHash = I2PSnarkUtil.toHex(hash).substring(0, 8);
        this.peerID = urlencode(snark.getID());
        this.trackers = new ArrayList<>(2);
        this.backupTrackers = new ArrayList<>(2);
    }

    /**
     * <p>Counts one announce round that was actually handed to the pool, and returns
     * the run length including this one. Atomic because the bump runs on the
     * SimpleTimer2 thread while the resets run on announce and DHT pool workers.
     *
     * @return the rounds dispatched since the last successful announce or DHT
     *         announce, which is what the failure backoff compares against
     *         {@link #MAX_CONSEC_FAILS}
     * @since 0.9.72+
     */
    int noteRoundStarted() {
        return _runCount.incrementAndGet();
    }

    /**
     * <p>How many rounds have been dispatched since the last success, without
     * changing the count.
     *
     * @return the current run length
     * @since 0.9.72+
     */
    int runCount() {
        return _runCount.get();
    }

    /**
     * <p>Start this tracker client, scheduling the first announce round on the
     * shared timer and pool.
     */
    public synchronized void start() {
        if (!stop) {
            if (_log.shouldDebug()) {
                _log.debug("Announce loop already running -> Infohash: " + shortInfoHash);
            }
            return;
        }
        stop = false;
        consecutiveFails = 0;
        runStarted = false;
        _fastUnannounce = false;
        snark.setTrackerProblems(null);
        // Schedule the first round on the shared timer with the batch-start
        // spread delay (SimpleTimer2 holds the delay; no pool worker sleeps),
        // and let it drive the periodic rounds from there. If a pre-halt
        // round is still queued on the pool it will run with stop cleared
        // and announce for us.
        queueLoop(initialAnnounceDelayMs(snark.getMetaInfo() != null,
                                         _util.getContext().random().nextInt(INITIAL_SLEEP),
                                         _util.getContext().random().nextInt(MAGNET_INITIAL_SLEEP)));
        started = true;
    }

    /**
     * <p>Check if this tracker client has been halted.
     *
     * @return true if halted
     */
    public boolean halted() {
        return stop;
    }

    /**
     * <p>Check if this tracker client has been started.
     *
     * @return true if started
     */
    public boolean started() {
        return started;
    }

    /**
     * <p>Interrupts this Thread to stop it.
     *
     * @param fast if true, limit the life of the unannounce threads
     */
    public synchronized void halt(boolean fast) {
        boolean wasStopped = stop;
        if (wasStopped) {
            if (_log.shouldDebug()) {
                _log.debug("Announce loop already stopped -> Infohash: " + shortInfoHash);
            }
        } else {
            // no line for the stop itself - the cancel and interrupt lines below
            // say what the halt did, and they name the torrent too
            stop = true;
        }
        SimpleTimer2.TimedEvent e = _event;
        if (e != null) {
            if (_log.shouldDebug()) {
                _log.debug("Cancelling the queued announce -> Infohash: " + shortInfoHash);
            }
            e.cancel();
            _event = null;
        }
        // _thread and _dhtThread name pool workers; the worker may already
        // have moved to another snark task, and every task on the pool
        // tolerates a spurious interrupt via its stop checks
        Thread t = _thread;
        Thread dt = _dhtThread;
        if (t != null) {
            t.interrupt();
        }
        if (dt != null) {
            dt.interrupt();
        }
        if (_log.shouldDebug() && (t != null || dt != null)) {
            // one line for the interrupt, and the torrent rather than the pool
            // worker's name - the worker has already moved on to another snark
            // task and its name says nothing about which torrent stopped
            _log.debug("Interrupting the "
                       + (t != null && dt != null ? "announce and DHT rounds"
                                                  : dt != null ? "DHT round"
                                                               : "announce round")
                       + " -> Infohash: " + shortInfoHash);
        }
        _fastUnannounce = true;
        if (!wasStopped) {
            unannounce();
        }
    }

    /**
     * <p>Wait, capped at ms, for the unannounces submitted by the last halt() to
     * complete. Returns immediately when nothing was submitted or they are done.
     *
     * @param ms the longest to wait, in milliseconds, for the last halt()'s
     *           unannounces to complete
     * @since 0.9.71+
     */
    public void awaitUnannounces(long ms) {
        CountDownLatch latch = _unannounceLatch;
        if (latch != null) {
            try {
                latch.await(ms, TimeUnit.MILLISECONDS);
            } catch (InterruptedException ie) {
                Thread.currentThread().interrupt();
            }
        }
    }

    /**
     * <p>Queues the next announce round on the shared timer.
     *
     * @param delayMs how long the timer holds the round, in milliseconds - the
     *                unit {@link SimpleTimer2.TimedEvent} takes, so a value in
     *                seconds here waits a thousand times too short
     */
    private void queueLoop(long delayMs) {
        _event = new Runner(delayMs);
    }

    /** <p>Queues the next announce on the shared timer. */
    private class Runner extends SimpleTimer2.TimedEvent {
        /**
         * <p>Schedules a run after the delay.
         *
         * @param delayMs the milliseconds to wait
         */
        public Runner(long delayMs) {
            super(_util.getContext().simpleTimer2(), delayMs);
        }

        public void timeReached() {
            _event = null;
            boolean slot = _roundQueued.compareAndSet(false, true);
            if (!shouldSubmitRound(slot, stop)) {
                if (slot) {
                    // halted between the timer firing and this check - release the slot
                    _roundQueued.set(false);
                } else if (!stop) {
                    // previous round still queued or parked (e.g. in a tunnel
                    // connect); retry shortly instead of stacking on the pool.
                    // When halted, drop the chain - the parked round exits on
                    // its stop check, and re-arming here would retry forever
                    queueLoop(ROUND_RETRY_MS);
                }
                return;
            }
            if (!poolHasCapacity(_announcers.getPoolSize(), MAX_ANNOUNCE_THREADS,
                                 _announcers.getQueue().remainingCapacity())) {
                // saturated pool (batch start); retry shortly without
                // paying for a rejected-execution stack trace
                _roundQueued.set(false);
                if (!stop) {
                    queueLoop(ROUND_RETRY_MS);
                }
                return;
            }
            try {
                _announcers.execute(TrackerClient.this);
                // count real rounds only - a rejected or capacity-skipped
                // retry must not burn the failure-backoff budget
                noteRoundStarted();
            } catch (RejectedExecutionException ree) {
                // pool and queue saturated; release the slot and retry shortly
                _roundQueued.set(false);
                if (!stop) {
                    queueLoop(ROUND_RETRY_MS);
                }
            }
        }
    }

    /**
     * <p>Checks that the session is usable for a request.
     *
     * @return true if the session is connected
     */
    private boolean verifyConnected() {
        while (!stop && !_util.connected()) {
            boolean ok = _util.connect();
            if (!ok) {
                try {
                    Thread.sleep((long) 30 * 1000);
                } catch (InterruptedException ie) { /* ignored */ }
            }
        }
        return !stop && _util.connected();
    }

    /**
     * <p>Run the tracker client thread.
     */
    @Override
    public void run() {
        // pool workers are reused; a stale interrupt left by another client's
        // halt() must not abort this round before the stop checks run
        Thread.interrupted();
        _thread = Thread.currentThread();
        long begin = _util.getContext().clock().now();
        try {
            if (!_initialized) {
                setup();
                _initialized = true;
            }
            if (trackers.isEmpty() && _util.getDHTForTorrent(snark.getInfoHash()) == null) {
                stop = true;
                this.snark.addMessage(
                        _util.getString(
                                "No valid trackers for {0} - enable opentrackers or DHT",
                                this.snark.getBaseName()));
                _log.error("No valid trackers for " + SnarkLogFormatter.torrent(this.snark));
                this.snark.stopTorrent();
                return;
            }
            // The first round's spread delay is held by the shared timer
            // (scheduled in start()), never burned on a pool worker.
            loop();
        } finally {
            // don't hold ref
            _thread = null;
            _roundQueued.set(false);
            long elapsed = _util.getContext().clock().now() - begin;
            // no line for a round that finished on time - the announce lines it
            // produced already name the tracker and the torrent, and the pair of
            // bookkeeping lines printed 3,354 times a day for no finding. Only a
            // round that blocked long enough to delay the next one is a finding
            if (_log.shouldDebug() && elapsed > SLOW_ROUND_MS)
                _log.debug("Announce round ran long -> Infohash: " + shortInfoHash
                           + " * Took: " + DataHelper.formatDuration(elapsed));
        }
    }

    /**
     * <p>Rebuild the tracker lists after the torrent has been edited. Only a
     * stopped client re-runs setup(), so a running torrent keeps the lists it
     * built when it started.
     *
     * @since 0.9.57
     */
    public synchronized void reinitialize() {
        if (!_initialized || !stop) {
            return;
        }
        trackers.clear();
        backupTrackers.clear();
        meta = snark.getMetaInfo();
        setup();
    }

    /**
     * <p>Hand this client the metadata a magnet link resolved. setup() runs once,
     * and a torrent added by magnet reaches it with no metadata at all, so
     * without this the private flag stays unknown for the life of the torrent:
     * reinitialize() will not re-run setup() on a running client. An unknown
     * private flag means the torrent is announced into the DHT and its peers are
     * shared over PEX, both of which BEP 3, BEP 11 and BEP 5 forbid for a
     * private torrent, and its own announce list and web seeds are never used.
     *
     * @param metainfo the metadata that just arrived, never null
     * @since 0.9.72+
     */
    synchronized void gotMetaInfo(MetaInfo metainfo) {
        meta = metainfo;
        if (!isPrivateTorrent(metainfo)) {
            return;
        }
        boolean cancelled = cancelDHTFetch();
        byte[] ih = snark.getInfoHash();
        DHT dht = _util.getDHTForTorrent(ih);
        if (dht != null) {
            dht.unannounce(ih);
        }
        if (_log.shouldInfo()) {
            _log.info("Stopping DHT and PEX -> The metadata marks this magnet torrent private"
                      + " * Infohash: " + shortInfoHash);
        }
        if (cancelled && _log.shouldDebug()) {
            _log.debug("Removing a queued DHT fetch -> The torrent is private"
                       + " * Infohash: " + shortInfoHash);
        }
    }

    /**
     * <p>Take this torrent's DHT fetch out of the line shared by every torrent. A
     * fetch that is already running is left alone - it re-checks the private
     * flag before it starts the lookup, and halt() interrupts it - so its queue
     * entry, its queued flag and its demand stay owned by the fetch thread that
     * is holding them.
     *
     * <p>The same rule covers a client the drain has already taken out of the line:
     * {@link DHTDrain} dequeues a client before it decides anything about it, so
     * from that moment the drain owns its flags and its demand count, and this
     * method can only take out a client it finds still in the line. That is what
     * keeps a cancellation from removing one client while the drain hands out
     * another.
     *
     * @return true if a fetch that had not started yet was taken out of the line
     * @since 0.9.72+
     */
    private boolean cancelDHTFetch() {
        if (!_dhtFetchQueue.remove(this)) {
            return false;
        }
        _dhtQueued.set(false);
        _pendingDHT = null;
        _dhtFetchDemand.decrementAndGet();
        return true;
    }

    /**
     * <p>Whether this torrent's metadata forbids public peer discovery. BEP 3 keeps
     * a private torrent out of the DHT and BEP 11 out of PEX, and BEP 12 keeps
     * its announce list to the trackers the torrent itself names. A magnet
     * torrent with no metadata yet is not private - that is what lets it look
     * the metadata up in the first place.
     *
     * @param metainfo the torrent's metadata, null while a magnet has none yet
     * @return true if the torrent is private
     * @since 0.9.72+
     */
    static boolean isPrivateTorrent(MetaInfo metainfo) {
        return metainfo != null && metainfo.isPrivate();
    }

    /**
     * <p>Whether the metadata this client holds right now forbids public peer
     * discovery - see {@link #isPrivateTorrent(MetaInfo)}.
     *
     * @return true if the torrent is private
     * @since 0.9.72+
     */
    boolean isPrivateTorrent() {
        return isPrivateTorrent(meta);
    }

    /**
     * <p>Snapshot the primary tracker list under the instance lock.
     * {@link #reinitialize()} clears and refills it, so a round still
     * running from before a halt must iterate a stable copy, not the live
     * ArrayList.
     *
     * @return the primary trackers as of this moment, never null
     * @since 0.9.72+
     */
    private synchronized List<TCTracker> primaryTrackers() {
        return new ArrayList<>(trackers);
    }

    /**
     * <p>Snapshot the backup tracker list under the instance lock, see
     * {@link #primaryTrackers()}.
     *
     * @return the backup trackers as of this moment, never null
     * @since 0.9.72+
     */
    private synchronized List<TCTracker> backupTrackers() {
        return new ArrayList<>(backupTrackers);
    }

    /**
     * <p>Do this one time only (not every time it is started). Unless torrent was edited.
     *
     * @since 0.9.1
     */
    private void setup() {
        // Construct the list of trackers for this torrent,
        // starting with the primary one listed in the metainfo,
        // followed by the secondary open trackers
        // It's painful, but try to make sure if an open tracker is also
        // the primary tracker, that we don't add it twice.
        String primary = null;
        if (meta != null) {
            primary = meta.getAnnounce();
        } else if (additionalTrackerURL != null) {
            primary = additionalTrackerURL;
        }
        Set<Hash> trackerHashes = new HashSet<>(8);

        // The other announce URLs this torrent names, plus the configured open
        // trackers, gathered before the primary is chosen. A tracker that
        // answers on both transports is listed twice, once per transport, and
        // both entries are one host, which is what the announce set holds a
        // slot for, so picking the URL for the primary's host has to see the
        // pair, not just the declared one.
        List<String> urls = new ArrayList<>(16);
        if (!isPrivateTorrent()) {
            if (meta != null) {
                List<List<String>> list = meta.getAnnounceList();
                if (list != null) {
                    for (List<String> llist : list) {
                        for (String url : llist) {
                            urls.add(url);
                        }
                    }
                }
            }
            // configured open trackers
            urls.addAll(_util.getOpenTrackers());
        }
        if (primary != null) {
            primary = preferUDP(primary, urls);
        }

        // announce URLs that name a host the set already holds, or that are not
        // usable at all - counted and reported once, because a magnet lookup
        // rebuilds this list on every pass and the same list comes out each time
        int unused = 0;

        // primary tracker
        if (primary != null) {
            if (isNewValidTracker(trackerHashes, primary)) {
                trackers.add(new TCTracker(primary, true));
                if (_log.shouldDebug())
                    _log.debug("Primary announce -> Tracker: " + primary + " * Infohash: "
                               + shortInfoHash);
            } else {
                if (_log.shouldWarn())
                    _log.warn("Primary announce not used -> Not a valid i2p host * Tracker: "
                              + primary + " * Torrent: " + SnarkLogFormatter.torrent(snark));
            }
        } else {
            if (_log.shouldDebug())
                _log.debug("No primary announce for " + SnarkLogFormatter.torrent(snark));
        }

        // announce list
        // We completely ignore the BEP 12 processing rules
        // When meta is null (magnet/lookup), skip the announce-list but still
        // add open trackers so we don't hit "No valid trackers" at startup.
        if (!isPrivateTorrent()) {
            if (urls.size() > 1) {
                Collections.shuffle(urls, _util.getContext().random());
                if (_util.udpEnabled()) {
                    Collections.sort(urls, new URLComparator());
                } // sort the list to put udp first so it will trump http
            }

            for (String url : urls) {
                if (!isNewValidTracker(trackerHashes, url)) {
                    unused++;
                    continue;
                }
                // first one is primary if we don't have a primary
                trackers.add(new TCTracker(url, trackers.isEmpty()));
            }
        }

        // Backup trackers, used when the DHT needs bootstrapping and - when the primary
        // trackers are reachable - as a different transport to try after a fruitless
        // round. getBackupTrackers() returns the open-tracker list, which is already in
        // `trackers`, so it only contributes anything when `trackers` is empty; the
        // default UDP tracker is what makes this list non-empty in the default
        // configuration, and it was previously unreachable because it was only added
        // inside the trackers.isEmpty() branch.
        if (!isPrivateTorrent()) {
            List<String> tlist = _util.getBackupTrackers();
            for (int i = 0; i < tlist.size(); i++) {
                String url = tlist.get(i);
                if (!isNewValidTracker(trackerHashes, url)) {
                    unused++;
                    continue;
                }
                backupTrackers.add(new TCTracker(url, false));
            }
            // Always reachable, whatever the open-tracker list holds. UDP needs no
            // per-torrent destination, so it still answers when the http trackers
            // cannot, which is precisely the case that left magnets with no source.
            backupTrackers.add(new TCTracker(SnarkManager.DEFAULT_BACKUP_TRACKER, false));
            if (backupTrackers.size() > 1) {
                Collections.shuffle(backupTrackers, _util.getContext().random());
            }
        }
        if (_log.shouldDebug()) {
            _log.debug("Announce set built -> Torrent: " + SnarkLogFormatter.torrent(snark)
                       + "\n* Trackers: " + trackers.size() + " * Backups: "
                       + backupTrackers.size() + " * URLs not used: " + unused);
        }
        // Ask the http trackers in this announce set whether they answer BEP 15,
        // so a later start can announce to them over udp. Off this thread, and
        // best effort.
        probeUDPTrackers();
        this.completed = coordinator.getLeft() == 0;
        _startedOn = _util.getContext().clock().now();
    }

    /**
     * <p>The announce URL to use for the primary tracker's host. Over BEP 15 when
     * the torrent lists that host over udp, using the URL and port the torrent
     * gives; over BEP 15 at the conventional port when a probe has learned that
     * the host answers it there; the declared URL otherwise. A primary that is
     * already udp, and a host nothing supports over udp, are left alone, so
     * with the preference off this changes nothing.
     * <p>
     * The announce set holds one entry per host, and the declared primary takes
     * that slot, so without this a torrent naming its own tracker twice, once
     * per transport, announces to it over http only.
     *
     * @param primary the declared announce URL, not null
     * @param candidates the other announce URLs of the torrent and the
     *                   configured open trackers, not null
     * @return the URL to announce to for the primary's host, never null
     * @since 0.9.72+
     */
    private String preferUDP(String primary, List<String> candidates) {
        TrackerProbe probe = _util.getTrackerProbe();
        if (probe == null || !_util.udpEnabled() || !probe.preferEnabled()) {
            return primary;
        }
        // A host the torrent lists over udp needs no probe to be trusted
        Set<String> udpHosts = TrackerProbe.hosts(candidates, true);
        String chosen =
                TrackerProbe.preferUDP(primary, candidates,
                                       h -> udpHosts.contains(h)
                                            || probe.support(h) == TrackerProbe.Support.UDP);
        if (!chosen.equals(primary) && _log.shouldInfo()) {
            _log.info("Announcing to the primary over BEP 15 -> "
                      + chosen
                      + "\n* Torrent: "
                      + snark.getBaseName());
        }
        return chosen;
    }

    /**
     * <p>Ask the trackers of this announce set that we reach over http whether
     * they answer BEP 15 on the conventional port, so a later start can
     * announce to them over udp. Best effort: the cache drops the request when
     * probing is off, the host is not an I2P name, a verdict is already known,
     * a probe is in flight, or the queue is full.
     *
     * @since 0.9.72+
     */
    private void probeUDPTrackers() {
        TrackerProbe probe = _util.getTrackerProbe();
        if (probe == null || !_util.udpEnabled() || !probe.probeEnabled()) {
            return;
        }
        for (TCTracker t : primaryTrackers()) {
            if (!t.isUDP && TrackerProbe.isProbeable(t.host)) {
                probe.probe(t.host, DEFAULT_UDP_TRACKER_PORT);
            }
        }
    }

    /**
     * <p>The hosts of this torrent's announce set that we announce to over BEP 15
     * (udp) rather than over http, so a page can say which transport a tracker
     * pill is using.
     *
     * @return the host names, lower-cased where the URL parser gives them,
     *         never null, empty when announcing over udp to none
     * @since 0.9.72+
     */
    synchronized Set<String> udpHosts() {
        List<TCTracker> list = primaryTrackers();
        Set<String> rv = new HashSet<>(list.size() + 2);
        for (TCTracker t : list) {
            if (t.isUDP && t.host != null) {
                rv.add(t.host.toLowerCase(Locale.US));
            }
        }
        return rv;
    }

    /**
     * <p>Whether the announce URL already exists in the list. A duplicate host says
     * nothing an operator can act on, so it is counted by {@link #setup()}'s
     * summary rather than logged here.
     *
     * @param existing the ones we already know about
     * @param ann an announce URL non-null
     * @return true if ann is valid and new; adds to existing if returns true
     * @since 0.9.5
     */
    private boolean isNewValidTracker(Set<Hash> existing, String ann) {
        Hash h = getHostHash(ann);
        if (h == null) {
            if (_log.shouldWarn())
                _log.warn("Bad announce URL -> Tracker: " + ann + " * Torrent: "
                          + SnarkLogFormatter.torrent(snark));
            return false;
        }
        if (existing.size() >= MAX_TRACKERS) {
            if (_log.shouldInfo())
                _log.info("Not using announce URL -> Tracker limit reached * Tracker: " + ann
                          + " * Torrent: " + SnarkLogFormatter.torrent(snark));
            return false;
        }
        boolean rv = existing.add(h);
        // a URL whose host is already in the set is a property of the torrent's
        // announce list and the configured open trackers, not an event, so the
        // caller counts it and reports it once instead of once per URL per pass
        return rv;
    }

    /**
     * <p>
     * Announce to all the trackers, get peers from PEX and DHT, then queue up a SimpleTimer2 event.
     * This will take several seconds to several minutes.
     *
     * @since 0.9.1
     */
    private void loop() {
        try {
            // normally this will only go once, then call queueLoop() and return
            while (!stop) {
                if (!verifyConnected()) {
                    stop = true;
                    return;
                }

                int webPeers = getWebPeers();
                boolean hadMeta = coordinator.getLeft() >= 0;

                // The wall-clock limit on what this round will spend on trackers. An
                // announce is a blocking fetch that EepGet retries, and a scrape is a
                // second one behind it, so a tracker that is not answering costs
                // minutes, not seconds, and a round used to walk its whole tracker
                // list at that cost: 93 rounds in a four hour window ran past the
                // 30-second line, and their durations ran 5 to 17 minutes. A torrent
                // whose fastest cadence is 90 seconds spent its whole life in tracker
                // I/O, with its peer discovery that far out of date.
                long roundDeadline = roundDeadline(_util.getContext().clock().now());

                // Local DHT tracker announce
                DHT dht = _util.getDHTForTorrent(snark.getInfoHash());
                if (dht != null && !isPrivateTorrent())
                    dht.announce(snark.getInfoHash(), coordinator.completed());

                int oldSeenPeers = snark.getTrackerSeenPeers();
                int maxSeenPeers = 0;
                int peersFromPrimaries = 0;
                // Started before the tracker round, not after it. The DHT fetch is the
                // other peer source and each tracker announce can block for a minute, so
                // queuing it behind all of them meant a magnet waited for every tracker
                // to fail before DHT was even asked.
                fetchPeersFromDHT();
                // zzzot metadata lookups are display-only: name and size arrive via
                // BEP 9 from DHT-discovered peers, so the tracker round would only
                // leak interest to open trackers, burn shared announce permits and
                // add scrape traffic for a result nobody downloads. Keep trackers
                // when the DHT is unavailable - then they are the only peer source.
                boolean contactTrackers = shouldAnnounceToTrackers(snark.isLookup(), dht != null);
                // snapshot under the instance lock: reinitialize() clears and
                // refills the lists, and a round still running from before a
                // halt would otherwise iterate a list being rebuilt (CME)
                List<TCTracker> primaries = primaryTrackers();
                List<TCTracker> backups = backupTrackers();
                if (!primaries.isEmpty() && contactTrackers) {
                    peersFromPrimaries = getPeersFromTrackers(primaries, roundDeadline);
                    maxSeenPeers = peersFromPrimaries;
                    // fast update for UI at startup
                    if (maxSeenPeers > oldSeenPeers) snark.setTrackerSeenPeers(maxSeenPeers);
                }
                int p = getPeersFromPEX();
                if (p > maxSeenPeers) maxSeenPeers = p;
                p = _dhtPeersSeen;
                if (p > maxSeenPeers) {
                    maxSeenPeers = p;
                    // fast update for UI at startup
                    if (maxSeenPeers > oldSeenPeers) snark.setTrackerSeenPeers(maxSeenPeers);
                }
                // backup: while downloading a trackerless torrent, always
                // consult the configured trackers regardless of DHT size;
                // for seeds, only fall back when the DHT still needs bootstrapping
                boolean wantMorePeers = coordinator.needOutboundPeers();
                if (contactTrackers
                        && (needBackupTrackers(
                        !primaries.isEmpty(),
                        !backups.isEmpty(),
                        dht != null,
                        dht != null ? dht.size() : 0,
                        wantMorePeers)
                        || shouldTryFallbackTrackers(peersFromPrimaries,
                                                     !backups.isEmpty(),
                                                     wantMorePeers))) {
                    p = getPeersFromTrackers(backups, roundDeadline);
                    if (p > maxSeenPeers) maxSeenPeers = p;
                }

                // we could try and total the unique peers but that's too hard for now
                snark.setTrackerSeenPeers(maxSeenPeers + webPeers);

                if (stop) return;

                // Wait some minutes...
                // This is the wake-up interval of the announce loop, not a per-tracker
                // interval: on each wake only the trackers whose own interval has passed
                // are contacted (see getPeersFromTrackers)
                Random r = _util.getContext().random();
                boolean trackerProblems = snark.getTrackerProblems() != null;
                if (trackerProblems) {
                    consecutiveFails++;
                }
                int delay = nextRoundDelay(completed && runStarted, trackerProblems,
                                           consecutiveFails,
                                           !runStarted && runCount() < MAX_CONSEC_FAILS,
                                           hadMeta, r.nextInt(120 * 1000));
                // The wait always goes to the shared timer, however short it is -
                // sleeping here parks a worker of the pool every torrent shares.
                //
                // Log the torrent, not the thread name - the log header already
                // shows the thread, and its number says nothing about which
                // torrent is waiting. The cadence is what is worth reporting:
                // the wait itself is jittered, so comparing the numbers would
                // call every round a change, and 11,545 rounds in four hours
                // each printed their own line. Say it when the torrent moves
                // between the retry, steady and seeding cadences.
                String cadence = roundCadence(delay);
                if (_log.shouldDebug() && !cadence.equals(_lastRoundCadence)) {
                    _lastRoundCadence = cadence;
                    _log.debug("Announce loop requeued -> Infohash: "
                               + SnarkLogFormatter.infoHash(snark.getInfoHash())
                               + " * Next pass in "
                               + DataHelper.formatDuration(delay)
                               + " * Cadence: " + cadence);
                }
                queueLoop(delay);
                return;
            } // *** end of while loop
        } // try
        catch (OutOfMemoryError oome) {
            _log.error("TrackerClient: " + oome, oome);
            throw oome;
        }
        catch (Throwable t) {
            _log.error("TrackerClient: " + t, t);
            // the normal reschedule at the end of loop() was skipped; without
            // this the torrent never announces again until a manual restart
            queueLoop(ROUND_RETRY_MS);
        }
    }


    /**
     * <p>Lower-cases a tracker problem message for prefix matching.
     *
     * <p>Never null: several {@link IOException} subtypes return a null
     * {@code getMessage()}, and the announce loop calls this on the result directly.
     * Letting that NPE escape would abort the announce for every remaining tracker
     * because of one malformed response from the first one.
     *
     * @param trackerProblem message from the exception, may be null
     * @return lower-cased message, or the empty string when there was none
     * @since 0.9.71+
     */
    static String normalizeTrackerProblem(String trackerProblem) {
        return trackerProblem == null ? "" : trackerProblem.toLowerCase(Locale.US);
    }

    /**
     * <p>The tracker host for a log line: {@link I2PSnarkUtil#trackerB32ToHostname}
     * with the scheme and the announce path cut. The path is the same on every
     * HTTP announce, and the thread name already says this is an announce, so it
     * is boilerplate; a UDP endpoint keeps its port, which is the part that
     * identifies it.
     *
     * @param announce the tracker's announce URL, may be null
     * @return the host, with a port when the URL carries one, empty if there is
     *         no URL
     * @since 0.9.72+
     */
    static String trackerHost(String announce) {
        String s = I2PSnarkUtil.trackerB32ToHostname(announce);
        if (s == null) {return "";}
        int scheme = s.indexOf("://");
        if (scheme >= 0) { s = s.substring(scheme + 3); }
        int slash = s.indexOf('/');
        return slash >= 0 ? s.substring(0, slash) : s;
    }

    /**
     * <p>The tracker host exactly as its announce URL spells it - no name table, no
     * shortening. A failure message written by the UDP client carries this form,
     * so it is what has to be matched when the reason is trimmed; the log line
     * itself shows the translated name from {@link #trackerHost(String)}.
     *
     * @param announce the tracker's announce URL, may be null
     * @return the host, with a port when the URL carries one, empty if there is
     *         no URL
     * @since 0.9.72+
     */
    static String rawTrackerHost(String announce) {
        if (announce == null) {return "";}
        int scheme = announce.indexOf("://");
        String s = scheme >= 0 ? announce.substring(scheme + 3) : announce;
        int slash = s.indexOf('/');
        return slash >= 0 ? s.substring(0, slash) : s;
    }

    /**
     * <p>The failure reason for a tracker line, with the tracker's own name cut
     * from the end. Both the HTTP and the UDP client end their messages with the
     * host they failed on - "No response from sigmatracker.i2p" - and the line
     * has already named that host, so printing it twice reads as two trackers.
     * Only a trailing clause is cut, and only when it names the host in full.
     *
     * <p>The line shows the name from the table while the message carries the
     * raw address, so both spellings are tried - a known tracker's 52-character
     * base32 address left in the reason is the longest thing on the line.
     *
     * @param announce the tracker's announce URL, may be null
     * @param t the failure, non-null
     * @return the reason, without the duplicated host
     * @since 0.9.72+
     */
    static String trackerFailure(String announce, Throwable t) {
        String msg = DataHelper.messageOf(t);
        String host = trackerHost(announce);
        if (host.isEmpty()) {return msg;}
        // The UDP client names the host without the port the announce URL carries,
        // so try the host both ways. A port is only split off a host:port form -
        // an IPv6 literal has colons with no port after them.
        Set<String> forms = new LinkedHashSet<>(4);
        for (String h : new String[] {host, rawTrackerHost(announce)}) {
            if (h.isEmpty()) {continue;}
            forms.add(h);
            int colon = h.indexOf(':');
            if (colon > 0 && h.indexOf(':', colon + 1) < 0 && colon + 1 < h.length()
                && Character.isDigit(h.charAt(colon + 1))) {
                forms.add(h.substring(0, colon));
            }
        }
        for (String h : forms) {
            for (String p : new String[] {" from: ", " from ", " to: ", " to "}) {
                if (msg.endsWith(p + h)) {
                    return msg.substring(0, msg.length() - p.length() - h.length());
                }
            }
        }
        return msg;
    }

    /**
     * <p>The row for an announce that could not be completed, with the tracker it was
     * sent to and what went wrong.
     * <p>The tracker is a segment, not the middle of the sentence. A base32 tracker host
     * translated to its <code>.i2p</code> name runs to 68 characters with the port, so the
     * finding and its outcome were what fell off the page - 9 of these rows on one live
     * router reached 124 characters, and the reason for the failure is the part an operator
     * acts on.
     *
     * @param host the tracker as {@link #trackerHost(String)} renders it, empty when the
     *             announce URL has no host to name
     * @param failure what the announce hit, as {@link #trackerFailure(String, Throwable)}
     *                trims it, capitalized
     * @return the row, every emitted line inside the log page
     * @since 0.9.72+
     */
    static String communicateFailureRow(String host, String failure) {
        return Log.packRow("Error communicating with the tracker -> " + failure,
                           host != null && !host.isEmpty() ? "Tracker: " + host
                                                           : "Tracker: not named");
    }

    /**
     * <p>Did the fetcher already report this announce failure? A fetch that ends with
     * no response is logged by the fetcher with the host, the reason, the path and the
     * attempt counts, so the announce row for the same failure is a repeat of a row
     * the operator already has. A tracker that answers - badly, slowly, with HTML - is
     * not the fetcher's finding, and stays a warning of its own.
     *
     * @param ioe the failure the announce threw, never null
     * @return whether the fetcher's own row already names this failure
     * @since 0.9.72+
     */
    static boolean reportedByFetcher(IOException ioe) {
        String msg = ioe.getMessage();
        return msg != null && msg.startsWith(ERROR_NO_RESPONSE);
    }


    /**
     * <p>Whether a tracker problem means this tracker will never accept the torrent,
     * as opposed to a transient failure worth retrying.
     *
     * @param trackerProblem message already passed through
     *                       {@link #normalizeTrackerProblem}, never null
     * @return true if the tracker is rejecting the torrent outright
     * @since 0.9.71+
     */
    static boolean isRegistrationFailure(String trackerProblem) {
        return trackerProblem.startsWith(NOT_REGISTERED)
                || trackerProblem.startsWith(NOT_REGISTERED_2)
                || trackerProblem.startsWith(NOT_REGISTERED_3)
                || trackerProblem.startsWith(ERROR_GOT_HTML);
    }

    /**
     * <p>Delay before a torrent's first announce.
     *
     * <p>Pure decision, separated so the magnet case can be pinned by test: the spread
     * exists to protect the trackers from a thundering herd, and that concern does not
     * apply to a single lookup, which is actively waiting for an answer.
     *
     * @param hasMeta true once the torrent has its metainfo
     * @param fullSpread random value in [0, INITIAL_SLEEP)
     * @param magnetSpread random value in [0, MAGNET_INITIAL_SLEEP)
     * @return ms to wait before the first announce
     * @since 0.9.71+
     */
    static long initialAnnounceDelayMs(boolean hasMeta, int fullSpread, int magnetSpread) {
        return hasMeta ? fullSpread : magnetSpread;
    }

    /**
     * <p>Should the fallback trackers be tried after a round that produced no peers?
     *
     * <p>{@link #needBackupTrackers} deliberately refuses to consult backups while a
     * primary tracker is configured, which is right for a download that is already
     * finding peers but leaves a magnet with nothing: every announce failed and the
     * next cycle is 90s away. A different transport is the only remaining option, and
     * the caller has already paid for the round that failed.
     *
     * @param peersFromPrimaries peers returned by the primary trackers this cycle
     * @param haveBackup whether any fallback tracker is configured
     * @param downloading whether the torrent still wants peers
     * @return true if the fallback round should run
     * @since 0.9.71+
     */
    static boolean shouldTryFallbackTrackers(int peersFromPrimaries, boolean haveBackup,
                                             boolean downloading) {
        return haveBackup && downloading && peersFromPrimaries <= 0;
    }

    /**
     * <p>Whether this torrent's peer round should contact HTTP trackers at all.
     * A transient zzzot metadata lookup resolves only the torrent name and size,
     * via BEP 9 metadata exchange with DHT-discovered peers; announcing it would
     * leak interest in the hash to every open tracker, consume a shared announce
     * permit and add scrape traffic for a torrent nobody downloads. When the DHT
     * is unavailable the tracker round stays, since it is then the only way to
     * find any peer.
     *
     * @param isLookup true for a transient zzzot metadata-lookup torrent
     * @param dhtAvailable true if a DHT instance is running for this torrent
     * @return true if the tracker announce/scrape round should run
     * @since 0.9.72+
     */
    static boolean shouldAnnounceToTrackers(boolean isLookup, boolean dhtAvailable) {
        return !isLookup || !dhtAvailable;
    }

    /**
     * <p>Whether a DHT round announces us into the swarm it just looked up. A transient zzzot
     * metadata lookup holds no data for the torrent and is deleted minutes after it
     * resolves, so the announce half of the round is one announce_peer query per node -
     * refused by any node that never handed us a token for it - spent on a torrent no peer
     * will ever dial. The get_peers half is what fetches the metadata.
     *
     * @param isLookup true for a transient zzzot metadata-lookup torrent
     * @return true to announce to the swarm after the lookup
     * @since 0.9.72+
     */
    static boolean announcesToSwarm(boolean isLookup) {
        return !isLookup;
    }

    /**
     * <p>Whether a round (announce or DHT fetch) may be submitted to the shared
     * pool now. The caller claims the client's single slot with compareAndSet;
     * a claimed slot that is not submitted (client halted) must be released by
     * the caller, and an unclaimed slot means the previous round is still
     * queued or running, so the caller should retry later rather than stack.
     *
     * @param slotTaken true if this call just claimed the client's slot
     * @param stopped true if the client has been halted
     * @return true if the task should be submitted to the pool
     * @since 0.9.72+
     */
    static boolean shouldSubmitRound(boolean slotTaken, boolean stopped) {
        return slotTaken && !stopped;
    }

    /**
     * <p>Whether the shared announce pool can take one more task without
     * rejecting it: it grows to MAX_ANNOUNCE_THREADS while the burst queue
     * is full, then accepts only into queue space. Checking first keeps a
     * saturated pool (a 1000-torrent batch start) from driving control flow
     * through RejectedExecutionException, whose stack trace is pure GC
     * churn at that scale; the catch remains as the rare race backstop.
     *
     * @param poolSize current worker count from getPoolSize()
     * @param maxSize the pool's maximum, MAX_ANNOUNCE_THREADS
     * @param queueRemaining free slots from the queue's remainingCapacity()
     * @return true if execute() is expected to accept the task
     * @since 0.9.72+
     */
    static boolean poolHasCapacity(int poolSize, int maxSize, int queueRemaining) {
        return poolSize < maxSize || queueRemaining > 0;
    }

    /**
     * <p>Whether the configured backup trackers should be consulted for a
     * trackerless torrent on this announce cycle.
     *
     * <p>Backup trackers are only populated when the torrent has no announce
     * URL at all (magnet-links and torrents missing an announce), and are the
     * only HTTP tracker peer source for such torrents. While actively
     * downloading, the backup trackers must be consulted regardless of the DHT
     * size: a healthy DHT may know many nodes yet hold no peers for this
     * infohash, and with DHT disabled they are the only peer source left. For a
     * seeding torrent no inbound peers are needed, so they are only used as a
     * bootstrapping fallback while the DHT is still too small to be useful.
     *
     * @param havePrimary whether the torrent has its own primary trackers
     * @param haveBackup whether backup trackers are configured
     * @param dhtEnabled whether a DHT is available for this torrent
     * @param dhtSize number of known DHT nodes, only meaningful if dhtEnabled
     * @param downloading whether the torrent is actively seeking outbound peers
     * @return true to query the backup trackers
     */
    static boolean needBackupTrackers(
            boolean havePrimary,
            boolean haveBackup,
            boolean dhtEnabled,
            int dhtSize,
            boolean downloading) {
        if (havePrimary || !haveBackup) {
            return false;
        }
        if (downloading) {
            return true;
        }
        return dhtEnabled && dhtSize < DHT_BOOTSTRAP_NODES;
    }

    /**
     * <p>The instant one announce round stops starting new tracker exchanges. Pure so the
     * budget can be pinned by test.
     *
     * @param roundStart the time the round began, in millis
     * @return the deadline, {@link #ROUND_BUDGET_MS} after the start
     * @since 0.9.72+
     */
    static long roundDeadline(long roundStart) {
        return roundStart + ROUND_BUDGET_MS;
    }

    /**
     * <p>Whether this tracker is due for an announce on this round. A tracker is due once
     * its own interval has passed since its last reply, unless the torrent is complete
     * or still needs outbound peers or the tracker has never been registered; and an
     * announce that just completed the download or just brought the metadata is always
     * due, because the tracker has to be told. Pure, and package-visible so the
     * interval rule can be pinned by test - the round budget is only meaningful
     * because a tracker skipped here is tried again when its own interval comes round.
     *
     * @param stopped true once this client is stopping
     * @param trackerStopped true if this tracker has been dropped
     * @param completed true if the download is complete
     * @param needOutboundPeers true if the torrent will use another connection
     * @param started true if this tracker has answered an announce at least once
     * @param newlyCompleted true if the download finished since the last round
     * @param newlyGotMeta true if the metadata arrived since the last round
     * @param now the current time, in millis
     * @param lastResponseTime when this tracker last replied, in millis
     * @param interval how often this tracker asks to be announced to, in millis
     * @return true to announce to this tracker this round
     * @since 0.9.72+
     */
    static boolean trackerDue(boolean stopped, boolean trackerStopped, boolean completed,
                              boolean needOutboundPeers, boolean started, boolean newlyCompleted,
                              boolean newlyGotMeta, long now, long lastResponseTime,
                              long interval) {
        if (stopped || trackerStopped) {return false;}
        if (!(completed || needOutboundPeers || !started)) {return false;}
        return newlyCompleted || newlyGotMeta || now > lastResponseTime + interval;
    }

    /**
     * <p>Fetch peers from a list of trackers.
     *
     * @param trckrs the list of trackers to query
     * @param roundDeadline the instant this round stops starting new tracker exchanges,
     *                      from {@link #roundDeadline(long)}
     * @return max peers seen
     * @throws Throwable from a tracker announce or scrape, e.g. I/O or protocol errors
     */
    private int getPeersFromTrackers(List<TCTracker> trckrs, long roundDeadline) throws Throwable {
        long left = coordinator.getLeft(); // -1 in magnet mode

        // First time we got a complete download?
        boolean newlyCompleted;
        if (!completed && left == 0) {
            completed = true;
            newlyCompleted = true;
        } else {
            newlyCompleted = false;
        }
        // First time we got the metainfo?
        // If so, ignore interval, because we previously sent left=1
        boolean hasMeta = left >= 0;
        boolean newlyGotMeta = hasMeta && !lastHadMeta;
        lastHadMeta = hasMeta;
        if ((newlyCompleted || newlyGotMeta) && _log.shouldDebug())
            _log.debug("Tracker state changed -> Announcing early" +
                       " * Torrent: " + snark.getBaseName() +
                       " * Completed: " + newlyCompleted + " * Metainfo: " + newlyGotMeta);

        // *** loop once for each tracker
        int maxSeenPeers = 0;
        int outOfTime = 0;
        int throttled = 0;
        for (TCTracker tr : trckrs) {
            long now = System.currentTimeMillis();
            boolean due =
                    trackerDue(stop, tr.stop, completed, coordinator.needOutboundPeers(),
                               tr.started, newlyCompleted, newlyGotMeta, now,
                               tr.lastResponseTime, tr.interval);
            if (due && now >= roundDeadline) {
                // The round has already spent its budget on the trackers before this
                // one. Its own interval still has to pass before it is tried again, so
                // skipping it here costs nothing it was going to spend anyway.
                outOfTime++;
                continue;
            }
            if (due) {
                try {
                    long uploaded = coordinator.getUploaded();
                    long downloaded = coordinator.getDownloaded();
                    long len = snark.getTotalLength();
                    if (len > 0 && downloaded > len) {
                        downloaded = len;
                    }
                    left = coordinator.getLeft();
                    // Partial seed: nothing wanted but pieces missing (BEP 21)
                    boolean partialSeed =
                            left == 0
                                    && coordinator.getStorage() != null
                                    && !coordinator.getStorage().getBitField().complete();
                    int event;
                    if (!tr.started) {
                        event = UDPTrackerClient.EVENT_STARTED;
                    } else if (partialSeed) {
                        event = UDPTrackerClient.EVENT_PAUSED;
                    } else if (newlyCompleted) {
                        event = UDPTrackerClient.EVENT_COMPLETED;
                    } else {
                        event = UDPTrackerClient.EVENT_NONE;
                    }
                    TrackerInfo info;
                    // Per-tracker throttle: max 20 req/min per host, plus
                    // global concurrency cap: space announces/scrapes across
                    // torrents so we never stampede trackers with parallel
                    // requests. The fetch timeout only begins once a permit
                    // is held. Throttle before acquiring global permit so
                    // we don't hold global slots while waiting for per-host quota.
                    if (!tryThrottleForTracker(tr.host)) {
                        throttled++;
                        continue;
                    }
                    if (stop || tr.stop) {
                        break;
                    }
                    ANNOUNCE_PERMITS.acquireUninterruptibly();
                    if (stop || tr.stop) {
                        // stopped while queued: give back the permit unused
                        ANNOUNCE_PERMITS.release();
                        break;
                    }
                    try {
                        info = doRequest(tr, uploaded, downloaded, left, event);
                    } finally {
                        ANNOUNCE_PERMITS.release();
                    }
                    tr.trackerProblems = null;
                    snark.setLastTrackerResponse(System.currentTimeMillis());
                    tr.registerFails = 0;
                    tr.consecutiveFails = 0;
                    if (tr.isPrimary) {
                        consecutiveFails = 0;
                    }
                    runStarted = true;
                    // a successful announce ends the consecutive-failure run
                    _runCount.set(0);
                    tr.started = true;
                    tr.seenPeers = info.getPeerCount();
                    // update rising number quickly
                    if (snark.getTrackerSeenPeers() < tr.seenPeers) {
                        snark.setTrackerSeenPeers(tr.seenPeers);
                    }
                    // Refresh swarm composition when the announce didn't report it.
                    // Only while the round still has time to spare: a scrape is a
                    // second blocking fetch behind the announce, and the counts it
                    // fills are the console's swarm display, not anything this round
                    // acts on.
                    if (info.getSeedCount() <= 0 && info.getLeechCount() <= 0
                            && System.currentTimeMillis() < roundDeadline) {
                        try {
                            TrackerInfo scrape = doScrape(tr);
                            if (scrape != null) {
                                scheduleNextScrape(tr, processScrapeResponse(tr, scrape));
                            }
                        } catch (IOException ioe) {
                            scheduleNextScrape(tr, false);
                            if (_log.shouldDebug()) {
                                // trackerFailure() drops the " from <host>" the failure
                                // messages carry - this line already names the tracker
                                _log.debug("Scrape of " + SnarkLogFormatter.host(tr.host)
                                           + " failed -> " + trackerFailure(tr.announce, ioe));
                            }
                        }
                    }
                    // auto stop
                    // These are very high thresholds for now, not configurable, just for update
                    // torrent
                    if (completed
                            && tr.isPrimary
                            && snark.isAutoStoppable()
                            && !snark.isChecking()
                            && info.getSeedCount() > 100
                            && coordinator.getPeerCount() <= 0
                            && _util.getContext().clock().now() > _startedOn + 30 * 60 * 1000
                            && snark.getTotalLength() > 0
                            && uploaded >= snark.getTotalLength() / 2) {

                        if (_log.shouldInfo()) {
                            _log.info("Auto stopping " + SnarkLogFormatter.torrent(snark));
                        }
                        snark.setAutoStoppable(false);
                        snark.stopTorrent();
                        return tr.seenPeers;
                    }

                    Set<Peer> peers = info.getPeers();
                    // Pass everybody over to our tracker
                    DHT dht = _util.getDHTForTorrent(snark.getInfoHash());
                    if (dht != null) {
                        for (Peer peer : peers) {
                            dht.announce(
                                    snark.getInfoHash(),
                                    peer.getPeerID().getDestHash(),
                                    false); // TODO actual seed/leech status
                        }
                    }

                    if (coordinator.needOutboundPeers()) {
                        // We only want to talk to new people if we need things
                        // from them (duh)
                        tryAddPeers(peers);
                    }
                } catch (IOException ioe) {
                    // Probably not fatal (if it doesn't last too long...)
                    // The cause belongs in the log: without it a read timeout, a
                    // refused connection and "no tunnel available" are all just
                    // "Error communicating with tracker", which is no help at all
                    // when the failure is that every tracker is failing at once.
                    if (reportedByFetcher(ioe)) {
                        // EepGet wrote why the fetch failed, at WARN, with the host, the
                        // reason, the path and the attempt counts. A second row naming
                        // the same tracker repeats it: one live router wrote both rows
                        // for each of 366 failed announces in 7h. It stays at DEBUG for
                        // anyone tracing one announce end to end.
                        if (_log.shouldDebug()) {
                            _log.debug(communicateFailureRow(trackerHost(tr.announce),
                                                             trackerFailure(tr.announce, ioe)));
                        }
                    } else if (_log.shouldWarn()) {
                        // One line. The cause is the fact - a read timeout, a
                        // refused connection and "no tunnel available" all read
                        // the same without it - and the tracker's own name is cut
                        // from the cause, which already names it. Throttled as a
                        // backstop; a tracker outage is per-announce.
                        _log.warnThrottled("tracker-communicate",
                                           communicateFailureRow(trackerHost(tr.announce),
                                                                 trackerFailure(tr.announce, ioe)));
                    }
                    tr.trackerProblems = ioe.getMessage();
                    String tplc = normalizeTrackerProblem(tr.trackerProblems);
                    if (isRegistrationFailure(tplc)) {
                        // Give a guy some time to register it if using opentrackers too
                        if (tr.registerFails++ > MAX_REGISTER_FAILS
                                || !completed /* no use retrying if we aren't seeding */
                                || tplc.startsWith(ERROR_GOT_HTML) /* fake msg from doRequest() */
                                || (!tr.isPrimary && tr.registerFails > MAX_REGISTER_FAILS / 2)) {
                            if (_log.shouldWarn()) {
                                // The announce URL is a 60-character base32 host plus a
                                // path nobody acts on; the host names the tracker.
                                _log.warn("No longer announcing to "
                                          + trackerHost(tr.announce) + " -> "
                                          + tr.trackerProblems + " after " + tr.registerFails
                                          + " failures");
                            }
                            tr.stop = true;
                        }
                    }
                    if (++tr.consecutiveFails == MAX_CONSEC_FAILS) {
                        tr.seenPeers = 0;
                        tr.interval = longSleepWithJitter(tr.interval,
                                _util.getContext().random().nextInt(LONG_SLEEP_JITTER));
                    } // slow down
                }
            } else {
                if (_log.shouldInfo()) {
                    _log.info("Not announcing to " + tr.announce + "\n* Last reply: "
                              + DataHelper.formatTime(tr.lastResponseTime) + " (interval: "
                              + DataHelper.formatDuration(tr.interval) + ")");
                }
                // Refresh swarm composition periodically even between announces (BEP 15/48)
                if ((!tr.stop) && now > tr.nextScrapeTime) {
                    try {
                        TrackerInfo scrape = doScrape(tr);
                        if (scrape != null) {
                            scheduleNextScrape(tr, processScrapeResponse(tr, scrape));
                        }
                    } catch (IOException ioe) {
                        scheduleNextScrape(tr, false);
                        if (_log.shouldDebug()) {
                            _log.debug("Periodic scrape of " + SnarkLogFormatter.host(tr.host)
                                       + " failed -> " + trackerFailure(tr.announce, ioe));
                        }
                    }
                }
            }
            if ((!tr.stop) && maxSeenPeers < tr.seenPeers) {
                maxSeenPeers = tr.seenPeers;
            }
        } // End of trackers loop here
        if (outOfTime + throttled > 0 && _log.shouldInfo()) {
            // one line for the whole round, naming how many trackers were skipped
            // and why - each of them is tried again as soon as its own interval
            // has passed
            _log.info("Announce round skipped trackers"
                      + " -> Out of time: " + outOfTime + " trackers"
                      + " * Throttled: " + throttled + " trackers"
                      + "\n* Infohash: " + shortInfoHash
                      + " * Budget: " + DataHelper.formatDuration(ROUND_BUDGET_MS));
        }
        updateTrackerProblems();
        return maxSeenPeers;
    }

    /**
     * <p>Update the torrent-level tracker problem state. Problems are only reported
     * when announces to every active tracker have failed; a single working
     * tracker clears the error state.
     */
    private void updateTrackerProblems() {
        boolean anyActive = false;
        boolean allFailed = true;
        String firstProblem = null;
        for (TCTracker tr : primaryTrackers()) {
            if (tr.stop) {
                continue;
            }
            anyActive = true;
            if (tr.trackerProblems == null) {
                allFailed = false;
            } else if (firstProblem == null) {
                firstProblem = tr.trackerProblems;
            }
        }
        if (anyActive && allFailed) {
            snark.setTrackerProblems(firstProblem);
        } else {
            snark.setTrackerProblems(null);
        }
    }

    /**
     * <p>Handle a successful scrape response: refresh the swarm composition and
     * clear the tracker's error indicator — the response proves the tracker
     * is reachable, so a "No response from..." announce failure no longer
     * applies.
     *
     * @param tr the tracker that answered, its error indicator is cleared
     * @param scrape the parsed scrape response carrying the swarm counts
     * @return true if the response reported a non-zero swarm size
     */
    private boolean processScrapeResponse(TCTracker tr, TrackerInfo scrape) {
        tr.trackerProblems = null;
        snark.setLastTrackerResponse(System.currentTimeMillis());
        boolean good = scrape.getSeedCount() + scrape.getLeechCount() > 0;
        if (good) {
            snark.updateScrape(
                    scrape.getSeedCount(),
                    scrape.getLeechCount(),
                    scrape.getPartialSeedCount());
        }
        return good;
    }

    /**
     * <p>Schedule the next scrape for a tracker: the standard interval, or the
     * longer deferral after a good response, plus random jitter so scrapes
     * from many torrents to a shared tracker do not fire in lockstep.
     *
     * @param tr the tracker record whose nextScrapeTime is set
     * @param good true if the last response reported a non-zero swarm size
     */
    private void scheduleNextScrape(TCTracker tr, boolean good) {
        long delay = (good ? SCRAPE_GOOD_DEFER : SCRAPE_INTERVAL)
                + _util.getContext().random().nextInt(SCRAPE_JITTER);
        tr.nextScrapeTime = System.currentTimeMillis() + delay;
    }

    /**
     * <p>Fetch peers from Peer Exchange (PEX).
     *
     * @return max peers seen
     */
    private int getPeersFromPEX() {
        // Get peers from PEX
        int rv = 0;
        if (coordinator.needOutboundPeers() && !isPrivateTorrent() && !stop) {
            Set<PeerID> pids = coordinator.getPEXPeers();
            if (!pids.isEmpty()) {
                if (_log.shouldInfo()) {
                    _log.info("Received " + pids.size() + " from PEX");
                }
                List<Peer> peers = new ArrayList<>(pids.size());
                for (PeerID pID : pids) {
                    peers.add(
                            new Peer(pID, snark.getID(), snark.getInfoHash(), snark.getMetaInfo()));
                }
                tryAddPeers(peers);
                rv = pids.size();
                pids.clear();
            }
        } else if (_log.shouldInfo()) {
            _log.info("Not requesting PEX peers -> Infohash: " + shortInfoHash);
        }
        return rv;
    }

    /**
     * <p>Start a DHT peer fetch in a separate thread, if one is not already running.
     * The lookup and announce can take minutes, so it must not block the announce loop.
     *
     * @since 0.9.71+
     */
    private void fetchPeersFromDHT() {
        DHT dht = _util.getDHTForTorrent(snark.getInfoHash());
        if (dht == null || isPrivateTorrent() || stop) {
            return;
        }
        if (meta != null
                && _util.getContext().clock().now()
                        <= lastDHTAnnounce + MIN_DHT_ANNOUNCE_INTERVAL
                                + _util.getContext().random().nextInt(
                                        DHT_ANNOUNCE_JITTER)) {
            return;
        }
        if (!_dhtQueued.compareAndSet(false, true)) {
            // a fetch is already queued or running for this client
            return;
        }
        if (stop) {
            _dhtQueued.set(false);
            return;
        }
        // Join the back of one line shared by every torrent, rather than racing for a slot on
        // a private schedule: a torrent that is passed over this round still sits ahead of
        // everyone who asks after it, so the torrents are served in turn and their peers come
        // in in parallel instead of one torrent's fetch after another's.
        _pendingDHT = dht;
        _dhtFetchQueue.add(this);
        _dhtFetchDemand.incrementAndGet();
        scheduleDHTDrain();
    }

    /**
     * <p>Hand the free fetch slots to the torrents at the head of the line, if no drain is already
     * doing it. Called when a torrent asks and again when a fetch finishes and frees a slot, so
     * a slot is never idle while a torrent waits.
     *
     * @since 0.9.72+
     */
    static void scheduleDHTDrain() {
        if (!_dhtDraining.compareAndSet(false, true)) {
            return;
        }
        try {
            _dhtFetchers.execute(new DHTDrain());
        } catch (RejectedExecutionException ree) {
            // no thread to hand out slots with; the torrents stay in the line and the next
            // fetch that finishes, or the next torrent that asks, tries again
            _dhtDraining.set(false);
        }
    }

    /**
     * <p>How many fetches to start per minute: what the torrents actually want, up to
     * {@link #DHT_FETCH_RATE_MAX}, and one at a time while the DHT is still bootstrapping,
     * because more walks over the same handful of nodes find nothing new. Package private so
     * the scaling can be pinned by test.
     *
     * @param demand torrents with a fetch queued or running
     * @param knownNodes nodes the DHT knows, from {@link DHT#size()}
     * @return fetch starts allowed per minute, at least one
     * @since 0.9.72+
     */
    static int dhtFetchRate(int demand, int knownNodes) {
        if (demand <= 0) {
            return 1;
        }
        if (knownNodes < DHT_BOOTSTRAP_NODES) {
            return 1;
        }
        return Math.min(demand, DHT_FETCH_RATE_MAX);
    }

    /**
     * <p>How many fetches may run at once to hold that start rate - Little's Law, the rate times
     * how long one fetch takes. A healthy DHT answers a get_peers round in seconds, so a few
     * slots hold forty starts a minute; a deaf one takes minutes, and then the slots, not the
     * rate, are what limits the load, which is exactly what keeps the router's network database
     * from being asked about hundreds of unreachable nodes at once.
     *
     * @param rate fetch starts allowed per minute
     * @param avgMs mean fetch duration so far, in millis, 0 with no sample yet
     * @param min fewest slots, {@link #DHT_FETCH_MIN_SLOTS}
     * @param max most slots, {@link #DHT_FETCH_MAX_SLOTS}
     * @return slots to run fetches in, between min and max
     * @since 0.9.72+
     */
    static int dhtFetchSlots(int rate, long avgMs, int min, int max) {
        if (avgMs <= 0) {
            // nothing measured yet, so start at the floor and let the first fetches report
            return min;
        }
        // rate per minute times a duration in millis, rounded up to whole fetches
        long slots = ((long) rate * avgMs + 60_000L - 1) / 60_000L;
        return slots < min ? min : slots > max ? max : (int) slots;
    }

    /**
     * <p>The gap between fetch starts, jittered by up to half again either way, so a round of
     * torrents does not line up on the same second and the floodfills its walks reach see a
     * trickle rather than a burst.
     *
     * @param rate fetch starts allowed per minute
     * @param rnd the util's random, so the spread is not reproducible in production
     * @return millis between starts, never negative
     * @since 0.9.72+
     */
    static long fetchStartSpacing(int rate, Random rnd) {
        long base = 60_000L / Math.max(1, rate);
        long jitter = base / 2;
        return base - jitter + (jitter > 0 ? rnd.nextInt((int) jitter * 2) : 0);
    }

    /**
     * <p>Fold one fetch duration into the running average: a quarter of the weight on the newest
     * sample, so the slots follow the DHT's current health within a few rounds instead of
     * remembering one bad hour for the life of the router.
     *
     * @param previous the average so far, 0 with no sample yet
     * @param sample the duration just measured, in millis
     * @return the average to keep, in millis
     * @since 0.9.72+
     */
    static long fetchDurationEwma(long previous, long sample) {
        if (sample < 0) {
            return previous;
        }
        if (previous <= 0) {
            return sample;
        }
        return previous + (sample - previous) / 4;
    }

    /**
     * <p>Gives the free fetch slots to the torrents at the head of {@link #_dhtFetchQueue}, one
     * task each, so the fetches that do run are in parallel. It stops when the slots are full;
     * the fetch that finishes re-runs it, so a freed slot goes to the next torrent at once.
     *
     * <p>A client is dequeued before anything is decided about it, so the drain holds it -
     * its queued flag, its pending DHT and its share of the demand count - from that moment
     * on. Nothing else may take it out of the line once it has been dequeued, and a client
     * put back because there was no slot for it goes to the tail, since it is no longer at
     * the head in this pass.
     *
     * @since 0.9.72+
     */
    private static class DHTDrain implements Runnable {

        /**
         * <p>A drain pass over the fetch queue, queued by the client that wants a slot.
         */
        DHTDrain() {
        }

        public void run() {
            // pool workers are reused; a stale interrupt from another client's halt()
            // must not abort the hand-out
            Thread.interrupted();
            try {
                while (true) {
                    // Taken out of the line before anything is decided about it. A
                    // peek-then-poll span let cancelDHTFetch() remove the head client
                    // between the two, and the poll then handed out the client behind
                    // it: that one left the line without ever being fetched, its queued
                    // flag stuck true so it never fetched again, and the cancelled
                    // client's own fetcher decremented the shared demand a second time.
                    TrackerClient client = _dhtFetchQueue.poll();
                    if (client == null) {
                        return;
                    }
                    DHT dht = client._pendingDHT;
                    if (client.stop || dht == null) {
                        // halted while it waited; its own halt() reports the stop
                        client._dhtQueued.set(false);
                        client._pendingDHT = null;
                        _dhtFetchDemand.decrementAndGet();
                        continue;
                    }
                    int rate = dhtFetchRate(_dhtFetchDemand.get(), dht.size());
                    int slots = dhtFetchSlots(rate, _dhtFetchAvgMs.get(),
                                              DHT_FETCH_MIN_SLOTS, DHT_FETCH_MAX_SLOTS);
                    if (_dhtFetchRunning.get() >= slots) {
                        // full, and the fetch that frees the next slot drains the line
                        // again; back of the line, because it is out of the line in
                        // this hand and nobody else can hand it out
                        _dhtFetchQueue.add(client);
                        return;
                    }
                    try {
                        _dhtFetchers.execute(client.new DHTFetcher(dht, rate));
                    } catch (RejectedExecutionException ree) {
                        // no thread for it after all: back of the line, and stop handing out
                        _dhtFetchQueue.add(client);
                        return;
                    }
                }
            } finally {
                _dhtDraining.set(false);
            }
        }
    }

    /**
     * <p>DHT peer lookup and announce, run off the announce loop thread so a slow or
     * unreachable DHT cannot delay HTTP tracker announces or PEX.
     *
     * @since 0.9.71+
     */
    private class DHTFetcher implements Runnable {
        /** <p>The DHT to fetch peers from. */
        private final DHT dht;

        /** <p>The fetches-per-minute rate the drain scaled from the demand when it handed this fetch its slot. */
        private final int rate;

        /**
         * <p>Stores the DHT to fetch from and the start rate in force for this fetch.
         *
         * @param dht the DHT to query
         * @param rate fetches per minute, from {@link #dhtFetchRate}
         */
        public DHTFetcher(DHT dht, int rate) {
            this.dht = dht;
            this.rate = rate;
        }

        public void run() {
            // pool workers are reused; a stale interrupt left by another
            // client's halt() must not abort this fetch
            Thread.interrupted();
            _dhtThread = Thread.currentThread();
            boolean running = false;
            boolean requeued = false;
            int slots = dhtFetchSlots(rate, _dhtFetchAvgMs.get(),
                                      DHT_FETCH_MIN_SLOTS, DHT_FETCH_MAX_SLOTS);
            try {
                // a fetch queued before halt() must not spend its multi-minute
                // lookup on a dead client, holding a slot and a worker; and one
                // queued before a magnet resolved the metadata must not announce
                // a torrent that turns out to be private
                if (!stop && !isPrivateTorrent()) {
                    running = takeDHTFetchSlot(slots, rate);
                    if (running) {
                        long started = _util.getContext().clock().now();
                        try {
                            fetchAndAddPeers();
                        } finally {
                            // the duration is what turns the start rate into slots
                            long elapsed = _util.getContext().clock().now() - started;
                            _dhtFetchAvgMs.accumulateAndGet(elapsed,
                                                            TrackerClient::fetchDurationEwma);
                        }
                    } else {
                        if (_log.shouldDebug()) {
                            _log.debug("Skipping a DHT peer fetch -> All " + slots
                                       + " slots are taken * Infohash: " + shortInfoHash);
                        }
                        // The slot went to another torrent first. Back to the end of the line
                        // rather than out of it: the torrent keeps its turn and is served when
                        // a slot frees, instead of waiting a whole announce round for one.
                        _dhtFetchQueue.add(TrackerClient.this);
                        requeued = true;
                    }
                } else if (!stop && _log.shouldDebug()) {
                    _log.debug("Skipping a DHT peer fetch -> The torrent is private"
                               + " * Infohash: " + shortInfoHash);
                }
            } finally {
                if (running) {
                    _dhtFetchRunning.decrementAndGet();
                }
                _dhtThread = null;
                if (!requeued) {
                    _dhtQueued.set(false);
                    _pendingDHT = null;
                    _dhtFetchDemand.decrementAndGet();
                }
                // a freed slot goes to the torrent at the head of the line at once
                scheduleDHTDrain();
            }
        }

        /**
         * <p>Take one of the running-fetch slots, then the next start token. The slots bound how
         * much DHT work the router's network database is asked about at once; the token is what
         * spreads the starts over the minute, so the walks do not reach the same floodfills in
         * one burst. Waits for the token, never longer than one spacing.
         *
         * @param slots fetches allowed to run at once, from {@link #dhtFetchSlots}
         * @param rate fetches per minute in force when this fetch was handed its slot
         * @return true if a slot was taken and the start token is held for this fetch
         */
        private boolean takeDHTFetchSlot(int slots, int rate) {
            for (;;) {
                int running = _dhtFetchRunning.get();
                if (running >= slots) {
                    return false;
                }
                if (_dhtFetchRunning.compareAndSet(running, running + 1)) {
                    break;
                }
            }
            long spacing = fetchStartSpacing(rate, _util.getContext().random());
            long now = _util.getContext().clock().now();
            long start = now;
            for (;;) {
                long next = _dhtFetchNext.get();
                start = Math.max(now, next);
                if (_dhtFetchNext.compareAndSet(next, start + spacing)) {
                    break;
                }
            }
            long wait = start - now;
            if (wait > 0) {
                try {
                    Thread.sleep(wait);
                } catch (InterruptedException ie) {
                    // halt() cutting the wait short; the fetch itself checks for the stop
                    Thread.currentThread().interrupt();
                }
            }
            return true;
        }

        /**
         * <p>The DHT query and peer add, run while the client's pool slot and
         * _dhtThread reference are held.
         */
        private void fetchAndAddPeers() {
            int numwant =
                    peerListWant(coordinator.needOutboundPeers(), coordinator.peerListWant());
            byte[] ih = snark.getInfoHash();
            // A metadata lookup is not a member of the swarm it is asking about, so it
            // does the lookup without the announce - see announcesToSwarm()
            Collection<Hash> hashes =
                    announcesToSwarm(snark.isLookup())
                            ? dht.getPeersAndAnnounce(
                                    ih,
                                    numwant,
                                    DHT_LOOKUP_WAIT,
                                    DHT_ANNOUNCE_PEERS,
                                    DHT_ANNOUNCE_WAIT,
                                    coordinator.completed(),
                                    numwant <= 1)
                            : dht.getPeers(ih, numwant, DHT_LOOKUP_WAIT, numwant <= 1);
            if (isPrivateTorrent()) {
                // The metadata arrived while this lookup was walking, so the
                // announce it just made is one a private torrent must not have.
                // gotMetaInfo() unannounces too; this is the other order of the
                // same race, where the announce lands after that unannounce.
                dht.unannounce(ih);
            }
            if (!hashes.isEmpty()) {
                runStarted = true;
                _runCount.set(0);
                lastDHTAnnounce = _util.getContext().clock().now();
                _dhtPeersSeen = hashes.size();
                // fast update for UI
                if (snark.getTrackerSeenPeers() < _dhtPeersSeen) {
                    snark.setTrackerSeenPeers(_dhtPeersSeen);
                }
            } else {
                lastDHTAnnounce = 0;
                // a fetch that came back empty must retire the previous
                // fetch's count, or the stale number keeps feeding
                // maxSeenPeers and the UI forever shows the old DHT peers
                _dhtPeersSeen = 0;
            }
            if (_log.shouldInfo() && hashes.size() > 0) {
                // the count at INFO, the addresses themselves only at DEBUG
                _log.info("Received a peer list from DHT ->"
                          + (_log.shouldDebug()
                             ? SnarkLogFormatter.afterArrow(
                                      SnarkLogFormatter.destList(hashes, "Peers",
                                                                 hashes.size()))
                             : " Peers: " + hashes.size()));
            }

            // Now try these peers
            if ((!stop) && !hashes.isEmpty() && !isPrivateTorrent()) {
                List<Peer> peers = new ArrayList<>(hashes.size());
                for (Hash h : hashes) {
                    try {
                        PeerID pID = new PeerID(h.getData(), _util);
                        peers.add(
                                new Peer(
                                        pID,
                                        snark.getID(),
                                        snark.getInfoHash(),
                                        snark.getMetaInfo()));
                    } catch (InvalidBEncodingException ibe) { /* ignored */ }
                }
                tryAddPeers(peers);
            }
        }
    }

    /**
     * <p>Valid web peers from the metainfo.
     *
     * @return valid web peers from metainfo
     * @since 0.9.49
     */
    private int getWebPeers() {
        if (meta == null) {
            return 0;
        }
        if (coordinator.getNeededLength() <= 0) {
            return 0;
        } // Prevent connecting out to a webseed for comments only
        List<String> urls = meta.getWebSeedURLs();
        if (urls == null || urls.isEmpty()) {
            return 0;
        }
        List<Peer> peers = new ArrayList<>(urls.size());
        for (String url : urls) {
            Hash h = getHostHash(url);
            if (h == null) {
                continue;
            }
            try {
                PeerID pID = new PeerID(h.getData(), _util);
                byte[] id = new byte[20];
                System.arraycopy(WebPeer.IDBytes, 0, id, 0, 12);
                System.arraycopy(h.getData(), 0, id, 12, 8);
                pID.setID(id);
                URI uri = new URI(url);
                String host = uri.getHost();
                if (host == null) {
                    continue;
                }
                if (coordinator.isWebPeerBanned(host)) {
                    if (_log.shouldInfo()) {
                        _log.info("Skipping a webseed -> Already banned * URL: " + url);
                    }
                    continue;
                }
                peers.add(new WebPeer(coordinator, uri, pID, snark.getMetaInfo()));
            } catch (InvalidBEncodingException ibe) { /* ignored */ } catch (URISyntaxException use) { /* ignored */ }
        }

        if (peers.isEmpty()) {
            return 0;
        }
        tryAddPeers(peers);
        return peers.size();
    }

    /**
     * <p>The delay each dial of a paced batch waits, in ms. The first dial is immediate
     * and each later one waits a random 2-8 s more, the same spread the old in-loop
     * sleep produced.
     *
     * @param random the source of the jitter
     * @param count how many dials the batch holds
     * @param min the shortest spacing between two dials, in ms
     * @param spread how much longer than min a spacing may run, in ms
     * @return one non-decreasing delay per dial, starting at 0, empty for an empty batch
     * @since 0.9.72+
     */
    static long[] pacingDelays(Random random, int count, int min, int spread) {
        long[] rv = new long[Math.max(0, count)];
        long delay = 0;
        for (int i = 1; i < rv.length; i++) {
            delay += min + (spread > 0 ? random.nextInt(spread) : 0);
            rv[i] = delay;
        }
        return rv;
    }

    /**
     * <p>How long to wait before the next announce round, split out of the loop so the
     * cadence can be pinned by test. This is the wake-up interval of the whole loop,
     * not a per-tracker interval - on each wake only the trackers whose own interval
     * has passed are contacted.
     *
     * <p>A seeding torrent sleeps three times as long as a downloading one; a torrent
     * whose announces are failing, that has never announced successfully, or that has no
     * metadata yet wakes at the fast retry rate instead.
     *
     * @param seeding true if the torrent is complete and has announced successfully
     * @param trackerProblems true if the last round reported a tracker problem, with
     *                        {@code consecutiveFails} already counted for this round
     * @param consecutiveFails how many rounds in a row have had problems
     * @param notStarted true if no announce has succeeded and the round counter is
     *                   still below its cap
     * @param hadMeta true if the torrent's metadata is in hand
     * @param jitter 0 to just under 2 minutes, added to the two long cadences so the
     *               router's torrents do not all wake on the same second
     * @return the wait in millis, at least {@link #INITIAL_SLEEP}
     * @since 0.9.72+
     */
    static int nextRoundDelay(boolean seeding, boolean trackerProblems, int consecutiveFails,
                              boolean notStarted, boolean hadMeta, int jitter) {
        if (seeding) {return 3 * SLEEP * 60 * 1000 + jitter;}
        if (trackerProblems && consecutiveFails < MAX_CONSEC_FAILS) {return INITIAL_SLEEP;}
        if (notStarted) {return INITIAL_SLEEP;}
        if (!hadMeta) {return INITIAL_SLEEP;}
        // a while, when we wake up we contact only the trackers whose intervals have passed
        return SLEEP * 60 * 1000 + jitter;
    }

    /**
     * <p>Which cadence produced a round delay, in words. The delay itself is jittered, so
     * two rounds of the same cadence rarely print the same number - the cadence is the
     * part that only changes when something worth reporting has happened. The three
     * ranges do not overlap: the retry cadence carries no jitter, the steady one tops
     * out at {@link #SLEEP} plus under two minutes, and the seeding one starts at three
     * times {@link #SLEEP}.
     *
     * @param delay the wait from {@link #nextRoundDelay}, in millis
     * @return the words the requeue line shows after {@code Cadence: }
     * @since 0.9.72+
     */
    static String roundCadence(int delay) {
        if (delay == INITIAL_SLEEP) {return "retry after failures";}
        if (delay >= 3 * SLEEP * 60 * 1000) {return "seeding";}
        return "steady";
    }

    /**
     * <p>How many of the candidates to dial at all. A tracker reply can name hundreds of
     * peers; dialing them all would start hundreds of threads that each find the
     * torrent full.
     *
     * @param candidates how many peers are available to dial
     * @param freeSlots how many more outbound connections the torrent can take
     * @return the number of dials to start, never negative
     * @since 0.9.72+
     */
    static int pacedDialCount(int candidates, int freeSlots) {
        return Math.max(0, Math.min(candidates, freeSlots));
    }

    /**
     * <p>How many peers one discovery round asks a tracker or the DHT for. A torrent that
     * cannot use another peer asks for a single spare, and the DHT fetch reads that one
     * back as "non-seeds only", so the small value has to stay small rather than
     * becoming the torrent's cap. When peers are wanted the cap is the torrent's own,
     * not the global 300: the addresses beyond it are parsed into peer ids, each with a
     * blocking destination lookup behind it, and are never usable.
     *
     * @param needPeers whether the torrent will actually use another peer
     * @param listWant how many peers the torrent's own connection cap allows, from
     *                 {@link PeerCoordinator#peerListWant()}
     * @return the peer count to request, at least one
     * @since 0.9.72+
     */
    static int peerListWant(boolean needPeers, int listWant) {
        return needPeers ? Math.max(1, listWant) : 1;
    }

    /**
     * <p>Try to connect to the given peers, spreading the connection attempts over time.
     * The peers are shuffled first so no single peer is always first; the passed
     * collection is not modified.
     *
     * <p>The spread is handed to each peer's own connection thread rather than slept
     * here: this runs on a worker of the shared announce pool, and a 2-8 s sleep per
     * peer held that worker for up to a minute and a half per batch, putting every
     * other torrent's announce and DHT fetch behind our connect pacing.
     *
     * @param peers the peers to try to connect to
     * @since 0.9.71+
     */
    private void tryAddPeers(Collection<Peer> peers) {
        if (peers.isEmpty()) {
            return;
        }
        for (Peer peer : peers) {
            coordinator.recordSwarmPeer(peer);
        }
        List<Peer> ordered = new ArrayList<>(peers);
        Random r = _util.getContext().random();
        if (ordered.size() > 1) {
            Collections.shuffle(ordered, r);
        }
        int dials = pacedDialCount(ordered.size(), coordinator.freeOutboundSlots());
        long[] delays = pacingDelays(r, dials, DELAY_MIN, DELAY_RAND);
        for (int i = 0; i < dials; i++) {
            coordinator.addPeer(ordered.get(i), delays[i]);
        }
    }

    /**
     * <p>Creates a thread for each tracker in parallel if tunnel is still open.
     *
     * @since 0.9.1
     */
    private void unannounce() {
        DHT dht = _util.getDHTForTorrent(snark.getInfoHash()); // Local DHT tracker unannounce
        if (dht != null) {
            dht.unannounce(snark.getInfoHash());
        }
        // Over budget? Give every dest one slot (its primary tracker) instead
        // of letting the dispatch window starve the tail randomly
        boolean primaryOnly = _unannouncers.getQueue().size() >= UNANNOUNCE_PRIMARY_THRESHOLD;
        // Two passes: the latch must count every submitted unannouncer, so
        // awaitUnannounces() waits for the last one, not the first
        List<TCTracker> toAnnounce = new ArrayList<>(trackers.size());
        for (TCTracker tr : primaryTrackers()) {
            if (_util.connected() && tr.started && (!tr.stop) && tr.trackerProblems == null) {
                if (primaryOnly && !toAnnounce.isEmpty()) {
                    tr.reset();
                    continue;
                }
                toAnnounce.add(tr);
            } else {
                tr.reset();
            }
        }
        CountDownLatch latch = new CountDownLatch(toAnnounce.size());
        _unannounceLatch = latch;
        for (TCTracker tr : toAnnounce) {
            try {
                _unannouncers.execute(new Unannouncer(tr, latch));
            } catch (RejectedExecutionException ree) {
                latch.countDown();
                tr.reset();
            } catch (OutOfMemoryError oom) {
                latch.countDown();
                tr.reset();
            } // queue full or out of threads, ignore
        }
    }

    /**
     * <p>Send "stopped" to a single tracker.
     *
     * @since 0.9.1
     */
    private class Unannouncer implements Runnable {
        /** <p>The tracker being unannounced. */
        private final TCTracker tr;
        /** <p>Counted down when the unannounce finishes. */
        private final CountDownLatch latch;

        /**
         * <p>Prepares to unannounce from one tracker.
         *
         * @param tr the tracker to unannounce from
         * @param latch counted down when done
         */
        public Unannouncer(TCTracker tr, CountDownLatch latch) {
            this.tr = tr;
            this.latch = latch;
        }

        public void run() {
            try {
                if (_log.shouldDebug()) {
                    _log.debug("Unannouncing to the tracker -> Infohash: " + shortInfoHash
                               + " * Tracker: " + SnarkLogFormatter.host(tr.host));
                }
                long uploaded = coordinator.getUploaded();
                long downloaded = coordinator.getDownloaded();
                long len = snark.getTotalLength();
                if (len > 0 && downloaded > len) {
                    downloaded = len;
                }
                long left = coordinator.getLeft();
                try {
                    // Don't try to restart I2CP connection just to say goodbye
                    if (_util.connected()) {
                        if (tr.started && (!tr.stop) && tr.trackerProblems == null) {
                            doRequest(
                                    tr, uploaded, downloaded, left, UDPTrackerClient.EVENT_STOPPED);
                        }
                    }
                } catch (Throwable t) {
                    /* ignored */
                }
                tr.reset();
            } finally {
                latch.countDown();
            }
        }
    }

    /**
     * <p>Announce - blocking, dispatches to HTTP or UDP by tracker type.
     *
     * <p>Note: IOException message text gets displayed in the UI
     *
     * @param tr the tracker to announce to, its isUDP flag picks the transport
     * @param uploaded bytes uploaded by this client
     * @param downloaded bytes downloaded by this client
     * @param left bytes remaining to download, -1 in magnet mode
     * @param event the BEP-3 announce event, e.g. started, completed or stopped
     * @return null if _fastUnannounce &amp;&amp; event == STOPPED
     * @throws IOException if the HTTP announce fails, the message shows in the UI
     * @throws Throwable if the UDP announce fails
     * @since 0.9.71+
     */
    private TrackerInfo doRequest(
            TCTracker tr, long uploaded, long downloaded, long left, int event)
            throws IOException, Throwable {
        if (tr.isUDP) {
            return doRequestUDP(tr, uploaded, downloaded, left, event);
        }
        return doRequestHTTP(tr, infoHash, peerID, uploaded, downloaded, left, event);
    }

    /**
     * <p>Scrape for swarm composition from a tracker, BEP 15 (UDP) or BEP 48 (HTTP).
     *
     * @param tr the tracker record, whose isUDP flag selects the BEP 15 or BEP 48 path
     * @return the scrape result, or null on failure
     * @throws IOException on HTTP scrape failure
     */
    private TrackerInfo doScrape(TCTracker tr) throws IOException {
        if (tr.isUDP) {
            UDPTrackerClient udptc = _util.getUDPTrackerClient(snark.getInfoHash());
            if (udptc == null) {
                return null;
            }
            UDPTrackerClient.TrackerResponse fetched =
                    udptc.scrape(snark.getInfoHash(), 15 * 1000, tr.host, tr.port);
            if (fetched == null || fetched.getFailureReason() != null) {
                return null;
            }
            return new TrackerInfo(
                    fetched.getPeers(),
                    0,
                    fetched.getSeedCount(),
                    fetched.getLeechCount(),
                    0,
                    null,
                    snark.getID(),
                    snark.getInfoHash(),
                    snark.getMetaInfo(),
                    _util);
        }
        return doScrapeHTTP(tr, infoHash);
    }

    /**
     * <p>Scrape for swarm composition from an HTTP tracker, BEP 48: the last path segment of the
     * announce URL is replaced with "scrape" and any query string is dropped.
     *
     * @param tr the tracker record, supplying the announce URL and the host name
     * @param infoHash the hex info hash
     * @return the scrape result, or null on failure
     * @throws IOException on fetch or parse failure
     */
    private TrackerInfo doScrapeHTTP(TCTracker tr, String infoHash) throws IOException {
        String url = scrapeURL(tr.announce) + "?info_hash=" + infoHash;
        if (_log.shouldDebug()) {
            // The URL carries the full info hash, so log the tracker and the
            // eight-character hash, not the request line.
            _log.debug("Scrape starting -> Tracker: " + SnarkLogFormatter.host(tr.host)
                       + " * Infohash: " + shortInfoHash);
        }
        // Single-torrent scrapes are ~60 bytes, but trackers may return the full files dict
        // (about 40 bytes per torrent), so allow up to 128K; only very large trackers exceed it
        byte[] fetched = _util.get(url, true, 1, 256, 128 * 1024, snark.getInfoHash());
        if (fetched == null || fetched.length == 0) {
            throw new IOException(ERROR_NO_RESPONSE + tr.host);
        }
        // The HTML check only works if we didn't exceed the maxium fetch size specified in get(),
        // otherwise we already threw an IOE.
        if (fetched[0] == '<') {
            throw new IOException(ERROR_GOT_HTML + " from " + tr.host);
        }
        BDecoder bd = new BDecoder(new ByteArrayInputStream(fetched), fetched.length);
        Map<String, BEValue> files;
        try {
            files = bd.bdecodeMap().getMap();
        } catch (IOException ioe) {
            throw ioe;
        } catch (Throwable t) {
            throw new IOException(t);
        }
        BEValue fv = files.get("files"); // BEP 48
        if (fv == null) {
            fv = files.get("peers"); // some trackers (opentracker) use this
        }
        if (fv == null) {
            throw new IOException("No files in response from " + tr.host);
        }
        int complete = 0;
        int incomplete = 0;
        int downloaders = 0;
        byte[] ih = snark.getInfoHash();
        for (Map.Entry<String, BEValue> e : fv.getMap().entrySet()) {
            if (!isMyHash(e.getKey(), ih)) {
                continue;
            }
            Map<String, BEValue> stats = e.getValue().getMap();
            BEValue cv = stats.get("complete");
            if (cv != null) {
                complete = cv.getInt();
            }
            BEValue iv = stats.get("incomplete");
            if (iv != null) {
                incomplete = iv.getInt();
            }
            BEValue dv = stats.get("downloaders");
            if (dv != null) {
                downloaders = dv.getInt();
            }
            break;
        }
        if (_log.shouldInfo()) {
            _log.info("Scrape response from " + SnarkLogFormatter.host(tr.host)
                    + " -> Swarm reported"
                    + "\n* Seeds: " + complete
                    + " * Leeches: " + incomplete
                    + " * Partial seeds: " + Math.max(0, incomplete - downloaders));
        }
        return new TrackerInfo(
                Collections.emptySet(),
                0,
                complete,
                incomplete,
                downloaders,
                null,
                snark.getID(),
                ih,
                snark.getMetaInfo(),
                _util);
    }

    /**
     * <p>Build the BEP 48 scrape URL from the announce URL: drop any query string and replace the
     * last path segment with "scrape". A trailing slash is stripped first, so the last non-empty
     * segment is replaced.
     *
     * @param announce the announce URL
     * @return the scrape URL
     */
    static String scrapeURL(String announce) {
        String base = announce;
        int q = base.indexOf('?');
        if (q >= 0) {
            base = base.substring(0, q);
        }
        while (base.endsWith("/")) {
            base = base.substring(0, base.length() - 1);
        }
        int schemeEnd = base.indexOf("://");
        int slash = base.lastIndexOf('/');
        if (slash >= 0 && (schemeEnd < 0 || slash > schemeEnd + 2)) {
            return base.substring(0, slash + 1) + SCRAPE;
        }
        return base + '/' + SCRAPE;
    }

    /**
     * <p>Whether the key was already in the dictionary.
     *
     * @param key a bencoded dictionary key
     * @param ih the torrent's info hash
     * @return whether the key is the info hash, byte for byte
     */
    private static boolean isMyHash(String key, byte[] ih) {
        if (key.length() != ih.length) {
            return false;
        }
        byte[] kb = key.getBytes(StandardCharsets.UTF_8);
        for (int i = 0; i < ih.length; i++) {
            if (kb[i] != ih[i]) {
                return false;
            }
        }
        return true;
    }

    /**
     * <p>HTTP - blocking.
     *
     * <p>Note: IOException message text gets displayed in the UI
     *
     * @param tr the tracker to announce to, its announce URL gets the query parameters
     * @param infoHash the hex info hash of the torrent, sent as the info_hash parameter
     * @param peerID our peer id, sent as the peer_id parameter
     * @param uploaded bytes uploaded by this client
     * @param downloaded bytes downloaded by this client
     * @param left bytes remaining to download, -1 in magnet mode
     * @param event the BEP-3 announce event, e.g. started, completed or stopped
     * @return the tracker's parsed announce response, never null
     * @throws IOException if the tracker is unreachable, returned HTML, or reported a failure
     * @throws Throwable if the bencoded response cannot be parsed
     */
    private TrackerInfo doRequestHTTP(
            TCTracker tr,
            String infoHash,
            String peerID,
            long uploaded,
            long downloaded,
            long left,
            int event)
            throws IOException, Throwable {
        StringBuilder buf = new StringBuilder(512);
        buf.append(tr.announce);
        if (tr.announce.contains("?")) {
            buf.append('&');
        } else {
            buf.append('?');
        }
        buf.append("info_hash=")
                .append(infoHash)
                .append("&peer_id=")
                .append(peerID)
                .append("&port=")
                .append(port)
                .append("&ip=")
                .append(_util.getOurIPString(snark.getInfoHash()))
                .append(".i2p")
                .append("&uploaded=")
                .append(uploaded)
                .append("&downloaded=")
                .append(downloaded)
                .append("&left=");
        // -1 for magnet.
        // The spec implies that "left" is required, and postman does indeed require it,
        // so we send left=1.
        // We will send another announce once we have the metainfo.
        if (left >= 0) {
            buf.append(left);
        } else {
            buf.append('1');
        }
        buf.append("&compact=1"); // NOTE: opentracker will return 400 for &compact alone
        if (event != UDPTrackerClient.EVENT_NONE) {
            buf.append("&event=").append(eventToString(event));
        }
        buf.append("&numwant=");
        boolean small = smallAnnounce(left, event);
        if (small) {
            buf.append('0');
        } else {
            buf.append(coordinator.peerListWant());
        }
        String s = buf.toString();
        if (_log.shouldDebug()) {
            // The URL carries the full info hash and our peer id, so log the
            // tracker and the six-character hash, not the request line.
            _log.debug("Announce starting -> Tracker: " + tr.host + " * Infohash: " + shortInfoHash);
        }

        tr.lastRequestTime = System.currentTimeMillis();
        // Don't wait for a response to stopped when shutting down
        boolean fast = _fastUnannounce && event == UDPTrackerClient.EVENT_STOPPED;
        // Retry each announce up to 3 times total; EepGet waits 5-65s between attempts and
        // also retries HTTP 504 gateway timeouts, so transient proxy failures are tolerated
        byte[] fetched =
                _util.get(
                        s,
                        true,
                        fast ? -1 : 2,
                        small ? 128 : 1024,
                        small ? 1024 : 32 * 1024,
                        snark.getInfoHash());
        if (fetched == null) {
            throw new IOException(ERROR_NO_RESPONSE + tr.host);
        }
        if (fetched.length == 0) {
            throw new IOException("No data from " + tr.host);
        }
        tr.lastResponseTime = System.currentTimeMillis();
        // The HTML check only works if we didn't exceed the maxium fetch size specified in get(),
        // otherwise we already threw an IOE.
        if (fetched[0] == '<') {
            throw new IOException(ERROR_GOT_HTML + " from " + tr.host);
        }

        InputStream in = new ByteArrayInputStream(fetched);
        TrackerInfo info =
                new TrackerInfo(in, snark.getID(), snark.getInfoHash(), snark.getMetaInfo(), _util);
        if (_log.shouldInfo()) {
            _log.info("Announce to " + SnarkLogFormatter.host(tr.host)
                      + (info.getFailureReason() != null ? " refused" : " accepted")
                      + info.logForm());
        }

        String failure = info.getFailureReason();
        if (failure != null) {
            throw new IOException(tr.host + " response: " + failure);
        }
        updateInterval(tr, info);
        return info;
    }

    /**
     * <p>UDP - blocking.
     *
     * @param tr the tracker to announce to over BEP 15
     * @param uploaded bytes uploaded by this client
     * @param downloaded bytes downloaded by this client
     * @param left bytes remaining to download, -1 in magnet mode
     * @param event the BEP-3 announce event, e.g. started, completed or stopped
     * @return null if _fastUnannounce &amp;&amp; event == STOPPED
     * @throws IOException if the UDP tracker client is unavailable or the exchange fails
     * @since 0.9.54
     */
    private TrackerInfo doRequestUDP(
            TCTracker tr, long uploaded, long downloaded, long left, int event)
            throws IOException {
        UDPTrackerClient udptc = _util.getUDPTrackerClient(snark.getInfoHash());
        if (udptc == null) {
            throw new IOException("No UDP tracker client available");
        }
        if (_log.shouldInfo()) {
            _log.info("Sending UDP tracker announce");
        }
        // BEP 15 has no paused event; partial seeds announce normally over UDP
        if (event == UDPTrackerClient.EVENT_PAUSED) {
            event = UDPTrackerClient.EVENT_NONE;
        }
        tr.lastRequestTime = System.currentTimeMillis();
        // Don't wait for a response to stopped when shutting down
        boolean fast = _fastUnannounce && event == UDPTrackerClient.EVENT_STOPPED;
        long maxWait = fast ? 5 * 1000 : 60 * 1000;
        boolean small = smallAnnounce(left, event);
        int numWant = small ? 0 : _util.getMaxConnections();
        UDPTrackerClient.TrackerResponse fetched =
                udptc.announce(
                        snark.getInfoHash(),
                        snark.getID(),
                        numWant,
                        maxWait,
                        tr.host,
                        tr.port,
                        downloaded,
                        left,
                        uploaded,
                        event,
                        fast);
        if (fast) {
            return null;
        }
        if (fetched == null) {
            throw new IOException("UDP announce error to: " + tr.host);
        }
        tr.lastResponseTime = System.currentTimeMillis();
        TrackerInfo info =
                new TrackerInfo(
                        fetched.getPeers(),
                        fetched.getInterval(),
                        fetched.getSeedCount(),
                        fetched.getLeechCount(),
                        0,
                        fetched.getFailureReason(),
                        snark.getID(),
                        snark.getInfoHash(),
                        snark.getMetaInfo(),
                        _util);
        if (_log.shouldInfo()) {
            _log.info("UDP announce to " + SnarkLogFormatter.host(tr.host)
                      + (info.getFailureReason() != null ? " refused" : " accepted")
                      + info.logForm());
        }
        String failure = info.getFailureReason();
        if (failure != null) {
            throw new IOException(failure);
        }
        updateInterval(tr, info);
        return info;
    }

    /**
     * <p>
     * The announce needs few peers, either the download is complete, we are stopping, or we do not
     * need outbound peers.
     *
     * @param left the bytes left to download, -1 for magnet
     * @param event the announce event
     * @return whether the announce should request few or no peers
     */
    private boolean smallAnnounce(long left, int event) {
        return left == 0 || event == UDPTrackerClient.EVENT_STOPPED || !coordinator.needOutboundPeers();
    }

    /**
     * <p>Clamp the tracker interval to the minimum and record it.
     *
     * @param tr the tracker record whose interval is clamped and recorded
     * @param info the announce response
     */
    private void updateInterval(TCTracker tr, TrackerInfo info) {
        tr.interval = Math.max(MIN_TRACKER_ANNOUNCE_INTERVAL, info.getInterval() * 1000L);
    }

    /**
     * <p>The HTTP announce event name for a UDP-style event code.
     *
     * @param event the UDP event code
     * @return the event name
     */
    private static String eventToString(int event) {
        switch (event) {
            case UDPTrackerClient.EVENT_STARTED:
                return STARTED_EVENT;
            case UDPTrackerClient.EVENT_COMPLETED:
                return COMPLETED_EVENT;
            case UDPTrackerClient.EVENT_STOPPED:
                return STOPPED_EVENT;
            case UDPTrackerClient.EVENT_PAUSED:
                return PAUSED_EVENT;
            default:
                return NO_EVENT;
        }
    }

    /**
     * <p>
     * Very lazy byte[] to URL encoder. Just encodes almost everything, even some "normal" chars. By
     * not encoding about 1/4 of the chars, we make random data like hashes about 16% smaller.
     *
     * <p>RFC1738: 0-9a-zA-Z$-_.+!*'(), Us: 0-9a-zA-Z
     *
     * @param bs the bytes to encode
     * @return the URL-encoded string
     */
    public static String urlencode(byte[] bs) {
        StringBuilder sb = new StringBuilder(bs.length * 3);
        for (int i = 0; i < bs.length; i++) {
            int c = bs[i] & 0xFF;
            if ((c >= '0' && c <= '9') || (c >= 'A' && c <= 'Z') || (c >= 'a' && c <= 'z')) {
                sb.append((char) c);
            } else {
                sb.append('%');
                if (c < 16) {
                    sb.append('0');
                }
                sb.append(Integer.toHexString(c));
            }
        }
        return sb.toString();
    }

    /**
     * <p>Whether the announce URL is an I2P host.
     *
     * @param ann an announce URL, may be null, returns false if null
     * @return true for i2p hosts only
     * @since 0.7.12
     */
    public static boolean isValidAnnounce(String ann) {
        if (ann == null) {
            return false;
        }
        URI url;
        try {
            url = new URI(ann);
        } catch (URISyntaxException use) {
            return false;
        }
        String path = url.getPath();
        if (path == null || !path.startsWith("/")) {
            return false;
        }
        String scheme = url.getScheme();
        if (!("http".equals(scheme) || "udp".equals(scheme))) {
            return false;
        }
        String host = url.getHost();
        return host != null && (host.endsWith(".i2p") || host.equals("i2p"));
    }

    /**
     * <p>This also validates the URL.
     *
     * @param ann an announce URL non-null
     * @return a Hash for i2p hosts only, null otherwise
     * @since 0.9.5
     */
    private Hash getHostHash(String ann) {
        URI url;
        try {
            url = new URI(ann);
        } catch (URISyntaxException use) {
            return null;
        }
        String scheme = url.getScheme();
        if (!("http".equals(scheme) || (_util.udpEnabled() && "udp".equals(scheme)))) {
            return null;
        }
        String host = url.getHost();
        if (host == null) {
            // URI can't handle b64dest or b64dest.i2p if it contains '~'
            // but it doesn't throw an exception, just returns a null host
            if (ann.startsWith("http://") && ann.length() >= 7 + 516 && ann.contains("~")) {
                ann = ann.substring(7);
                int slash = ann.indexOf('/');
                if (slash >= 516) {
                    ann = ann.substring(0, slash);
                    if (ann.endsWith(".i2p")) {
                        ann = ann.substring(0, ann.length() - 4);
                    }
                    return ConvertToHash.getHash(ann);
                }
            }
            return null;
        }
        if (host.endsWith(".i2p")) {
            String path = url.getPath();
            if (path == null || !path.startsWith("/")) {
                return null;
            }
            return ConvertToHash.getHash(host);
        }
        if (host.equals("i2p")) {
            String path = url.getPath();
            if (path == null || path.length() < 517 || !path.startsWith("/")) {
                return null;
            }
            String[] parts = DataHelper.split(path.substring(1), "[/\\?&;]", 2);
            return ConvertToHash.getHash(parts[0]);
        }
        return null;
    }

    /**
     * <p>UDP before HTTP.
     *
     * @since 0.9.67
     */
    private static class URLComparator implements Comparator<String> {
        /** <p>Orders tracker URLs by name. */
        private URLComparator() {}
        public int compare(String l, String r) {
            boolean ul = l.startsWith("udp://");
            boolean ur = r.startsWith("udp://");
            if (ul && !ur) {
                return -1;
            }
            if (ur && !ul) {
                return 1;
            }
            return 0;
        }
    }

    /** <p>One tracker's URL and per-tracker state. */
    private static class TCTracker {
        /** <p>The announce URL for this tracker. */
        final String announce;
        /** <p>The tracker's host name. */
        final String host;
        /** <p>True for the torrent's own announce list. */
        final boolean isPrimary;
        /** <p>True for a UDP tracker. */
        final boolean isUDP;
        /** <p>The UDP tracker's port. */
        final int port;
        /** <p>Seconds between announces, set by the tracker. */
        volatile long interval;
         /** <p>When the last request was sent. */
         volatile long lastRequestTime;
         /** <p>When the last response arrived. */
         volatile long lastResponseTime;
         /** <p>When the next scrape is due. */
         volatile long nextScrapeTime;
        /** <p>The last error message from this tracker. */
        volatile String trackerProblems;
        /** <p>Set to stop announcing to this tracker. */
        volatile boolean stop;
        /** <p>Set once an announce has been sent. */
        volatile boolean started;
        /** <p>Failed registrations with this tracker. */
        volatile int registerFails;
        /** <p>Consecutive failed requests to this tracker. */
        volatile int consecutiveFails;
        /** <p>Peers returned by the last response. */
        volatile int seenPeers;

        /**
         * <p>Create a tracker entry for the announce URL.
         *
         * @param a must be a valid http URL with a path, or a udp URL (path is ignored)
         * @param p true if primary
         */
        public TCTracker(String a, boolean p) {
            announce = a;
            URI url;
            try {
                url = new URI(a);
                isUDP = "udp".equals(url.getScheme());
                host = url.getHost();
                int pt = url.getPort();
                if (pt < 0) {
                    pt = isUDP ? DEFAULT_UDP_TRACKER_PORT : 80;
                }
                port = pt;
            } catch (URISyntaxException use) {
                throw new IllegalArgumentException(use);
            } // shouldn't happen, already validated
            isPrimary = p;
             interval = INITIAL_SLEEP;
             lastResponseTime = 0;
         }

        /**
         * <p>Call before restarting.
         *
         * @since 0.9.1
         */
        public void reset() {
             lastRequestTime = 0;
             lastResponseTime = 0;
             nextScrapeTime = 0;
            trackerProblems = null;
            stop = false;
            started = false;
            registerFails = 0;
            consecutiveFails = 0;
            seenPeers = 0;
        }
    }
}
