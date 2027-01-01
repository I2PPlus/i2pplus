package net.i2p.router.tunnel.pool;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.Iterator;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;

import net.i2p.data.DataHelper;
import net.i2p.router.JobImpl;
import net.i2p.router.TunnelTestStatus;
import net.i2p.router.RouterContext;
import net.i2p.util.Log;

/**
 * <p>Handles tunnel expiration in two phases for graceful shutdown.
 * Uses batch processing to reduce job queue overhead.
 * First run removes tunnel from LeaseSet and triggers refresh.
 * Second run stops accepting data for the tunnel entirely.
 * Uses randomized early expiration with different timing for inbound vs outbound tunnels.
 *
 * @since 0.9.68+ Batch expiry
 */
class ExpireJob extends JobImpl {
    /** <p>The tunnels being expired, by tunnel key. */
    private static final ConcurrentHashMap<Long, TunnelExpiration> _expirations = new ConcurrentHashMap<>();
    /** <p>True while the job is scheduled. */
    private static volatile boolean _isScheduled = false;

    /** <p>Expiration window handled per run. */
    private static final long BATCH_WINDOW = 5 * 1000L;
    /** <p>How early outbound tunnels are replaced. */
    private static final long OB_EARLY_EXPIRE = 30*1000L;
    /** <p>How early inbound tunnels are replaced. */
    private static final long IB_EARLY_EXPIRE = OB_EARLY_EXPIRE + 7500;
    /**
     * <p>Keep tunnels alive for 10 minutes after LeaseSet refresh so clients
     * with cached (stale) LeaseSets can still connect using old tunnel IDs.
     */
    private static final long LEASESET_GRACE_PERIOD = 10 * 60 * 1000L;
    /**
     * <p>Longest an entry may stay in the map. With early expiration the
     * entries live about 21 minutes; the extra time covers clock skew
     * and slow job execution.
     */
    private static final long MAX_ENTRY_LIFETIME = 25 * 60 * 1000L;
    /** <p>Entries examined per normal run. */
    private static final int MAX_ITERATE_PER_RUN = 2000;
    /** <p>Entries examined when pools are short. */
    private static final int MAX_ITERATE_BACKED_UP = 5000;
    /** <p>Build failures counting as backed up. */
    private static final int BACKED_UP_THRESHOLD = 100;

    @Override
    public String getName() {return "Expire Local Tunnels";}

    /**
     * <p>Schedule a tunnel for batched expiration.
     * Applies randomized early expiration to reduce the chance of
     * LeaseSet/tunnel mismatch during the transition period.
     * If the tunnel is already scheduled with a later expiration (e.g. by
     * BuildExecutor at build completion), an earlier expiration set by the
     * caller on the config is merged in so early-expiry paths (slow-tunnel
     * removal, budget pruning) actually take effect.
     * @param ctx the router context
     * @param cfg the tunnel config to expire
     */
    public static void scheduleExpiration(RouterContext ctx, PooledTunnelCreatorConfig cfg) {
        Long key = getTunnelKey(cfg);
        if (key == null) {
            return;
        }
        TunnelExpiration existing = _expirations.get(key);
        if (existing != null) {
            // Callers (TunnelPoolManager.replaceSlowTunnels(), TunnelPool.pruneExcessTunnels())
            // set an explicit earlier expiration on the config before re-scheduling.
            // Honor the earliest, but never disturb a tunnel already in its phase 2
            // grace period (dropTime is final and phase 1 must not re-fire).
            long cfgExpire = cfg.getExpiration();
            if (cfgExpire > 0 && !existing.phase1Complete && cfgExpire < existing.expirationTime) {
                existing.expirationTime = cfgExpire;
            }
            return;
        }
        long expire = cfg.getExpiration();
        // Apply randomized early expiration so tunnels expire before their
        // official expiration time, giving LeaseSet refresh time to propagate
        TunnelPool pool = cfg.getTunnelPool();
        if (pool.getSettings().isInbound()) {
            if (pool.getSettings().isExploratory()) {
                expire -= IB_EARLY_EXPIRE + ctx.random().nextLong(IB_EARLY_EXPIRE);
            } else {
                // Non-exploratory (client) pools: wider early expiration window
                // (60-120s) spreads tunnel expirations over a 2-minute window
                // instead of the old 45s, preventing synchronized mass expiry.
                // Replacement builds are triggered in ExpireJob.phase1 BEFORE
                // tunnels are removed, so this is safe.
                expire -= 60*1000L + ctx.random().nextLong(60*1000L);
            }
        } else {
            if (pool.getSettings().isExploratory()) {
                expire -= OB_EARLY_EXPIRE + ctx.random().nextLong(OB_EARLY_EXPIRE);
            } else {
                expire -= 60*1000L + ctx.random().nextLong(60*1000L);
            }
        }
        cfg.setExpiration(expire);
        // Keep tunnel alive for 10 minutes after phase 1 (LeaseSet refresh)
        // so clients with cached LeaseSets can still connect using old tunnel IDs.
        long dropAfter = expire + LEASESET_GRACE_PERIOD;
        long now = ctx.clock().now();
        TunnelExpiration te = new TunnelExpiration(cfg, key, expire, dropAfter, now);
        _expirations.put(key, te);

        Log log = ctx.logManager().getLog(ExpireJob.class);
        if (log.shouldInfo()) {
            log.info(expirationLine(key, expire, dropAfter, now));
        }

        synchronized (ExpireJob.class) {
            if (!_isScheduled) {
                _isScheduled = true;
                ExpireJob job = new ExpireJob(ctx);
                long delay = expire - now;
                if (delay < 0) delay = 0;
                if (delay > BATCH_WINDOW) delay = BATCH_WINDOW;
                job.getTiming().setStartAfter(now + delay);
                ctx.jobQueue().addJob(job);
            }
        }
    }

