package net.i2p.router.transport.udp;

import java.util.Locale;
import net.i2p.I2PAppContext;
import net.i2p.data.DataHelper;
import net.i2p.util.BandwidthEstimator;
import net.i2p.util.Log;

/**
 * <p>A Westwood+ bandwidth estimator with:
 * &lt;ul&gt;
 * &lt;li&gt;A first-stage anti-aliasing low-pass filter based on RTT&lt;/li&gt;
 * &lt;li&gt;A time-varying EWMA filter based on inter-arrival time&lt;/li&gt;
 * &lt;/ul&gt;
 * <p>
 * &lt;p&gt;This estimator is adapted from the Linux kernel's &lt;code&gt;tcp_westwood.c&lt;/code&gt;
 * implementation and the Westwood+ research paper.&lt;/p&gt;
 * <p>
 * &lt;p&gt;Ref: &lt;em&gt;TCP Westwood: End-to-End Congestion Control for Wired/Wireless Networks&lt;/em&gt; - Casetti et al.&lt;/p&gt;
 * &lt;p&gt;Ref: &lt;em&gt;End-to-End Bandwidth Estimation for Congestion Control in Packet Networks&lt;/em&gt; - Grieco and Mascolo.&lt;/p&gt;
 * <p>
 * &lt;p&gt;Adapted for I2P streaming transport in 0.9.49.&lt;/p&gt;
 */
public class SimpleBandwidthEstimator implements BandwidthEstimator {

    /** <p>The app context. */
    private final I2PAppContext _context;
    /** <p>Logger for the bandwidth estimator. */
    private final Log _log;
    /** <p>The peer state being estimated. */
    private final PeerState _state;

    /** <p>When the last ack arrived. */
    private long _tAck;
    /** <p>Filtered bandwidth estimate from the acks. */
    private float _bKFiltered;
    /** <p>Estimate excluding the zero-hop peers. */
    private float _bK_ns_est;
    /** <p>Messages acked so far. */
    private int _acked;

    /** <p>Default decay factor of the estimate. */
    private static final int DEFAULT_DECAY_FACTOR = 8;
    /** <p>Current decay factor from the config. */
    private static volatile int _decayFactor = DEFAULT_DECAY_FACTOR;
    /** <p>Smallest RTT used in the estimate, in ms. */
    private static final int WESTWOOD_RTT_MIN = 500;

    /**
     * <p>Decay factor used for the zero-hop peers, snapshotted at
     * construction so runtime tuning never perturbs a live stream.
     */
    private final int _localDecayFactor;

    /**
     * <p>Returns the current EWMA decay factor.
     * @return the decay factor
     * @since 0.9.70+
     */
    public static int getDecayFactor() { return _decayFactor; }

    /**
     * <p>The EWMA decay factor for new estimators.
     * Higher = more smoothing, lower = faster adaptation.
     * @param factor EWMA decay factor to apply to new estimators, 2-16; values
     * @since 0.9.70+
               outside that range are silently ignored
     */
    public static void setDecayFactor(int factor) {
        if (factor >= 2 && factor <= 16)
            _decayFactor = factor;
    }

    /**
     * <p>Creates a new bandwidth estimator for the given peer.
     *
     * @param ctx I2P application context
     * @param state peer state for RTT and other transport metrics
     */
    SimpleBandwidthEstimator(I2PAppContext ctx, PeerState state) {
        _log = ctx.logManager().getLog(SimpleBandwidthEstimator.class);
        _context = ctx;
        _state = state;
        _localDecayFactor = _decayFactor;
        _tAck = ctx.clock().now();
        _acked = -1;
    }

    /**
     * <p>Records a new bandwidth sample based on the number of bytes acknowledged.
     *
     * @param acked number of bytes newly acknowledged
     */
    @Override
    public void addSample(int acked) {
        long now = _context.clock().now();
        int rtt = _state.getRTT();
        addSample(acked, now, rtt);
    }

    /**
     * <p>Internal synchronized version of addSample that also takes the current time and RTT.
     *
     * @param acked number of bytes newly acknowledged
     * @param now current time in milliseconds
     * @param rtt current round-trip time estimate
     */
    private synchronized void addSample(int acked, long now, int rtt) {
        if (_acked < 0) {
            long deltaT = Math.max(now - _tAck, WESTWOOD_RTT_MIN);
            float bkdt = ((float) acked) / deltaT;
            _bKFiltered = bkdt;
            _bK_ns_est = bkdt;
            _acked = 0;
            _tAck = now;
            if (_log.shouldDebug()) {
                _log.debug(String.format(Locale.ROOT,
                                         "Initial bandwidth sample -> %d bytes over %dms\n" +
                                         "* Rate: %.4f bytes/ms (%s/s)",
                                         acked, deltaT, _bKFiltered, formatRate(_bKFiltered * 1000)));
            }
        } else {
            _acked += acked;
            if (now - _tAck >= Math.max(rtt, WESTWOOD_RTT_MIN))
                computeBWE(now, rtt);
        }
    }

