package net.i2p.router.transport;

import java.util.ArrayList;
import java.util.List;
import net.i2p.router.Router;
import net.i2p.router.RouterContext;

import net.i2p.stat.RateConstants;
import net.i2p.util.Log;
import net.i2p.util.SyntheticREDQueue;
import net.i2p.util.SystemVersion;

/**
 * <p>Bandwidth token refiller for FIFO-based bandwidth limiting.
 * <p>
 * This thread periodically refills bandwidth token buckets
 * for the FIFOBandwidthLimiter. It runs independently
 * to ensure tokens are available at regular intervals,
 * preventing traffic starvation and maintaining consistent
 * throughput.
 * <p>
 * <strong>Refill Strategy:</strong>
 * <ul>
 * <li>Fixed interval token replenishment</li>
 * <li>Configurable refill rates and amounts</li>
 * <li>Separate inbound and outbound bandwidth tracking</li>
 * <li>Participating bandwidth counter (since 0.8.12)</li>
 * <li>Thread-safe operations with atomic counters</li>
 * </ul>
 * <p>
 * <strong>Configuration:</strong>
 * <ul>
 * <li>Configurable inbound bandwidth limits (KBps)</li>
 * <li>Configurable outbound bandwidth limits (KBps)</li>
 * <li>Adjustable refill intervals and amounts</li>
 * <li>System property integration for defaults</li>
 * </ul>
 * <p>
 * <strong>Thread Safety:</strong>
 * <ul>
 * <li>Atomic counters for bandwidth tracking</li>
 * <li>Thread-safe refill operations</li>
 * <li>Non-blocking queue operations</li>
 * </ul>
 * <p>
 * <strong>Note:</strong> This class was originally created to provide a
 * dedicated thread for bandwidth refilling when the main limiter
 * needed thread resources. As of 0.8.12, it also includes
 * participating bandwidth counter functionality.
 * <p>
 * Public only for properties and defaults.
 */
public class FIFOBandwidthRefiller implements Runnable {
    /** <p>Logger for the bandwidth refiller. */
    private final Log _log;
    /** <p>The router context. */
    private final RouterContext _context;
    /** <p>The limiter whose queues are refilled. */
    private final FIFOBandwidthLimiter _limiter;
    /** <p>Queue estimating the outbound share. */
    private volatile SyntheticREDQueue _partBWE;
    /** <p>Queue estimating the inbound share. */
    private volatile SyntheticREDQueue _partBWEIn;

    /** <p>How many KBps to allow. */
    private volatile int _inboundKBytesPerSecond;
    /** <p>How many KBps to allow. */
    private volatile int _outboundKBytesPerSecond;
    /** <p>How many KBps to allow during burst. */
    private volatile int _inboundBurstKBytesPerSecond;
    /** <p>How many KBps to allow during burst. */
    private volatile int _outboundBurstKBytesPerSecond;
    /** <p>When we last replenished the queue. */
    private volatile long _lastRefillTime;
    /**
     * <p>The rates the refill loop last wrote its status dump with, so an
     * unchanged configuration is not written again. Null until the first pass,
     * and read only from the refill thread.
     */
    private String _lastStatusRates;
    /** <p>Whether the last status dump was written while the allowance was behind its rate. */
    private boolean _lastStatusBacklogged;
    /** <p>When we last checked the config for updates. */
    private volatile long _lastCheckConfigTime;
    /** <p>How frequently we check the config for updates. */
    private volatile long _configCheckPeriodMs = 60*1000L;
    /** <p>True while the refiller runs. */
    private volatile boolean _isRunning;

