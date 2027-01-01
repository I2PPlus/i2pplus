package net.i2p.router.transport;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import net.i2p.data.DataHelper;
import net.i2p.router.RouterContext;
import net.i2p.router.util.PQEntry;
import net.i2p.stat.RateConstants;
import net.i2p.util.I2PThread;
import net.i2p.util.Log;

/**
 * <p>FIFO-based bandwidth limiter for managing inbound and outbound traffic.
 * <p>
 * This class provides bandwidth management using First-In-First-Out
 * queues for both inbound and outbound traffic. It implements
 * token bucket algorithm to control data rates and prevent burst
 * traffic patterns.
 * <p>
 * <strong>Core Features:</strong>
 * <ul>
 * <li>FIFO request queuing for fair bandwidth allocation</li>
 * <li>Token bucket rate limiting</li>
 * <li>Separate inbound and outbound management</li>
 * <li>Configurable bandwidth limits and refill rates</li>
 * <li>Thread-safe operations with atomic counters</li>
 * <li>Request satisfaction and partial fulfillment handling</li>
 * </ul>
 * <p>
 * <strong>Concurrency Strategy:</strong>
 * <ul>
 * <li>Java 5: Used synchronized ArrayList with head/tail access</li>
 * <li>Java 6+: Uses LinkedBlockingDeque for lock-free operations</li>
 * <li>Request polling from queue head for efficiency</li>
 * <li>Partial request satisfaction with push-back mechanism</li>
 * </ul>
 * <p>
 * <strong>Algorithm:</strong>
 * <ul>
 * <li>Token refill at fixed intervals</li>
 * <li>Request processing when tokens available</li>
 * <li>Burst prevention through token depletion</li>
 * <li>Priority-based request handling</li>
 * </ul>
 */
public class FIFOBandwidthLimiter {
    /** <p>Logger for the bandwidth limiter. */
    private final Log _log;
    /** <p>The router context. */
    private final RouterContext _context;
    /** <p>Inbound requests waiting for capacity. */
    private final List<SimpleRequest> _pendingInboundRequests;
    /** <p>Outbound requests waiting for capacity. */
    private final List<SimpleRequest> _pendingOutboundRequests;
    /** <p>How many bytes we can consume for inbound transmission immediately. */
    private final AtomicInteger _availableInbound = new AtomicInteger();
    /** <p>How many bytes we can consume for outbound transmission immediately. */
    private final AtomicInteger _availableOutbound = new AtomicInteger();
    /** <p>How many bytes we can queue up for bursting. */
    private final AtomicInteger _unavailableInboundBurst = new AtomicInteger();
    /** <p>How many bytes we can queue up for bursting. */
    private final AtomicInteger _unavailableOutboundBurst = new AtomicInteger();
    /** <p>How large _unavailableInbound can get. */
    private volatile int _maxInboundBurst;
    /** <p>How large _unavailableInbound can get. */
    private volatile int _maxOutboundBurst;
    /** <p>How large _availableInbound can get - aka our inbound rate during a burst. */
    private volatile int _maxInbound;
    /** <p>How large _availableOutbound can get - aka our outbound rate during a burst. */
    private volatile int _maxOutbound;
    /** <p>Shortcut of whether our outbound rate is unlimited - UNUSED, always false for now. */
    private volatile boolean _outboundUnlimited;
    /** <p>Shortcut of whether our inbound rate is unlimited - UNUSED, always false for now. */
    private volatile boolean _inboundUnlimited;
    /** <p>Lifetime counter of bytes received. */
    private final AtomicLong _totalAllocatedInboundBytes = new AtomicLong();
    /** <p>Lifetime counter of bytes sent. */
    private final AtomicLong _totalAllocatedOutboundBytes = new AtomicLong();
    /** <p>Counter handing out request ids. */
    private static final AtomicLong __requestId = new AtomicLong();


    /** <p>Job that refills the capacity buckets. */
    private final FIFOBandwidthRefiller _refiller;
    /** <p>Thread running the refiller. */
    private final Thread _refillerThread;

    /** <p>Total sent when the stats were last updated. */
    private volatile long _lastTotalSent;
    /** <p>Total received when the stats were last updated. */
    private volatile long _lastTotalReceived;
    /** <p>When the rate stats were last updated. */
    private volatile long _lastStatsUpdated;
    /** <p>Cached send rate, in bytes per second. */
    private volatile float _sendBps;
    /** <p>Cached receive rate, in bytes per second. */
    private volatile float _recvBps;
    /** <p>Cached send rate over 15 seconds. */
    private volatile float _sendBps15s;
    /** <p>Cached receive rate over 15 seconds. */
    private volatile float _recvBps15s;

    /**
     * <p>Current time in milliseconds from the System clock.
     * @return milliseconds since the epoch, from {@link java.lang.System#currentTimeMillis}
     */
    public /* static */ long now() {
        // Don't use the clock().now(), since that may jump
        return System.currentTimeMillis();
    }

    /**
     * <p>Creates a limiter with empty queues and starts the background refiller.
     * @param context the router context, used for the clock, logging, statistics and the refiller
     */
    public FIFOBandwidthLimiter(RouterContext context) {
        _context = context;
        _log = context.logManager().getLog(FIFOBandwidthLimiter.class);
        _context.statManager().createRateStat("bwLimiter.pendingOutboundRequests", "Outbound non-zero length requests ahead of current", "BandwidthLimiter", RateConstants.BANDWIDTH_RATES);
        _context.statManager().createRateStat("bwLimiter.pendingInboundRequests", "Inbound non-zero length requests ahead of current", "BandwidthLimiter", RateConstants.BANDWIDTH_RATES);
        _context.statManager().createRateStat("bwLimiter.outboundDelayedTime", "Time to honor non-zero length outbound request (ms)", "BandwidthLimiter", RateConstants.BANDWIDTH_RATES);
        _context.statManager().createRateStat("bwLimiter.inboundDelayedTime", "Time to honor non-zero length inbound request (ms)", "BandwidthLimiter", RateConstants.BANDWIDTH_RATES);
        _pendingInboundRequests = new ArrayList<>(16);
        _pendingOutboundRequests = new ArrayList<>(16);
        _lastTotalSent = _totalAllocatedOutboundBytes.get();
        _lastTotalReceived = _totalAllocatedInboundBytes.get();
        _lastStatsUpdated = now();
        _refiller = new FIFOBandwidthRefiller(_context, this);
        // The refiller reads the limiter's pending lists and its counters, all
        // assigned above, so handing it {@code this} and starting it here
        // publishes nothing that is still unset.
        _refillerThread = new I2PThread(_refiller, "BWRefiller", true);
        _refillerThread.setPriority(Thread.MAX_PRIORITY);
        _refillerThread.start();
    }

