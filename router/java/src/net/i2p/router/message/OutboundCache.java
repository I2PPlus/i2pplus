package net.i2p.router.message;

import java.util.ArrayList;
import java.util.Iterator;
import java.util.List;
import java.util.Map;
import java.util.Random;
import java.util.concurrent.ConcurrentHashMap;
import net.i2p.data.Hash;
import net.i2p.data.Lease;
import net.i2p.data.LeaseSet;
import net.i2p.router.Router;
import net.i2p.router.RouterContext;
import net.i2p.router.TunnelInfo;
import net.i2p.util.SimpleTimer2;

/**
 * <p>Helper cache manager for outbound message optimization in OCMOSJ.
 * <p>This class maintains several caches to optimize outbound message routing and delivery:
 * <ul>
 * <li>LeaseSet cache - minimizes overhead by reusing our own LeaseSet.</li>
 * <li>Lease cache - persists sending to the same lease to reduce out-of-order delivery.</li>
 * <li>Tunnel caches - caches outbound tunnels per destination to stabilize delivery paths.</li>
 * <li>Last reply request cache - ensures periodic replies to detect failed tunnels.</li>
 * <li>Multihomed cache - tracks LeaseSets for multihomed routers.</li>
 * </ul>
 * <p>All caches use {@link ConcurrentHashMap} with tuned initial capacity, load factor, and concurrency level
 * to allow safe concurrent access and high throughput with low contention.
 * Tunnel caches have been converted from HashMaps with explicit synchronization to ConcurrentHashMaps
 * for consistent concurrency management without external locking.
 * <p>Cache cleaning occurs periodically with a configurable interval, removing expired entries
 * to balance memory use and cache freshness.
 */
public class OutboundCache {

    /**
     * <p>Cache for outbound tunnels per source-destination pair.
     * Maintains consistent outbound tunnel usage to optimize streaming performance.
     * Uses ConcurrentHashMap for thread safety and high concurrency.
     */
    final ConcurrentHashMap<HashPair, TunnelInfo> tunnelCache = new ConcurrentHashMap<>(128, 0.9f, 16);

    /**
     * <p>Cache for backlogged tunnels per source-destination pair.
     * Also uses ConcurrentHashMap for consistency and concurrency.
     */
    final ConcurrentHashMap<HashPair, TunnelInfo> backloggedTunnelCache = new ConcurrentHashMap<>(128, 0.9f, 16);
    /**
     * <p>Cache for tunnels set aside because the stream to that destination
     * stalled. Held apart from tunnelCache so the pair reselects, and read on
     * the reselect so the draw cannot land straight back on the path that just
     * stopped delivering. Drained with the backlogged cache so an entry cannot
     * pin a dead tunnel, and dropped when the pair goes back to using it.
     * Purely advisory: the caller still uses this tunnel when the pool offers
     * no other.
     * @since 0.9.71+
     */
    final ConcurrentHashMap<HashPair, TunnelInfo> stalledTunnelCache = new ConcurrentHashMap<>(128, 0.9f, 16);

    /**
     * <p>Tracks when each tunnel was first selected for a source-destination pair,
     * to prevent rapid tunnel switching that causes out-of-order delivery
     * and unnecessary NACKs in the streaming layer.
     */
    final ConcurrentHashMap<HashPair, Long> tunnelStartTime = new ConcurrentHashMap<>(128, 0.9f, 16);

    /**
     * <p>When a saturated tunnel rotation was last warned about, per
     * source-destination pair. Evicting the cached tunnel is the response to a
     * saturated rotation, and it stays the response until the pool rebuilds, so
     * a client reconnecting in a loop warns on every fresh connection - eight in
     * one millisecond was measured. One warning per interval per pair, a debug
     * in between. Pruned by age, not by the tunnel caches: a saturated pair is
     * precisely a pair with no cached tunnel.
     *
     * @since 0.9.72+
     */
    final ConcurrentHashMap<HashPair, Long> rotationWarnTime = new ConcurrentHashMap<>(16, 0.9f, 4);

    /**
     * <p>LeaseSet cache keyed by source-destination pairs.
     * Controls when to bundle our own LeaseSet to reduce overhead on repeated communications.
     */
    final ConcurrentHashMap<HashPair, LeaseSet> leaseSetCache = new ConcurrentHashMap<>(128, 0.9f, 16);