    /** <p>Property for inbound bandwidth. */
    public static final String PROP_INBOUND_BANDWIDTH = "i2np.bandwidth.inboundKBytesPerSecond";
    /** <p>Property for outbound bandwidth. */
    public static final String PROP_OUTBOUND_BANDWIDTH = "i2np.bandwidth.outboundKBytesPerSecond";
    /** <p>Property for inbound burst bandwidth. */
    public static final String PROP_INBOUND_BURST_BANDWIDTH = "i2np.bandwidth.inboundBurstKBytesPerSecond";
    /** <p>Property for outbound burst bandwidth. */
    public static final String PROP_OUTBOUND_BURST_BANDWIDTH = "i2np.bandwidth.outboundBurstKBytesPerSecond";
    /** <p>Property for inbound bandwidth peak. */
    public static final String PROP_INBOUND_BANDWIDTH_PEAK = "i2np.bandwidth.inboundBurstKBytes";
    /** <p>Property for outbound bandwidth peak. */
    public static final String PROP_OUTBOUND_BANDWIDTH_PEAK = "i2np.bandwidth.outboundBurstKBytes";
    /** <p>Default inbound bandwidth, in KBps, unlimited is not allowed. */
    public static final int DEFAULT_INBOUND_BANDWIDTH = 1024;
    /**
     * <p>Default outbound bandwidth, in KBps, unlimited is not allowed.
     *
     * <p>Caution, this value and the inbound one together set our bandwidth class:
     * Router.getBandwidthClass() takes the lesser of the two and multiplies it by
     * router.sharePercentage (90% by default), then picks the class from the
     * Router.MIN_BW_* thresholds. At 256 the math is 256 * 0.9 = 230, which lands
     * in the O class (129-256 after the share math) rather than the N class the
     * old 128 sat in. Moving class changes what we publish in our RouterInfo and
     * what we will take on: the per-transport connection factor in
     * TransportImpl.getMaxConnections() goes from x3 to x5, so a floodfill
     * participant goes from 1,800 to 3,000 peer connections per transport, under
     * the 4,000 cap. Anything above 142 leaves the N class; anything above 284
     * leaves the O class.
     */
    public static final int DEFAULT_OUTBOUND_BANDWIDTH = 256;
    /** <p>Default inbound burst bandwidth. */
    public static final int DEFAULT_INBOUND_BURST_BANDWIDTH = 1024;
    /**
     * <p>Default outbound burst bandwidth, in KBps. Kept at the sustained default
     * the way the inbound pair is: the console's bandwidth forms derive the
     * sustained value by discounting the burst value, so a burst default below
     * the sustained default is a pair the forms never produce.
     */
    public static final int DEFAULT_OUTBOUND_BURST_BANDWIDTH = 256;

    /** <p>Default burst seconds. */
    public static final int DEFAULT_BURST_SECONDS = 60;

    /** <p>For now, until there is some tuning and safe throttling, we set the floor at this inbound (KBps). */
    public static final int MIN_INBOUND_BANDWIDTH = 32;
    /** <p>For now, until there is some tuning and safe throttling, we set the floor at this outbound (KBps). */
    public static final int MIN_OUTBOUND_BANDWIDTH = 32;
    /** <p>For now, until there is some tuning and safe throttling, we set the floor at this during burst (KBps). */
    public static final int MIN_INBOUND_BANDWIDTH_PEAK = 32;
    /** <p>For now, until there is some tuning and safe throttling, we set the floor at this during burst (KBps). */
    public static final int MIN_OUTBOUND_BANDWIDTH_PEAK = 32;
    /**
     * <p>Max for reasonable Bloom filter false positive rate.
     * Do not increase without adding a new Bloom filter size!
     * See util/DecayingBloomFilter and tunnel/BloomFilterIVValidator.
     */
    public static final int MAX_OUTBOUND_BANDWIDTH = SystemVersion.isSlow() || SystemVersion.getCores() == 1 ? 16384 :
                                                     SystemVersion.getCores() < 3 || SystemVersion.getMaxMemory() < 1024*1024*1024L ? 32768 :
                                                     SystemVersion.getCores() < 6 || SystemVersion.getMaxMemory() < 3072*1024*1024L ? 65536 :
                                                     SystemVersion.getCores() >= 8 && SystemVersion.getMaxMemory() >= 4096*1024*1024L ? 262144 :
                                                     131072;

    /** <p>Largest share of the capacity we take. */
    private static final float MAX_SHARE_PERCENTAGE = 0.90f;
    /** <p>Share of the limit the refill stays under. */
    private static final float SHARE_LIMIT_FACTOR = 0.95f;

