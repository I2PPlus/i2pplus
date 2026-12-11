package net.i2p.router.networkdb.kademlia;

import java.util.ArrayList;
import java.util.Collections;
import java.util.Iterator;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentLinkedDeque;
import net.i2p.data.Hash;
import net.i2p.data.TunnelId;
import net.i2p.util.SimpleTimer2;

/**
 * <p>Tracks lookup frequency per (peer, tunnel) pair to provide DOS protection
 * via temporary bans on excessive requesters. Uses burst detection over a
 * 1-second window and sustained-rate threshold over a 30-second sliding window.
 * Maps are size-bounded to prevent memory exhaustion.
 *
 * @since 0.9.59
 */
class LookupBanHammer {
    /** <p>The lookup counts, by reply tunnel. */
    private final ConcurrentHashMap<ReplyTunnel, ConcurrentLinkedDeque<Long>> burstTimestamps;
    /** <p>The banned reply tunnels, by expiry time. */
    private final ConcurrentHashMap<ReplyTunnel, Long> banExpiration;

    /** <p>Tunnel id standing in for an unknown id. */
    private static final TunnelId DUMMY_ID = new TunnelId();
    /** <p>Lookups per window before a peer is banned. */
    private static final int MAX_LOOKUPS = 120;
    /** <p>Interval of the counter cleanup. */
    private static final long CLEAN_TIME = 30 * 1000L;
    /**
     * <p>Length of the sliding window the lookup counts are measured over. It is
     * not the cleanup interval: a counter older than this is out of the count
     * whether or not the cleaner has run yet.
     */
    private static final long COUNT_WINDOW_MS = 30 * 1000L;
    /** <p>Lookups per window counted as a burst. */
    private static volatile int _burstThreshold = 10;
    /** <p>Length of the lookup counting window. */
    private static final long BURST_WINDOW_MS = 1000L;
    /** <p>Time a banned peer stays banned. */
    private static final long BAN_DURATION_MS = 5 * 60 * 1000L;
    /** <p>Most counted tunnels held at once. */
    private static volatile int _maxEntries = 50000;
    /**
     * <p>Interval between cleanup passes in milliseconds. The first pass is
     * scheduled with CLEAN_TIME instead, so this only governs rescheduling
     * and can be retuned at runtime.
     */
    static volatile long _cleanTimeMs = CLEAN_TIME;

    /** <p>Timer cleaning the counters and bans. */
    private final Cleaner _cleaner;

    /** <p>Create the tracker maps and schedule the first cleanup pass. */
    LookupBanHammer() {
        burstTimestamps = new ConcurrentHashMap<ReplyTunnel, ConcurrentLinkedDeque<Long>>();
        banExpiration = new ConcurrentHashMap<ReplyTunnel, Long>();
        _cleaner = new Cleaner();
        _cleaner.schedule(CLEAN_TIME);
    }

    /** <p>Stop the periodic cleanup. */
    void cancel() { _cleaner.cancel(); }

    /**
     * <p>Set the cap on tracked (peer, tunnel) pairs, clamped to 1000..200000.
     * @param max requested cap on the number of tracked pairs
     * @since 0.9.70+
     */
    static void setMaxEntries(int max) {
        _maxEntries = Math.max(1000, Math.min(200000, max));
    }

    /**
     * <p>Read the cap last set by {@link #setMaxEntries}.
     * @return cap on the number of tracked (peer, tunnel) pairs
     */
    static int getMaxEntries() { return _maxEntries; }

    /**
     * <p>Set the cleanup interval, clamped to 5000..120000 ms.
     * @param ms requested interval between cleanup passes, in milliseconds
     * @since 0.9.70+
     */
    static void setCleanTimeMs(long ms) {
        _cleanTimeMs = Math.max(5000, Math.min(120000, ms));
    }

    /**
     * <p>Set the burst ban threshold, clamped to 2..100.
     * @param t lookups allowed within the 1-second burst window before a ban is imposed
     * @since 0.9.70+
     */
    static void setBurstThreshold(int t) {
        _burstThreshold = Math.max(2, Math.min(100, t));
    }

    /**
     * <p>Read the burst threshold last set by {@link #setBurstThreshold}.
     *
     * @return lookups inside the burst window that trigger a ban
     * @since 0.9.72+
     */
    static int getBurstThreshold() { return _burstThreshold; }

    /**
     * <p>Read the lookup count that bans a peer.
     *
     * @return lookups per {@link #getCountWindowMs()} window before a ban
     * @since 0.9.72+
     */
    static int getMaxLookups() { return MAX_LOOKUPS; }

    /**
     * <p>Read the length of the sliding window the lookup counts are measured over.
     *
     * @return counting window in ms
     * @since 0.9.72+
     */
    static long getCountWindowMs() { return COUNT_WINDOW_MS; }

    /**
     * <p>Read the length of the burst window.
     *
     * @return burst window in ms
     * @since 0.9.72+
     */
    static long getBurstWindowMs() { return BURST_WINDOW_MS; }