    /**
     * <p>Total bytes allocated for inbound messages since start.
     * @return the total allocated inbound bytes
     */
    public long getTotalAllocatedInboundBytes() { return _totalAllocatedInboundBytes.get(); }
    /**
     * <p>Total bytes allocated for outbound messages since start.
     * @return the total allocated outbound bytes
     */
    public long getTotalAllocatedOutboundBytes() { return _totalAllocatedOutboundBytes.get(); }
    /**
     * <p>Smoothed one-second send rate.
     *
     * @return smoothed one second rate
     */
    public float getSendBps() { return _sendBps; }

    /**
     * <p>Smoothed one-second receive rate.
     *
     * @return smoothed one second rate
     */
    public float getReceiveBps() { return _recvBps; }

    /**
     * <p>Smoothed 15-second send rate.
     *
     * @return smoothed 15 second rate
     */
    public float getSendBps15s() { return _sendBps15s; }

    /**
     * <p>Smoothed 15-second receive rate.
     *
     * @return smoothed 15 second rate
     */
    public float getReceiveBps15s() { return _recvBps15s; }

    /**
     * <p>The configured maximum, not the current rate.
     * In binary K, i.e. rate / 1024.
     * @return the outbound k bytes per second
     */
    public int getOutboundKBytesPerSecond() { return _refiller.getOutboundKBytesPerSecond(); }

    /**
     * <p>The configured maximum, not the current rate.
     * In binary K, i.e. rate / 1024.
     * @return the inbound k bytes per second
     */
    public int getInboundKBytesPerSecond() { return _refiller.getInboundKBytesPerSecond(); }

    /**
     * <p>The configured maximum, not the current rate.
     * In binary K, i.e. rate / 1024.
     * @return the outbound burst k bytes per second
     */
    public int getOutboundBurstKBytesPerSecond() { return _refiller.getOutboundBurstKBytesPerSecond(); }

    /**
     * <p>The configured maximum, not the current rate.
     * In binary K, i.e. rate / 1024.
     * @return the inbound burst k bytes per second
     */
    public int getInboundBurstKBytesPerSecond() { return _refiller.getInboundBurstKBytesPerSecond(); }

    /**
     * <p>Clear and reinitialize the refiller and queues.
     */
    public synchronized void reinitialize() {
        clear();
        _refiller.reinitialize();
    }

    /** <p>Shut down the bandwidth limiter. */
    public synchronized void shutdown() {
        _refiller.shutdown();
        _refillerThread.interrupt();
        clear();
    }

    /** <p>Clear all pending requests and reset counters. */
    private void clear() {
        _pendingInboundRequests.clear();
        _pendingOutboundRequests.clear();
        _availableInbound.set(0);
        _availableOutbound.set(0);
        _maxInbound = 0;
        _maxOutbound = 0;
        _maxInboundBurst = 0;
        _maxOutboundBurst = 0;
        _unavailableInboundBurst.set(0);
        _unavailableOutboundBurst.set(0);

    }

    /**
     * <p>We intend to send traffic for a participating tunnel
     * with the given size and adjustment factor.
     * Returns true if the message can be sent within the current
     * share bandwidth limits, or false if it should be dropped.
     *
     * @param size the size of the participating message in bytes
     * @param factor multiplier of size for the drop calculation, 1 for no adjustment
     * @return true for accepted, false for drop
     * @since 0.8.12
     */
    public boolean sentParticipatingMessage(int size, float factor) {
        return _refiller.incrementParticipatingMessageBytes(size, factor);
    }

    /**
     * <p>Check if we should accept an inbound participating message.
     *
     * @param size the size of the participating message in bytes
     * @param factor multiplier of size for the drop calculation, 1 for no adjustment
     * @return true for accepted, false for drop
     */
    public boolean receivedParticipatingMessage(int size, float factor) {
        return _refiller.incrementParticipatingMessageBytesIn(size, factor);
    }

    /**
     * <p>Out bandwidth. Actual bandwidth, not smoothed, not bucketed.
     *
     * @return Bps in recent period (a few seconds)
     * @since 0.8.12
     */
    public int getCurrentParticipatingBandwidth() {
        return _refiller.getCurrentParticipatingBandwidth();
    }

    /**
     * <p>In bandwidth. Actual bandwidth, not smoothed, not bucketed.
     *
     * @return Bps in recent period (a few seconds)
     */
    public int getCurrentParticipatingBandwidthIn() {
        return _refiller.getCurrentParticipatingBandwidthIn();
    }

    /**
     * <p>In Bytes per second.
     * @return the max share bandwidth
     * @since 0.9.68
     */
    public int getMaxShareBandwidth() {
        return _refiller.getMaxShareBandwidth();
    }

    /**
     * <p>Request some bytes. Does not block.
     * @param bytesIn the number of bytes requested
     * @param purpose the purpose of the request, for logging
     * @return the request to use; never null
     */
    public Request requestInbound(int bytesIn, String purpose) {
        // try to satisfy without grabbing the global lock
        if (shortcutSatisfyInboundRequest(bytesIn))
            return _noop;
        SimpleRequest req = new SimpleRequest(bytesIn, 0);
        requestInbound(req, bytesIn, purpose);
        return req;
    }

    /**
     * <p>Request some bytes, reusing the given request if possible.
     * Does not block.
     * <p>
     * If the candidate is a SimpleRequest that is complete
     * (fully allocated and not aborted), it is reset and re-queued, avoiding a
     * new allocation. If the candidate is the shared no-op request and the
     * shortcut still applies, it is returned as-is.
     * <p>The reuse check, reset, and re-queue are serialized on the pending
     * inbound queue so the SimpleRequest is never doubled up by concurrent
     * allocators or concurrent reuse of the same candidate.
     *
     * @param candidate the request from a previous allocation for this
     *                  consumer, or null for a new request
     * @param bytesIn the number of bytes requested
     * @param purpose the purpose of the request, for logging
     * @return the request to use; never null
     * @since 0.9.71+
     */
    public Request requestInbound(Request candidate, int bytesIn, String purpose) {
        if (candidate != null) {
            if (candidate instanceof SimpleRequest) {
                SimpleRequest sr = (SimpleRequest) candidate;
                if (resetIfReusable(sr, bytesIn, 0)) {
                    requestInbound(sr, bytesIn, purpose);
                    return sr;
                }
            } else if (candidate == _noop && shortcutSatisfyInboundRequest(bytesIn)) {
                return _noop;
            }
        }
        return requestInbound(bytesIn, purpose);
    }

