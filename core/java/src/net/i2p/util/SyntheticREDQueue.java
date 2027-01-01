package net.i2p.util;

import net.i2p.I2PAppContext;
import net.i2p.data.DataHelper;

import java.lang.ref.WeakReference;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Random;
import java.util.concurrent.CopyOnWriteArrayList;

/**
 * <p>A "synthetic" queue that does not store data but estimates the average queue size
 * assuming a fixed output bandwidth, and applies the Random Early Detection (RED)
 * algorithm to decide probabilistically whether to accept or drop packets.
 * <p>
 * The purpose is to model queue behavior and preemptively drop packets to prevent congestion
 * before an actual queue is affected downstream.
 * <p>
 * The average queue size is measured in bytes and is updated continuously, assuming the
 * queue drains at a constant rate defined at construction.
 * <p>
 * Packet acceptance is based on the RED algorithm, which uses the current average queue size
 * and the offered packet size to calculate a drop probability. The drop probability is adjusted
 * by a factor parameter and limited by configurable minimum and maximum queue size thresholds.
 * <p>
 * This class also incorporates a Westwood+ bandwidth estimator that updates bandwidth estimates
 * based on acknowledged packet sizes and timing, using an exponential weighted moving average (EWMA).
 * Both bandwidth and queue size estimates are only updated when packets are accepted.
 * <p>
 * The implementation is adapted from the Linux kernel tcp_westwood.c logic and follows
 * established research including:
 * - Random Early Detection Gateways for Congestion Avoidance (Floyd &amp; Jacobson)
 * - TCP Westwood: End-to-End Congestion Control for Wired/Wireless Networks (Casetti et al.)
 * - End-to-End Bandwidth Estimation for Congestion Control (Grieco &amp; Mascolo)
 * <p>
 * Note: minThB (minimum threshold) must be less than maxThB (maximum threshold) for correct RED operation.
 *
 * @since 0.9.50 adapted from streaming; moved from transport in 0.9.62
 */
public class SyntheticREDQueue implements BandwidthEstimator {

    /** <p>Largest drop probability used. */
    private static volatile float _maxDropProbability = 0.005f;
    /** <p>Low queue threshold last asked of every instance, or -1 before the first. */
    private static volatile int _lastMinThresholdBytes = -1;
    /** <p>High queue threshold last asked of every instance, or -1 before the first. */
    private static volatile int _lastMaxThresholdBytes = -1;
    /** <p>Divisor of the queue size decay. */
    private static final int DECAY_FACTOR = 8;
    /** <p>Smallest round trip time assumed, in ms. */
    private static final int WESTWOOD_RTT_MIN = 50; // ms

    /** <p>Divisor giving the low queue threshold. */
    private static final int DEFAULT_LOW_THRESHOLD_DIV = 4;
    /** <p>Divisor giving the high queue threshold. */
    private static final int DEFAULT_HIGH_THRESHOLD_DIV = 2;

    /** <p>Active instances for dynamic tuning — weak refs prevent leak when tunnels expire. */
    private static final CopyOnWriteArrayList<WeakReference<SyntheticREDQueue>> INSTANCES = new CopyOnWriteArrayList<>();

    /**
     * <p>Remove this instance from the tuning list.
     * Called when the owning tunnel/queue is no longer active.
     *
     * @since 0.9.70+
     */
    public void dispose() {
        INSTANCES.removeIf(ref -> ref.get() == this || ref.get() == null);
    }

    /**
     * <p>Remove cleared (GC'd) weak references from the list.
     *
     * @since 0.9.70+
     */
    public static void expungeStaleInstances() {
        INSTANCES.removeIf(ref -> ref.get() == null);
    }

    /**
     * <p>Update max drop probability on all active instances.
     *
     * @param probability new max drop probability (0.0 - 1.0)
     * @since 0.9.70+
     */
    public static void updateAllMaxDropProbability(float probability) {
        _maxDropProbability = probability;
        expungeStaleInstances();
        for (WeakReference<SyntheticREDQueue> ref : INSTANCES) {
            SyntheticREDQueue q = ref.get();
            if (q != null) q._maxDropProbability = probability;
        }
    }