    /**
     * <p>When we last bundled our own LeaseSet for a source-destination pair that
     * has not acknowledged it, in ms since the epoch.
     * <p>Only the ACK path fills {@link #leaseSetCache}, so a pair whose
     * messages are never ACKed has no entry there and re-sends the same
     * LeaseSet with every message - 7,606 re-sends across 1,115 destinations in
     * one live router's 133-minute window, 2,142 of them for one destination.
     * This lets the sender hold off for one resend interval instead. Pruned by
     * age alongside the reply cache.
     *
     * @since 0.9.72+
     */
    final ConcurrentHashMap<HashPair, Long> replyLeaseSetSentOn = new ConcurrentHashMap<>(128, 0.9f, 16);

    /**
     * <p>Lease cache keyed by source-destination pairs.
     * Ensures persistent use of the same inbound lease to minimize out-of-order delivery.
     */
    final ConcurrentHashMap<HashPair, Lease> leaseCache = new ConcurrentHashMap<>(128, 0.9f, 16);

    /**
     * <p>Cache to track the last reply request time per source-destination pair.
     * Used to detect and recover from failed tunnels.
     */
    final ConcurrentHashMap<HashPair, Long> lastReplyRequestCache = new ConcurrentHashMap<>(128, 0.9f, 16);

    /**
     * <p>Cache for LeaseSets associated with multihomed routers or hosted destinations.
     */
    public final ConcurrentHashMap<Hash, LeaseSet> multihomedCache = new ConcurrentHashMap<>(128, 0.9f, 16);

    /**
     * <p>Per-destination cooldown timestamps (epoch ms) after a LeaseSet lookup that
     * said something lasting about the destination: it proved unusable, or a full
     * search of the network came back empty. Gates rapid-fire sends to
     * destinations we cannot reach. The duration is chosen by
     * {@link #failCooldownMs}; entries are cleaned by {@code OCMOSJCacheCleaner}.
     *
     * @since 0.9.71+
     */
    final ConcurrentHashMap<Hash, Long> lsFailCooldown = new ConcurrentHashMap<>(128, 0.9f, 16);

    /**
     * <p>Cooldown (ms) after a LeaseSet lookup that proved the destination unusable,
     * or after a search that ran its whole window and came back empty. No retry
     * can succeed inside it, so the full period saves the work.
     *
     * @since 0.9.71+
     */
    static final long LS_FAIL_COOLDOWN_MS = 30 * 1000L;

    /**
     * <p>Cooldown (ms) after a LeaseSet lookup that aborted without asking the
     * network - throttled, dropped, no peers to query, or a negative-cache
     * shortcut. That says nothing about the destination, and holding a
     * destination we browsed minutes ago off the wire for the full
     * {@link #LS_FAIL_COOLDOWN_MS} is the difference between a slow page load
     * and a site that reads as down. Short enough that the caller's own
     * retransmits (streaming resends a SYN every second or two) get through.
     *
     * @since 0.9.72+
     */
    static final long LS_TRANSIENT_FAIL_COOLDOWN_MS = 5 * 1000L;

    /**
     * <p>A search is treated as having run its whole window when it took at least
     * this much of it, so a lookup that died just short of the timeout is not
     * mistaken for an early abort.
     *
     * @since 0.9.72+
     */
    static final long LOOKUP_WINDOW_SLACK_MS = 2 * 1000L;

    /**
     * <p>A destination whose LeaseSet was valid within this window is treated as
     * "transiently unreachable", not confirmed dead, so a missing local copy
     * must not hard-fail sends for long: the negative cache is swept and a real
     * search is run, see {@link #leaseSetSendSkip} and the probe in
     * {@link OutboundClientMessageOneShotJob}.
     *
     * @since 0.9.71+
     */
    static final long TRANSIENT_GAP_GRACE_MS = 10 * 60 * 1000L;

    /**
     * <p>Timestamp (epoch ms) when a valid LeaseSet for the destination was last
     * observed locally (set on local find and on successful send).
     * Pruned by {@code OCMOSJCacheCleaner}.
     *
     * @since 0.9.71+
     */
    final ConcurrentHashMap<Hash, Long> lsLastValid = new ConcurrentHashMap<>(128, 0.9f, 16);

