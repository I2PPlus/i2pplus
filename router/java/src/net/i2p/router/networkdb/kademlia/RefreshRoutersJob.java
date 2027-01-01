package net.i2p.router.networkdb.kademlia;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.Deque;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Random;
import java.util.Set;

import net.i2p.data.DataHelper;
import net.i2p.data.Hash;
import net.i2p.data.router.RouterAddress;
import net.i2p.data.router.RouterInfo;
import net.i2p.router.CommSystemFacade.Status;
import net.i2p.router.JobImpl;
import net.i2p.router.Router;
import net.i2p.router.RouterContext;
import net.i2p.util.Log;
import net.i2p.util.SimpleTimer2;
import net.i2p.util.VersionComparator;

/**
 * <p>RefreshRoutersJob performs router info refresh operations periodically.
 * <p>
 * After startup, refetches router infos, prioritizing floodfill routers,
 * to keep the network database fresh and healthy. This class tries to balance
 * load and avoid overload by controlling timing and refresh intervals.
 *
 * @since 0.8.9
 */
class RefreshRoutersJob extends JobImpl {
    /** <p>Logger for this class. */
    private final Log _log;
    /** <p>The facade whose routers are refreshed. */
    private final FloodfillNetworkDatabaseFacade _facade;
    /**
     * <p>The routers still to visit this cycle, highest-value first. A deque, not
     * an ArrayList: the job drains from the head a few at a time, and
     * {@code ArrayList.remove(0)} shifts every remaining element - up to the
     * whole netdb - on each visit.
     */
    private Deque<Hash> _routers;

    /** <p>How long to wait before restarting a stalled refresh - 1 minute. */
    private long _restartDelayMs = 60 * 1000L;

    /** <p>Shared instance, for the jitter and delays below. */
    private static final Random _random = new Random();

    /**
     * <p>Stores the network database and the log the refresh runs under.
     *
     * @param ctx the router context
     * @param facade the network database the job refetches router infos through
     */
    public RefreshRoutersJob(RouterContext ctx, FloodfillNetworkDatabaseFacade facade) {
        super(ctx);
        _log = ctx.logManager().getLog(RefreshRoutersJob.class);
        _facade = facade;
    }

    /**
     * <p>Name of this job.
     *
     * @return the name this job is listed under in the job queue and the logs,
     *         "Refresh NetDb Routers"
     */
    @Override
    public String getName() {
        return "Refresh NetDb Routers";
    }

    /**
     * <p>Entry point for the job execution.
     * Performs checks and delegates detailed router refresh logic.
     */
    @Override
    public void runJob() {
        if (!shouldRunJob()) {
            logSuspendedReason();
            scheduleNextRunRandom();
            return;
        }

        initializeRouterListIfNeeded();

        if (_routers == null || _routers.isEmpty()) {
            adjustRestartDelayBasedOnNetDbCount();
            logRefreshCompletion();
            requeue(_restartDelayMs);
            _routers = null;
            return;
        }

        processNextRouterForRefresh();
        scheduleNextRunRandom();
    }

    /**
     * <p>Checks if conditions are suitable for running the refresh job.
     * @return whether run job
     */
    private boolean shouldRunJob() {
        RouterContext ctx = getContext();
        return _facade.isInitialized()
            && ctx.jobQueue().getMaxLag() < 500
            && ctx.commSystem().getStatus() != Status.DISCONNECTED
            && ctx.router().getUptime() > 60 * 1000L;
    }

    /**
     * <p>Logs job suspension reasons if not running.
     */
    private void logSuspendedReason() {
        RouterContext ctx = getContext();
        if (ctx.jobQueue().getMaxLag() > 500)
            if (_log.shouldInfo()) {
                _log.info("Job lag over 500ms, suspending Refresh Routers job");
            }
        else if (ctx.commSystem().getStatus() == Status.DISCONNECTED)
            if (_log.shouldInfo()) {
                _log.info("Network disconnected, suspending Refresh Routers job");
            }
    }