    /**
     * <p>Update min threshold on all active instances.
     * <p>An instance whose own maximum is at or below the value keeps the pair it was
     * built with - a queue with a 4 KB ceiling cannot take a 2 MB floor - so the update
     * is what was asked for, not what every queue ends up holding. The value is recorded
     * for {@link #getCurrentMinThreshold()} for the same reason.
     *
     * @param threshold new minimum threshold in bytes (must be less than max)
     * @since 0.9.70+
     */
    public static void updateAllMinThresholds(int threshold) {
        _lastMinThresholdBytes = threshold;
        expungeStaleInstances();
        for (WeakReference<SyntheticREDQueue> ref : INSTANCES) {
            SyntheticREDQueue q = ref.get();
            if (q != null && threshold < q._maxThresholdBytes) {
                q._minThresholdBytes = threshold;
            }
        }
    }

    /**
     * <p>Update max threshold on all active instances.
     * <p>An instance whose own minimum is at or above the value keeps the pair it was
     * built with, as {@link #updateAllMinThresholds} does.
     *
     * @param threshold new maximum threshold in bytes (must be greater than min)
     * @since 0.9.70+
     */
    public static void updateAllMaxThresholds(int threshold) {
        _lastMaxThresholdBytes = threshold;
        expungeStaleInstances();
        for (WeakReference<SyntheticREDQueue> ref : INSTANCES) {
            SyntheticREDQueue q = ref.get();
            if (q != null && threshold > q._minThresholdBytes) {
                q._maxThresholdBytes = threshold;
            }
        }
    }

    /**
     * <p>Returns current max drop probability across all instances.
     *
     * @return the current max drop probability
     * @since 0.9.70+
     */
    public static float getCurrentMaxDropProbability() {
        return _maxDropProbability;
    }

    /**
     * <p>Returns the minimum threshold last asked of every instance.
     * <p>Reading it back off one instance does not measure the update. Every queue is
     * built with thresholds derived from its own bandwidth, the update leaves a queue
     * whose ceiling is too small alone, and a queue built after the update starts from
     * its own pair again - so the first live instance reports a number that may never
     * have been asked for. That read made the tuner log "Target 2352751 did not take
     * effect -&gt; Runtime still reports 2270320" for an update that landed on every
     * queue that could take it.
     * <p>Before the first update there is nothing asked for, so the instance value is
     * the only thing to report.
     *
     * @return the min threshold last set in bytes, or that of the first active instance
     *         before any update, or -1 if there is none
     * @since 0.9.70+
     */
    public static int getCurrentMinThreshold() {
        int asked = _lastMinThresholdBytes;
        if (asked > 0)
            return asked;
        for (WeakReference<SyntheticREDQueue> ref : INSTANCES) {
            SyntheticREDQueue q = ref.get();
            if (q != null) return q._minThresholdBytes;
        }
        return -1;
    }

    /**
     * <p>Returns the maximum threshold last asked of every instance, on the same terms
     * as {@link #getCurrentMinThreshold()}.
     *
     * @return the max threshold last set in bytes, or that of the first active instance
     *         before any update, or -1 if there is none
     * @since 0.9.70+
     */
    public static int getCurrentMaxThreshold() {
        int asked = _lastMaxThresholdBytes;
        if (asked > 0)
            return asked;
        for (WeakReference<SyntheticREDQueue> ref : INSTANCES) {
            SyntheticREDQueue q = ref.get();
            if (q != null) return q._maxThresholdBytes;
        }
        return -1;
    }

    /**
     * <p>Returns a snapshot of all active SyntheticREDQueue instances.
     *
     * @return the instances still strongly reachable, as the rest are held
     *         weakly
     * @since 0.9.70+
     */
    public static List<SyntheticREDQueue> getInstances() {
        List<SyntheticREDQueue> result = new ArrayList<>();
        for (WeakReference<SyntheticREDQueue> ref : INSTANCES) {
            SyntheticREDQueue q = ref.get();
            if (q != null) result.add(q);
        }
        return result;
    }

    /** <p>The app context. */
    private final I2PAppContext _context;
    /** <p>Logger for the queue. */
    private final Log _log;
    /** <p>Random source for the drop decisions. */
    private final Random _random;

    /** <p>When the last ack was received. */
    private volatile long _lastAckTime;
    /** <p>Filtered bandwidth-delay estimate. */
    private volatile float _bKFiltered;
    /** <p>Unsmoothed bandwidth-delay estimate. */
    private float _bKNonSmoothed;
    /** <p>Bytes acknowledged in the current period. */
    private volatile int _bytesAcked;