    /**
     * <p>End time (epoch ms) of an in-flight LeaseSet lookup for the destination.
     * Deduplicates concurrent sends while a search is running: a browser loading
     * a page fires many parallel requests, and each one would otherwise start its
     * own search and pay for it. The marker is cleared the moment the lookup
     * completes, in success and in failure alike, so suppression ends with the
     * lookup - typically a few hundred ms - and the stamped end time is only a
     * safety net for a completion callback that never runs.
     * Pruned by {@code OCMOSJCacheCleaner}.
     *
     * @since 0.9.72+
     */
    final ConcurrentHashMap<Hash, Long> lsLookupInFlight = new ConcurrentHashMap<>(128, 0.9f, 16);

    /**
     * <p>End time (epoch ms) of the suppression window for a background LeaseSet
     * refresh started for a destination whose local LeaseSet is still usable but
     * expiring. Unlike {@link #lsLookupInFlight}, which the next message clears as
     * soon as it finds any local copy, this marker survives: the copy we hold is
     * the expiring one, so clearing it on every send would start a fresh network
     * search per message. Pruned by {@code OCMOSJCacheCleaner}.
     *
     * @since 0.9.72+
     */
    final ConcurrentHashMap<Hash, Long> lsRefreshInFlight = new ConcurrentHashMap<>(128, 0.9f, 16);

    /** <p>The router sending the messages. */
    private final RouterContext _context;

    /** <p>How often expired tags are dropped - every 2 minutes. */
    private static final int CLEAN_INTERVAL = 2 * 60 * 1000; // 2 minutes cleaning interval
    /**
     * <p>How long a saturated-rotation warn throttle is kept. An hour: a pair that
     * stops being saturated is forgotten, and one that stays saturated is not
     * forgotten between the two-minute cleanups.
     *
     * @since 0.9.72+
     */
    private static final long ROTATION_WARN_KEEP_MS = 60 * 60 * 1000L;

    /**
     * <p>Creates an OutboundCache instance and schedules periodic cache cleanup.
     *
     * @param ctx the router context providing environment and utilities.
     */
    public OutboundCache(final RouterContext ctx) {
        _context = ctx;
        new OCMOSJCacheCleaner().schedule(CLEAN_INTERVAL);
    }

    /**
     * <p>Composite key for caches, combining source and destination Hashes.
     * Implements robust hashCode and equals for minimal collisions.
     *
     * @since 0.8.3
     */
    static class HashPair {
        /** <p>The session's remote hash. */
        private final Hash sh;
        /** <p>The session's local hash. */
        private final Hash dh;

        /**
         * <p>Hash pair.
         * @param s source Hash, the first half of the composite cache key
         * @param d destination Hash, the second half of the composite cache key
         */
        HashPair(final Hash s, final Hash d) {
            sh = s;
            dh = d;
        }

        /**
         * <p>Computes the hash code for this pair.
         *
         * @return whether h code is present
         */
        @Override
        public int hashCode() {
            int result = sh.hashCode();
            result = 31 * result + dh.hashCode();
            return result;
        }

        /**
         * <p>Whether this pair equals the given object.
         */
        @Override
        public boolean equals(final Object o) {
            if (!(o instanceof HashPair)) return false;
            final HashPair hp = (HashPair) o;
            return sh.equals(hp.sh) && dh.equals(hp.dh);
        }
    }

    /**
     * <p>Clears cache entries related to the provided key and elements upon failure,
     * allowing retries with fresh associations.
     *
     * @param hashPair the source-destination key for caches.
     * @param lease    lease to clear from leaseCache, may be null.
     * @param inTunnel inbound tunnel to check for leaseSetCache invalidation, may be null.
     * @param outTunnel outbound tunnel to clear from tunnel caches, may be null.
     */
    void clearCaches(final HashPair hashPair, final Lease lease, final TunnelInfo inTunnel, final TunnelInfo outTunnel) {
        if (inTunnel != null) {
            leaseSetCache.remove(hashPair);
            replyLeaseSetSentOn.remove(hashPair);
        }
        if (lease != null) {
            leaseCache.remove(hashPair, lease);
        }
        if (outTunnel != null) {
            backloggedTunnelCache.remove(hashPair, outTunnel);
            stalledTunnelCache.remove(hashPair, outTunnel);
            tunnelCache.remove(hashPair, outTunnel);
            tunnelStartTime.remove(hashPair);
        }
    }

