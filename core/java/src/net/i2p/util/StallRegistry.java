package net.i2p.util;

import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

import net.i2p.data.Hash;

/**
 * <p>Records which streaming paths stalled, so the router can prefer a different
 * outbound tunnel when sending along one of them again.
 * <p>The signal lives in core because the two layers that need it cannot see
 * each other: {@code apps/streaming} is compiled against core and
 * ministreaming only, so it cannot reference a router class, and the router
 * cannot reach into a streaming connection. Core is the one place both already
 * depend on, so the channel is this small static registry.
 * <p>Keyed by the <b>pair</b> - the local destination that was sending and the
 * destination it was sending to. The remote half on its own is shared by every
 * client on the router, so a remote-only key makes one client's bad path every
 * client's: measured on a live router, one destination was marked 304 times a
 * minute by connects giving up on an unacknowledged SYN, and every local
 * destination sending to it - nine server tunnels and the HTTP proxy - moved off
 * a healthy established tunnel on the strength of a stall a different client saw.
 * <p>Both sides can name their half, contrary to the earlier note here:
 * {@code I2PSession.getMyDestination()} gives the streaming layer its local
 * destination, and the router's send job holds the source destination of the
 * message it is choosing a tunnel for. A stalled path is a property of the path,
 * and the pair is the smallest key that describes one.
 * <p>Deliberately tunnel-agnostic: the registry records that a path stalled and
 * when; the router decides what to do, because tunnel selection is a router
 * concern.
 * <p>This is a hint, never a veto. A destination whose every tunnel is inside
 * its cooldown must still be sent to, so the registry only answers "was this
 * marked" and the caller is responsible for falling back.
 * <p>Marks are written at most once per path per {@link
 * #DEFAULT_MARK_WINDOW_MS}. One page fetch opens a dozen streams, so an undamped
 * write rate keeps the mark fresh for as long as any stream is stalling and every
 * pair to that destination rotates on every cache miss.
 * <p>Each mark carries the lifetime its writer's evidence supports - see
 * {@link #markStalled(Hash, Hash, long, long, long)}. The reader's cooldown is a
 * ceiling on that, never a floor.
 * <p>The registry also keeps the <b>reporting</b> ladder for a path - see {@link
 * #takeReport(Hash, Hash, long, long, long)} - so a path that stalls a hundred
 * times an hour is reported a handful of times, with the count of what was
 * collapsed carried on the row that is written. Reporting state is kept apart from
 * the marks on purpose: taking a report slot must never look like a stall to the
 * tunnel selector.
 *
 * @since 0.9.71+
 */
public class StallRegistry {

    /**
     * <p>Upper bound on tracked paths. Entries are tiny, but the key space is
     * every local destination this router has times every destination it streams
     * to, so the map is capped and pruned rather than allowed to grow with that
     * product.
     */
    private static final int MAX_ENTRIES = 4096;

    /**
     * <p>Marks older than this are dropped on the next prune. Must exceed the
     * longest cooldown a caller may ask about, or a mark still in effect would
     * be collected.
     */
    private static final long PRUNE_AGE_MS = 30 * 60 * 1000L;

    /** <p>Last stall time for each (local, remote) path */
    private static final Map<Path, Mark> _stalls = new ConcurrentHashMap<>(256, 0.9f, 16);

    /**
     * <p>When each path was last reported and how long until the next report, kept
     * apart from {@link #_stalls} because a report is not a routing signal - taking a
     * slot must not mark a path or move a mark.
     */
    private static final Map<Path, Report> _reports = new ConcurrentHashMap<>(256, 0.9f, 16);

    /**
     * <p>How long one mark stands on its own, before another stall to the same
     * path is allowed to move it forward.
     * <p>The mark is path-level and a browser fetches one site over a dozen
     * streams, so a path whose streams are bad is marked once per stalled stream:
     * a live router wrote 332 marks a minute and the router rotated 122 times a minute,
     * each pair moving off its tunnel at the once-per-5s rate the mark made possible.
     * A mark written inside this window is counted as suppressed and the original
     * timestamp is kept, so the mark ages out on the schedule the first stall set and
     * one bad path cannot hold every stream to it in a permanent rotation.
     * <p>Thirty seconds is well above the 5s a pair is left on the tunnel it was moved
     * onto, and well below the 90s a stalled stream takes to give up on a path, so a
     * stall that is genuinely still there re-marks and rotates again.
     */
    public static final long DEFAULT_MARK_WINDOW_MS = 30 * 1000L;