    /** <p>Packets dropped since the last ack, -1 if none. */
    private int _dropCount = -1;
    /** <p>Average queue size estimate. */
    private volatile float _avgQueueSize;
    /** <p>Current queue size estimate. */
    private float _queueSizeEstimate;
    /** <p>Bytes queued but not sent yet. */
    private int _newDataSize;
    /** <p>When the queue estimate was last updated. */
    private volatile long _lastQueueUpdateTime;

    /** <p>Queue size where dropping starts. */
    private int _minThresholdBytes;
    /** <p>Queue size where dropping is certain. */
    private int _maxThresholdBytes;
    /** <p>The link bandwidth, in bytes per second. */
    private final int _bandwidthBps;
    /** <p>The link bandwidth, in bytes per ms. */
    private final float _bandwidthBytesPerMs;

    /**
     * <p>With default queue size thresholds based on bandwidth.
     *
     * @param ctx the I2P application context
     * @param bwBps nominal output bandwidth in bytes per second
     */
    public SyntheticREDQueue(I2PAppContext ctx, int bwBps) {
        this(ctx, bwBps, Math.max(1,  (bwBps / DEFAULT_LOW_THRESHOLD_DIV)), Math.max(1,  (bwBps / DEFAULT_HIGH_THRESHOLD_DIV)));
    }

    /**
     * <p>With the given bandwidth and queue size thresholds.
     * <p>
     * Queue size thresholds:
     * - minThB: queue size in bytes to start probabilistically dropping packets
     * - maxThB: queue size in bytes at which all packets are dropped (100% drop probability)
     * <p>
     * NOTE: minThB must be less than maxThB for proper operation.
     *
     * @param ctx the I2P application context
     * @param bwBps nominal output bandwidth in bytes per second
     * @param minThB minimum threshold queue size to start dropping (Bytes)
     * @param maxThB maximum threshold queue size to drop all packets (Bytes)
     */
    public SyntheticREDQueue(I2PAppContext ctx, int bwBps, int minThB, int maxThB) {
        if (minThB >= maxThB) {
            throw new IllegalArgumentException("minThB (" + minThB + ") must be less than maxThB (" + maxThB + ")");
        }
        _context = ctx;
        _log = ctx.logManager().getLog(SyntheticREDQueue.class);
        _random = _context.random();

        _lastAckTime = ctx.clock().now();
        _bytesAcked = -1;

        _minThresholdBytes = minThB;
        _maxThresholdBytes = maxThB;

        _bandwidthBps = bwBps;
        _bandwidthBytesPerMs = bwBps / 1000f;

        _lastQueueUpdateTime = _lastAckTime;
        expungeStaleInstances();
        INSTANCES.add(new WeakReference<>(this));
        if (_log.shouldDebug()) {
            _log.debug("Configuring the queue -> Bandwidth: " + bwBps + "B/s"
                       + " * Min threshold: " + minThB + "B * Max threshold: " + maxThB + "B");
        }
    }

    /**
     * <p>Maximum bandwidth this queue is configured for.
     *
     * @return the configured maximum bandwidth in bytes per second
     */
    public int getMaxBandwidth() {
        return _bandwidthBps;
    }

    /**
     * <p>Returns the current minimum threshold in bytes.
     *
     * @return the min threshold
     * @since 0.9.70+
     */
    public int getMinThreshold() {
        return _minThresholdBytes;
    }

    /**
     * <p>Returns the current maximum threshold in bytes.
     *
     * @return the max threshold
     * @since 0.9.70+
     */
    public int getMaxThreshold() {
        return _maxThresholdBytes;
    }

    /**
     * <p>The ceiling on the random drop probability for this queue.
     *
     * @return the max drop probability
     * @since 0.9.70+
     */
    public float getMaxDropProbability() {
        return _maxDropProbability;
    }

    /**
     * <p>Unconditionally accepts the given packet size.
     * Updates queue size and bandwidth estimates accordingly.
     *
     * @param size size of packet in bytes
     */
    @Override
    public void addSample(int size) {
        offer(size, 0f);
    }