    /**
     * <p>Score a peer for refresh priority.
     * Higher score = refresh sooner (high-value peers first).
     *
     * @param peer the router to score from its RouterInfo in the local NetDb
     * @return the score, 0 when the router is not cached locally or has no valuable capability
     * @since 0.9.70
     */
    private int scorePeer(Hash peer) {
        RouterContext ctx = getContext();
        RouterInfo ri = ctx.netDb().lookupRouterInfoLocally(peer);
        if (ri == null) return 0;
        int score = 0;
        String cap = ri.getCapabilities();
        if (cap != null) {
            if (cap.indexOf(Router.CAPABILITY_REACHABLE) >= 0) score += 10;
            if (cap.indexOf(FloodfillNetworkDatabaseFacade.CAPABILITY_FLOODFILL) >= 0) score += 5;
        }
        String bw = ri.getBandwidthTier();
        if (bw != null) {
            if (bw.equals("X")) score += 8;
            else if (bw.equals("P")) score += 6;
            else if (bw.equals("O")) score += 4;
        }
        return score;
    }

    /**
     * <p>Initializes the router list with floodfill routers sorted first,
     * then all other routers sorted by performance score.
     */
    private void initializeRouterListIfNeeded() {
        if (_routers == null || _routers.isEmpty()) {
            // Create defensive copies to avoid ConcurrentModificationException
            List<Hash> floodfills = new ArrayList<>(_facade.getFloodfillPeers());
            Set<Hash> allRouters = new HashSet<>(_facade.getAllRouters());
            allRouters.removeAll(floodfills);
            // Sort non-floodfill peers by score so high-value peers are refreshed first
            // Compute scores once to avoid TimSort contract violations when RouterInfo changes during sort
            List<Hash> nonFloodfills = new ArrayList<>(allRouters);
            final Map<Hash, Integer> scores = new HashMap<>(nonFloodfills.size());
            for (Hash h : nonFloodfills) {
                scores.put(h, scorePeer(h));
            }
            Collections.sort(nonFloodfills, new Comparator<Hash>() {
                /**
                 * <p>Compare two routers by precomputed refresh score, highest first.
                 */
                public int compare(Hash a, Hash b) {
                    int sa = scores.getOrDefault(a, 0);
                    int sb = scores.getOrDefault(b, 0);
                    return Integer.compare(sb, sa);
                }
            });
            _routers = new ArrayDeque<>(floodfills.size() + nonFloodfills.size());
            _routers.addAll(floodfills);
            _routers.addAll(nonFloodfills);

            if (_log.shouldInfo()) {
                _log.info("To check: " + floodfills.size()
                    + " Floodfills and " + nonFloodfills.size() + " non-Floodfills");
            }
        }
    }

    /**
     * <p>Adjust _restartDelayMs based on known router count and uptime.
     */
    private void adjustRestartDelayBasedOnNetDbCount() {
        int netDbCount = getContext().netDb().getKnownRouters();
        long uptime = getContext().router().getUptime();
        if (uptime < 60 * 60 * 1000L) {
            _restartDelayMs = 30 * 1000L;
        } else if (netDbCount > 10000) {
            _restartDelayMs *= 3;
        } else if (netDbCount > 6000) {
            _restartDelayMs *= 2;
        }
    }

    /**
     * <p>Logs completion message when refresh cycle finishes.
     */
    private void logRefreshCompletion() {
        int netDbCount = getContext().netDb().getKnownRouters();
        if (netDbCount > 10000) {
            if (_log.shouldInfo())
                _log.info("Finished refreshing NetDb -> Over 10000 known routers * Job will rerun in " +
                          DataHelper.formatDuration(_restartDelayMs));
        } else {
            if (_log.shouldInfo())
                _log.info("Finished refreshing NetDb routers -> Job will rerun in " +
                          DataHelper.formatDuration(_restartDelayMs));
        }
    }

    /**
     * <p>Processes the next router(s) in the list to determine whether to refresh their info.
     * Processes up to {@code router.refreshBatchSize} routers (default 5) per invocation for faster coverage.
     * @since 0.9.70
     */
    private void processNextRouterForRefresh() {
        RouterContext ctx = getContext();
        int processed = 0;
        int maxPerCycle = ctx.getProperty("router.refreshBatchSize", 5);
        while (processed < maxPerCycle) {
            Hash routerHash;
            synchronized (this) {
                if (_routers == null || _routers.isEmpty()) return;
                routerHash = _routers.pollFirst();
            }

            if (routerHash == null) continue;
            if (routerHash.equals(ctx.routerHash())) continue;

            RouterInfo ri = ctx.netDb().lookupRouterInfoLocally(routerHash);
            if (ri == null) continue;

            if (shouldRefreshRouter(ri, routerHash)) {
                performRouterRefresh(routerHash, ri);
                processed++;
            }
        }
    }