    /**
     * <p>Reset a previously allocated SimpleRequest for reuse if it is complete
     * (fully allocated) and not aborted. The check and the reset are performed
     * together under the pending inbound queue lock, so the request cannot be
     * observed by an allocator, reset twice, or re-queued by two threads.
     * <p>This deliberately acquires the pending queue lock <i>before</i> the
     * request lock, matching the ordering used by the satisfy/refill paths.
     * Acquiring them in the opposite order (request lock then queue lock) can
     * deadlock against a refill pass, so callers of this method must never hold
     * a SimpleRequest lock while taking the inbound queue lock.
     *
     * @param sr the SimpleRequest to consider for reuse; never the shared no-op
     * @param bytesIn the number of bytes for the reused request
     * @param priority 0 for now
     * @return true if the request was reset and should be re-queued
     * @since 0.9.71+
     */
    private boolean resetIfReusable(SimpleRequest sr, int bytesIn, int priority) {
        synchronized (_pendingInboundRequests) {
            synchronized (sr) {
                if (!sr._aborted && sr.getPendingRequested() == 0) {
                    sr.reset(bytesIn, priority);
                    return true;
                }
            }
        }
        return false;
    }

    /**
     * <p>The transports don't use this any more, so make it private
     * and a SimpleRequest instead of a Request
     * So there's no more casting.
     *
     * @param req the request to enqueue, satisfied when bytes are available
     * @param bytesIn the number of inbound bytes wanted
     * @param purpose label naming the requester, currently unused
     */
    private void requestInbound(SimpleRequest req, int bytesIn, String purpose) {
        int pending;
        synchronized (_pendingInboundRequests) {
            pending = _pendingInboundRequests.size();
            _pendingInboundRequests.add(req);
        }
        satisfyInboundRequests(req.satisfiedBuffer);
        req.satisfiedBuffer.clear();
        if (pending > 0)
            _context.statManager().addRateData("bwLimiter.pendingInboundRequests", pending);
    }

    /**
     * <p>Request some bytes. Does not block.
     * @param bytesOut the number of bytes requested
     * @param priority 0 for now
     * @param purpose the purpose of the request, for logging
     * @return the request to use; never null
     */
    public Request requestOutbound(int bytesOut, int priority, String purpose) {
        // try to satisfy without grabbing the global lock
        if (shortcutSatisfyOutboundRequest(bytesOut))
            return _noop;
        SimpleRequest req = new SimpleRequest(bytesOut, priority);
        requestOutbound(req, bytesOut, purpose);
        return req;
    }

    /**
     * <p>Request some bytes, reusing the given request if possible.
     * Does not block.
     * <p>
     * If the candidate is a SimpleRequest that is complete
     * (fully allocated and not aborted), it is reset and re-queued, avoiding a
     * new allocation. If the candidate is the shared no-op request and the
     * shortcut still applies, it is returned as-is.
     *
     * @param candidate the request from a previous allocation for this
     *                  consumer, or null for a new request
     * @param bytesOut the number of bytes requested
     * @param priority 0 for now
     * @param purpose the purpose of the request, for logging
     * @return the request to use; never null
     * @since 0.9.71+
     */
    public Request requestOutbound(Request candidate, int bytesOut, int priority, String purpose) {
        if (candidate != null) {
            if (candidate instanceof SimpleRequest) {
                SimpleRequest sr = (SimpleRequest) candidate;
                if (resetIfReusableOutbound(sr, bytesOut, priority)) {
                    requestOutbound(sr, bytesOut, purpose);
                    return sr;
                }
            } else if (candidate == _noop && shortcutSatisfyOutboundRequest(bytesOut)) {
                return _noop;
            }
        }
        return requestOutbound(bytesOut, priority, purpose);
    }

    /**
     * <p>Reset a previously allocated SimpleRequest for reuse if it is complete
     * (fully allocated) and not aborted. The check and the reset are performed
     * together under the pending outbound queue lock, so the request cannot be
     * observed by an allocator, reset twice, or re-queued by two threads.
     * <p>This deliberately acquires the pending queue lock <i>before</i> the
     * request lock, matching the ordering used by the satisfy/refill paths.
     * Acquiring them in the opposite order (request lock then queue lock) can
     * deadlock against a refill pass, so callers of this method must never hold
     * a SimpleRequest lock while taking the outbound queue lock.
     *
     * @param sr the SimpleRequest to consider for reuse; never the shared no-op
     * @param bytesOut the number of bytes for the reused request
     * @param priority 0 for now
     * @return true if the request was reset and should be re-queued
     * @since 0.9.71+
     */
    private boolean resetIfReusableOutbound(SimpleRequest sr, int bytesOut, int priority) {
        synchronized (_pendingOutboundRequests) {
            synchronized (sr) {
                if (!sr._aborted && sr.getPendingRequested() == 0) {
                    sr.reset(bytesOut, priority);
                    return true;
                }
            }
        }
        return false;
    }

    /**
     * <p>Queues an outbound request for capacity.
     *
     * @param req the request to queue
     * @param bytesOut bytes of capacity wanted
     * @param purpose the request purpose for the log
     */
    private void requestOutbound(SimpleRequest req, int bytesOut, String purpose) {
        int pending;
        synchronized (_pendingOutboundRequests) {
            pending = _pendingOutboundRequests.size();
            _pendingOutboundRequests.add(req);
        }
        satisfyOutboundRequests(req.satisfiedBuffer);
        req.satisfiedBuffer.clear();
        if (pending > 0)
            _context.statManager().addRateData("bwLimiter.pendingOutboundRequests", pending);
    }