    /**
     * <p>Offer a packet to the queue.
     * <p>
     * The decision to accept or drop the packet is made based on RED algorithm using
     * the current average queue size and the offered packet size with a drop probability.
     * If packet is accepted, the queue size and bandwidth estimators are updated.
     *
     * @param size size in bytes of the packet
     * @param factor drop probability adjustment factor (1.0 for standard, 0 disables dropping)
     * @return true if accepted, false if dropped
     */
    public boolean offer(int size, float factor) {
        long now = _context.clock().now();
        return addSampleInternal(size, factor, now);
    }

    /**
     * <p>Core synchronized update method that processes incoming byte packets,
     * decides whether to accept or drop them based on queue size and probabilistic dropping,
     * and updates bandwidth and queue statistics accordingly.
     *
     * @param bytes Number of bytes in the sample or packet received.
     * @param factor A factor affecting drop probability, typically related to congestion level (0 if no drop logic needed).
     * @param now Current timestamp in milliseconds.
     * @return true if the bytes are accepted and stats updated, false if the sample is dropped.
     */
    private synchronized boolean addSampleInternal(int bytes, float factor, long now) {
        // Initialization block for the very first sample received
        // Sets initial bandwidth estimates using bytes and elapsed time since lastAckTime (or a minimum RTT)
        if (_bytesAcked < 0) {
            long deltaT = Math.max(now - _lastAckTime, WESTWOOD_RTT_MIN);
            float bkdt = (float) bytes / deltaT; // Initial bandwidth estimate in bytes per millisecond
            _bKFiltered = bkdt; // Smoothed bandwidth estimate (filtered)
            _bKNonSmoothed = bkdt; // Raw bandwidth estimate (non-smoothed)
            _bytesAcked = 0; // Total bytes acknowledged so far initialized to zero
            _lastAckTime = now; // Timestamp of last acknowledged sample
            _lastQueueUpdateTime = now; // Timestamp of last queue size update
            _newDataSize = bytes; // Pending new data size to accumulate
            if (_log.shouldDebug()) {
                _log.debug("First sample bytes: " + bytes + " deltaT: " + deltaT + " " + this);
            }
            return true;
        }

        // Update the estimated queue size if enough time has elapsed since last update
        long deltaTQueue = now - _lastQueueUpdateTime;
        if (deltaTQueue > WESTWOOD_RTT_MIN) {
            updateQueueSize(now, deltaTQueue);
        }

        // If drop probability factor is positive, apply probabilistic dropping logic based on queue thresholds
        if (factor > 0f) {
            // Immediately drop all bytes if queue size exceeds the configured max threshold
            if (_avgQueueSize > _maxThresholdBytes) {
                if (_log.shouldWarn()) {
                    _log.warnThrottled("sredq-drop-over-max",
                                       "Dropping bytes at the SyntheticRED queue ->" +
                                       " Over the maximum average queue size" +
                                       " * Size: " + bytes + " bytes");
                }
                _dropCount = 0; // Reset consecutive drop counter
                return false; // Drop this sample (bytes rejected)
            }

            // If average queue size is above min threshold but below max, probabilistically drop bytes
            if (_avgQueueSize > _minThresholdBytes) {
                _dropCount++; // Increment count of consecutive drop attempts

                // Compute base drop probability proportional to bytes size, factor, max drop probability, and queue size above min threshold
                float pb = (bytes / 1024f) * factor * _maxDropProbability * (_avgQueueSize - _minThresholdBytes) / (_maxThresholdBytes - _minThresholdBytes);
                pb = Math.min(pb, _maxDropProbability); // Clamp to max drop probability

                // Calculate adjusted drop probability pa that accounts for consecutive drops to avoid over-dropping
                float denominator = 1.0f - (_dropCount * pb);
                if (denominator <= 0) {
                    denominator = Float.MIN_VALUE; // Prevent division by zero or negative values
                }
                float pa = pb / denominator;

                // Clamp pa to maximum of 0.99 to avoid nonsensical probability >= 1
                pa = Math.min(pa, 0.99f);

                float rand = _random.nextFloat(); // Random float
                if (rand < pa) {
                    if (_log.shouldWarn()) {
                        _log.warnThrottled("sredq-drop-probabilistic",
                                           "Dropping bytes at the SyntheticRED queue ->" +
                                           " Chosen by the drop probability" +
                                           "\n* Probability: " +
                                           String.format(Locale.ROOT, "%.4f", pa) +
                                           " * Size: " + bytes + " bytes * Factor: " +
                                           String.format(Locale.ROOT, "%.2f", factor) +
                                           " * Queue age: " + deltaTQueue + "ms");
                    }
                    _dropCount = 0;
                    return false;
                }
                _dropCount = -1;
            }
        }

        // Accepted, update stats
        _newDataSize += bytes;
        _bytesAcked += bytes;

        long deltaTAck = now - _lastAckTime;
        if (deltaTAck >= WESTWOOD_RTT_MIN) {
            computeBandwidthEstimate(now, (int) deltaTAck);
        }

        if (_log.shouldDebug()) {
            _log.debug("Bytes accepted by the queue -> Kept for the estimate" +
                       " * Size: " + bytes + " bytes * Factor: " +
                       String.format(Locale.ROOT, "%.2f", factor) + this);
        }
        return true;
    }

