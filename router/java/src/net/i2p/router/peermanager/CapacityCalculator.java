package net.i2p.router.peermanager;

import net.i2p.data.router.RouterInfo;
import net.i2p.router.NetworkDatabaseFacade;
import net.i2p.router.Router;
import net.i2p.router.RouterContext;
import net.i2p.router.networkdb.kademlia.FloodfillNetworkDatabaseFacade;
import net.i2p.stat.Rate;
import net.i2p.stat.RateAverages;
import net.i2p.stat.RateStat;

/**
 * <p>Estimate how many of our tunnels the peer can join per hour.
 * <p>
 * Combines measured tunnel accept/reject/fail rates across three time windows
 * (10 min, 1 hour, 1 day) with capability-based penalties and bonuses
 * (congestion caps, unreachable, established connection, XOR distance).
 * Peers with no recent activity (tooOld) default to 1 tunnel/hour.
 * New peers receive a time-based penalty that ramps from PENALTY_NEW down to 0
 * over the first 2 hours of observed lifetime.
 * A peer whose last send to us failed is penalised, and penalised further while
 * that failure is under 30 minutes old.
 */
class CapacityCalculator {

    /** <p>Prevents instantiating the utility class. */
    private CapacityCalculator() {}

    /** <p>Property for bonus applied to peers in the same country. */
    public static final String PROP_COUNTRY_BONUS = "profileOrganizer.sameCountryBonus";

    /** <p>Used to adjust each period so that we keep trying to expand the peer's capacity. */
    static final long GROWTH_FACTOR = 5;

    /** <p>The calculator estimates over a 1 hour period. */
    private static long ESTIMATE_PERIOD = 60*60*1000L;

    /**
     * <p>Bonus for a peer we are connected to. The total of all the
     * bonuses stays under 4, since bad peers start at 1 and the base is 5.
     */
    private static final double BONUS_ESTABLISHED = 0.65;
    /** <p>Bonus for a peer close in XOR distance. */
    private static final double BONUS_XOR = .25;
    /** <p>Penalty for a peer never tried. */
    private static final double PENALTY_NEW = 4;
    /** <p>Penalty for a peer marked unreachable. */
    private static final double PENALTY_UNREACHABLE = 3;
    /** <p>Penalty for a peer with no router info. */
    private static final double PENALTY_NO_RI = 4;
    /** <p>Penalty for a peer with the low bandwidth flag. */
    private static final double PENALTY_L_CAP = 3;
    /** <p>Penalty for a peer without the reachable flag. */
    private static final double PENALTY_NO_R_CAP = 2;
    /** <p>Penalty for a peer with the unreachable flag. */
    private static final double PENALTY_U_CAP = 3;
    /**
     * <p>Penalty when the peer's last send to us failed - it did not answer something
     * we sent it, the strongest sign we have that it will not answer a tunnel build
     * either.
     */
    static final double PENALTY_LAST_SEND_FAIL = 4;
    /** <p>Config key for the moderate congestion penalty. */
    private static final String PROP_D_CAP = "router.penaltyCapD";
    /** <p>Default penalty for moderate congestion. */
    private static final double PENALTY_CAP_D = 2.5;
    /** <p>Config key for the severe congestion penalty. */
    private static final String PROP_E_CAP = "router.penaltyCapE";
    /** <p>Default penalty for severe congestion. */
    private static final double PENALTY_CAP_E = 4.75;
    /**
     * <p>Extra penalty while a failed send is under 30 minutes old, on top of
     * {@link #PENALTY_LAST_SEND_FAIL}.
     */
    static final double PENALTY_RECENT_SEND_FAIL = 4;

    /** <p>Config text the cached D penalty was parsed from. */
    private static String _cachedDcapProp;
    /** <p>Cached moderate congestion penalty. */
    private static double _cachedDcap = PENALTY_CAP_D;
    /** <p>Config text the cached E penalty was parsed from. */
    private static String _cachedEcapProp;
    /** <p>Cached severe congestion penalty. */
    private static double _cachedEcap = PENALTY_CAP_E;

    /**
     * <p>Get the D-cap penalty, cached to avoid repeated Double.parseDouble.
     * @param ctx the router context, source of the d-cap property
     * @return the cached dcap
     */
    private static double getCachedDcap(RouterContext ctx) {
        String p = ctx.getProperty(PROP_D_CAP);
        if (p != null ? p.equals(_cachedDcapProp) : _cachedDcapProp == null) {return _cachedDcap;}
        _cachedDcapProp = p;
        if (p != null) {
            try {_cachedDcap = Double.parseDouble(p);}
            catch (NumberFormatException nfe) {_cachedDcap = PENALTY_CAP_D;}
        } else {_cachedDcap = PENALTY_CAP_D;}
        return _cachedDcap;
    }