    /**
     * <p>Inbound burst rate in KBps.
     * @param kbytesPerSecond the new inbound burst rate in KBps, stored internally in bytes
     */
    void setInboundBurstKBps(int kbytesPerSecond) {
        _maxInbound = kbytesPerSecond * 1024;
    }
    /**
     * <p>Outbound burst rate in KBps.
     * @param kbytesPerSecond the new outbound burst rate in KBps, stored internally in bytes
     */
    void setOutboundBurstKBps(int kbytesPerSecond) {
        _maxOutbound = kbytesPerSecond * 1024;
    }
    /**
     * <p>The max inbound burst, in bytes.
     * @return the inbound burst bytes
     */
    public int getInboundBurstBytes() { return _maxInboundBurst; }
    /**
     * <p>The max outbound burst, in bytes.
     * @return the outbound burst bytes
     */
    public int getOutboundBurstBytes() { return _maxOutboundBurst; }
    /**
     * <p>Inbound burst maximum, in bytes.
     * @param bytes the new inbound burst maximum, in bytes per second
     */
    void setInboundBurstBytes(int bytes) { _maxInboundBurst = bytes; }
    /**
     * <p>Outbound burst maximum, in bytes.
     * @param bytes the new outbound burst maximum, in bytes per second
     */
    void setOutboundBurstBytes(int bytes) { _maxOutboundBurst = bytes; }

    /**
     * <p>Whether either direction's allowance is behind the rate it was configured
     * with. An allocation is allowed to overdraw the allowance, so a negative
     * balance is what it looks like from the outside when senders are queued
     * against the limit and the refill has to earn the deficit back first.
     *
     * @return true if the inbound or the outbound allowance is negative
     * @since 0.9.72+
     */
    boolean isBacklogged() {
        return _availableInbound.get() < 0 || _availableOutbound.get() < 0;
    }

    /**
     * <p>The current status string.
     * @return the available, max, burst and burst-max rates for both directions
     */
    StringBuilder getStatus() {
        StringBuilder rv = new StringBuilder(128);
        rv.append("Available: ").append(_availableInbound).append('/').append(_availableOutbound).append(" * ");
        rv.append("Max: ").append(_maxInbound).append('/').append(_maxOutbound).append(" * ");
        rv.append("Burst: ").append(_unavailableInboundBurst).append('/').append(_unavailableOutboundBurst).append(" * ");
        rv.append("Burst max: ").append(_maxInboundBurst).append('/').append(_maxOutboundBurst);
        return rv;
    }

    /**
     * <p>The inbound bandwidth status.
     * @return the inbound status
     * @since 0.9.53
     */
    private StringBuilder getInboundStatus() {
        StringBuilder rv = new StringBuilder(128);
        rv.append("Available: ").append(_availableInbound).append(" * ");
        rv.append("Max: ").append(_maxInbound).append(" * ");
        rv.append("Burst: ").append(_unavailableInboundBurst).append(" * ");
        rv.append("Burst max: ").append(_maxInboundBurst);
        return rv;
    }

    /**
     * <p>The outbound bandwidth status.
     * @return the outbound status
     * @since 0.9.53
     */
    private StringBuilder getOutboundStatus() {
        StringBuilder rv = new StringBuilder(128);
        rv.append("Available: ").append(_availableOutbound).append(" * ");
        rv.append("Max: ").append(_maxOutbound).append(" * ");
        rv.append("Burst: ").append(_unavailableOutboundBurst).append(" * ");
        rv.append("Burst max: ").append(_maxOutboundBurst);
        return rv;
    }

    /**
     * <p>More bytes are available - add them to the queue and satisfy any requests
     * we can.
     *
     * @param buf contains satisfied outbound requests, really just to avoid object thrash, not really used
     * @param bytesInbound allowance to add to the inbound queue, in bytes, for the elapsed period
     * @param bytesOutbound allowance to add to the outbound queue, in bytes, for the elapsed period
     * @param maxBurstIn allow up to this many bytes in from the burst section for this time period (may be negative)
     * @param maxBurstOut allow up to this many bytes in from the burst section for this time period (may be negative)
     */
    final void refillBandwidthQueues(List<Request> buf, long bytesInbound, long bytesOutbound, long maxBurstIn, long maxBurstOut) {
        // Take some care throughout to minimize accesses to the atomics,
        // both for efficiency and to not let strange things happen if
        // it changes out from under us
        // This never had locks before concurrent, anyway

        // FIXME wrap - change to AtomicLong or detect
        int avi = _availableInbound.addAndGet((int) bytesInbound);
        if (avi > _maxInbound) {
            int uib = _unavailableInboundBurst.addAndGet(avi - _maxInbound);
            _availableInbound.set(_maxInbound);
            if (uib > _maxInboundBurst) {
                _unavailableInboundBurst.set(_maxInboundBurst);
            }
        } else {
            // try to pull in up to 1/10th of the burst rate, since we refill every 100ms
            int want = (int)maxBurstIn;
            if (want > (_maxInbound - avi))
                want = _maxInbound - avi;
            if (want > 0) {
                int uib = _unavailableInboundBurst.get();
                if (want <= uib) {
                    _availableInbound.addAndGet(want);
                    _unavailableInboundBurst.addAndGet(0 - want);
                } else {
                    _availableInbound.addAndGet(uib);
                    _unavailableInboundBurst.set(0);
                }
            }
        }

        int avo = _availableOutbound.addAndGet((int) bytesOutbound);
        if (avo > _maxOutbound) {
            int uob = _unavailableOutboundBurst.getAndAdd(avo - _maxOutbound);
            _availableOutbound.set(_maxOutbound);

            if (uob > _maxOutboundBurst) {
                _unavailableOutboundBurst.set(_maxOutboundBurst);
            }
        } else {
            // try to pull in up to the burst rate, since we refill periodically
            int want = (int)maxBurstOut;
            if (want > (_maxOutbound - avo))
                want = _maxOutbound - avo;
            if (want > 0) {
                int uob = _unavailableOutboundBurst.get();
                if (want <= uob) {
                    _availableOutbound.addAndGet(want);
                    _unavailableOutboundBurst.addAndGet(0 - want);
                } else {
                    _availableOutbound.addAndGet(uob);
                    _unavailableOutboundBurst.set(0);
                }
            }
        }

        satisfyRequests(buf);
        updateStats();
    }