    /**
     * <p>How long a path may keep stalling before its second report is written.
     * <p>A stalled path is one problem reported once per stalled stream, not one per
     * stream: measured on a live router over 11h28m, 36,911 stall rows named 36,911
     * different streams and only about 90 destinations - each of those destinations
     * stalled a stream roughly every hundred seconds, for hours, and every stall wrote
     * its own three-line row. Five minutes is long enough to see a path that is still
     * bad at the next look and short enough that a path that went bad a minute ago is
     * not hidden for an hour.
     */
    public static final long DEFAULT_REPORT_GAP_MS = 5 * 60 * 1000L;

    /**
     * <p>Largest gap the report ladder reaches for one path, however long that path
     * keeps stalling. A path reported every half hour still says it is there; a
     * shorter cap would stop reporting a path that has been bad all day, which is the
     * one case a reader needs to keep seeing.
     */
    public static final long MAX_REPORT_GAP_MS = 30 * 60 * 1000L;

    /** <p>Utility class, not intended for instantiation. */
    private StallRegistry() {}

    /**
     * <p>Note that a stream along this path stopped making progress, with the
     * default write window.
     *
     * @param local the sending destination's hash; a null local half is keyed as
     *              unknown and is only read back by a caller that also has no local
     *              destination
     * @param remote the remote destination hash; ignored when null
     * @param now    current time in ms
     * @return true if this stall wrote the mark, false if a mark already in the write
     *         window was left in place
     * @since 0.9.71+
     */
    public static boolean markStalled(Hash local, Hash remote, long now) {
        return markStalled(local, remote, now, DEFAULT_MARK_WINDOW_MS);
    }

    /**
     * <p>Note that a stream along this path stopped making progress, with the mark
     * standing for as long as any caller's cooldown runs - the lifetime a
     * retransmit-stall verdict earns, because that verdict has 90s of no progress
     * behind it.
     *
     * @param local    the sending destination's hash, keyed as unknown when null -
     *                 a caller that can name its own destination should, or the mark
     *                 is invisible to it
     * @param remote   the remote destination hash; ignored when null
     * @param now      current time in ms
     * @param windowMs how far apart two marks to the same path have to be to
     *                 both take effect; 0 lets every mark move the timestamp
     * @return true if this stall wrote the mark, false if a mark already in the write
     *         window was left in place
     * @since 0.9.72+
     */
    public static boolean markStalled(Hash local, Hash remote, long now, long windowMs) {
        return markStalled(local, remote, now, windowMs, 0);
    }

    /**
     * <p>Note that a stream along this path stopped making progress, with the mark's
     * own lifetime stated by the writer.
     * <p>The lifetime belongs to the writer because the strength of the evidence does.
     * A retransmit-stall verdict has {@code Connection.STALL_GRACE_MS} of no forward
     * progress behind it; a connect giving up on an unacknowledged SYN has one
     * unacknowledged packet and the 16-22s it waited for it. Measured on a live
     * router over 20 minutes, the two writers produced 10 marks and 304 marks a
     * minute respectively, and the router held every marked path off its healthy
     * established tunnel for the full 3-minute cooldown either way - so the weak
     * writer was churning the tunnel selection of paths the strong writer had never
     * condemned.
     *
     * @param local    the sending destination's hash, keyed as unknown when null -
     *                 a caller that can name its own destination should, or the mark
     *                 is invisible to it
     * @param remote   the remote destination hash; ignored when null
     * @param now      current time in ms
     * @param windowMs how far apart two marks to the same path have to be to
     *                 both take effect; 0 lets every mark move the timestamp
     * @param ttlMs    how long this mark stands on its own; non-positive means "as
     *                 long as the reader's cooldown", the uncapped form
     * @return true if this stall wrote the mark, false if a mark already in the write
     *         window was left in place
     * @since 0.9.72+
     */
    public static boolean markStalled(Hash local, Hash remote, long now,
                                      long windowMs, long ttlMs) {
        if (remote == null) {return false;}
        if (_stalls.size() >= MAX_ENTRIES) {prune(now);}
        long window = Math.max(windowMs, 0);
        long ttl = ttlMs > 0 ? ttlMs : Long.MAX_VALUE;
        boolean[] wrote = new boolean[1];
        _stalls.compute(new Path(local, remote), (k, prev) -> {
            // A mark, no mark, an expired mark or a clock that stepped backwards all
            // take the new one; only a mark still inside the window holds its ground.
            if (prev == null || now - prev._markedOn >= window || now < prev._markedOn) {
                wrote[0] = true;
                return new Mark(now, ttl);
            }
            // Suppressed: the timestamp stays, but a stronger verdict arriving inside
            // the window must not inherit the shorter lifetime of the weaker one that
            // got here first.
            return prev._ttlMs >= ttl ? prev : new Mark(prev._markedOn, ttl);
        });
        return wrote[0];
    }