    /**
     * <p>Get the E-cap penalty, cached to avoid repeated Double.parseDouble.
     * @param ctx the router context, source of the e-cap property
     * @return the cached ecap
     */
    private static double getCachedEcap(RouterContext ctx) {
        String p = ctx.getProperty(PROP_E_CAP);
        if (p != null ? p.equals(_cachedEcapProp) : _cachedEcapProp == null) {return _cachedEcap;}
        _cachedEcapProp = p;
        if (p != null) {
            try {_cachedEcap = Double.parseDouble(p);}
            catch (NumberFormatException nfe) {_cachedEcap = PENALTY_CAP_E;}
        } else {_cachedEcap = PENALTY_CAP_E;}
        return _cachedEcap;
    }

    /** <p>Bonus when the last send to the peer succeeded. */
    private static final double BONUS_LAST_SEND_SUCCESS = 1;
    /** <p>Bonus for a recent send success. */
    private static final double BONUS_RECENT_SEND_SUCCESS = 1;
    /**
     * <p>Bonus for a peer that is not a floodfill. A bonus for the others,
     * not a penalty for floodfills, keeps the floodfills at the default.
     */
    private static final double BONUS_NON_FLOODFILL = 1.0;

    /**
     * <p>Calculate the capacity for the given peer profile.
     *
     * @param profile the peer profile
     * @return the calculated capacity
     */
    public static double calc(PeerProfile profile) {
        double capacity;
        RouterContext context = profile.getContext();
        long now = context.clock().now();
        TunnelHistory history = profile.getTunnelHistory();
        RateStat acceptStat = profile.getTunnelCreateResponseTime();
        if (acceptStat == null) {
            // Never accepted or rejected a tunnel build request for us; there
            // is no tunnel response data to estimate capacity from.
            return 1.0d;
        }
        Router r = context.router();
        long down = (r != null) ? r.getEstimatedDowntime() : 0;
        long up = (r != null) ? r.getUptime() : 0;
        boolean enableAgeChecks = (down > 0 && down < 45*60*1000L) || up > 60*60*1000L;
        if (enableAgeChecks && tooOld(profile, now)) {
            capacity = 1;
        } else {
            RateStat rejectStat = history.getRejectionRate();
            RateStat failedStat = history.getFailedRate();

            double capacity10m = estimateCapacity(acceptStat, rejectStat, failedStat, 10*60*1000);
            // if we actively know they're bad, who cares if they used to be good?
            if (capacity10m <= 0) {
                capacity = 0;
            } else {
                double capacity60m = estimateCapacity(acceptStat, rejectStat, failedStat, 60*60*1000);
                double capacity1d  = estimateCapacity(acceptStat, rejectStat, failedStat, 24*60*60*1000);

                // now take into account recent tunnel rejections
                long cutoff = now - PeerManager.REORGANIZE_TIME_LONG;
                if (history.getLastRejectedProbabalistic() > cutoff) {
                    capacity10m /= 2;
                } else if (history.getLastRejectedTransient() > cutoff) {
                    // never happens
                    capacity10m /= 4;
                }

                capacity = capacity10m * 0.4 +
                           capacity60m * 0.5 +
                           capacity1d  * 0.1;
            }
        }

        // penalize new profiles
        if (enableAgeChecks) {
            long firstHeard = profile.getFirstHeardAbout();
            long ago = now - firstHeard;
            if (ago < 2*60*60*1000L)
                capacity -= PENALTY_NEW * (2*60*60*1000L - ago) /  (2*60*60*1000L);
        }
        // boost connected peers
        if (profile.isEstablished())
            capacity += BONUS_ESTABLISHED;

        // penalize unreachable peers
        if (profile.wasUnreachable())
            capacity -= PENALTY_UNREACHABLE;

        // credit non-floodfill to reduce conn limit issues at floodfills
        // TODO only if we aren't floodfill ourselves?
        // null for tests
        NetworkDatabaseFacade ndb =  context.netDb();
        if (ndb != null) {
            RouterInfo ri = (RouterInfo) ndb.lookupLocallyWithoutValidation(profile.getPeer());
            if (ri != null) {
                if (!FloodfillNetworkDatabaseFacade.isFloodfill(ri))
                    capacity += BONUS_NON_FLOODFILL;
                String caps = ri.getCapabilities();
                if (caps.indexOf(Router.CAPABILITY_REACHABLE) < 0)
                    capacity -= PENALTY_NO_R_CAP;
                if (caps.indexOf(Router.CAPABILITY_UNREACHABLE) >= 0)
                    capacity -= PENALTY_U_CAP;
                if (caps.indexOf(Router.CAPABILITY_BW32) >= 0)
                    capacity -= PENALTY_L_CAP;
                if (caps.indexOf(Router.CAPABILITY_CONGESTION_MODERATE) >= 0) {
                    double dcap = getCachedDcap(context);
                    capacity -= dcap;
                } else if (caps.indexOf(Router.CAPABILITY_CONGESTION_SEVERE) >= 0){
                    // Use E-cap penalty for recent RouterInfos (younger than 30 min).
                    // For older RouterInfos, the congestion report may be stale,
                    // so fall back to the milder D-cap penalty per proposal 162.
                    long riAge = context.clock().now() - ri.getPublished();
                    double sevPenalty = riAge < 30*60*1000L ? getCachedEcap(context) : getCachedDcap(context);
                    capacity -= sevPenalty;
                } else if (caps.indexOf(Router.CAPABILITY_NO_TUNNELS) >= 0) {
                    capacity = 0;
                }
            } else {
                capacity -= PENALTY_NO_RI;
            }
        }

        long lastGood = profile.getLastSendSuccessful();
        long lastBad = profile.getLastSendFailed();
        if (lastBad > lastGood) {
            capacity -= PENALTY_LAST_SEND_FAIL;
            // Recency is a property of the failure, not of the last success, and it
            // deepens the penalty rather than offsetting it: the peer that was answering
            // us until a minute ago is the one whose failure says most, not the one it
            // cancels out.
            if (lastBad > now - 30*60*1000L)
                capacity -= PENALTY_RECENT_SEND_FAIL;
        } else if (lastGood > 0) {
            capacity += BONUS_LAST_SEND_SUCCESS;
            if (lastGood > now - 30*60*1000L)
                capacity += BONUS_RECENT_SEND_SUCCESS;
        }

        // a tiny tweak to break ties and encourage closeness, -.25 to +.25
        capacity -= profile.getXORDistance() * (BONUS_XOR / 128);

        capacity += profile.getCapacityBonus();
        if (capacity < 0)
            capacity = 0;

        return capacity;
    }