    /**
     * <p>The entry recording when a tunnel expires and when it is dropped for
     * good, as durations from now rather than raw epoch milliseconds.
     *
     * @param key the tunnel's id, as used in the expiration map
     * @param expire when phase 1 replaces the tunnel, in ms
     * @param dropAt when the tunnel is dropped, in ms
     * @param now the current time, in ms
     * @return the log entry, never null
     * @since 0.9.72+
     */
    static String expirationLine(long key, long expire, long dropAt, long now) {
        return "Scheduled expiration for TunnelID " + key + " -> Expires in: " +
               DataHelper.formatDuration(expire - now) + " * Drop in: " +
               DataHelper.formatDuration(dropAt - now);
    }

    /**
     * <p>Remove a tunnel from the expiration queue.
     * Called during pool shutdown to prevent memory leaks.
     * @param cfg config to remove
     * @since 0.9.69+
     */
    public static void removeFromExpiration(PooledTunnelCreatorConfig cfg) {
        if (cfg == null) return;
        Long key = getTunnelKey(cfg);
        if (key != null) {_expirations.remove(key);}
    }

    /**
     * <p>Get the unique key for this tunnel config.
     * Uses tunnel IDs when available; falls back to identity hash for
     * partially cleaned-up or zero-ID configs.
     * @param cfg the tunnel config whose expiration key is wanted; may be null
     * @return key or null
     * @since 0.9.69+
     */
    public static Long getTunnelKey(PooledTunnelCreatorConfig cfg) {
        if (cfg == null) return null;
        try {
            net.i2p.data.TunnelId recvIdObj = cfg.getReceiveTunnelId(0);
            net.i2p.data.TunnelId sendIdObj = cfg.getSendTunnelId(0);
            if (recvIdObj != null && sendIdObj != null) {
                long recvId = recvIdObj.getTunnelId();
                long sendId = sendIdObj.getTunnelId();
                if (recvId != 0 && sendId != 0) {
                    return Long.valueOf((recvId << 32) | (sendId & 0xFFFFFFFFL));
                }
            }
        } catch (Exception e) {
            // fall through to identity fallback
        }
        TunnelPool pool = cfg.getTunnelPool();
        int poolHash = (pool != null) ? System.identityHashCode(pool) : 0;
        return Long.valueOf(((long)poolHash << 32) | (System.identityHashCode(cfg) & 0xFFFFFFFFL));
    }

    /**
     * <p>Constructor for the batch job, with no tunnel config.
     *
     * @param ctx the router context
     */
    private ExpireJob(RouterContext ctx) {
        super(ctx);
    }