    /**
     * <p>Clears all caches managed by this instance.
     * Use cautiously as this impacts performance temporarily.
     *
     * @since 0.8.8
     */
    public void clearAllCaches() {
        leaseSetCache.clear();
        replyLeaseSetSentOn.clear();
        leaseCache.clear();
        backloggedTunnelCache.clear();
        stalledTunnelCache.clear();
        tunnelStartTime.clear();
        tunnelCache.clear();
        lastReplyRequestCache.clear();
        multihomedCache.clear();
        lsFailCooldown.clear();
        lsLookupInFlight.clear();
        lsRefreshInFlight.clear();
    }

    /**
     * <p>Removes expired LeaseSets from the provided cache.
     *
     * @param ctx the router context for current time.
     * @param tc  the LeaseSet cache to clean.
     */
    private static void cleanLeaseSetCache(final RouterContext ctx, final Map<HashPair, LeaseSet> tc) {
        final long now = ctx.clock().now();
        for (Iterator<LeaseSet> iter = tc.values().iterator(); iter.hasNext(); ) {
            final LeaseSet l = iter.next();
            if (l.getEarliestLeaseDate() < now) {
                iter.remove();
            }
        }
    }

    /**
     * <p>Removes expired Leases from the provided cache.
     *
     * @param tc the Lease cache to clean.
     */
    private static void cleanLeaseCache(final Map<HashPair, Lease> tc) {
        for (Iterator<Lease> iter = tc.values().iterator(); iter.hasNext(); ) {
            final Lease l = iter.next();
            if (l.isExpired(Router.LEASE_FUDGE_FACTOR)) {
                iter.remove();
            }
        }
    }

    /**
     * <p>Removes invalid or expired TunnelInfo entries from the provided tunnel cache.
     *
     * @param ctx the router context for tunnel validation.
     * @param tc  the TunnelInfo cache to clean.
     */
    private static void cleanTunnelCache(final RouterContext ctx, final Map<HashPair, TunnelInfo> tc) {
        for (Iterator<Map.Entry<HashPair, TunnelInfo>> iter = tc.entrySet().iterator(); iter.hasNext(); ) {
            final Map.Entry<HashPair, TunnelInfo> entry = iter.next();
            final HashPair key = entry.getKey();
            final TunnelInfo tunnel = entry.getValue();
            if (!ctx.tunnelManager().isValidTunnel(key.sh, tunnel)) {
                iter.remove();
            }
        }
    }

    /**
     * <p>Removes stale entries from one of the pair-keyed timestamp caches - the
     * last reply request cache or the last reply LeaseSet send.
     * Entries older than CLEAN_INTERVAL are purged, which is longer than either
     * window they guard, so a live entry is never dropped out from under its
     * user.
     *
     * @param ctx the router context for current time.
     * @param tc  the timestamp cache to clean.
     */
    private static void cleanReplyCache(final RouterContext ctx, final Map<HashPair, Long> tc) {
        final long now = ctx.clock().now();
        final long expiration = now - CLEAN_INTERVAL;
        for (Iterator<Long> iter = tc.values().iterator(); iter.hasNext(); ) {
            final Long timestamp = iter.next();
            if (timestamp < expiration) {
                iter.remove();
            }
        }
    }

    /**
     * <p>Removes expired LeaseSets from the multihomed cache.
     *
     * @param ctx the router context for current time.
     * @param mc  the multihomed cache to clean.
     */
    private static void cleanMultihomedCache(final RouterContext ctx, final Map<Hash, LeaseSet> mc) {
        final long now = ctx.clock().now();
        for (Iterator<LeaseSet> iter = mc.values().iterator(); iter.hasNext(); ) {
            final LeaseSet l = iter.next();
            if (l.getEarliestLeaseDate() < now) {
                iter.remove();
            }
        }
    }

    /**
     * <p>Removes expired LS fail cooldown entries.
     *
     * @param ctx the router context for current time.
     * @param cc  the cooldown cache to clean.
     * @since 0.9.71+
     */
    private static void cleanLsFailCooldown(final RouterContext ctx, final Map<Hash, Long> cc) {
        final long now = ctx.clock().now();
        cc.entrySet().removeIf(e -> e.getValue() < now);
    }