    /**
     * <p>Returns the current bandwidth estimate in bytes/ms.
     * Updates estimate if enough time elapsed since last update.
     *
     * @return bandwidth estimate in bytes/ms
     */
    @Override
    public float getBandwidthEstimate() {
        return _bKFiltered;
    }

    /**
     * <p>Returns the current estimated average queue size in bytes.
     * Updates estimate if enough time elapsed since last update.
     *
     * @return queue size estimate in bytes
     */
    public float getQueueSizeEstimate() {
        return _avgQueueSize;
    }

    /**
     * <p>Computes and updates the bandwidth estimate applying the Westwood EWMA filter.
     * Resets acknowledged byte count after update.
     *
     * @param now current time in milliseconds
     * @param rtt round-trip time in milliseconds (used as filter parameter)
     * @return the updated bandwidth estimate in bytes/ms
     */
    private float computeBandwidthEstimate(long now, int rtt) {
        if (_bytesAcked < 0) {
            return 0.0f;
        }
        updateBandwidthEstimate(now, _bytesAcked, rtt);
        _bytesAcked = 0;
        return _bKFiltered;
    }

    /**
     * <p>Applies an exponential weighted moving average (EWMA) decay to the bandwidth estimate,
     * simulating bandwidth reduction when no packets have been received.
     */
    private void decayBandwidth() {
        _bKNonSmoothed *= (DECAY_FACTOR - 1) / (float) DECAY_FACTOR;
        _bKFiltered = westwoodFilter(_bKFiltered, _bKNonSmoothed);
    }

    /**
     * <p>
     * Applies EWMA decay to the queue size estimate to simulate queue draining over the given RTT.
     * Ensures queue size estimate does not drop below zero.
     *
     * @param rtt round-trip time in milliseconds to use for decay calculation
     */
    private void decayQueue(int rtt) {
        _queueSizeEstimate -= rtt * _bandwidthBytesPerMs;
        if (_queueSizeEstimate < 1) {
            _queueSizeEstimate = 0;
        }
        _avgQueueSize = westwoodFilter(_avgQueueSize, _queueSizeEstimate);
    }

    /**
     * <p>Updates the bandwidth estimate based on newly acknowledged bytes and elapsed time,
     * applying Westwood EWMA filtering and injecting decay for periods with no packets.
     *
     * @param time current time in milliseconds
     * @param packets number of bytes acknowledged since last update
     * @param rtt current round-trip time in milliseconds (minimum enforced)
     */
    private void updateBandwidthEstimate(long time, int packets, int rtt) {
        long deltaT = time - _lastAckTime;
        if (rtt < WESTWOOD_RTT_MIN) {
            rtt = WESTWOOD_RTT_MIN;
        }
        if (deltaT > 2 * rtt) {
            int numRTTs = Math.min((int) ((deltaT / rtt) - 1), 2 * DECAY_FACTOR);
            for (int i = 0; i < numRTTs; i++) {
                decayBandwidth();
            }
            deltaT -= (long) numRTTs * rtt;
        }

        if (packets > 0) {
            float bkdt = ((float) packets) / deltaT;
            _bKNonSmoothed = westwoodFilter(_bKNonSmoothed, bkdt);
            _bKFiltered = westwoodFilter(_bKFiltered, _bKNonSmoothed);
        } else {
            decayBandwidth();
        }
        _lastAckTime = time;
    }