    public void runJob() {
        synchronized (ExpireJob.class) {
            _isScheduled = false;
        }
        long now = getContext().clock().now();
        // Always run phase 1/2: delaying LeaseSet refresh or dispatcher
        // removal by a global throttle eats the client early-expiry margin.
        // CPU is bounded by per-pool ensureSufficientTunnels gates
        // (15s healthy / 2s collapsed floor) and deficit-build cooldowns.
        Log log = getContext().logManager().getLog(ExpireJob.class);

        try {
            runPhase(log, now);
        } catch (Exception e) {
            log.error("ExpireJob crashed -> Rescheduling anyway to keep the lifecycle alive", e);
        }

        int remaining = _expirations.size();
        // Reschedule if there are remaining entries to process
        if (remaining > 0) {
            synchronized (ExpireJob.class) {
                if (!_isScheduled) {
                    _isScheduled = true;
                    ExpireJob nextJob = new ExpireJob(getContext());
                    nextJob.getTiming().setStartAfter(now + BATCH_WINDOW);
                    getContext().jobQueue().addJob(nextJob);
                }
            }
        }
    }

    /**
     * <p>Runs one expiration phase.
     *
     * @param log the logger for the phase
     * @param now the current time
     */
    private void runPhase(Log log, long now) {
        List<TunnelExpiration> readyToExpire = new ArrayList<>();
        List<TunnelExpiration> readyToDrop = new ArrayList<>();

        boolean isBackedUp = _expirations.size() > BACKED_UP_THRESHOLD;
        int maxIterate = isBackedUp ? MAX_ITERATE_BACKED_UP : MAX_ITERATE_PER_RUN;

        int iterated = 0;
        Iterator<Map.Entry<Long, TunnelExpiration>> it = _expirations.entrySet().iterator();
        while (it.hasNext()) {
            if (iterated++ >= maxIterate) {
                if (!isBackedUp) {
                    break;
                }
                if (iterated >= maxIterate * 2) {
                    break;
                }
            }

            Map.Entry<Long, TunnelExpiration> entry = it.next();
            TunnelExpiration te = entry.getValue();
            if (te == null) {
                it.remove();
                continue;
            }
            if (now - te.createdAt > MAX_ENTRY_LIFETIME) {
                if (log.shouldWarn()) {
                    log.warn("Evicting an orphaned ExpireJob entry " + te.tunnelKey +
                             " -> Past its maximum lifetime"
                             + "\n* Age: " + DataHelper.formatDuration(now - te.createdAt)
                             + " * Phase 1 complete: " + te.phase1Complete);
                }
                it.remove();
                continue;
            }
            if (te.expirationTime <= now && !te.phase1Complete) {
                readyToExpire.add(te);
            } else if (te.dropTime <= now && te.phase1Complete) {
                readyToDrop.add(te);
            }
        }

        // Trigger replacement builds BEFORE removing tunnels so the build pipeline
        // is primed when the pool shrinks.  Without this, removeTunnel() calls
        // ensureSufficientTunnels() which may not build if UNTESTED/TESTING tunnels
        // inflate the count — by then the pool has already lost a tunnel.
        // Rate limiting is entirely inside ensureSufficientTunnels() (per-pool).
        Set<TunnelPool> poolsToPreBuild = new HashSet<>();
        for (TunnelExpiration te : readyToExpire) {
            PooledTunnelCreatorConfig cfg = te.config;
            if (cfg == null) continue;
            TunnelPool pool = cfg.getTunnelPool();
            if (pool != null) {poolsToPreBuild.add(pool);}
        }
        for (TunnelPool pool : poolsToPreBuild) {
            pool.ensureSufficientTunnels();
        }

        Set<TunnelPool> poolsToRefresh = new HashSet<>();
        int extendedCount = 0;
        for (TunnelExpiration te : readyToExpire) {
            PooledTunnelCreatorConfig cfg = te.config;
            if (cfg == null) {
                te.phase1Complete = true;
                continue;
            }
            TunnelPool pool = cfg.getTunnelPool();
            if (pool == null) {
                te.phase1Complete = true;
                continue;
            }

            // Don't remove UNTESTED tunnels — they haven't been tested yet.
            // Removing them before testing creates a death spiral where every
            // new build is removed before it can prove itself, resulting in 0
            // safe tunnels and perpetual EMERGENCY builds.
            if (cfg.getTestStatus() == TunnelTestStatus.UNTESTED
                    && te.untestedExtensions < MAX_UNTESTED_EXTENSIONS) {
                te.untestedExtensions++;
                te.expirationTime = now + UNTESTED_EXTENSION_MS;
                // Bookkeeping, not a fault: extensions are bounded by
                // MAX_UNTESTED_EXTENSIONS and this fires for every young tunnel
                // in the pool. At INFO it was the largest single INFO source in
                // the router log.
                if (log.shouldDebug()) {
                    log.debug("Extending UNTESTED tunnel " + te.tunnelKey +
                        " (+" + UNTESTED_EXTENSION_MS + "ms, extension " +
                        te.untestedExtensions + "/" + MAX_UNTESTED_EXTENSIONS + ")");
                }
                extendedCount++;
                continue;
            }

            try {
                pool.removeTunnel(cfg);
            } catch (Exception e) {
                if (log.shouldWarn())
                    log.warn("Removing expired tunnel from pool failed -> Marking phase 1 done" +
                             " * Tunnel: " + te.tunnelKey + Log.errorWords(e));
                te.phase1Complete = true;
                continue;
            }
            poolsToRefresh.add(pool);
            te.phase1Complete = true;
            // Routine eviction bookkeeping (see the UNTESTED extension note).
            if (log.shouldDebug()) {
                log.debug("Phase 1 complete for tunnel " + te.tunnelKey +
                    " (removed from pool, LeaseSet refresh pending)");
            }
            // Never allow immediate phase 2 - always enforce grace period
            // even if the job runs late, to give clients with cached LeaseSets
            // time to transition to the new tunnels
        }
        if (extendedCount > 0 && log.shouldInfo()) {
            log.info("Extended " + extendedCount + " UNTESTED tunnels to allow testing");
        }

        // Refresh all affected pools so the LeaseSet is updated.
        // Uses non-forced refresh so the 5-minute REFRESH_THROTTLE
        // prevents cascading republishes on staggered tunnel expiries.
        for (TunnelPool pool : poolsToRefresh) {
            try {
                pool.refreshLeaseSet(false);
            } catch (Exception e) {
                if (log.shouldWarn())
                    log.warn("Refreshing leaseset failed -> Trying again on next pass" +
                             " * Pool: " + pool + Log.errorWords(e));
            }
        }

        for (TunnelExpiration te : readyToDrop) {
            PooledTunnelCreatorConfig cfg = te.config;
            if (cfg != null) {
                try {
                    getContext().tunnelDispatcher().remove(cfg);
                } catch (Exception e) {
                    if (log.shouldWarn())
                        log.warn("Removing expired tunnel from dispatcher failed -> " +
                                 "Continuing expiry" +
                                 "\n* Tunnel: " + te.tunnelKey + Log.errorWords(e));
                }
                // Routine eviction bookkeeping (see the UNTESTED extension note).
                if (log.shouldDebug()) {
                    log.debug("Phase 2 complete for tunnel " + te.tunnelKey +
                        " (removed from dispatcher)");
                }
            }
            _expirations.remove(te.tunnelKey);
        }

        if (log.shouldDebug() && (!readyToExpire.isEmpty() || !readyToDrop.isEmpty())) {
            log.debug("ExpireJob processed " + readyToExpire.size() + " phase 1, " +
                readyToDrop.size() + " phase 2, " + _expirations.size() + " remaining");
        }
    }