    /**
     * <p>How often we replenish the queues.
     * The bandwidth limiter will get an update this often (ms).
     */
    private static volatile long _replenishFrequency = SystemVersion.isSlow() || SystemVersion.getCPULoadAvg() > 80 ? 100 : 20;

    /**
     * <p>How often the queues are replenished.
     * @return the replenish frequency in ms
     */
    public static long getReplenishFrequency() { return _replenishFrequency; }

    /**
     * <p>Set the replenish frequency, bounded to 5..200 ms.
     * @param ms requested interval between queue replenishments, in milliseconds
     */
    public static void setReplenishFrequency(long ms) { _replenishFrequency = Math.max(5, Math.min(200, ms)); }

    /**
     * <p>Refiller keeping the given limiter's queues full.
     * @param context the router context supplying the log and the stats
     * @param limiter the limiter whose queues are replenished
     */
    FIFOBandwidthRefiller(RouterContext context, FIFOBandwidthLimiter limiter) {
        _limiter = limiter;
        _context = context;
        _log = context.logManager().getLog(FIFOBandwidthRefiller.class);
        _context.statManager().createRequiredRateStat("bwLimiter.participatingBandwidthQueue",
                                              "Participating tunnel queue (bytes)", "BandwidthLimiter",
                                              RateConstants.SIDEBAR_RATES);
        reinitialize();
        _isRunning = true;
    }

    /** <p>Shut down the bandwidth refiller. */
    synchronized void shutdown() {
        _isRunning = false;
    }

    public void run() {
        // bootstrap 'em with nothing
        _lastRefillTime = _limiter.now();
        List<FIFOBandwidthLimiter.Request> buffer = new ArrayList<>(2);
        byte i = 0;
        while (_isRunning) {
            long now = _limiter.now();
            if (now >= _lastCheckConfigTime + _configCheckPeriodMs) {
                checkConfig();
                now = _limiter.now();
                _lastCheckConfigTime = now;
            }
            // just for the stats
            if ((++i) == 0)
                updateParticipating(now);

            boolean updated = updateQueues(buffer, now);
            if (updated) {
                _lastRefillTime = now;
            }

            try { Thread.sleep(_replenishFrequency); } catch (InterruptedException ie) { Thread.currentThread().interrupt(); }
        }
    }

    /** <p>Reset refill timing and reload configuration. */
    synchronized void reinitialize() {
        _lastRefillTime = _limiter.now();
        checkConfig();
        _lastCheckConfigTime = _lastRefillTime;
    }

    /**
     * <p>Refills the queues and reports any change.
     *
     * @param buffer the queues to refill
     * @param now the current time, in ms
     * @return true if any limit changed
     */
    private boolean updateQueues(List<FIFOBandwidthLimiter.Request> buffer, long now) {
        long numMs = (now - _lastRefillTime);
        if (_log.shouldDebug())
            logStatus();
        // clock skew
        if (numMs >= _replenishFrequency * 50 || numMs <= 0)
            numMs = _replenishFrequency;
        if (numMs >= _replenishFrequency) {
            long inboundToAdd = ((long) 1024 * _inboundKBytesPerSecond * numMs)/1000;
            long outboundToAdd = ((long) 1024 * _outboundKBytesPerSecond * numMs)/1000;

            if (inboundToAdd < 0) inboundToAdd = 0;
            if (outboundToAdd < 0) outboundToAdd = 0;

            long maxBurstIn = ((long) (_inboundBurstKBytesPerSecond-_inboundKBytesPerSecond) * 1024 * numMs)/1000;
            long maxBurstOut = ((long) (_outboundBurstKBytesPerSecond-_outboundKBytesPerSecond) * 1024 * numMs)/1000;
            _limiter.refillBandwidthQueues(buffer, inboundToAdd, outboundToAdd, maxBurstIn, maxBurstOut);

            return true;
        } else {
            if (_log.shouldDebug())
                _log.debug("Refresh delay too fast (" + numMs + "ms)");
            return false;
        }
    }