    /**
     * <p>Take the next reporting slot for this path, with the default ladder, and
     * report how much was collapsed into it.
     *
     * @param local the sending destination's hash, keyed as unknown when null
     * @param remote the destination being sent to; a null remote is always due
     * @param now current time in ms
     * @return the reports collapsed into this one, or -1 if this one is not due
     * @since 0.9.72+
     */
    public static int takeReport(Hash local, Hash remote, long now) {
        return takeReport(local, remote, now, DEFAULT_REPORT_GAP_MS, MAX_REPORT_GAP_MS);
    }

    /**
     * <p>Take the next reporting slot for this path, or say that it is not due yet.
     * <p>The first report for a path is always taken. After that, a report is taken
     * only once the gap has passed, and the gap doubles with each report up to the cap,
     * so a path that stalls continuously costs a handful of rows an hour instead of one
     * per stall, while the count of what was skipped rides along on the row that is
     * taken - the caller writes it, so the reader sees how many stalls the silence
     * covered rather than having to assume none.
     * <p>Reporting never marks: a path with no mark here still gets its first report,
     * and taking that slot does not put a mark in {@link #_stalls} for the tunnel
     * selector to act on.
     *
     * @param local the sending destination's hash, keyed as unknown when null
     * @param remote the destination being sent to; a null remote is always due, since
     *               there is no path to keep a ladder for
     * @param now current time in ms
     * @param firstGapMs how long after the first report the second one is due; 0 or
     *                   less reports every call
     * @param maxGapMs the largest gap the ladder reaches; below firstGapMs means the
     *                 gap never grows
     * @return the number of reports skipped since the one taken, 0 or more when a
     *         report is due, or -1 when it is not
     * @since 0.9.72+
     */
    public static int takeReport(Hash local, Hash remote, long now,
                                 long firstGapMs, long maxGapMs) {
        if (remote == null) {return 0;}
        if (_reports.size() >= MAX_ENTRIES) {pruneReports(now);}
        // -1 until the lambda decides, so "not due" and "due with 0 collapsed" cannot
        // be confused by a default value.
        final int[] collapsed = {-1};
        _reports.compute(new Path(local, remote), (k, prev) -> {
            if (prev == null || now < prev._reportedOn) {
                // First report for this path, or the clock stepped backwards - either
                // way there is no ladder to wait on.
                collapsed[0] = 0;
                return new Report(now, Math.max(firstGapMs, 0));
            }
            if (now - prev._reportedOn >= prev._gapMs) {
                collapsed[0] = prev._collapsed;
                // Doubling from a zero gap would stay zero forever, so a caller that
                // asked for no gap keeps getting every report.
                long next = prev._gapMs <= 0 ? 0 : Math.min(maxGapMs, prev._gapMs * 2);
                return new Report(now, next);
            }
            // Not due: counted, and the slot stays where it is so the gap does not
            // slide forward every time a stream asks.
            prev._collapsed++;
            return prev;
        });
        return collapsed[0];
    }