    /**
     * <p>Record a lookup and check if the requester should be banned.
     * @param key the requesting peer's router hash, one half of the identity a ban is recorded against
     * @param id reply tunnel, or null for direct
     * @return true if currently banned
     */
    boolean shouldBan(Hash key, TunnelId id) {
        ReplyTunnel rt = new ReplyTunnel(key, id);
        long now = System.currentTimeMillis();
        if (isBanned(rt, now))
            return true;
        ConcurrentLinkedDeque<Long> deque = burstTimestamps.computeIfAbsent(rt, k -> new ConcurrentLinkedDeque<Long>());
        synchronized (deque) {
            slideWindow(deque, now);
            deque.addLast(now);
            if (burstCount(deque, now) > _burstThreshold)
                return imposeBan(rt, now);
            if (deque.size() > MAX_LOOKUPS)
                return imposeBan(rt, now);
        }
        return false;
    }

    /**
     * <p>Check whether the requester has an active ban. Removes expired entries inline.
     *
     * @param rt the reply tunnel whose ban is checked
     * @param now the current time in ms, compared against the ban expiry
     * @return true if the ban is still active
     */
    private boolean isBanned(ReplyTunnel rt, long now) {
        Long until = banExpiration.get(rt);
        if (until == null) return false;
        if (now < until) return true;
        banExpiration.remove(rt);
        return false;
    }

    /**
     * <p>Drop the timestamps that have slid out of the counting window.
     *
     * @param deque lookup timestamps in ms, oldest first
     * @param now the current time in ms
     */
    private static void slideWindow(ConcurrentLinkedDeque<Long> deque, long now) {
        while (!deque.isEmpty() && (now - deque.peekFirst() > COUNT_WINDOW_MS))
            deque.pollFirst();
    }

    /**
     * <p>Count entries in the last 1-second window (newest-first iteration).
     *
     * @param deque lookup timestamps in ms, counted newest first
     * @param now the current time in ms
     * @return the number of lookups within the last BURST_WINDOW_MS
     */
    private static int burstCount(ConcurrentLinkedDeque<Long> deque, long now) {
        int count = 0;
        Iterator<Long> it = deque.descendingIterator();
        while (it.hasNext()) {
            if (now - it.next() <= BURST_WINDOW_MS)
                count++;
            else
                break;
        }
        return count;
    }

    /**
     * <p>Record a ban, evicting the oldest if at capacity. Returns true.
     *
     * @param rt the reply tunnel to ban
     * @param now the current time in ms, the base of the ban expiry
     * @return always true, so callers can return the call directly
     */
    private boolean imposeBan(ReplyTunnel rt, long now) {
        if (banExpiration.size() >= _maxEntries)
            evictOneBan();
        banExpiration.put(rt, now + BAN_DURATION_MS);
        burstTimestamps.remove(rt);
        return true;
    }

    /** <p>Evict the first available ban entry (the Cleaner handles bulk expiry). */
    private void evictOneBan() {
        for (Map.Entry<ReplyTunnel, Long> e : banExpiration.entrySet()) {
            banExpiration.remove(e.getKey());
            return;
        }
    }

    /** <p>Periodic cleanup: remove expired bans, prune idle burst trackers, size-bound. */
    private class Cleaner extends SimpleTimer2.TimedEvent {
        /** <p>Builds the cleanup timer. */
        public Cleaner() { super(SimpleTimer2.getInstance()); }

        @Override
        public void timeReached() {
            long now = System.currentTimeMillis();
            banExpiration.entrySet().removeIf(e -> e.getValue() <= now);
            if (!burstTimestamps.isEmpty()) {
                long cutoff = now - 30000;
                burstTimestamps.entrySet().removeIf(e -> {
                    Long last = e.getValue().peekLast();
                    return last == null || last < cutoff;
                });
            }
            if (burstTimestamps.size() > _maxEntries) {
                int over = burstTimestamps.size() - _maxEntries;
                List<Long> sample = new ArrayList<Long>();
                int s = 0;
                for (ConcurrentLinkedDeque<Long> d : burstTimestamps.values()) {
                    if (s++ >= 8192) break;
                    Long last = d.peekLast();
                    if (last != null) {
                        sample.add(last);
                    } else {
                        sample.add(Long.MAX_VALUE);
                    }
                }
                if (!sample.isEmpty()) {
                    Collections.sort(sample);
                    int idx = Math.min((over * sample.size()) / burstTimestamps.size(), sample.size() - 1);
                    long cutoff = sample.get(idx);
                    burstTimestamps.entrySet().removeIf(e -> {
                        Long last = e.getValue().peekLast();
                        return last != null && last <= cutoff;
                    });
                }
            }
            long interval = _cleanTimeMs;
            if (burstTimestamps.size() + banExpiration.size() > _maxEntries * 3 / 2)
                interval = Math.max(interval / 6, 1000);
            reschedule(interval);
        }
    }

    /** <p>(peer, tunnel) key with cached hash. */
    private static class ReplyTunnel {
        /** <p>The hash of the peer that replied. */
        public final Hash h;
        /** <p>The tunnel id the reply came through. */
        public final TunnelId id;
        /** <p>Cached hash code of the pair. */
        private final int cachedHash;

        /**
         * <p>Identifies one reply tunnel.
         *
         * @param h the hash of the peer that replied
         * @param id the tunnel id the reply came through
         */
        ReplyTunnel(Hash h, TunnelId id) {
            this.h = h;
            this.id = (id != null) ? id : DUMMY_ID;
            this.cachedHash = h.hashCode() ^ this.id.hashCode();
        }

        @Override
        public boolean equals(Object obj) {
            if (!(obj instanceof ReplyTunnel)) return false;
            ReplyTunnel o = (ReplyTunnel) obj;
            return id.equals(o.id) && h.equals(o.h);
        }

        @Override
        public int hashCode() { return cachedHash; }
    }
}