    /**
     * <p>Choose the outbound tunnel for a fresh connection, preferring a candidate
     * different from the one used by the previous connection to the same
     * destination.  Called by {@link OutboundClientMessageOneShotJob} on the first
     * message of a new stream (streaming SYN carrying the fresh-connection
     * marker), so an HTTP/protocol retry does not ride the same tunnel that
     * stalled the prior connection.
     * <p>This is pure decision logic - identity comparison only, no router
     * context - extracted so the rotation behaviour is unit-testable.
     *
     * @param old the outbound tunnel used by the previous connection, or null
     * @param candidates pool picks gathered for this rotation, never null; may
     *                   be empty when no tunnels are currently available
     * @param rnd randomness source for choosing among several distinct tunnels
     * @return a candidate distinct from {@code old} when one exists, otherwise
     *         {@code old} unchanged. The caller reads "unchanged" as rotation
     *         finding no alternative and drops the cached tunnel so the
     *         fall-through selection re-draws; this method itself never blocks
     *         and never drops a connection. A caller whose pool cannot offer an
     *         alternative at all (a single-tunnel client pool) should not call it
     *         at all, or the eviction that follows repeats on every fresh
     *         connection without changing anything.
     * @since 0.9.71+
     */
    static TunnelInfo pickDistinctTunnel(TunnelInfo old, List<TunnelInfo> candidates, Random rnd) {
        if (old == null || candidates.isEmpty()) return old;
        List<TunnelInfo> distinct = new ArrayList<>(candidates.size());
        for (TunnelInfo t : candidates) {
            if (t != old) distinct.add(t);
        }
        if (distinct.isEmpty()) return old;
        return distinct.get(rnd.nextInt(distinct.size()));
    }

    /**
     * <p>Why a send to a destination whose LeaseSet was not found locally is being
     * suppressed, or that it is not. The two suppressions are the same action
     * (fail the send now, let the caller's own retransmits try again) with
     * opposite lifetimes, so they are counted separately: a lookup that is
     * running is routine deduplication, a cooldown is a destination we have
     * decided we cannot reach.
     *
     * @since 0.9.72+
     */
    enum LsSkip {
        /** <p>No suppression: run the lookup and send. */
        NONE,
        /** <p>A LeaseSet lookup for this destination is running; skip to deduplicate it. */
        IN_FLIGHT,
        /** <p>A prior lookup left a cooldown that has not expired; skip to avoid a flood. */
        COOLDOWN
    }

    /**
     * <p>Decide whether a send to a destination whose LeaseSet was not found
     * locally is suppressed, and why.
     * <p>
     * A cooldown is a decision about the <em>destination</em>, so it suppresses
     * every send until it expires. An in-flight lookup is a decision about the
     * <em>work</em>, so it suppresses only while the search runs: the marker is
     * cleared when the search completes, and a destination that resolves in half
     * a second is therefore off the wire for half a second. Suppressing on a
     * fixed interval instead - the shape this replaces - is what made a page
     * load: the first request started a search, and its parallel asset requests
     * were failed for the whole interval even after the search had succeeded.
     *
     * @param cooldownEnd end time of the fail cooldown, or null if none (epoch ms)
     * @param inFlightEnd end time of the in-flight lookup marker, or null if none
     *                    (epoch ms)
     * @param now current time in ms
     * @return the suppression decision, never null
     * @since 0.9.72+
     */
    static LsSkip leaseSetSendSkip(Long cooldownEnd, Long inFlightEnd, long now) {
        if (cooldownEnd != null && now < cooldownEnd) {return LsSkip.COOLDOWN;}
        if (inFlightEnd != null && now < inFlightEnd) {return LsSkip.IN_FLIGHT;}
        return LsSkip.NONE;
    }

    /**
     * <p>How long to suppress sends to a destination after a LeaseSet lookup
     * failed.
     * <p>
     * Only a lookup that learned something earns the long cooldown: one that
     * proved the destination unusable - negatively cached forever, so an
     * unsupported signature type no retry can fix - or a search that ran its
     * whole window and came back empty. A lookup that never asked the
     * network - throttled, dropped, no peers to query, a negative-cache
     * shortcut - is a statement about this router's momentary load, and
     * blackholing a destination for the full period on that basis is the
     * failure this replaces.
     *
     * @param provedUnusable true when the destination is negatively cached
     *                       forever, so no search can succeed
     * @param lookupTimeMs how long the lookup ran before failing, 0 when no
     *                     search was started
     * @param lookupWindowMs the window a full search is given, i.e. the
     *                       caller's lookup timeout
     * @return cooldown in ms, {@link #LS_FAIL_COOLDOWN_MS} for a lookup that
     *         learned something, {@link #LS_TRANSIENT_FAIL_COOLDOWN_MS} otherwise
     * @since 0.9.72+
     */
    static long failCooldownMs(boolean provedUnusable, long lookupTimeMs, long lookupWindowMs) {
        if (provedUnusable) {return LS_FAIL_COOLDOWN_MS;}
        if (lookupTimeMs >= lookupWindowMs - LOOKUP_WINDOW_SLACK_MS) {return LS_FAIL_COOLDOWN_MS;}
        return LS_TRANSIENT_FAIL_COOLDOWN_MS;
    }