    /** <p>Recomputes the cached rate statistics. */
    private void updateStats() {
        long now = now();
        long time = now - _lastStatsUpdated;
        // If at least one second has passed
        if (time >= 1000) {
            long totS = _totalAllocatedOutboundBytes.get();
            long totR = _totalAllocatedInboundBytes.get();
            long sent = totS - _lastTotalSent; // How much we sent meanwhile
            long recv = totR - _lastTotalReceived; // How much we received meanwhile
            _lastTotalSent = totS;
            _lastTotalReceived = totR;
            _lastStatsUpdated = now;

            if (_sendBps <= 0)
                _sendBps = (sent*1000f)/time;
            else
                _sendBps = (0.9f)*_sendBps + (0.1f)*(sent*1000f)/time;
            if (_recvBps <= 0)
                _recvBps = (recv*1000f)/time;
            else
                _recvBps = (0.9f)*_recvBps + (0.1f)*((float)recv*1000)/time;

            // Maintain an approximate average with a 15-second halflife
            // Weights (0.955 and 0.045) are tuned so that transition between two values (e.g. 0..10)
            // would reach their midpoint (e.g. 5) in 15s
                _sendBps15s = (0.955f)*_sendBps15s + (0.045f)*(sent*1000f)/time;

                _recvBps15s = (0.955f)*_recvBps15s + (0.045f)*((float)recv*1000)/time;
        }
    }

    /**
     * <p>Go through the queue, satisfying as many requests as possible
     * (notifying each one satisfied that the request has been granted).
     *
     * @param buffer Out parameter, returned with the satisfied outbound requests only
     */
    private final void satisfyRequests(List<Request> buffer) {
        buffer.clear();
        satisfyInboundRequests(buffer);
        buffer.clear();
        satisfyOutboundRequests(buffer);
    }

    /**
     * <p>Satisfy the pending inbound requests with currently available bandwidth.
     * @param satisfied Out parameter, returned with the satisfied requests added
     */
    private final void satisfyInboundRequests(List<Request> satisfied) {
        synchronized (_pendingInboundRequests) {
            if (_inboundUnlimited) {
                locked_satisfyInboundUnlimited(satisfied);
            } else {
                if (_availableInbound.get() > 0) {
                    locked_satisfyInboundAvailable(satisfied);
                } else {
                    // no bandwidth available
                    if (_log.shouldDebug())
                        _log.debug("Denying " + _pendingInboundRequests.size()
                                  + " pending inbound requests (no bandwidth available)\n* Status: " + getInboundStatus()
                                  + "Longest waited " + locked_getLongestInboundWait() + "ms");
                }
            }
        }

        if (satisfied != null) {
            for (int i = 0; i < satisfied.size(); i++) {
                SimpleRequest creq = (SimpleRequest)satisfied.get(i);
                creq.notifyAllocation();
            }
        }
    }

    /**
     * <p>Called from debug logging only.
     *
     * @return how long the longest-waiting inbound request has waited in ms, 0 if none pending
     */
    private long locked_getLongestInboundWait() {
        long start = -1;
        for (int i = 0; i < _pendingInboundRequests.size(); i++) {
            Request req = _pendingInboundRequests.get(i);
            if ( (start < 0) || (start > req.getRequestTime()) )
                start = req.getRequestTime();
        }
        if (start == -1)
            return 0;
        else
            return now() - start;
    }

    /**
     * <p>Called from debug logging only.
     *
     * @return how long the longest-waiting outbound request has waited in ms, 0 if none pending
     */
    private long locked_getLongestOutboundWait() {
        long start = -1;
        for (int i = 0; i < _pendingOutboundRequests.size(); i++) {
            Request req = _pendingOutboundRequests.get(i);
            if (req == null) continue;
            if ( (start < 0) || (start > req.getRequestTime()) )
                start = req.getRequestTime();
        }
        if (start == -1)
            return 0;
        else
            return now() - start;
    }

    /**
     * <p>There are no limits, so just give every inbound request whatever they want.
     *
     * @param satisfied out param, list of requests that were completely satisfied
     */
    private final void locked_satisfyInboundUnlimited(List<Request> satisfied) {
        while (!_pendingInboundRequests.isEmpty()) {
            SimpleRequest req = _pendingInboundRequests.remove(0);
            int allocated = req.getPendingRequested();
            _totalAllocatedInboundBytes.addAndGet(allocated);
            req.allocateBytes(allocated);
            satisfied.add(req);
            long waited = now() - req.getRequestTime();
            if (_log.shouldDebug())
                 _log.debug(fullGrantRow("inbound", req.segments(), waited,
                                         _pendingInboundRequests.size(), -1));
            if (waited > 10)
                _context.statManager().addRateData("bwLimiter.inboundDelayedTime", waited);
        }
    }

    /**
     * <p>We have limits, so iterate through the requests, allocating as much
     * bandwidth as we can to those who have used what we have given them and are waiting
     * for more (giving priority to the first ones who requested it).
     *
     * @param satisfied out param, list of requests that were completely satisfied
     */
    private final void locked_satisfyInboundAvailable(List<Request> satisfied) {
        for (int i = 0; i < _pendingInboundRequests.size(); i++) {
            SimpleRequest req = _pendingInboundRequests.get(i);
            long waited = now() - req.getRequestTime();
            if (req.getAborted()) {
                // connection decided they don't want the data anymore
                if (_log.shouldDebug())
                     _log.debug(abortRow("inbound", req.segments(), waited,
                                             _pendingInboundRequests.size()));
                _pendingInboundRequests.remove(i);
                i--;
                continue;
            }
            int avi = _availableInbound.get();
            if (avi <= 0) break;
            // NO, don't do this, since SSU requires a full allocation to proceed.
            // By stopping after a partial allocation, we stall SSU.
            // ok, they are really waiting for us to give them stuff
            int requested = req.getPendingRequested();
            int allocated;
            if (avi >= requested)
                allocated = requested;
            else
                allocated = avi;
            _availableInbound.addAndGet(0 - allocated);
            _totalAllocatedInboundBytes.addAndGet(allocated);
            req.allocateBytes(allocated);
            satisfied.add(req);
            if (req.getPendingRequested() > 0) {
                if (_log.shouldDebug())
                     _log.debug(partialGrantRow(allocated, "inbound", false, req.segments(),
                                                waited, _pendingInboundRequests.size(),
                                                locked_getLongestInboundWait()));
            } else {
                if (_log.shouldDebug())
                     _log.debug(partialGrantRow(allocated, "inbound", true, req.segments(),
                                                waited, _pendingInboundRequests.size(),
                                                locked_getLongestInboundWait()));
                _pendingInboundRequests.remove(i);
                i--;
                if (waited > 10)
                    _context.statManager().addRateData("bwLimiter.inboundDelayedTime", waited);
            }
        }
    }