    /**
     * <p>Determines whether to refresh the given router info.
     * Includes checks for age, version, capabilities, and context properties.
     *
     * @param ri the router info whose age and capabilities are examined
     * @param _routerHash unused, the hash is taken from ri instead
     * @return true if the router has been published longer than its age threshold
     */
    private boolean shouldRefreshRouter(RouterInfo ri, Hash _routerHash) {
        RouterContext ctx = getContext();
        long now = ctx.clock().now();
        long age = now - ri.getPublished();

        int netDbCount = ctx.netDb().getKnownRouters();
        long uptime = ctx.router().getUptime();

        String version = ri.getVersion();
        Hash us = ctx.routerHash();
        boolean isUs = us.equals(ri.getIdentity().getHash());
        boolean isFloodfill = ctx.netDb().floodfillEnabled();
        boolean isHidden = ctx.router().isHidden();

        // Uninteresting routers filter
        boolean uninteresting = (ri.getCapabilities().contains(Character.toString(Router.CAPABILITY_UNREACHABLE))
                                || ri.getCapabilities().contains(Character.toString(Router.CAPABILITY_BW12))
                                || ri.getCapabilities().contains(Character.toString(Router.CAPABILITY_BW32))
                                || VersionComparator.comp(version, "0.9.64") < 0)
                                && netDbCount > 5000
                                && uptime > 15 * 60 * 1000L
                                && !isHidden
                                && !isUs;

        boolean refreshUninteresting = ctx.getBooleanProperty("router.refreshUninteresting");
        int routerAgeThreshold = getRouterAgeThreshold(uninteresting, refreshUninteresting, netDbCount, uptime, isFloodfill);

        return age > routerAgeThreshold;
    }

    /**
     * <p>Returns the router age threshold in milliseconds for refresh decision.
     *
     * @param uninteresting true for a router flagged unreachable, low bandwidth, or old version
     * @param refreshUninteresting the router.refreshUninteresting property, true to refresh those
     *                             routers on the normal schedule
     * @param netDbCount the routers we know, a larger NetDb gets a longer threshold
     * @param _uptime unused, the caller has already applied the uptime gate
     * @param isFloodfill true if we are a floodfill, which uses the longer thresholds
     * @return the age in milliseconds a router must exceed before it is refreshed again
     */
    private int getRouterAgeThreshold(boolean uninteresting, boolean refreshUninteresting, int netDbCount,
                                      long _uptime, boolean isFloodfill) {
        final int FIFTEEN_MINUTES = 15 * 60 * 1000;
        final int RAPID_SCAN = 10 * 60 * 1000;

        if (uninteresting && !refreshUninteresting) {
            return RAPID_SCAN;
        } else {
            if (refreshUninteresting || !isFloodfill) {
                return FIFTEEN_MINUTES;
            } else if (netDbCount > 6000) {
                return 8 * 60 * 60 * 1000;
            } else if (netDbCount > 4000) {
                return 6 * 60 * 60 * 1000;
            } else {
                return FIFTEEN_MINUTES;
            }
        }
    }

    /**
     * <p>Performs the router refresh operation by calling the facade search with proper timeout.
     *
     * @param routerHash the router to look up again
     * @param ri its current router info, used for the reverse DNS lookup and the log line
     */
    private void performRouterRefresh(Hash routerHash, RouterInfo ri) {
        RouterContext ctx = getContext();
        long uptime = ctx.router().getUptime();
        String refreshTimeoutProp = ctx.getProperty("router.refreshTimeout");
        boolean enableReverseLookups = ctx.commSystem().enableReverseLookups();
        int refreshTimeoutSeconds;

        if (refreshTimeoutProp != null) {
            try {refreshTimeoutSeconds = Integer.parseInt(refreshTimeoutProp);}
            catch (NumberFormatException nfe) {refreshTimeoutSeconds = 20;}
        } else {
            if (uptime < 60 * 60 * 1000L) {refreshTimeoutSeconds = 20;}
            else if (uptime < 8 * 60 * 60 * 1000L) {refreshTimeoutSeconds = 15;}
            else {refreshTimeoutSeconds = 10;}
        }

        // Reverse DNS lookup leveraging CommSystemFacadeImpl cache
        if (enableReverseLookups && uptime > 30 * 1000L) {
            RouterAddress address = null;
            for (RouterAddress ra : ri.getAddresses()) {
                if (ra.getTransportStyle().contains("SSU")) {
                    address = ra;
                    break;
                }
            }
            if (address != null) {
                String ipAddress = address.getHost();
                if (ipAddress != null && !ipAddress.isEmpty()) {
                    // Use the CommSystemFacadeImpl's reverse DNS cache and lookup method
                    String rdns = ctx.commSystem().getCanonicalHostName(ipAddress);
                    if (_log.shouldInfo()) {
                        _log.info("Reverse DNS for " + ipAddress + ": " + rdns);
                    }
                }
            }
        }

        if (_log.shouldInfo()) {
            _log.info(refreshRow(refreshTimeoutSeconds, routerHash.toShortBase64(),
                                 DataHelper.formatTime(ri.getPublished())));
        }

        _facade.search(routerHash, null, null, refreshTimeoutSeconds * 1000L, false);
    }

