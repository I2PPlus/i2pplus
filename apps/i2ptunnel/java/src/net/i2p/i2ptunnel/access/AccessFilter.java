package net.i2p.i2ptunnel.access;

import java.io.BufferedReader;
import java.io.BufferedWriter;
import java.io.File;
import java.io.FileInputStream;
import java.io.IOException;
import java.io.InputStreamReader;
import java.io.OutputStreamWriter;
import java.nio.charset.StandardCharsets;
import java.util.HashMap;
import java.util.Iterator;
import java.util.LinkedHashSet;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import net.i2p.I2PAppContext;
import net.i2p.client.streaming.StatefulConnectionFilter;
import net.i2p.data.Destination;
import net.i2p.data.Hash;
import net.i2p.util.Log;
import net.i2p.util.SecureFileOutputStream;
import net.i2p.util.SimpleTimer2;

/**
 * <p>Incoming connection filter configurable through access list rules.
 * <p>
 * Tracks known destinations (defined in access lists) and unknown destinations
 * (recently attempted connections). Reloads access lists from disk when modified
 * to allow user edits. Writes recorder data to disk at intervals when
 * new threshold breaches occur.
 *
 * @since 0.9.40
 */
class AccessFilter implements StatefulConnectionFilter {

    /** <p>Interval between the expired entry purges. */
    private static final long PURGE_INTERVAL = 1000;
    /** <p>Interval between the writes to disk. */
    private static final long SYNC_INTERVAL = (long) 5 * 1000;
    /** <p>Destinations remembered between the writes. */
    private static final int MAX_STORED_DESTS = 1024;

    /**
     * <p>Tasks the shared disk writer will hold. Every filtered tunnel submits one
     * every SYNC_INTERVAL, and a writer blocked on a bad disk - a hung mount, a
     * full filesystem, an fsync that does not return - never drains them, so an
     * unbounded queue grows by one task per interval per tunnel, each holding its
     * filter and its definition alive, and replays all of them against state that
     * is hours stale when the disk comes back.
     */
    static final int MAX_PENDING_WRITES = 128;

    /**
     * <p>All disk i/o from all instances of this filter
     * happen on this thread (apart from initial load).
     * <p>
     * The queue is bounded, so a stalled writer sheds the work it cannot do
     * instead of accumulating it, and the backlog on shutdown is a number that
     * can be read rather than an unbounded one that is discarded.
     */
    private static final ThreadPoolExecutor DISK_WRITER = new ThreadPoolExecutor(
            1, 1, 0L, TimeUnit.MILLISECONDS,
            new ArrayBlockingQueue<Runnable>(MAX_PENDING_WRITES),
            r -> {
                Thread t = new Thread(r, "AccLogWtr");
                t.setDaemon(true);
                return t;
            });

    static {
        Runtime.getRuntime().addShutdownHook(new Thread("AccLogShut") {
            @Override
            public void run() {
                shutdownDiskWriter();
            }
        });
    }

    /** <p>Stops the timer writing the filter to disk. */
    private static void shutdownDiskWriter() {
        DISK_WRITER.shutdown();
        try {
            if (!DISK_WRITER.awaitTermination(5, TimeUnit.SECONDS)) {
                DISK_WRITER.shutdownNow();
            }
        } catch (InterruptedException e) {
            DISK_WRITER.shutdownNow();
            Thread.currentThread().interrupt();
        }
    }

    /**
     * <p>How many disk tasks are waiting for the shared writer, the backlog a
     * stalled disk leaves behind.
     *
     * @return the queued task count, not counting the one being written
     * @since 0.9.72+
     */
    static int pendingWrites() {
        return DISK_WRITER.getQueue().size();
    }

    /**
     * <p>The shared writer itself, so the ceiling on its queue can be pinned by a
     * test rather than only asserted about the decision that reads it.
     *
     * @return the executor every filter's disk i/o runs on
     * @since 0.9.72+
     */
    static ThreadPoolExecutor diskWriter() {
        return DISK_WRITER;
    }