    /**
     * <p>Satisfy the pending outbound requests with currently available bandwidth.
     * @param satisfied Out parameter, returned with the satisfied requests added
     */
    private final void satisfyOutboundRequests(List<Request> satisfied) {
        synchronized (_pendingOutboundRequests) {
            if (_outboundUnlimited) {
                locked_satisfyOutboundUnlimited(satisfied);
            } else {
                if (_availableOutbound.get() > 0) {
                    locked_satisfyOutboundAvailable(satisfied);
                } else {
                    // no bandwidth available
                    if (_log.shouldDebug())
                        _log.debug("Denying " + _pendingOutboundRequests.size()
                                  + " pending outbound requests (no bandwidth available)\n* Status: " + getOutboundStatus()
                                  + "Longest waited " + locked_getLongestOutboundWait() + "ms");
                }
            }
        }

        if (satisfied != null) {
            for (int i = 0; i < satisfied.size(); i++) {
                SimpleRequest creq = (SimpleRequest)satisfied.get(i);
                creq.notifyAllocation();
            }
        }
    }

    /**
     * <p>There are no limits, so just give every outbound request whatever they want.
     *
     * @param satisfied out param, list of requests that were completely satisfied
     */
    private final void locked_satisfyOutboundUnlimited(List<Request> satisfied) {
        while (!_pendingOutboundRequests.isEmpty()) {
            SimpleRequest req = _pendingOutboundRequests.remove(0);
            int allocated = req.getPendingRequested();
            _totalAllocatedOutboundBytes.addAndGet(allocated);
            req.allocateBytes(allocated);
            satisfied.add(req);
            long waited = now() - req.getRequestTime();
            if (_log.shouldDebug())
                 _log.debug(fullGrantRow("outbound", req.segments(), waited,
                                         _pendingOutboundRequests.size(),
                                         locked_getLongestOutboundWait()));
            if (waited > 10)
                _context.statManager().addRateData("bwLimiter.outboundDelayedTime", waited);
        }
    }

    /**
     * <p>We have limits, so iterate through the requests, allocating as much
     * bandwidth as we can to those who have used what we have given them and are waiting
     * for more (giving priority to the first ones who requested it).
     *
     * @param satisfied out param, list of requests that were completely satisfied
     */
    private final void locked_satisfyOutboundAvailable(List<Request> satisfied) {
        for (int i = 0; i < _pendingOutboundRequests.size(); i++) {
            SimpleRequest req = _pendingOutboundRequests.get(i);
            long waited = now() - req.getRequestTime();
            if (req.getAborted()) {
                // connection decided they don't want the data anymore
                if (_log.shouldDebug())
                     _log.debug(abortRow("outbound", req.segments(), waited,
                                             _pendingOutboundRequests.size()));
                _pendingOutboundRequests.remove(i);
                i--;
                continue;
            }
            int avo = _availableOutbound.get();
            if (avo <= 0) break;
            // NO, don't do this, since SSU requires a full allocation to proceed.
            // By stopping after a partial allocation, we stall SSU.
            // ok, they are really waiting for us to give them stuff
            int requested = req.getPendingRequested();
            int allocated;
            if (avo >= requested)
                allocated = requested;
            else
                allocated = avo;
            _availableOutbound.addAndGet(0 - allocated);
            _totalAllocatedOutboundBytes.addAndGet(allocated);
            req.allocateBytes(allocated);
            satisfied.add(req);
            if (req.getPendingRequested() > 0) {
                if (_log.shouldDebug())
                     _log.debug(partialGrantRow(allocated, "outbound", false, req.segments(),
                                                waited, _pendingOutboundRequests.size(),
                                                locked_getLongestOutboundWait()));
            } else {
                if (_log.shouldDebug())
                     _log.debug(partialGrantRow(allocated, "outbound", true, req.segments(),
                                                waited, _pendingOutboundRequests.size(),
                                                locked_getLongestOutboundWait()));
                _pendingOutboundRequests.remove(i);
                i--;
                if (waited > 10)
                    _context.statManager().addRateData("bwLimiter.outboundDelayedTime", waited);
            }
        }
    }

    /**
     * <p>The row for a request given everything it asked for in one pass.
     * <p>Hand-joined, the request's own text sat in the middle of the sentence -
     * "Granting inbound request Req: 42 priority: 5 12000/12000 bytes fully (waited
     * 43ms) pending 7" - 118 columns, with the wait and the queue size, the two
     * numbers that say whether the limiter is the bottleneck, past the page. The
     * wait also ran in bare milliseconds, so a sub-second wait printed as a number
     * with no unit and a long one as a five-digit run.
     *
     * @param direction {@code inbound} or {@code outbound}
     * @param request the request, in labelled segments, from
     *                {@code SimpleRequest.segments()}
     * @param waited how long the request waited, in ms
     * @param pending requests still queued when this one was granted
     * @param longest the longest wait in the queue, in ms, or -1 to leave it off
     * @return the row, every line inside the log page, never null
     * @since 0.9.72+
     */
    static String fullGrantRow(String direction, List<String> request, long waited,
                               int pending, long longest) {
        List<String> segs = new ArrayList<>(request);
        segs.add("Waited: " + DataHelper.formatDuration(waited));
        segs.add("Pending requests: " + pending);
        if (longest >= 0)
            segs.add("Longest wait: " + DataHelper.formatDuration(longest));
        return Log.packRow("Granting an " + direction + " request in full", segs);
    }

    /**
     * <p>The row for a pass that granted part of what a request asked for, and
     * whether that part finished the request or left it queued.
     * <p>The request text rode inside the sentence after a {@code Request:} label
     * that then contained three more labels, and the row spent two continuation
     * lines whatever the values held.
     *
     * @param allocated bytes granted by this pass
     * @param direction {@code inbound} or {@code outbound}
     * @param finished whether the grant completed the request
     * @param request the request, in labelled segments, from
     *                {@code SimpleRequest.segments()}
     * @param waited how long the request waited, in ms
     * @param pending requests still queued when this grant ran
     * @param longest the longest wait in the queue, in ms
     * @return the row, every line inside the log page, never null
     * @since 0.9.72+
     */
    static String partialGrantRow(int allocated, String direction, boolean finished,
                                  List<String> request, long waited, int pending,
                                  long longest) {
        List<String> segs = new ArrayList<>(request);
        segs.add("Waited: " + DataHelper.formatDuration(waited));
        segs.add("Pending requests: " + pending);
        segs.add("Longest wait: " + DataHelper.formatDuration(longest));
        return Log.packRow("Allocating " + allocated + " bytes " + direction +
                           (finished ? " to finish a partial grant" : " as a partial grant"),
                           segs);
    }

