package net.i2p.router.peermanager;

import net.i2p.data.router.RouterInfo;
import net.i2p.router.NetworkDatabaseFacade;
import net.i2p.router.Router;
import net.i2p.router.RouterContext;

/**
 * <p>Quantify how fast the peer is based on advertised bandwidth tier,
 * measured latency, congestion capability, and actual tunnel throughput.
 * <p>
 * Scoring:
 * - Base score from bandwidth tier (X=10000, P=5000, O=2500, N=1250, M=625, L=312, K=125)
 * - RTT penalty reduces score for high-latency peers (linear: factor = max(0.1, 1 - RTT/16s))
 * - Congestion caps (D=0.75x, E=0.50x) multiply down the effective speed
 * - Actual peak 1-min tunnel throughput adds to bandwidth tier estimate when available
 * - When no throughput data exists, the bandwidth-tier estimate stands alone
 * (freshness is handled by selection gates, not by eroding the score).
 */
class SpeedCalculator {

    /** <p>Not called, the calculator class is never instantiated. */
    private SpeedCalculator() {}

    /** <p>Base scores for profiled bandwidth tiers. */
    private static final double BASE_X = 10000;
    /** <p>Base speed score of a tier P peer. */
    private static final double BASE_P = 5000;
    /** <p>Base speed score of a tier O peer. */
    private static final double BASE_O = 2500;
    /** <p>Base speed score of a tier N peer. */
    private static final double BASE_N = 1250;
    /** <p>Base speed score of a tier M peer. */
    private static final double BASE_M = 625;
    /** <p>Base speed score of a tier L peer. */
    private static final double BASE_L = 312;
    /** <p>Base speed score of a tier K peer. */
    private static final double BASE_K = 125;
    /** <p>Base speed score of an untracked peer. */
    private static final double BASE_UNKNOWN = 100;

    /** <p>RTT threshold where speed is fully penalized (16s). */
    private static final double MAX_RTT = 16000;

    /** <p>Congestion capability multipliers. */
    private static final double CONGESTION_D = 0.75;
    /** <p>Factor penalizing a congested peer. */
    private static final double CONGESTION_E = 0.50;

    /**
     * <p>Calculate the estimated speed score for the given peer.
     *
     * @param profile the peer to score, read for its bandwidth tier, average RTT and peak 1-minute tunnel throughput
     * @return the score in bytes per second, never negative
     */
    public static double calc(PeerProfile profile) {
        RouterContext context = profile.getContext();
        double baseScore = getBaseScore(context, profile);
        double rttFactor = getRTTFactor(profile);
        double congestionFactor = getCongestionFactor(context, profile);

        double estimatedSpeed = baseScore * rttFactor * congestionFactor;
        double actualThroughput = profile.getPeakTunnel1mThroughputKBps() * 1024d;

        double speed;
        if (actualThroughput > 0) {
            // Peer has proven throughput — use it as additive bonus.
            // The tier estimate provides the floor, measured throughput
            // rewards peers that actually deliver beyond their tier.
            speed = estimatedSpeed + actualThroughput;
        } else {
            // No throughput data: the bandwidth-tier estimate IS the speed.
            // Freshness is handled by selection gates (isLowLatency,
            // getIsActive, hasValidRouterInfo), not by decaying this score.
            speed = estimatedSpeed;
        }

        return Math.max(speed, 0.0d);
    }

    /**
     * <p>The base speed score of the peer.
     *
     * @param context the router context
     * @param profile the peer's profile
     * @return the base score
     */
    private static double getBaseScore(RouterContext context, PeerProfile profile) {
        NetworkDatabaseFacade ndb = context.netDb();
        if (ndb == null) return BASE_O; // Default to medium if netDb unavailable

        RouterInfo ri = (RouterInfo) ndb.lookupLocallyWithoutValidation(profile.getPeer());
        if (ri == null) return BASE_O; // Default to medium if RouterInfo unavailable

        String tier = ri.getBandwidthTier();
        if ("X".equals(tier)) return BASE_X;
        if ("P".equals(tier)) return BASE_P;
        if ("O".equals(tier)) return BASE_O;
        if ("N".equals(tier)) return BASE_N;
        if ("M".equals(tier)) return BASE_M;
        if ("L".equals(tier)) return BASE_L;
        if ("K".equals(tier)) return BASE_K;
        return BASE_UNKNOWN;
    }

    /**
     * <p>Factor scaling the score by the round trip time.
     *
     * @param profile the peer's profile
     * @return the factor, one if unknown
     */
    @SuppressWarnings("deprecation")
    private static double getRTTFactor(PeerProfile profile) {
        float avgRTT = profile.getTunnelTestTimeAverage();
        if (avgRTT <= 0) return 1.0; // No RTT data, assume average
        double factor = 1.0 - (avgRTT / MAX_RTT);
        return Math.max(0.1, factor);
    }

    /**
     * <p>Factor scaling the score by the network congestion.
     *
     * @param context the router context
     * @param profile the peer's profile
     * @return the factor, one if uncongested
     */
    private static double getCongestionFactor(RouterContext context, PeerProfile profile) {
        NetworkDatabaseFacade ndb = context.netDb();
        if (ndb == null) return 1.0;

        RouterInfo ri = (RouterInfo) ndb.lookupLocallyWithoutValidation(profile.getPeer());
        if (ri == null) return 1.0;

        String caps = ri.getCapabilities();
        if (caps.indexOf(Router.CAPABILITY_CONGESTION_SEVERE) >= 0) return CONGESTION_E;
        if (caps.indexOf(Router.CAPABILITY_CONGESTION_MODERATE) >= 0) return CONGESTION_D;
        return 1.0;
    }
}