    /**
     * <p>Whether one more disk pass may be queued behind the tasks already waiting.
     * A stalled writer makes every queued pass stale before it runs - it records
     * and re-reads state that has moved on since the pass was scheduled - so
     * shedding the work is better than holding it: the backlog stays at the
     * ceiling and the next tick tries again.
     *
     * @param queued tasks already waiting on the shared writer
     * @param limit the queue ceiling
     * @return true to queue another pass, false to skip this one and wait for the
     *         next sync interval
     * @since 0.9.72+
     */
    static boolean mayQueueDiskPass(int queued, int limit) {
        return queued < limit;
    }

    /** <p>The definition the filter was built from. */
    private final FilterDefinition definition;
    /** <p>The app context. */
    private final I2PAppContext context;
    /** <p>True while the purge and sync timers run. */
    private final AtomicBoolean timersRunning = new AtomicBoolean();

    /**
     * <p>Per-recorder file read cache; keyed by the persisted breach file and
     * only touched on the single DISK_WRITER thread inside {@link #record},
     * so no locking is required.
     */
    private final Map<File, RecorderFileState> recorderFiles = new HashMap<>();

    /**
     * <p>Trackers for known destinations defined in access lists.
     */
    private final Map<Hash, DestTracker> knownDests = new HashMap<>();
    /**
     * <p>Trackers for unknown destinations not defined in access lists.
     */
    private final Map<Hash, DestTracker> unknownDests = new HashMap<>();

    /**
     * <p>The timer writing the filter to disk, null while the filter is stopped.
     * Package-visible so a test can see that a restart leaves one of each.
     */
    volatile Syncer syncer;
    /**
     * <p>The timer purging the expired entries, held so {@link #stop()} can cancel it
     * rather than leave it to stop itself on its next tick, and null while the
     * filter is stopped.
     *
     * @since 0.9.72+
     */
    volatile Purger purger;

    /**
     * <p>Create a new access filter.
     *
     * @param context the context, used for scheduling and timer purposes
     * @param definition definition of this filter
     * @throws IOException if an I/O error occurs
     */
    AccessFilter(I2PAppContext context, FilterDefinition definition) throws IOException {
        this.context = context;
        this.definition = definition;
        reload();
    }

    /**
     * <p>Starts the filter's background tasks.
     * <p>
     * Initializes the purger and syncer timers to begin tracking connection
     * attempts and periodically saving state to disk.
     *
     * @since 0.9.40
     */
    @Override
    public void start() {
        if (timersRunning.compareAndSet(false, true)) {
            purger = new Purger();
            syncer = new Syncer();
        }
    }

    /**
     * <p>Stops the filter's background tasks.
     * <p>
     * Cancels the purger and syncer timers, so a filter started again has one of
     * each. A purge already in flight when the filter stopped still clears the
     * tracked connections; otherwise they are kept and age out by the purge
     * interval once the filter runs again.
     *
     * @since 0.9.40
     */
    @Override
    public void stop() {
        timersRunning.set(false);
        // Cancel by identity: null the field first, so the syncer's disk task, if
        // one is queued, sees no current syncer and does not reschedule one this
        // filter no longer owns.
        Syncer s = syncer;
        syncer = null;
        if (s != null)
            s.cancel();
        Purger p = purger;
        purger = null;
        if (p != null)
            p.cancel();
    }

    /**
     * <p>Determines if a connection to the given destination should be allowed.
     * <p>
     * Checks the destination against known and unknown destination trackers.
     * If the destination has exceeded its threshold for the current time window,
     * the connection is denied. Unknown destinations start with the default threshold.
     *
     * @param d the destination to check
     * @return true if the connection should be allowed, false if denied
     * @since 0.9.40
     */
    @Override
    public boolean allowDestination(Destination d) {
        Hash hash = d.getHash();
        long now = context.clock().now();
        DestTracker tracker;
        synchronized(knownDests) {
            tracker = knownDests.get(hash);
        }
        if (tracker == null) {
            synchronized(unknownDests) {
                tracker = unknownDests.get(hash);
                if (tracker == null) {
                    tracker = new DestTracker(hash, definition.getDefaultThreshold(),
                                              definition.getMaxRecorderConnections());
                    if (unknownDests.size() >= MAX_STORED_DESTS) {
                        Iterator<Map.Entry<Hash, DestTracker>> iter = unknownDests.entrySet().iterator();
                        if (iter.hasNext()) {
                            iter.next();
                            iter.remove();
                        }
                    }
                    unknownDests.put(hash, tracker);
                }
            }
        }

        return !tracker.recordAccess(now);
    }