    /**
     * <p>Whether this path was marked within the cooldown, meaning a caller may
     * prefer a different outbound tunnel.
     *
     * @param local      the sending destination's hash, matching the half the mark
     *                   was written with
     * @param remote     the remote destination hash; ignored when null
     * @param now        current time in ms
     * @param cooldownMs how long a mark stays in effect; non-positive disables
     * @return true if the path was marked and the mark is still in effect
     * @since 0.9.71+
     */
    public static boolean recentlyStalled(Hash local, Hash remote, long now, long cooldownMs) {
        return stallAge(local, remote, now, cooldownMs) < cooldownMs;
    }

    /**
     * <p>How long ago this path was marked, clamped to the cooldown.
     * <p>A mark that carried its own shorter lifetime reads as expired once that
     * lifetime passes, even inside a longer cooldown: the reader's cooldown is a
     * ceiling on how long any mark may stand, never a floor on how long this one
     * stands.
     *
     * @param local      the sending destination's hash, matching the half the mark
     *                   was written with
     * @param remote     the remote destination hash; ignored when null
     * @param now        current time in ms
     * @param cooldownMs how long a mark stays in effect; non-positive disables
     * @return elapsed ms since the mark, or {@code cooldownMs} when unmarked,
     *         disabled, or long expired — never less than the cooldown
     * @since 0.9.71+
     */
    public static long stallAge(Hash local, Hash remote, long now, long cooldownMs) {
        if (remote == null || cooldownMs <= 0) {return cooldownMs;}
        Mark at = _stalls.get(new Path(local, remote));
        if (at == null) {return cooldownMs;}
        long age = now - at._markedOn;
        long limit = Math.min(cooldownMs, at._ttlMs);
        return (age < 0 || age >= limit) ? cooldownMs : age;
    }

    /**
     * <p>Drop marks that can no longer be in effect for any cooldown a caller may
     * use, so the map stays bounded without discarding a live signal. When every
     * mark is still young enough to be in effect, the excess is dropped too rather
     * than growing without bound - and the <b>oldest</b> one goes, not an arbitrary
     * one, so a mark a caller is still acting on is never discarded ahead of a stale
     * one. The scan is bounded by {@link #MAX_ENTRIES} and runs only while the map is
     * over that cap.
     *
     * @param now current time in ms
     * @since 0.9.71+
     */
    private static void prune(long now) {
        long cutoff = now - PRUNE_AGE_MS;
        _stalls.entrySet().removeIf(e -> e.getValue()._markedOn < cutoff);
        while (_stalls.size() > MAX_ENTRIES) {
            Path oldest = null;
            long oldestAt = Long.MAX_VALUE;
            for (Map.Entry<Path, Mark> e : _stalls.entrySet()) {
                long at = e.getValue()._markedOn;
                if (at < oldestAt) {
                    oldestAt = at;
                    oldest = e.getKey();
                }
            }
            if (oldest == null) {break;}
            _stalls.remove(oldest);
        }
    }

    /**
     * <p>Number of tracked paths. For tests and diagnostics.
     *
     * @return current entry count
     * @since 0.9.71+
     */
    public static int size() {return _stalls.size();}

    /**
     * <p>Drop all marks and all report ladders. For tests.
     *
     * @since 0.9.71+
     */
    public static void clear() {
        _stalls.clear();
        _reports.clear();
    }

    /**
     * <p>Number of paths with a report ladder. For tests and diagnostics.
     *
     * @return current report-ladder count
     * @since 0.9.72+
     */
    public static int reportSize() {return _reports.size();}

    /**
     * <p>Drop report ladders that can no longer be in effect. A ladder older than the
     * prune age is a path nobody has stalled recently, and the next stall to it should
     * start a fresh ladder and write its row at once.
     *
     * @param now current time in ms
     * @since 0.9.72+
     */
    private static void pruneReports(long now) {
        long cutoff = now - PRUNE_AGE_MS;
        _reports.entrySet().removeIf(e -> e.getValue()._reportedOn < cutoff);
        while (_reports.size() > MAX_ENTRIES) {
            Path oldest = null;
            long oldestAt = Long.MAX_VALUE;
            for (Map.Entry<Path, Report> e : _reports.entrySet()) {
                long at = e.getValue()._reportedOn;
                if (at < oldestAt) {
                    oldestAt = at;
                    oldest = e.getKey();
                }
            }
            if (oldest == null) {break;}
            _reports.remove(oldest);
        }
    }