    /**
     * <p>Writes the bandwidth status, but only when something an operator could
     * act on has changed: a configured rate, or the allowance going behind or
     * back in front of its rate.
     */
    private void logStatus() {
        String rates = "Rate in: " + _inboundKBytesPerSecond + "KB/s" +
                       " * Rate out: " + _outboundKBytesPerSecond + "KB/s";
        String burst = "Burst rate in: " + _inboundBurstKBytesPerSecond + "KB/s" +
                       " * Burst rate out: " + _outboundBurstKBytesPerSecond + "KB/s";
        // the four rates are the comparison key, whatever shape the dump below
        // writes them in
        String key = statusKey(rates, burst);
        boolean backlogged = _limiter.isBacklogged();
        if (!statusChanged(key, _lastStatusRates, backlogged, _lastStatusBacklogged))
            return;
        boolean changed = _lastStatusRates == null || !_lastStatusRates.equals(key);
        _lastStatusRates = key;
        _lastStatusBacklogged = backlogged;
        if (changed) {
            if (_log.shouldDebug())
                _log.debug(statusRow("Bandwidth limits changed", "", rates, burst,
                                   _limiter.getStatus().toString()));
        } else {
            String outcome = backlogged ? "Senders are queued" : "Senders are released";
            String finding = backlogged ? "Bandwidth allowance exhausted"
                                        : "Bandwidth allowance recovered";
            if (_log.shouldDebug())
                _log.debug(statusRow(finding, outcome, rates, burst,
                                     _limiter.getStatus().toString()));
        }
    }

    /**
     * <p>The comparison key that decides whether the status dump is written at all - the
     * four rates, joined, whatever shape the dump below writes them in. The limiter's own
     * tally is deliberately not part of it: it moves every pass, and keying on it wrote
     * the dump on every refill tick.
     *
     * @param rates the steady-state in and out rates as one segment
     * @param burst the burst in and out rates as one segment
     * @return the key, never null
     * @since 0.9.72+
     */
    static String statusKey(String rates, String burst) {
        return rates + " * " + burst;
    }

    /**
     * <p>The status dump: what happened, then the two rate segments and the limiter's
     * tally, packed onto as few lines as the column takes.
     * <p>Both call sites joined the same three parts by hand with the same markers, and the
     * backlog pair spelled its outcome inside the finding string, so an arrow could end up
     * in front of the rates as well. The packer places the segments now and the outcome is
     * a separate argument, so the row carries exactly one arrow.
     *
     * @param finding what happened, before the arrow
     * @param outcome what the router did about it, after the arrow, empty for a rate change
     * @param rates the steady-state in and out rates as one segment
     * @param burst the burst in and out rates as one segment
     * @param limiter the limiter's tally, one line of {@code key: value} segments
     * @return the row, every line inside the log page, never null
     * @since 0.9.72+
     */
    static String statusRow(String finding, String outcome, String rates, String burst,
                            String limiter) {
        List<String> segments = new ArrayList<String>(4);
        if (outcome.isEmpty()) {
            // A rate change has no separate outcome: the new rates are the finding.
            finding += " -> " + rates;
        } else {
            finding += " -> " + outcome;
            segments.add(rates);
        }
        segments.add(burst);
        segments.add(limiter);
        return Log.packRow(finding, segments);
    }

    /**
     * <p>Whether the refill loop should write its status dump. The loop runs at the
     * replenish frequency - five ms on a router with the Tuner at its floor -
     * while the rates it reports change only when the config is re-read once a
     * minute, so writing it on every pass put 273,572 dumps, 1.64M lines and 56%
     * of a 24-minute DEBUG log ring, on disk to report 18,338 distinct states.
     *
     * @param rates the configured rates as the dump writes them
     * @param lastRates the same form as of the previous dump, or null for the
     *                  first pass
     * @param backlogged whether an allowance is currently behind its rate, i.e.
     *                   senders are queued against it
     * @param lastBacklogged the same as of the previous dump
     * @return true if the rates changed or the backlog state flipped
     * @since 0.9.72+
     */
    static boolean statusChanged(String rates, String lastRates, boolean backlogged, boolean lastBacklogged) {
        return lastRates == null || !lastRates.equals(rates) || backlogged != lastBacklogged;
    }