    /**
     * <p>Pure decision: is a background LeaseSet refresh already marked for this
     * destination, so a further send must not start another search?
     * <p>A client-initiated LeaseSet search is deliberately not deduplicated by
     * the NetDb facade (see FloodfillNetworkDatabaseFacade#search), so without a
     * marker of our own every message to a destination with an expiring LeaseSet
     * pays for a full iterative search.
     *
     * @param stamp the destination's suppression end time in ms since the epoch,
     *              or null if no refresh is marked
     * @param now the current clock time, in ms since the epoch
     * @return true while the marker is in force
     * @since 0.9.72+
     */
    static boolean leaseSetRefreshInFlight(Long stamp, long now) {
        return stamp != null && stamp > now;
    }

    /**
     * <p>Prunes last-valid timestamps older than the transient-gap grace window
     * plus one cleanup interval (so a two-minute slack is kept).
     *
     * @param ctx the router context for current time.
     * @param mc  the last-valid cache to clean.
     * @since 0.9.71+
     */
    private static void cleanLsLastValid(final RouterContext ctx, final Map<Hash, Long> mc) {
        final long cutoff = ctx.clock().now() - TRANSIENT_GAP_GRACE_MS - CLEAN_INTERVAL;
        mc.entrySet().removeIf(e -> e.getValue() < cutoff);
    }

    /**
     * <p>Prunes in-flight LeaseSet lookup markers whose stamped end has passed, so
     * a lookup whose completion callback never ran cannot suppress a destination
     * forever.
     *
     * @param ctx the router context for current time.
     * @param mc  the in-flight marker cache to clean.
     * @since 0.9.72+
     */
    private static void cleanLsLookupInFlight(final RouterContext ctx, final Map<Hash, Long> mc) {
        final long now = ctx.clock().now();
        mc.entrySet().removeIf(e -> e.getValue() < now);
    }

    /**
     * <p>Prunes LeaseSet refresh suppression markers whose window has passed, so a
     * refresh whose completion callback never ran cannot keep a destination from
     * being refreshed.
     *
     * @param ctx the router context for current time.
     * @param mc  the refresh marker cache to clean.
     * @since 0.9.72+
     */
    private static void cleanLsRefreshInFlight(final RouterContext ctx, final Map<Hash, Long> mc) {
        final long now = ctx.clock().now();
        mc.entrySet().removeIf(e -> e.getValue() < now);
    }

    /**
     * <p>Internal timer event that periodically cleans all caches.
     */
    private class OCMOSJCacheCleaner extends SimpleTimer2.TimedEvent {
        /**
         * <p>Schedules the cleanup event on the router's simple timer.
         */
        public OCMOSJCacheCleaner() { super(_context.simpleTimer2()); }
        /**
         * <p>Clean all caches and reschedule the cleanup timer.
         */
        @Override
        public void timeReached() {
            cleanLeaseSetCache(_context, leaseSetCache);
            cleanLeaseCache(leaseCache);
            cleanTunnelCache(_context, tunnelCache);
            cleanTunnelCache(_context, backloggedTunnelCache);
            cleanTunnelCache(_context, stalledTunnelCache);
            // Remove stale tunnel start times for tunnels no longer cached
            tunnelStartTime.keySet().removeIf(k -> !tunnelCache.containsKey(k));
            // Drop warn throttles for pairs that have not been saturated for a while
            long warnCutoff = _context.clock().now() - ROTATION_WARN_KEEP_MS;
            rotationWarnTime.entrySet().removeIf(e -> e.getValue() < warnCutoff);
            cleanReplyCache(_context, lastReplyRequestCache);
            cleanReplyCache(_context, replyLeaseSetSentOn);
            cleanMultihomedCache(_context, multihomedCache);
            cleanLsFailCooldown(_context, lsFailCooldown);
            cleanLsLastValid(_context, lsLastValid);
            cleanLsLookupInFlight(_context, lsLookupInFlight);
            cleanLsRefreshInFlight(_context, lsRefreshInFlight);
            schedule(CLEAN_INTERVAL);
        }
    }
}
