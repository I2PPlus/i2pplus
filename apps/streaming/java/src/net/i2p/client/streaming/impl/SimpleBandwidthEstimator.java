package net.i2p.client.streaming.impl;

import net.i2p.I2PAppContext;
import net.i2p.data.DataHelper;
import net.i2p.util.BandwidthEstimator;
import net.i2p.util.Log;

/**
 * <p>A Westwood+ bandwidth estimator with
 * a first stage anti-aliasing low pass filter based on RTT,
 * and the time-varying Westwood filter based on inter-arrival time.
 * <p>
 * Ref: TCP Westwood: End-to-End Congestion Control for Wired/Wireless Networks
 * Casetti et al
 * (Westwood)
 * <p>
 * Ref: End-to-End Bandwidth Estimation for Congestion Control in Packet Networks
 * Grieco and Mascolo
 * (Westwood+)
 * <p>
 * Adapted from: Linux kernel tcp_westwood.c (GPLv2).
 *
 * @since 0.9.46
 */
class SimpleBandwidthEstimator implements BandwidthEstimator {

    /** <p>The app context. */
    private final I2PAppContext _context;
    /** <p>Logger for the bandwidth estimator. */
    private final Log _log;
    /** <p>The connection options being estimated. */
    private final ConnectionOptions _opts;

    /** <p>When the last ack arrived. */
    private long _tAck;
    /** <p>Filtered bandwidth estimate from the acks, the kernel's bw_est. */
    private float _bKFiltered;
    /** <p>Estimate excluding zero-hop connections, the kernel's bw_ns_est. */
    private float _bK_ns_est;
    /** <p>Messages acked so far, the kernel's bk counter. */
    private int _acked;

    /**
     * <p>Default decay factor of the estimate, as in the kernel Westwood
     * code, matching the TCP alpha.
     */
    private static final int DEFAULT_DECAY_FACTOR = 8;
    /** <p>Current decay factor from the config. */
    private static volatile int decayFactor = DEFAULT_DECAY_FACTOR;
    /** <p>Smallest RTT used in the estimate, in ms. */
    private static final int WESTWOOD_RTT_MIN = 500;

    /**
     * <p>Returns the current EWMA decay factor.
     *
     * @return the current decay factor
     * @since 0.9.70+
     */
    public static int getDecayFactor() { return decayFactor; }

    /**
     * <p>EWMA decay factor for new estimators.
     * Higher = more smoothing, lower = faster adaptation.
     * Runtime changes apply to all estimators via the static field.
     *
     * @param factor the new decay factor (clamped to 2..16)
     * @since 0.9.70+
     */
    public static void setDecayFactor(int factor) {
        if (factor >= 2 && factor <= 16)
            decayFactor = factor;
    }

    /**
     * <p>New estimator bound to the given options.
     *
     * @param ctx application context, used for the log and the initial timestamp
     * @param opts connection options supplying the RTT floor and maximum message size
     */
    SimpleBandwidthEstimator(I2PAppContext ctx, ConnectionOptions opts) {
        _log = ctx.logManager().getLog(SimpleBandwidthEstimator.class);
        _context = ctx;
        _opts = opts;
        // assume we're about to send something
        _tAck = ctx.clock().now();
        _acked = -1;
    }

    /**
     * <p>Records an arriving ack.
     * @param acked how many packets were acked with this ack
     */
    @Override
    public synchronized void addSample(int acked) {
        long now = _context.clock().now();
        if (_acked < 0) {
            // first sample
            // use time since constructed as the RTT
            // getRTT() would return zero here.
            long deltaT = Math.max(now - _tAck, WESTWOOD_RTT_MIN);
            float bkdt = ((float) acked) / deltaT;
            _bKFiltered = bkdt;
            _bK_ns_est = bkdt;
            _acked = 0;
            _tAck = now;
            if (_log.shouldDebug())
                _log.debug("First sample packets: " + acked + " deltaT: " + deltaT + ' ' + this);
        } else {
            _acked += acked;
            // anti-aliasing filter
            // As in kernel tcp_westwood.c
            // and the Westwood+ paper
            if (now - _tAck >= Math.max(_opts.getRTT(), WESTWOOD_RTT_MIN))
                computeBWE(now);
        }
    }