    /**
     * <p>Maximum number of times an UNTESTED tunnel's expiry can be extended
     * to give tests time to complete.  Each extension is {@link #UNTESTED_EXTENSION_MS}.
     */
    static final int MAX_UNTESTED_EXTENSIONS = 6;

    /**
     * <p>How long to extend an UNTESTED tunnel's expiry each time.
     * 30s gives the test pipeline enough time for one full test cycle.
     */
    static final long UNTESTED_EXTENSION_MS = 30 * 1000L;

    /** <p>One tunnel tracked for expiration. */
    private static class TunnelExpiration {
        /** <p>The tunnel's config. */
        final PooledTunnelCreatorConfig config;
        /** <p>The tunnel's key in the map. */
        final Long tunnelKey;
        /** <p>When the tunnel expires. */
        volatile long expirationTime;
        /** <p>When the tunnel was added to the map. */
        final long dropTime;
        /** <p>When the tunnel was created. */
        final long createdAt;
        /** <p>True once the first phase was done. */
        volatile boolean phase1Complete = false;
        /** <p>Extensions granted while untested. */
        int untestedExtensions = 0;

        /**
         * <p>Tracks one tunnel for expiration.
         *
         * @param cfg the tunnel's config
         * @param key the tunnel's key in the map
         * @param expire when the tunnel expires
         * @param drop when the tunnel was added to the map
         * @param created when the tunnel was created
         */
        TunnelExpiration(PooledTunnelCreatorConfig cfg, Long key, long expire, long drop, long created) {
            this.config = cfg;
            this.tunnelKey = key;
            this.expirationTime = expire;
            this.dropTime = drop;
            this.createdAt = created;
        }
    }
}