    /**
     * <p>Re-reads the filter definitions from disk.
     *
     * @throws IOException if the definitions cannot be read
     */
    private void reload() throws IOException {
        Map<Hash, DestTracker> tmp = new HashMap<>();
        // A recorder rule is tested only over the destinations no access-list
        // element names - the loop in checkRecorders() walks unknownDests. A
        // destination named by a file or explicit element lands in knownDests and
        // is judged by the rule that names it and nothing else, so its tracker
        // keeps exactly what that rule asks for. Widening these to the definition's
        // widest recorder costs a ring per list entry for a list no recorder ever
        // reads: a 60,000-entry deny file beside a 1000/60 recorder allocates some
        // 480 MB of rings while the filter is being built.
        for (FilterDefinitionElement element : definition.getElements()) {
            element.update(tmp, 0);
        }

        synchronized(knownDests) {
            knownDests.keySet().retainAll(tmp.keySet());
            for (Map.Entry<Hash, DestTracker> e : tmp.entrySet()) {
                Hash newHash = e.getKey();
                DestTracker existing = knownDests.get(newHash);
                if (existing == null) {
                    knownDests.put(newHash, e.getValue());
                } else if (!existing.getThreshold().equals(e.getValue().getThreshold())) {
                    // The rule for this destination changed (e.g. 15/5 explicit
                    // -> deny). The threshold is final in DestTracker, so keep
                    // the old tracker means the edit never takes effect.
                    knownDests.put(newHash, e.getValue());
                }
            }
        }

    }

    /**
     * <p>One disk cycle: write what has been recorded, then re-read the access lists.
     * <p>
     * The two halves are kept apart on purpose. A recorder that cannot be read or
     * written — a read-only directory, a full disk, a file another process holds —
     * says nothing about the deny and throttle lists, which are the ones the
     * operator edits; with both calls in one try, one persistently bad recorder
     * meant those lists were never re-read again for the life of the tunnel.
     *
     * @since 0.9.72+
     */
    void syncCycle() {
        Log log = context.logManager().getLog(AccessFilter.class);
        try {
            record();
        } catch (IOException bad) {
            log.throttled(Log.CRIT, "access-filter-record",
                          "Recording the tunnel filter's access list failed -> The deny and throttle lists are still re-read" +
                          "\n* Error: " + bad);
        }
        try {
            reload();
        } catch (IOException bad) {
            log.throttled(Log.CRIT, "access-filter-reload",
                          "Reloading the tunnel filter's access lists failed -> The lists in force stay in force" +
                          "\n* Error: " + bad);
        }
    }