    /**
     * <p>Updates the average queue size estimator with new data sizes and elapsed time,
     * applying EWMA filtering and decay to reflect queue drainage.
     *
     * @param time current time in milliseconds
     * @param deltaT time elapsed since the last update in milliseconds
     */
    private void updateQueueSize(long time, long deltaT) {
        long originalDeltaT = deltaT;

        if (deltaT > 2 * WESTWOOD_RTT_MIN) {
            int numRTTs = Math.min((int) ((deltaT / WESTWOOD_RTT_MIN) - 1), 2 * DECAY_FACTOR);
            for (int i = 0; i < numRTTs; i++) {
                if (_avgQueueSize <= 0) break;
                decayQueue(WESTWOOD_RTT_MIN);
            }
            deltaT -= (long) numRTTs * WESTWOOD_RTT_MIN;
        }

        int originalNewDataSize = _newDataSize;
        float newQueueSize = _newDataSize;

        if (_newDataSize > 0) {
            // Decrease queue size by drained bytes since last update
            newQueueSize -= deltaT * _bandwidthBytesPerMs;
            if (newQueueSize < 1) {
                newQueueSize = 0;
            }
            _queueSizeEstimate = westwoodFilter(_queueSizeEstimate, newQueueSize);
            _avgQueueSize = westwoodFilter(_avgQueueSize, _queueSizeEstimate);
            _newDataSize = 0;
        } else {
            // No new data, decay queue estimate to simulate drainage
            decayQueue((int) deltaT);
        }
        _lastQueueUpdateTime = time;

        if (_log.shouldDebug()) {
            _log.debug("Queue update -> Queue size: " + newQueueSize + " bytes" +
                       "\n* Elapsed: " + DataHelper.formatDuration(originalDeltaT) +
                       " * New data: " + originalNewDataSize + " bytes" +
                       " * Estimate: " + _queueSizeEstimate + " bytes " + this);
        }
    }

    /**
     * <p>Applies a Westwood exponential weighted moving average (EWMA) filter,
     * combining previous and new sample values with a weighted average.
     *
     * @param oldVal previous filtered value
     * @param newVal new sample value
     * @return updated filtered value
     */
    private static float westwoodFilter(float oldVal, float newVal) {
        return (((DECAY_FACTOR - 1) * oldVal) + newVal) / DECAY_FACTOR;
    }

    /**
     * <p>Returns the bandwidth estimate, the average queue size, and the configured
     * limit as log-line segments, each led by the "\n* " continuation marker the
     * router logs use between values. The caller appends this directly to a log
     * message, so it supplies the leading separator itself and needs no label.
     * The average queue size is an internal RED estimator depth, so it is only
     * shown once it is meaningful.
     *
     * @return formatted log segments for the bandwidth, queue size, and limit
     */
    @Override
    public String toString() {
        StringBuilder buf = new StringBuilder(128);
        buf.append("\n* Bandwidth: ").append(DataHelper.formatSize2Decimal((long) (_bKFiltered * 1000), false)).append("Bytes/s");
        if (_avgQueueSize > 0) {
            buf.append(" * Average queue size: ").append(DataHelper.formatSize2((long) _avgQueueSize, false)).append("B");
        }
        buf.append(" * Limit: ").append(DataHelper.formatSize2Decimal(_bandwidthBps, false)).append("Bytes/s");
        return buf.toString();
    }

    /**
     * <p>Returns a cut-down status string with the bandwidth estimate and the configured limit,
     * omitting the average queue size. The queue size is an internal RED estimator depth, useful
     * when diagnosing the estimator at DEBUG but noise on an operator-facing summary row, so the
     * I2PSnark netstatus debug section uses this form instead of {@link #toString}.
     * <p>Values are separated by a bullet, matching the multi-value debug spans in {@code KRPC}.
     * Inline HTML is deliberate: this method exists only for that single debug row.
     *
     * @return formatted status string with bandwidth and limit only
     * @since 0.9.71+
     */
    public String toStringShort() {
        String bullet = "&nbsp;&bullet;&nbsp;";
        StringBuilder buf = new StringBuilder(128);
        buf.append(DataHelper.formatSize2Decimal((long) (_bKFiltered * 1000), false)).append("Bytes/s")
           .append(bullet).append("Limit: ").append(DataHelper.formatSize2Decimal(_bandwidthBps, false)).append("Bytes/s");
        return buf.toString();
    }

}