    /**
     * <p>In Bytes per second.
     * @return the share bandwidth
     */
    private int getShareBandwidth() {
        int maxKBps = Math.min(_inboundKBytesPerSecond, _outboundKBytesPerSecond);
        // limit to 90% so it doesn't clog up at the transport bandwidth limiter
        // router() may be null before the router is fully wired (e.g. test contexts)
        double sharePct = _context.router() != null ? _context.router().getSharePercentage()
                                                    : Router.DEFAULT_SHARE_PERCENTAGE / 100.0d;
        float share = Math.min((float) sharePct, MAX_SHARE_PERCENTAGE);
        return (int) (maxKBps * share * 1024f * SHARE_LIMIT_FACTOR);
    }

    /** <p>Re-reads the bandwidth settings if they changed. */
    private void checkConfig() {
        updateInboundRate();
        updateOutboundRate();
        updateInboundBurstRate();
        updateOutboundBurstRate();
        updateInboundPeak();
        updateOutboundPeak();

        // if share bandwidth config changed, throw out the SyntheticREDQueue and make a new one
        int maxBps = getShareBandwidth();
        if (_partBWE == null || maxBps != _partBWE.getMaxBandwidth()) {
            _partBWE = new SyntheticREDQueue(_context, maxBps);
            _partBWEIn = new SyntheticREDQueue(_context, maxBps);
        }


    }

    /** <p>Refills the inbound bandwidth queue. */
    private void updateInboundRate() {
        int in = _context.getProperty(PROP_INBOUND_BANDWIDTH, DEFAULT_INBOUND_BANDWIDTH);
        if (in != _inboundKBytesPerSecond) {
            // bandwidth was specified *and* changed
                if ( (in <= 0) || (in > MIN_INBOUND_BANDWIDTH) )
                    _inboundKBytesPerSecond = in;
                else
                    _inboundKBytesPerSecond = MIN_INBOUND_BANDWIDTH;
                if (_log.shouldDebug())
                    _log.debug("Updating Inbound rate to " + _inboundKBytesPerSecond + " KB/s");
        }

        if (_inboundKBytesPerSecond <= 0)
            _inboundKBytesPerSecond = DEFAULT_INBOUND_BANDWIDTH;
    }

    /** <p>Refills the outbound bandwidth queue. */
    private void updateOutboundRate() {
        int out = _context.getProperty(PROP_OUTBOUND_BANDWIDTH, DEFAULT_OUTBOUND_BANDWIDTH);
        if (out != _outboundKBytesPerSecond) {
            // bandwidth was specified *and* changed
                if (out >= MAX_OUTBOUND_BANDWIDTH)
                    _outboundKBytesPerSecond = MAX_OUTBOUND_BANDWIDTH;
                else if ( (out <= 0) || (out >= MIN_OUTBOUND_BANDWIDTH) )
                    _outboundKBytesPerSecond = out;
                else
                    _outboundKBytesPerSecond = MIN_OUTBOUND_BANDWIDTH;
                if (_log.shouldDebug())
                    _log.debug("Updating Outbound rate to " + _outboundKBytesPerSecond + " KB/s");
        }

        if (_outboundKBytesPerSecond <= 0)
            _outboundKBytesPerSecond = DEFAULT_OUTBOUND_BANDWIDTH;
    }

    /** <p>Refills the inbound burst queue. */
    private void updateInboundBurstRate() {
        int in = _context.getProperty(PROP_INBOUND_BURST_BANDWIDTH, DEFAULT_INBOUND_BURST_BANDWIDTH);
        if (in != _inboundBurstKBytesPerSecond) {
            // bandwidth was specified *and* changed
                if ( (in <= 0) || (in >= _inboundKBytesPerSecond) )
                    _inboundBurstKBytesPerSecond = in;
                else
                    _inboundBurstKBytesPerSecond = _inboundKBytesPerSecond;
                if (_log.shouldDebug())
                    _log.debug("Updating Inbound burst rate to " + _inboundBurstKBytesPerSecond + " KB/s");
        }

        if (_inboundBurstKBytesPerSecond <= 0)
            _inboundBurstKBytesPerSecond = DEFAULT_INBOUND_BURST_BANDWIDTH;
        if (_inboundBurstKBytesPerSecond < _inboundKBytesPerSecond)
            _inboundBurstKBytesPerSecond = _inboundKBytesPerSecond;
        _limiter.setInboundBurstKBps(_inboundBurstKBytesPerSecond);
    }