    /**
     * <p>If we haven't heard from them in an hour, they aren't too useful.
     *
     * @param profile the peer profile whose activity is checked
     * @param now the current time in ms since epoch
     * @return true if the peer has not been active in the last hour
     */
    private static boolean tooOld(PeerProfile profile, long now) {
        return !profile.getIsActive(60*60*1000L, now);
    }

    /**
     * <p>Compute a tunnel accept capacity-per-hour for the given period
     * This is perhaps the most critical part of the peer ranking and selection
     * system, so adjust with great care and testing to ensure good network
     * performance and prevent congestion collapse.
     * <p>
     * The baseline or "growth factor" is 5.
     * Rejects will not reduce the baseline. Failures will.
     * Let A = accepts, R = rejects, F = fails.
     *
     * @param acceptStat Accept counter (1 = 1 accept)
     * @param rejectStat Reject counter (1 = 1 reject)
     * @param failedStat Failed counter (100 = 1 fail)
     * @param period the rate period in ms whose rates are evaluated
     * @return estimated and adjusted accepts per hour, for the given period
     *         which is, more or less, max(0, 5 + (A * (A / (A + 2R))) - (4 * F))
     */
    private static double estimateCapacity(RateStat acceptStat, RateStat rejectStat, RateStat failedStat, int period) {
        Rate curAccepted = acceptStat.getRate(period);
        Rate curRejected = rejectStat.getRate(period);
        Rate curFailed = failedStat.getRate(period);
        RateAverages ra = RateAverages.getTemp();

        double eventCount = 0;
        if (curAccepted != null) {
            eventCount = curAccepted.computeAverages(ra, false).getTotalEventCount();
            // Punish for rejections.
            // We don't want to simply do eventCount -= rejected or we get to zero with 50% rejection,
            // and we don't want everybody to be at zero during times of congestion.
            if (eventCount > 0 && curRejected != null) {
                long rejected = curRejected.computeAverages(ra,false).getTotalEventCount();
                if (rejected > 0)
                    eventCount *= eventCount / (eventCount + (2 * rejected));
            }
        }

        double stretch = ((double)ESTIMATE_PERIOD) / period;
        double val = eventCount * stretch;

        // Let's say a failure is 4 times worse than a rejection.
        // It's actually much worse than that, but with 2-hop tunnels and a 8-peer
        // fast pool, for example, you have a 1/7 chance of being falsely blamed.
        // We also don't want to drive everybody's capacity to zero, that isn't helpful.
        if (curFailed != null) {
            double failed = curFailed.computeAverages(ra, false).getTotalValues();
            if (failed > 0) {
                // .04 = 4.0 / 100.0 adjustment to failed
                val -= 0.04 * failed * stretch;
            }
        }

        val += GROWTH_FACTOR;

        if (val >= 0) {
            return val;
        } else {
            return 0.0d;
        }
    }
}