    /**
     * <p>Returns the current bandwidth estimate in bytes per millisecond.
     *
     * @return bandwidth estimate in bytes per millisecond
     */
    @Override
    public float getBandwidthEstimate() {
        return getBandwidthEstimate(_context.clock().now());
    }

    /**
     * <p>Returns the current bandwidth estimate at the specified time.
     *
     * @param now current time in milliseconds
     * @return bandwidth estimate in bytes per millisecond
     * @since 0.9.58
     */
    public float getBandwidthEstimate(long now) {
        int rtt = _state.getRTT();
        synchronized(this) {
            if (now - _tAck >= Math.max(rtt, WESTWOOD_RTT_MIN))
                return computeBWE(now, rtt);
            return _bKFiltered;
        }
    }

    /**
     * <p>Returns the current estimate without taking the sample. The estimate is
     * built from the bytes acknowledged since it was last read, and reading it
     * clears that count and injects decay for the idle interval, so a caller that
     * only displays the number spends a sample the congestion window never
     * got. The peers page reads one row per peer and the bps sorter twice per
     * comparison.
     *
     * @return the last filtered estimate, in bytes per millisecond
     * @since 0.9.72+
     */
    public synchronized float peekBandwidthEstimate() {
        return _bKFiltered;
    }

    /**
     * <p>Synchronized version of the bandwidth computation method.
     *
     * @param now current time in milliseconds
     * @param rtt current round-trip time
     * @return updated bandwidth estimate
     */
    private synchronized float computeBWE(final long now, final int rtt) {
        if (_acked < 0)
            return 0.0f; // nothing ever sampled
        updateBK(now, _acked, rtt);
        _acked = 0;
        return _bKFiltered;
    }

    /**
     * <p>Applies exponential decay to the bandwidth estimate when no new data is received.
     */
    private void decay() {
        _bK_ns_est *= (_localDecayFactor - 1) / (float) _localDecayFactor;
        _bKFiltered = westwood_do_filter(_bKFiltered, _bK_ns_est);
    }

    /**
     * <p>Updates the bandwidth estimate using the latest sample.
     * If no recent acknowledgments were received, virtual null samples are inserted.
     *
     * @param time time of the measurement
     * @param packets number of bytes acknowledged
     * @param rtt current round-trip time
     */
    private void updateBK(long time, int packets, int rtt) {
        long deltaT = time - _tAck;
        if (rtt < WESTWOOD_RTT_MIN)
            rtt = WESTWOOD_RTT_MIN;
        if (deltaT > 2 * rtt) {
            int numrtts = Math.min((int) ((deltaT / rtt) - 1), 2 * _localDecayFactor);
            for (int i = 0; i < numrtts; i++) {
                decay();
            }
            deltaT -= (long) numrtts * rtt;
            if (_log.shouldDebug()) {
                String rate = formatRate(_bK_ns_est * 1000);
                _log.debug(String.format(Locale.ROOT,
                                         "No ACKs received -> Decaying the estimate %d times\n" +
                                         "* Rate: %s/s", numrtts, rate));
            }
        }
        float bkdt;
        if (packets > 0) {
            bkdt = ((float) packets) / deltaT;
            _bK_ns_est = westwood_do_filter(_bK_ns_est, bkdt);
            _bKFiltered = westwood_do_filter(_bKFiltered, _bK_ns_est);
        } else {
            bkdt = 0;
            decay();
        }
        _tAck = time;
        if (_log.shouldDebug()) {
            String rate = formatRate(_bK_ns_est * 1000);
            _log.debug(String.format(Locale.ROOT,
                                     "Bandwidth sample -> %d bytes over %dms\n" +
                                     "* Rate: %.4f bytes/ms (%s/s)", packets, deltaT, bkdt, rate));
        }
    }

    /**
     * <p>Formats a byte rate for the debug log.
     *
     * @param value the rate in bytes per second
     * @return the formatted rate
     */
    private String formatRate(double value) {
        return DataHelper.formatSize2Decimal((long) value, false).trim();
    }

    /**
     * <p>Applies an exponential weighted moving average (EWMA) filter to the bandwidth estimate.
     *
     * @param a the previous estimate in bytes per millisecond, weighted by
     *          {@code decayFactor - 1}
     * @param b the new measurement in bytes per millisecond, weight 1
     * @return the filtered estimate, with the weight of {@code a} set by the
     *         decay factor snapshotted at construction
     */
    private float westwood_do_filter(float a, float b) {
        return (((_localDecayFactor - 1) * a) + b) / _localDecayFactor;
    }

    /**
     * <p>Returns a string representation of this estimator's current state.
     * The sample time is an age, not the epoch timestamp it was taken at.
     *
     * @return string representation
     */
    @Override
    public synchronized String toString() {
        return String.format(Locale.ROOT, "Bandwidth: %.4f bytes/ms (%s/s) * Last sample: %s",
                             _bKFiltered, formatRate(_bKFiltered * 1000),
                             DataHelper.formatDuration(_context.clock().now() - _tAck));
    }
}