    /**
     * <p>One stall mark: when the path stalled, and how long that verdict stands on
     * its own.
     * <p>The lifetime travels with the mark because the writer is the only party that
     * knows how the evidence was gathered - a 90s retransmit stall and a single
     * unacknowledged SYN are not the same finding, and pinning both to the reader's
     * cooldown made the weak one sideline a healthy tunnel eight times longer than it
     * had evidence for.
     *
     * @since 0.9.72+
     */
    private static final class Mark {

        /** <p>When the path was marked, in ms */
        final long _markedOn;

        /** <p>How long this mark stands on its own; MAX_VALUE means uncapped */
        final long _ttlMs;

        /**
         * @param markedOn when the path stalled, in ms
         * @param ttlMs how long the mark stands, in ms, never non-positive
         */
        Mark(long markedOn, long ttlMs) {
            _markedOn = markedOn;
            _ttlMs = ttlMs;
        }
    }

    /**
     * <p>One path's reporting ladder: when it was last reported, how long until the
     * next report, and how many reports have been skipped since.
     * <p>The gap is the ladder's whole state - doubling it is what makes a path that
     * has been bad all day cost four rows an hour instead of thirty-five - so it is
     * kept here rather than in the caller, where each stream would start its own and
     * report every stall again.
     *
     * @since 0.9.72+
     */
    private static final class Report {

        /** <p>When the last report was taken, in ms */
        final long _reportedOn;

        /** <p>How long to wait before the next report; 0 reports every call */
        final long _gapMs;

        /**
         * <p>Reports skipped since the last one was taken. Mutated in place inside
         * {@link ConcurrentHashMap#compute} so a skipped report does not allocate a
         * new ladder, and read back by the report that is finally taken.
         */
        int _collapsed;

        /**
         * @param reportedOn when the last report was taken, in ms
         * @param gapMs how long until the next one; 0 reports every call
         */
        Report(long reportedOn, long gapMs) {
            _reportedOn = reportedOn;
            _gapMs = gapMs;
        }
    }

    /**
     * <p>One streaming path: the destination that was sending, and the destination
     * it was sending to. Both halves have to match for a read to find a mark, which
     * is the whole point of the key - a stall seen by one local destination must not
     * rotate another local destination's sends to the same peer.
     * <p>A null local half is a distinct key that only ever matches another null, so
     * a caller that cannot name its own destination writes a mark nothing that
     * <em>can</em> name it will read, rather than a mark that blames every local
     * destination on the router.
     *
     * @since 0.9.72+
     */
    private static final class Path {

        /** <p>The sending destination's hash, null when the caller does not know it */
        private final Hash _local;

        /** <p>The destination being sent to, never null */
        private final Hash _remote;

        /**
         * @param local the sending destination's hash, null when unknown
         * @param remote the destination being sent to
         */
        Path(Hash local, Hash remote) {
            _local = local;
            _remote = remote;
        }

        /**
         * <p>The same path when both halves are the same destination, nulls
         * matching only nulls.
         *
         * @param obj another key, or an unrelated object
         * @return true if this key and the other describe the same path
         */
        @Override
        public boolean equals(Object obj) {
            if (this == obj) {return true;}
            if (!(obj instanceof Path)) {return false;}
            Path other = (Path) obj;
            return same(_local, other._local) && same(_remote, other._remote);
        }

        /**
         * <p>Consistent with {@link #equals(Object)}: both halves contribute, and a
         * null half contributes nothing.
         *
         * @return the hash code of this key
         */
        @Override
        public int hashCode() {
            int h = _remote.hashCode();
            if (_local != null) {h = h * 31 + _local.hashCode();}
            return h;
        }

        /**
         * <p>Null-safe identity of one half of the key.
         *
         * @param left one half, possibly null
         * @param right the other half, possibly null
         * @return true if both are null or both are the same hash
         */
        private static boolean same(Hash left, Hash right) {
            return left == null ? right == null : left.equals(right);
        }
    }
}