    /**
     * <p>Writes the recorded connections to disk.
     *
     * @throws IOException if the records cannot be written
     */
    private void record() throws IOException {
        final long now = context.clock().now();
        for (Recorder recorder : definition.getRecorders()) {
            Threshold threshold = recorder.getThreshold();
            File file = recorder.getFile();
            RecorderFileState cached = recorderFiles.get(file);
            Set<String> breached;
            if (recorderFileUnchanged(cached, file)) {
                // File is unchanged since we last read it — reuse the cached
                // breached set instead of re-opening the file every 5s.
                breached = cached.breached;
            } else {
                RecorderFileState fresh = readRecorderFile(file);
                recorderFiles.put(file, fresh);
                breached = fresh.breached;
            }

            // If the file already exists, the cached set already holds
            // previously breached b32s (from disk or an earlier cycle).
            boolean newBreaches = false;
            synchronized(unknownDests) {
                for (DestTracker tracker : unknownDests.values()) {
                    if (!tracker.isBreached(threshold, now))
                        continue;
                    newBreaches |= breached.add(tracker.getHash().toBase32());
                }
            }

            if (breached.isEmpty() || !newBreaches)
                continue;

            try (BufferedWriter writer = new BufferedWriter(
                    new OutputStreamWriter(
                        new SecureFileOutputStream(file), StandardCharsets.UTF_8))) {
                for (String b32 : breached) {
                    writer.write(b32);
                    writer.newLine();
                }
            }
            // The file now reflects the merged set; update the cache signature
            // so the next cycle does not re-read what we just wrote.
            recorderFiles.put(file, new RecorderFileState(true, file.lastModified(), file.length(), breached));
        }
    }

    /**
     * <p>Read the persisted breached-b32 set for a recorder file, capturing its
     * {@code (lastModified, length)} signature at read time.
     * <p>
     * The set is the plain set of lines in the file (raw b32 strings); no
     * parsing is done, matching the historic reader. A missing or non-file
     * yields an empty set with {@code valid == false} so a later appearance
     * of the file is detected as a change.
     *
     * @param file the breach recorder file
     * @return the read set plus its signature
     * @throws IOException on an error reading the file
     * @since 0.9.71+
     */
    static RecorderFileState readRecorderFile(File file) throws IOException {
        if (!(file.exists() && file.isFile()))
            return new RecorderFileState(false, 0, 0, new LinkedHashSet<>());
        Set<String> breached = new LinkedHashSet<>();
        try (BufferedReader reader = new BufferedReader(new InputStreamReader(new FileInputStream(file), StandardCharsets.UTF_8))) {
            String b32;
            while((b32 = reader.readLine()) != null) {
                breached.add(b32);
            }
        }
        return new RecorderFileState(true, file.lastModified(), file.length(), breached);
    }

    /**
     * <p>Whether a recorder file's on-disk signature still matches the one
     * captured when {@code cached} was read, i.e. whether the cached breached
     * set can be reused without opening the file again.
     * <p>
     * The recorder file is almost always written only by this filter, so on
     * the 5-second sync cycle the file is unchanged and the set is reused.
     * External edits (recreating the file) change the signature and force a
     * re-read, so user changes are still picked up. Misses on a missing file
     * are reported as unchanged so an absent file does not re-read either.
     *
     * @param cached the previous {@link RecorderFileState}, or null on first use
     * @param file the breach recorder file
     * @return true if {@code cached.breached} is still current
     * @since 0.9.71+
     */
    static boolean recorderFileUnchanged(RecorderFileState cached, File file) {
        if (file.exists() && file.isFile()) {
            return cached != null && cached.valid &&
                   cached.modified == file.lastModified() &&
                   cached.length == file.length();
        }
        return cached != null && !cached.valid;
    }

    /**
     * <p>Parsed recorder file plus the {@code (lastModified, length)} signature
     * it was read under.
     *
     * @since 0.9.71+
     */
    static final class RecorderFileState {
        /** <p>Whether the file was a real file when the state was captured. */
        final boolean valid;
        /** <p>The file's lastModified() in milliseconds since the epoch, or 0 if not valid. */
        final long modified;
        /** <p>The file's length in bytes, or 0 if not valid. */
        final long length;
        /** <p>The recorded destination base32 strings, one per line, empty if not valid. */
        final Set<String> breached;

        /**
         * <p>Captures the recorder file's content and the on-disk signature it was
         * read or written under.
         *
         * @param valid true if the file was a real file when read
         * @param modified the file's lastModified() value
         * @param length the file's length() value
         * @param breached the parsed b32 set
         * @since 0.9.71+
         */
        RecorderFileState(boolean valid, long modified, long length, Set<String> breached) {
            this.valid = valid;
            this.modified = modified;
            this.length = length;
            this.breached = breached;
        }
    }