    /** <p>Refills the outbound burst queue. */
    private void updateOutboundBurstRate() {
        int out = _context.getProperty(PROP_OUTBOUND_BURST_BANDWIDTH, DEFAULT_OUTBOUND_BURST_BANDWIDTH);
        if (out != _outboundBurstKBytesPerSecond) {
            // bandwidth was specified *and* changed
                if ( (out <= 0) || (out >= _outboundKBytesPerSecond) )
                    _outboundBurstKBytesPerSecond = out;
                else
                    _outboundBurstKBytesPerSecond = _outboundKBytesPerSecond;
                if (_log.shouldDebug())
                    _log.debug("Updating Outbound burst rate to " + _outboundBurstKBytesPerSecond + " KB/s");
        }

        if (_outboundBurstKBytesPerSecond <= 0)
            _outboundBurstKBytesPerSecond = DEFAULT_OUTBOUND_BURST_BANDWIDTH;
        if (_outboundBurstKBytesPerSecond < _outboundKBytesPerSecond)
            _outboundBurstKBytesPerSecond = _outboundKBytesPerSecond;
        _limiter.setOutboundBurstKBps(_outboundBurstKBytesPerSecond);
    }

    /**
     * <p>Converts a burst peak from KB to bytes, the unit the limiter holds it in.
     * The net config page and the setup wizard both write the peak as KB, and
     * the default is {@code DEFAULT_BURST_SECONDS} times the burst rate, so any
     * router above about 35 MB/s asks for more than {@link Integer#MAX_VALUE}
     * bytes and a plain {@code * 1024} wraps the peak negative: a running router
     * held 2,343,730 KB and its limiter status line printed {@code Burst max:
     * -1894987776} on all 273,572 refills of a 24-minute log window, leaving
     * the inbound burst clamped to a negative floor.
     *
     * @param kbytes the burst peak, in kilobytes
     * @return the same peak in bytes, capped at {@link Integer#MAX_VALUE}
     *         instead of wrapping, or 0 if the peak is not positive
     * @since 0.9.72+
     */
    static int burstBytes(long kbytes) {
        if (kbytes <= 0) {
            return 0;
        }
        long bytes = kbytes * 1024L;
        return bytes > Integer.MAX_VALUE ? Integer.MAX_VALUE : (int) bytes;
    }

    /**
     * <p>Picks one direction's burst peak in bytes from what the config check has
     * on hand. A peak below the floor is treated as unset, and the burst rate
     * is the floor under the peak either way, so the peak never ends below what
     * one second of burst traffic needs.
     *
     * @param peakKB the configured peak, in kilobytes, or the
     *               {@code DEFAULT_BURST_SECONDS} times burst-rate default
     * @param burstKBps that direction's burst rate, in kilobytes per second
     * @param minPeakKB the floor below which the configured peak is ignored
     * @return the peak in bytes, never negative and never below one second of
     *         burst traffic
     * @since 0.9.72+
     */
    static int burstPeakBytes(int peakKB, int burstKBps, int minPeakKB) {
        long kb = peakKB >= minPeakKB ? peakKB : minPeakKB;
        return burstBytes(Math.max(kb, burstKBps));
    }

    /** <p>Updates the peak inbound rate estimate, in bytes, from the KB property. */
    private void updateInboundPeak() {
        int peak = _context.getProperty(PROP_INBOUND_BANDWIDTH_PEAK,
                                        DEFAULT_BURST_SECONDS * _inboundBurstKBytesPerSecond);
        int bytes = burstPeakBytes(peak, _inboundBurstKBytesPerSecond, MIN_INBOUND_BANDWIDTH_PEAK);
        // the property is KB and the limiter holds bytes, so compare the two in
        // the limiter's unit - comparing them as written differed on every
        // check and re-set the peak once a minute forever
        if (bytes != _limiter.getInboundBurstBytes()) {
            _limiter.setInboundBurstBytes(bytes);
        }
    }