    /**
     * <p>Builds the one-line INFO row for one router refresh. The job refreshes
     * one router per run at a 1.5-6.5 s requeue, so every rendered line this row
     * spends is 600-1,400 lines an hour: the breakdown rides the subject line.
     *
     * @param timeoutSeconds how long the refresh search waits before it gives up
     * @param routerHash the short base64 hash of the router being refreshed
     * @param published the publish date of the RouterInfo we hold, already
     *                  formatted for the reader's own zone
     * @return the log row, on one line, with the router hash bracketed for the
     *         console log linkifier
     * @since 0.9.72+
     */
    static String refreshRow(int timeoutSeconds, String routerHash, String published) {
        return "Refreshing router [" + routerHash + "] -> Timeout: " + timeoutSeconds +
               "s * Published: " + published;
    }

    /**
     * <p>Schedules the next run of the job with randomized delay.
     * Delay depends on router count, system load, and configured properties.
     */
    private void scheduleNextRunRandom() {
        RouterContext ctx = getContext();
        int netDbCount = ctx.netDb().getKnownRouters();

        int baseDelay = (1500 * (_random.nextInt(3) + 1))
                + _random.nextInt(1000)
                + _random.nextInt(1000)
                + (_random.nextInt(1000) * (_random.nextInt(3) + 1));

        String refreshProp = ctx.getProperty("router.refreshRouterDelay");

        if (netDbCount > 10000) {
            baseDelay *= 10;
            if (_log.shouldDebug()) {
                _log.debug("Over 10000 known peers -> Queuing the next RouterInfo check in " +
                           DataHelper.formatDuration(baseDelay));
            }
            requeue(baseDelay);
            return;
        }

        if (refreshProp == null) {
            // Adjust delay based on load and netDb count
            if (ctx.jobQueue().getMaxLag() > 150 || ctx.throttle().getMessageDelay() > 750) {
                baseDelay *= (_random.nextInt(3) + 1);
            } else if (netDbCount < 500 || ctx.router().getUptime() < 30 * 60 * 1000L) {
                baseDelay = Math.max(Math.min(baseDelay - 6000, baseDelay - _random.nextInt(7000)),
                                     300 + _random.nextInt(150));
            } else if (netDbCount < 1000) {
                baseDelay = Math.max(baseDelay - _random.nextInt(1250) - _random.nextInt(1250),
                                     400 + _random.nextInt(150));
            } else if (netDbCount < 2000) {
                baseDelay -= _random.nextInt(750) / (_random.nextInt(3) + 1);
            } else {
                baseDelay -= ((_random.nextInt(750) / (_random.nextInt(3) + 1)) * _random.nextInt(6) + 1);
            }
            if (_log.shouldDebug()) {
                _log.debug("Next RouterInfo check in " + baseDelay + "ms");
            }
            requeue(baseDelay);
        } else {
            int delay;
            try {delay = Integer.parseInt(refreshProp);}
            catch (NumberFormatException nfe) {delay = 15000;}
            if (_log.shouldDebug()) {
                _log.debug("Next RouterInfo check in " + delay + "ms");
            }
            requeue(delay);
        }
    }

    /** <p>Disconnects a router whose refresh has stalled. */
    private class Disconnector extends SimpleTimer2.TimedEvent {
        /** <p>The router to disconnect. */
        private final Hash h;
        /**
         * <p>Force a disconnect for the peer on refresh timeout.
         *
         * @param h the peer to disconnect if its refresh does not finish in time
         */
        public Disconnector(Hash h) {super(getContext().simpleTimer2()); this.h = h;}
        /**
         * <p>Disconnect the peer when the refresh timeout is reached.
         */
        public void timeReached() {getContext().commSystem().forceDisconnect(h, "Routers refresh timeout");}
    }

}
