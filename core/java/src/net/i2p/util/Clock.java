package net.i2p.util;

import net.i2p.I2PAppContext;
import net.i2p.stat.RateConstants;
import net.i2p.time.BuildTime;
import net.i2p.time.Timestamper;

import java.time.Instant;
import java.util.Set;
import java.util.concurrent.CopyOnWriteArraySet;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;

/**
 * <p>Alternate location for determining the time which takes into account an offset.
 * This offset will ideally be periodically updated so as to serve as the difference
 * between the local computer's current time and the time as known by some reference
 * (such as an NTP synchronized clock).
 * <p>
 * Protected members are used in the subclass RouterClock,
 * which has access to a router's transports (particularly peer clock skews)
 * to second-guess the sanity of clock adjustments.
 */
public class Clock implements Timestamper.UpdateListener {
    /** <p>The I2P application context. */
    protected final I2PAppContext _context;
    /** <p>Whether the system clock was determined to be invalid at startup. */
    protected final boolean _isSystemClockBad;
    /** <p>The time when this clock was started. */
    protected long _startedOn;
    /** <p>Whether the clock skew stat has been created. */
    protected boolean _statCreated;
    /** <p>The current offset from system time. */
    protected volatile long _offset;
    /** <p>Whether the offset has ever been changed. */
    protected boolean _alreadyChanged;
    /** <p>Notified when the clock is reconfigured. */
    private final Set<ClockUpdateListener> _listeners;

    /** <p>How many times the clock has been reconfigured. */
    private AtomicInteger _iter = new AtomicInteger(0);
    /** <p>How often the clock is reconfigured, in ms. */
    private AtomicInteger _frequency = new AtomicInteger(0);
    /** <p>Last time read from the saved clock file. */
    private AtomicLong _savedTime = new AtomicLong(0);

    /**
     * <p>Create a new Clock with the given context, detecting system clock validity.
     *
     * @param context the I2P app context
     */
    public Clock(I2PAppContext context) {
        _context = context;
        _listeners = new CopyOnWriteArraySet<>();
        long now = System.currentTimeMillis();
        long min = BuildTime.getEarliestTime();
        long max = BuildTime.getLatestTime();
        // If the system clock is obviously bad, set our offset so our time is something "close"
        // We do not call setOffset() here as it sets _alreadyChanged.
        // Don't use Log here.
        if (now < min) {
            // positive offset
            _offset = min - now;
            System.out.println("System clock is too far in the past: " + Instant.ofEpochMilli(now) +
                               " -> Using the build date instead");
            now = min;
            _isSystemClockBad = true;
        } else if (now > max) {
            // negative offset
            _offset = max - now;
            System.out.println("System clock is too far in the future: " +
                               Instant.ofEpochMilli(now) +
                               " -> Using the build date instead");
            now = max;
            _isSystemClockBad = true;
        } else {
            _isSystemClockBad = false;
        }
        _startedOn = now;
    }

    /**
     * <p>Shared clock for code without a router context.
     *
     * @return the clock of the global context, never null
     */
    public static Clock getInstance() {
        return I2PAppContext.getGlobalContext().clock();
    }

    /**
     * <p>This is a dummy, see RouterClock and RouterTimestamper for the real thing.
     *
     * @return a newly built dummy timestamper, as the base Clock keeps none
     */
    public Timestamper getTimestamper() {
        return new Timestamper();
    }

    /**
     * <p>Fetch the log on demand to avoid circular dependencies (logging uses the clock).
     *
     * @return the log for this class, fetched from the context's LogManager on
     *         each call
     */
    protected Log getLog() {
        return _context.logManager().getLog(Clock.class);
    }

    /** <p>If the clock is skewed by 3+ days, forget it. */
    public static final long MAX_OFFSET = 3 * 24 * 60 * (long) 60 * 1000;

    /** <p>After we've started up and shifted the clock, don't allow shifts of more than 10 minutes. */
    public static final long MAX_LIVE_OFFSET = 10 * (long) 60 * 1000;

    /** <p>If the clock skew changes by less than this, ignore the update (so we don't slide all over the place). */
    public static final long MIN_OFFSET_CHANGE = (long) 5 * 1000;

    /**
     * <p>Specify how far away from the "correct" time the computer is - a positive
     * value means that the system time is slow, while a negative value means the system time is fast.
     *
     * @param offsetMs the delta from {@link java.lang.System#currentTimeMillis} (NOT the delta from now())
     */
    public void setOffset(long offsetMs) {
        setOffset(offsetMs, false);
    }