    /** <p>Drops the expired entries from the filter. */
    private void purge() {
        long olderThan = context.clock().now() - (long) definition.getPurgeSeconds() * 1000;

        synchronized(knownDests) {
            for (DestTracker tracker : knownDests.values()) {
                tracker.purge(olderThan);
            }
        }

        synchronized(unknownDests) {
            for (Iterator<Map.Entry<Hash,DestTracker>> iter = unknownDests.entrySet().iterator();
                    iter.hasNext();) {
                Map.Entry<Hash,DestTracker> entry = iter.next();
                if (entry.getValue().purge(olderThan))
                    iter.remove();
            }
        }
    }

    /** <p>Timer purging the expired entries. */
    class Purger extends SimpleTimer2.TimedEvent {
        /** <p>Builds the purge timer. */
        Purger() {
            super(context.simpleTimer2(), PURGE_INTERVAL);
        }

        /**
         * <p>Called by the timer when the purge interval has elapsed.
         * Removes old connection records and clears all data if stopped.
         * <p>
         * Only reschedules the purger this filter still owns: if stop() and start()
         * replaced it while this tick was queued, rescheduling the new one from here
         * leaves two purge timers running for the life of the tunnel.
         *
         * @since 0.9.40
         */
        @Override
        public void timeReached() {
            if (!timersRunning.get()) {
                synchronized(knownDests) {
                    knownDests.clear();
                }
                synchronized(unknownDests) {
                    unknownDests.clear();
                }
                return;
            }
            final Purger self = this;
            purge();
            Purger current = AccessFilter.this.purger;
            if (current == self)
                current.schedule(PURGE_INTERVAL);
        }
    }

    /** <p>Timer writing the filter to disk. */
    class Syncer extends SimpleTimer2.TimedEvent {
        /** <p>Builds the sync timer. */
        Syncer() {
            super(context.simpleTimer2(), SYNC_INTERVAL);
        }

        /**
         * <p>Called by the timer when the sync interval has elapsed.
         * Saves recorder data and reloads access lists from disk.
         * <p>
         * A tick is skipped, not queued, while the shared writer is at its queue
         * ceiling: the pass would record and re-read state that has moved on
         * anyway, and queueing it would keep the backlog growing for as long as
         * the disk stays blocked.
         *
         * @since 0.9.40
         */
        @Override
        public void timeReached() {
            if (!timersRunning.get())
                return;
            // Capture THIS syncer: if stop()/start() replaces it while the
            // disk task is queued, rescheduling the *current* syncer from the
            // old task's finally would double-schedule it.
            final Syncer self = this;
            if (!mayQueueDiskPass(pendingWrites(), MAX_PENDING_WRITES)) {
                reportStalledWriter(self);
                return;
            }
            try {
                DISK_WRITER.submit(new Runnable() {
                    @Override
                    public void run() {
                        try {
                            syncCycle();
                        } finally {
                            // always reschedule, even on I/O error, so reloads don't stop permanently
                            Syncer current = AccessFilter.this.syncer;
                            if (current == self && current != null)
                                current.schedule(SYNC_INTERVAL);
                        }
                    }
                });
            } catch (RejectedExecutionException ree) {
                // the queue filled between the check and the submit
                reportStalledWriter(self);
            }
         }

        /**
         * <p>The shared writer is behind: say so, throttled rather than once per
         * interval from every filtered tunnel, and try again next interval.
         *
         * @param self the syncer that was turned down
         * @since 0.9.72+
         */
        private void reportStalledWriter(Syncer self) {
            Log log = context.logManager().getLog(AccessFilter.class);
            log.throttled(Log.CRIT, "access-filter-sync",
                          "Syncing the tunnel filter's access list -> Write queue full" +
                          " * Pending: " + pendingWrites() + " of " + MAX_PENDING_WRITES);
            if (timersRunning.get() && AccessFilter.this.syncer == self)
                self.schedule(SYNC_INTERVAL);
        }
    }
}