    /**
     * <p>The row for a request the connection stopped wanting before it was served.
     *
     * @param direction {@code inbound} or {@code outbound}
     * @param request the request, in labelled segments, from
     *                {@code SimpleRequest.segments()}
     * @param waited how long the request waited before it was dropped, in ms
     * @param pending requests still queued after this one went
     * @return the row, every line inside the log page, never null
     * @since 0.9.72+
     */
    static String abortRow(String direction, List<String> request, long waited,
                           int pending) {
        List<String> segs = new ArrayList<>(request);
        segs.add("Waited: " + DataHelper.formatDuration(waited));
        segs.add("Pending requests: " + pending);
        return Log.packRow("Aborting an " + direction + " request -> Dropping it", segs);
    }

    /**
     * <p>Lockless total satisfaction,
     * at some minor risk of exceeding the limits
     * and driving the available counter below zero.
     *
     * @param requested number of bytes
     * @return true if the request was satisfied outright, false if it was queued
     * @since 0.7.13
     */
    private boolean shortcutSatisfyInboundRequest(int requested) {
        boolean rv = _inboundUnlimited ||
                     (_pendingInboundRequests.isEmpty() &&
                      _availableInbound.get() >= requested);
        if (rv) {
            _availableInbound.addAndGet(0 - requested);
            _totalAllocatedInboundBytes.addAndGet(requested);
        }
        return rv;
    }

    /**
     * <p>Lockless total satisfaction,
     * at some minor risk of exceeding the limits
     * and driving the available counter below zero.
     *
     * @param requested number of bytes
     * @return true if the request was satisfied outright, false if it was queued
     * @since 0.7.13
     */
    private boolean shortcutSatisfyOutboundRequest(int requested) {
        boolean rv = _outboundUnlimited ||
                     (_pendingOutboundRequests.isEmpty() &&
                      _availableOutbound.get() >= requested);
        if (rv) {
            _availableOutbound.addAndGet(0 - requested);
            _totalAllocatedOutboundBytes.addAndGet(requested);
        }
        return rv;
    }

    /** <p>One bandwidth capacity request. */
    private static class SimpleRequest implements Request {
        /** <p>Capacity granted so far. */
        private int _allocated;
        /** <p>Capacity requested in total. */
        private int _total;
        /** <p>Unique id of the request. */
        private long _requestId;
        /** <p>When the request was made. */
        private long _requestTime;
        /** <p>Grants made since the request last waited. */
        private int _allocationsSinceWait;
        /** <p>True if the requester gave up. */
        private volatile boolean _aborted;
        /** <p>True if the request has ever waited. */
        private boolean _waited;
        /** <p>Requests satisfied in the same pass. */
        final List<Request> satisfiedBuffer;
        /** <p>Listener notified when the request completes. */
        private CompleteListener _lsnr;
        /** <p>Caller's object stored with the request. */
        private Object _attachment;
        /** <p>Priority of the request. */
        private int _priority;

        /**
         * <p>Allocation request for the given byte count.
         *
         * @param bytes bytes of capacity wanted
         * @param priority 0 for now
         */
        public SimpleRequest(int bytes, int priority) {
            satisfiedBuffer = new ArrayList<>(1);
            reset(bytes, priority);
        }

        /**
         * <p>Reinitialize this request for a new allocation by the same consumer.
         * Only called when the request is complete (fully allocated) and no
         * longer in the pending queue; aborted requests are never reset.
         *
         * @param bytes the byte count
         * @param priority 0 for now
         * @since 0.9.71+
         */
        public void reset(int bytes, int priority) {
            _total = bytes;
            _priority = priority;
            // following two are temp until switch to PBQ
            _requestTime = System.currentTimeMillis();
            _requestId = __requestId.incrementAndGet();
            _allocated = 0;
            _allocationsSinceWait = 0;
            _aborted = false;
            _waited = false;
            _lsnr = null;
            _attachment = null;
        }

        /** <p>Uses System clock, not context clock. */
        public long getRequestTime() { return _requestTime; }
        /**
         * <p>The total number of bytes requested.
         * @return the total requested
         */
        public int getTotalRequested() { return _total; }
        /**
         * <p>The number of requested bytes not yet allocated.
         * @return the outstanding allocation in bytes, 0 when fully allocated
         */
        public synchronized int getPendingRequested() { return _total - _allocated; }
        /**
         * <p>Whether this request has been aborted.
         * @return true if {@link #abort()} was called, so no more bytes will be allocated
         */
        public boolean getAborted() { return _aborted; }
        /**
         * <p>Abort the request; the connection no longer wants the data.
         */
        public synchronized void abort() {
            _aborted = true;
            // so isComplete() will return true
            _allocated = _total;
            notifyAllocation();
        }
        /**
         * <p>The listener notified when the request completes.
         * @return the complete listener
         */
        public synchronized CompleteListener getCompleteListener() { return _lsnr; }

        /**
         * <p>Only used by NTCP.
         */
        public void setCompleteListener(CompleteListener lsnr) {
            boolean complete = false;
            synchronized (this) {
                _lsnr = lsnr;
                if (isComplete()) {
                    complete = true;
                }
            }
            if (complete && lsnr != null) {
                lsnr.complete(this);
            }
        }

        /**
         * <p>Checks whether the request got all its capacity.
         *
         * @return true if fully allocated
         */
        private synchronized boolean isComplete() { return _allocated >= _total; }

        /**
         * <p>Only used by SSU.
         * May return without allocating.
         * Check {@link #getPendingRequested()} &gt; 0 in a loop.
         */
        public void waitForNextAllocation() {
            boolean complete = false;
            try {
                synchronized (this) {
                    _waited = true;
                    _allocationsSinceWait = 0;
                    if (isComplete())
                        complete = true;
                    else
                        wait(100);
                }
            } catch (InterruptedException ie) {
                Thread.currentThread().interrupt();
            }
            if (complete && _lsnr != null)
                _lsnr.complete(this);
        }