    /** <p>Updates the peak outbound rate estimate, in bytes, from the KB property. */
    private void updateOutboundPeak() {
        int peak = _context.getProperty(PROP_OUTBOUND_BANDWIDTH_PEAK,
                                        DEFAULT_BURST_SECONDS * _outboundBurstKBytesPerSecond);
        int bytes = burstPeakBytes(peak, _outboundBurstKBytesPerSecond, MIN_OUTBOUND_BANDWIDTH_PEAK);
        if (bytes != _limiter.getOutboundBurstBytes()) {
            _limiter.setOutboundBurstBytes(bytes);
        }
    }

    /**
     * <p>Configured outbound bandwidth.
     * @return the configured outbound bandwidth in KBps
     */
    int getOutboundKBytesPerSecond() { return _outboundKBytesPerSecond; }
    /**
     * <p>Configured inbound bandwidth.
     * @return the configured inbound bandwidth in KBps
     */
    int getInboundKBytesPerSecond() { return _inboundKBytesPerSecond; }
    /**
     * <p>Configured outbound burst bandwidth.
     * @return the configured outbound burst bandwidth in KBps
     */
    int getOutboundBurstKBytesPerSecond() { return _outboundBurstKBytesPerSecond; }
    /**
     * <p>Configured inbound burst bandwidth.
     * @return the configured inbound burst bandwidth in KBps
     */
    int getInboundBurstKBytesPerSecond() { return _inboundBurstKBytesPerSecond; }

    /**
     * <p>We intend to send traffic for a participating tunnel
     * with the given size and adjustment factor.
     * Returns true if the message can be sent within the current
     * share bandwidth limits, or false if it should be dropped.
     *
     * @param size the message size in bytes
     * @param factor multiplier of size for the drop calculation, 1 for no adjustment
     * @return true for accepted, false for drop
     * @since 0.8.12
     */
    boolean incrementParticipatingMessageBytes(int size, float factor) {
        return _partBWE.offer(size, factor);
    }

    /**
     * <p>We intend to receive traffic for a participating tunnel
     * with the given size and adjustment factor.
     * Returns true if the message can be accepted within the current
     * share bandwidth limits, or false if it should be dropped.
     *
     * @param size the message size in bytes
     * @param factor multiplier of size for the drop calculation, 1 for no adjustment
     * @return true for accepted, false for drop
     */
    boolean incrementParticipatingMessageBytesIn(int size, float factor) {
        return _partBWEIn == null || _partBWEIn.offer(size, factor);
    }

    /**
     * <p>Out bandwidth. Actual bandwidth, not smoothed, not bucketed.
     *
     * @return Bps in recent period (a few seconds)
     * @since 0.8.12
     */
    int getCurrentParticipatingBandwidth() {
        return (int) (_partBWE.getBandwidthEstimate() * 1000f);
    }

    /**
     * <p>In bandwidth. Actual bandwidth, not smoothed, not bucketed.
     *
     * @return Bps in recent period (a few seconds)
     */
    int getCurrentParticipatingBandwidthIn() {
        return _partBWEIn != null ? (int) (_partBWEIn.getBandwidthEstimate() * 1000f) : 0;
    }

    /**
     * <p>Cap on bytes per second available to participating tunnels.
     *
     * @return the cap in Bps, or the outbound default before the queue exists
     * @since 0.9.68
     */
    int getMaxShareBandwidth() {
        return _partBWE != null ? _partBWE.getMaxBandwidth() : DEFAULT_OUTBOUND_BANDWIDTH;
    }

    /**
     * <p>Call a few times a minute to update the stats.
     *
     * @param now the current time in ms; currently unused
     * @since 0.8.12
     */
    private void updateParticipating(long now) {
            _context.statManager().addRateData("tunnel.participating OutBps", getCurrentParticipatingBandwidth());
            _context.statManager().addRateData("tunnel.participating InBps", getCurrentParticipatingBandwidthIn());
            // this one is not a required stat
            if (_context.getBooleanProperty("stat.full"))
                _context.statManager().addRateData("bwLimiter.participatingBandwidthQueue", (long) _partBWE.getQueueSizeEstimate());
    }
}