    /**
     * <p>Current bandwidth estimate.
     * @return the current bandwidth estimate in packets/ms.
     */
    @Override
    public synchronized float getBandwidthEstimate() {
        long now = _context.clock().now();
        // anti-aliasing filter
        // As in kernel tcp_westwood.c
        // and the Westwood+ paper
        if (now - _tAck >= Math.max(_opts.getRTT(), WESTWOOD_RTT_MIN))
            return computeBWE(now);
        return _bKFiltered;
    }

    /**
     * <p>Computes the current bandwidth estimate.
     *
     * @param now the current time
     * @return the estimate in bytes per second
     */
    private float computeBWE(final long now) {
        if (_acked < 0)
            return 0.0f; // nothing ever sampled
        updateBK(now, _acked);
        _acked = 0;
        return _bKFiltered;
    }

    /**
     * <p>Optimized version of updateBK with packets == 0.
     */
    private void decay() {
        _bK_ns_est *= (decayFactor - 1) / (float) decayFactor;
        _bKFiltered = westwood_do_filter(_bKFiltered, _bK_ns_est);
    }

    /**
     * <p>Here we insert virtual null samples if necessary as in Westwood,
     * And use a very simple EWMA (exponential weighted moving average)
     * time-varying filter, as in kernel tcp_westwood.c.
     *
     * @param time the time of the measurement
     * @param packets number of packets acked
     */
    private void updateBK(long time, int packets) {
        long deltaT = time - _tAck;
        int rtt = Math.max(_opts.getRTT(), WESTWOOD_RTT_MIN);
        if (deltaT > 2 * rtt) {
            // Decay with virtual null samples as in the Westwood paper
            int numrtts = Math.min((int) ((deltaT / rtt) - 1), 2 * decayFactor);
            for (int i = 0; i < numrtts; i++) {
                decay();
            }
            deltaT -= (long) numrtts * rtt;
            if (_log.shouldDebug())
                _log.debug("Decayed bandwidth estimate " + numrtts +
                           " times -> Filtered estimate: " + _bK_ns_est + " packets/ms " + this);
        }
        float bkdt;
        if (packets > 0) {
            // As in kernel tcp_westwood.c
            bkdt = ((float) packets) / deltaT;
            _bK_ns_est = westwood_do_filter(_bK_ns_est, bkdt);
            _bKFiltered = westwood_do_filter(_bKFiltered, _bK_ns_est);
        } else {
            bkdt = 0;
            decay();
        }
        _tAck = time;
        if (_log.shouldDebug())
            _log.debug("Bandwidth estimate update -> Filtered estimate: " + _bK_ns_est + " packets/ms" +
                       "\n* Packets acknowledged: " + packets + " * Elapsed: " + deltaT +
                       "ms * Sample rate: " + bkdt + " packets/ms " + this);
    }

    /**
     * <p>As in kernel tcp_westwood.c.
     *
     * @param a the previous filtered estimate in packets per millisecond
     * @param b the new sample in packets per millisecond
     * @return the exponentially decayed average of a and b, in packets per
     *         millisecond
     */
    private float westwood_do_filter(float a, float b) {
        return (((decayFactor - 1) * a) + b) / decayFactor;
    }

    /**
     * <p>Debug representation of the estimate state.
     */
    @Override
    public synchronized String toString() {
        return "\n* SimpleBandwidthEstimator: " +
                DataHelper.formatSize2Decimal((long) (_bKFiltered * 1000 * _opts.getMaxMessageSize()), false) + "Bps" +
                " * Last ack: " + (_tAck > 0
                        ? DataHelper.formatDuration(_context.clock().now() - _tAck) + " ago"
                        : "never");
    }
}