        /**
         * <p>Only returns nonzero if there's no listener and {@link #waitForNextAllocation()}
         * has been called (i.e. SSU)
         * Now unused.
         *
         * @return grants since the last wait, zero if there is a listener
         */
        synchronized int getAllocationsSinceWait() { return _waited ? _allocationsSinceWait : 0; }

        /**
         * <p>Increments allocationsSinceWait only if there is a listener.
         * Does not notify; caller must call notifyAllocation().
         *
         * @param bytes bytes of capacity granted
         */
        synchronized void allocateBytes(int bytes) {
            _allocated += bytes;
            if (_lsnr == null)
                _allocationsSinceWait++;
        }

        /** <p>Counts one grant since the last wait. */
        void notifyAllocation() {
            boolean complete = false;
            synchronized (this) {
                if (isComplete())
                    complete = true;
                notifyAll();
            }
            if (complete && _lsnr != null) {
                _lsnr.complete(this);

            }
        }

        /**
         * <p>Attach an arbitrary object to this request.
         */
        public void attach(Object obj) { _attachment = obj; }
        /**
         * <p>The attached object, or null.
         */
        public Object attachment() { return _attachment; }

        /**
         * <p>The request priority, as required by the PQEntry interface.
         * @return the priority passed to the request constructor
         */
        public int getPriority() { return _priority; }
        /**
         * <p>Sequence number assigned to this request.
         * Currently a no-op - the assignment is commented out, uncomment it when
         * switching to PBQ.
         */
        public void setSeqNum(long num) { /** <p>_requestId = num; */ }
        public long getSeqNum() { return _requestId; }

        /**
        /**
         * <p>The request as labelled segments, for a log row built with
         * {@link Log#packRow}.
         * <p>{@link #toString()} writes the three values as one run, so a row that
         * labels that run nests three segments inside its own label and the packer
         * cannot break between them - the request alone left 45 columns for the rest
         * of a 100-column line.
         *
         * @return the id, the priority and the bytes granted so far, never null
         * @since 0.9.72+
         */
        List<String> segments() {
            return Arrays.asList("Request: " + _requestId,
                                 "Priority: " + _priority,
                                 "Granted: " + _allocated + " of " + _total + " bytes");
        }

        /**
         * <p>The string representation of the request.
         */
        @Override
        public String toString() {
            return "Req: " + _requestId + " priority: " + _priority +
                   ' ' + _allocated + '/' + _total + " bytes";
        }
    }

    /**
     * <p>A bandwidth request, either inbound or outbound.
     */
    public interface Request extends PQEntry {
        /**
         * <p>When the request was made.
         * @return the creation time in milliseconds from the System clock
         */
        public long getRequestTime();
        /**
         * <p>How many bytes were requested.
         * @return the size of the request in bytes
         */
        public int getTotalRequested();
        /**
         * <p>How many bytes were requested and haven't yet been allocated.
         * @return the outstanding allocation in bytes, 0 when fully allocated
         */
        public int getPendingRequested();
        /**
         * <p>Block until we are allocated some more bytes.
         * May return without allocating.
         * Check getPendingRequested() &gt; 0 in a loop.
         */
        public void waitForNextAllocation();
        /** <p>We no longer want the data requested (the connection closed). */
        public void abort();
        /**
         * <p>Whether this request was aborted.
         * @return true if abort() has been called, so no more bytes will be allocated
         */
        public boolean getAborted();
        /**
         * <p>The listener notified when the request is complete.
         * @param lsnr notified once fully allocated; null clears any previously set listener
         */
        public void setCompleteListener(CompleteListener lsnr);
        /**
         * <p>Only supported if the request is not satisfied.
         * @param obj the caller's own state, returned by {@link #attachment()}
         */
        public void attach(Object obj);
        /**
         * <p>The attached object, or null.
         * @return the object passed to {@link #attach}, or null if none was attached
         */
        public Object attachment();
        /**
         * <p>The listener notified when the request completes.
         * @return the complete listener
         */
        public CompleteListener getCompleteListener();
    }

    /**
     * <p>Listener for bandwidth request completion events.
     */
    public interface CompleteListener {
        /**
         * <p>Notify the listener that the request completed.
         * @param req the request that has now been fully allocated
         */
        public void complete(Request req);
    }

    /** <p>The shared request that consumes no capacity. */
    private static final NoopRequest _noop = new NoopRequest();

    /** <p>A request that always succeeds without capacity. */
    private static class NoopRequest implements Request {
        /** <p>A bandwidth request that transfers nothing. */
        private NoopRequest() {}

        /**
         * <p>Abort the request; no-op.
         */
        public void abort() {
            // No-op - intentionally empty
        }
        /**
         * <p>Whether this request was aborted; always false.
         * @return always false, a no-op request is never aborted
         */
        public boolean getAborted() { return false; }
        /**
         * <p>The pending requested bytes; always 0.
         * @return always 0, a no-op request never has anything outstanding
         */
        public int getPendingRequested() { return 0; }
        /**
         * <p>The string representation; "noop".
         */
        @Override
        public String toString() { return "noop"; }
        /**
         * <p>The request time; always 0.
         * @return the request time
         */
        public long getRequestTime() { return 0; }
        /**
         * <p>The total requested bytes; always 0.
         * @return the total requested
         */
        public int getTotalRequested() { return 0; }
        /**
         * <p>Wait for the next allocation; no-op.
         */
        public void waitForNextAllocation() {
            // No-op - intentionally empty
        }
        /**
         * <p>The complete listener; always null.
         * @return the complete listener
         */
        public CompleteListener getCompleteListener() { return null; }
        /**
         * <p>Immediately notify the listener that the request completed.
         */
        public void setCompleteListener(CompleteListener lsnr) {
            lsnr.complete(NoopRequest.this);
        }
        /**
         * <p>Throw, since a satisfied request cannot be attached to.
         */
        public void attach(Object obj) {
            throw new UnsupportedOperationException("Don't attach to a satisfied request");
        }
        /**
         * <p>The attached object; always null.
         */
        public Object attachment() { return null; }
        /**
         * <p>The request priority; always 0, as required by the PQEntry interface.
         * @return always 0, a no-op request carries no priority
         */
        public int getPriority() { return 0; }
        /**
         * <p>Sequence number assigned to this request; no-op.
         */
        public void setSeqNum(long num) {
            // No-op - intentionally empty
        }
        /**
         * <p>The sequence number; always 0.
         * @return always 0, a no-op request is never sequenced
         */
        public long getSeqNum() { return 0; }
    }
}