    /**
     * <p>Specify how far away from the "correct" time the computer is - a positive
     * value means that the system time is slow, while a negative value means the system time is fast.
     * <p>
     * Warning - overridden in RouterClock.
     *
     * @param offsetMs the delta from {@link java.lang.System#currentTimeMillis} (NOT the delta from now())
     * @param force if true, bypass all sanity checks
     */
    public synchronized void setOffset(long offsetMs, boolean force) {
        long delta = offsetMs - _offset;
        if (!force) {
            if (!_isSystemClockBad && (offsetMs > MAX_OFFSET || offsetMs < 0 - MAX_OFFSET)) {
                Log log = getLog();
                if (log.shouldWarn())
                    log.warn("Maximum offset shift exceeded -> Not honoring it" +
                             " * Offset: " + offsetMs + "ms");
                return;
            }

            // only allow substantial modifications before the first 10 minutes
            if (_alreadyChanged && (System.currentTimeMillis() - _startedOn > 10 * 60 * 1000) &&
                ((delta > MAX_LIVE_OFFSET) || (delta < 0 - MAX_LIVE_OFFSET))) {
                Log log = getLog();
                if (log.shouldWarn()) {
                    log.warn("Clock already updated -> Ignoring the change * By: " + delta +
                             "ms * To: " + offsetMs + "ms");
                }
                return;
            }

            if ((delta < MIN_OFFSET_CHANGE) && (delta > 0 - MIN_OFFSET_CHANGE)) {
                Log log = getLog();
                if (log.shouldDebug()) log.debug("Not changing offset since it is only " + delta + "ms");
                _alreadyChanged = true;
                return;
            }
        }
        if (_alreadyChanged) {
            if (delta > 15 * 1000) getLog().log(Log.CRIT, "Updating clock offset to " + offsetMs + "ms from " + _offset + "ms");
            else if (getLog().shouldInfo()) getLog().info("Updating clock offset to " + offsetMs + "ms from " + _offset + "ms");

            if (!_statCreated) {
                _context.statManager().createRateStat("clock.skew", "Clock step adjustment (ms)", "Router", new long[] {RateConstants.ONE_MINUTE, RateConstants.ONE_HOUR});
                _statCreated = true;
            }
            _context.statManager().addRateData("clock.skew", delta, 0);
        } else {
            Log log = getLog();
            if (log.shouldInfo()) log.info("Initializing clock offset to " + offsetMs + "ms from " + _offset + "ms");
        }
        _alreadyChanged = true;
        _offset = offsetMs;
        fireOffsetChanged(delta);
    }

    /**
     * <p>Current offset from system time.
     *
     * @return the current delta from {@link java.lang.System#currentTimeMillis} in milliseconds
     */
    public synchronized long getOffset() {
        return _offset;
    }

    /**
     * <p>Check whether the offset has been updated at least once.
     *
     * @return whether the offset has been updated at least once
     */
    public boolean getUpdatedSuccessfully() {
        return _alreadyChanged;
    }

    /**
     * <p>Adjust the clock to the given real time, computing the offset.
     *
     * @param realTime the real time in milliseconds
     */
    public void setNow(long realTime) {
        if (realTime < BuildTime.getEarliestTime() || realTime > BuildTime.getLatestTime()) {
            Log log = getLog();
            String msg = "Invalid time received: " + Instant.ofEpochMilli(realTime);
            if (log.shouldWarn()) log.warn(msg);
            else log.logAlways(Log.WARN, msg);
            return;
        }
        long diff = realTime - System.currentTimeMillis();
        setOffset(diff);
    }

    /**
     * <p>Warning - overridden in RouterClock.
     *
     * @param stratum the reference clock's stratum, discarded here and used only by {@code RouterClock}
     * @since 0.7.12
     */
    @Override
    public void setNow(long realTime, int stratum) {
        setNow(realTime);
    }

    /**
     * <p>Retrieve the current time synchronized with whatever reference clock is in
     * use.
     *
     * @return the current synchronized time in milliseconds
     */
    public long now() {
        // aims to check currentTimeMillis twice per ms under constant load
        // negative clock shift avg 0.25 ms under constant load
        // saves 99% system calls at 200 calls / sec
        if (_iter.incrementAndGet() <= _frequency.get()) return _savedTime.get();
        _iter.set(0);
        long newTime = _offset + System.currentTimeMillis();
        if (newTime == _savedTime.getAndSet(newTime)) _frequency.incrementAndGet();
        else _frequency.decrementAndGet();
        // saves > 94% system calls at 200 calls / sec
        // negative clock shift avg < 0.06 ms at 200 calls / sec
        return newTime;
    }

    /**
     * <p>Register a listener for clock offset changes.
     *
     * @param lsnr the listener to add
     */
    public void addUpdateListener(ClockUpdateListener lsnr) {
        _listeners.add(lsnr);
    }

    /**
     * <p>Unregister a listener for clock offset changes.
     *
     * @param lsnr the listener to remove
     */
    public void removeUpdateListener(ClockUpdateListener lsnr) {
        _listeners.remove(lsnr);
    }

    /**
     * <p>Notify registered listeners of a clock offset change.
     *
     * @param delta the offset change in milliseconds
     */
    protected void fireOffsetChanged(long delta) {
        for (ClockUpdateListener lsnr : _listeners) {
            lsnr.offsetChanged(delta);
        }
    }

    /**
     * <p>Listener for clock offset changes.
     *
     * @since 0.9.35
     */
    public interface ClockUpdateListener {

        /**
         * <p>Called when the clock offset changes.
         *
         * @param delta = (new offset - old offset),
         * where each offset = (now() - {@link java.lang.System#currentTimeMillis})
         */
        public void offsetChanged(long delta);
    }
}
