package net.i2p.router;

import java.util.Date;
import java.util.Set;
import java.util.concurrent.CopyOnWriteArraySet;
import net.i2p.data.DataHelper;
import net.i2p.router.time.RouterTimestamper;
import net.i2p.time.BuildTime;
import net.i2p.time.Timestamper;
import net.i2p.util.Clock;
import net.i2p.util.Log;

/**
 * <p>Alternate location for determining the time which takes into account an offset.
 * This offset will ideally be periodically updated so as to serve as the difference
 * between the local computer's current time and the time as known by some reference
 * (such as an NTP synchronized clock).
 * <p>
 * RouterClock is a subclass of Clock with access to router transports.
 * Configuration permitting, it will block clock offset changes
 * which would increase peer clock skew.
 */
public class RouterClock extends Clock {

    /**
     * <p>How often we will slew the clock
     * i.e. ppm = 1000000/MAX_SLEW
     * We should be able to slew really fast,
     * this is probably a lot faster than what NTP does
     * 1/50 is 12s in a 10m tunnel lifetime, that should be fine.
     * All of this is @since 0.7.12.
     */
    private static final long MAX_SLEW = 25;
    /**
     * <p>NTP stratum assumed before any external time source is known.
     */
    public static final int DEFAULT_STRATUM = 8;
    /** <p>Worst NTP stratum accepted. */
    private static final int WORST_STRATUM = 16;

    /** <p>The max NTP Timestamper delay is 30m right now, make this longer than that. */
    private static final long MIN_DELAY_FOR_WORSE_STRATUM = 45L*60*1000;
    /** <p>The clock offset being sought. */
    private volatile long _desiredOffset;
    /** <p>When the clock was last slewed. */
    private volatile long _lastSlewed;
    /** <p>Use system time for this. */
    private long _lastChanged;
    /** <p>The stratum of the last proposal. */
    private int _lastStratum;
    /** <p>The offset of the last proposal. */
    private long _lastProposedOffset;
    /** <p>The timestamper making the proposals. */
    private final RouterTimestamper _timeStamper;

    /**
     * <p>If the system clock shifts by this much,
     * call the callback, we probably need a soft restart.
     *
     * @since 0.8.8
     */
    private static final long MASSIVE_SHIFT_FORWARD = 360L*1000;
    /** <p>Backward shift that counts as massive. */
    private static final long MASSIVE_SHIFT_BACKWARD = 61L*1000;

    /** <p>Testing only - disables clock adjustment when set. */
    private static final String PROP_DISABLE_ADJUSTMENT = "time.disableOffset";

    /** <p>The listeners for clock shifts. */
    private final Set<ClockShiftListener> _shiftListeners;
    /** <p>When the clock was last shifted. */
    private volatile long _lastShiftNanos;

    /**
     * <p>Does not start. Caller MUST call {@link #start()}.
     *
     * @param context the router context used to create the timestamper and to
     * resolve clock settings
     */
    public RouterClock(RouterContext context) {
        super(context);
        _lastStratum = WORST_STRATUM;
        _lastSlewed = System.currentTimeMillis();
        _shiftListeners = new CopyOnWriteArraySet<>();
        _lastShiftNanos = System.nanoTime();
        _timeStamper = new RouterTimestamper(context, this);
    }

    /**
     * <p>Start the router clock and its associated timestamper.
     * The timestamper will begin synchronizing with NTP or peer time sources.
     *
     * @since 0.9.20
     */
    public void start() {
        _timeStamper.startTimestamper();
    }

    /**
     * <p>The timestamper used for time synchronization.
     *
     * @return the RouterTimestamper instance
     */
    @Override
    public Timestamper getTimestamper() { return _timeStamper; }

    /**
     * <p>Specify how far away from the "correct" time the computer is - a positive
     * value means that the system time is slow, while a negative value means the system time is fast.
     *
     * @param offsetMs the delta from {@link java.lang.System#currentTimeMillis} (NOT the delta from now())
     */
    @Override
    public void setOffset(long offsetMs, boolean force) {
         setOffset(offsetMs, force, DEFAULT_STRATUM);
    }

    /**
     * <p>The offset with the given stratum.
     *
     * @param offsetMs the delta from {@link java.lang.System#currentTimeMillis} (NOT the delta from now())
     * @param stratum the stratum of the time source
     * @since 0.7.12
     */
    private void setOffset(long offsetMs, int stratum) {
         setOffset(offsetMs, false, stratum);
    }

    /**
     * <p>The offset, optionally forcing the change.
     *
     * @param offsetMs the delta from {@link java.lang.System#currentTimeMillis} (NOT the delta from now())
     * @param force whether to bypass sanity checks
     * @param stratum the stratum of the time source
     * @since 0.7.12
     */
    private synchronized void setOffset(long offsetMs, boolean force, int stratum) {
        long delta = offsetMs - _offset;
        long systemNow = System.currentTimeMillis();
        if (!force) {
            if (!_isSystemClockBad && (offsetMs > MAX_OFFSET || offsetMs < 0 - MAX_OFFSET)) {
                Log log = getLog();
                if (log.shouldWarn())
                    log.warn("Maximum offset shift exceeded -> Not honoring it" +
                             " * Offset: " + offsetMs + "ms");
                return;
            }

            // only allow substantial modifications before the first 10 minutes
            if (_alreadyChanged && (systemNow - _startedOn > 10 * 60 * 1000) &&
                ( (delta > MAX_LIVE_OFFSET) || (delta < 0 - MAX_LIVE_OFFSET) ) ) {
                Log log = getLog();
                if (log.shouldWarn())
                    log.warn("Clock already updated -> Ignoring the change * By: " + delta +
                             "ms * To: " + offsetMs + "ms");
                return;
            }

            // let's be perfect
            if (delta == 0) {
                getLog().debug("Not changing offset, delta: 0");
                _alreadyChanged = true;
                return;
            }

            // only listen to a worse stratum if it's been a while
            if (_alreadyChanged && stratum > _lastStratum &&
                systemNow - _lastChanged < MIN_DELAY_FOR_WORSE_STRATUM) {
                Log log = getLog();
                if (log.shouldDebug())
                    log.debug("Ignoring update from a stratum " + stratum +
                              " clock, we recently had an update from a stratum " + _lastStratum + " clock");
                return;
            }

            // If so configured, check sanity of proposed clock offset
            if (_context.getBooleanPropertyDefaultTrue("router.clockOffsetSanityCheck") &&
                _alreadyChanged) {

                // Try calculating peer clock skew
                // This may get called very early at startup, before RouterContext.initAll() is completed,
                // so the comm system may be null. Avoid NPE.
                CommSystemFacade csf = ((RouterContext)_context).commSystem();
                long currentPeerClockSkew = (csf != null) ? csf.getFramedAveragePeerClockSkew(10) : 0;

                    // Predict the effect of applying the proposed clock offset
                    long predictedPeerClockSkew = currentPeerClockSkew + delta;

                    // Fail sanity check if applying the offset would increase peer clock skew
                    Log log = getLog();
                    if ((Math.abs(predictedPeerClockSkew) > (Math.abs(currentPeerClockSkew) + 5*1000)) ||
                        (Math.abs(predictedPeerClockSkew) > 20*1000)) {

                        if (log.shouldWarn())
                            log.warn("Ignoring clock offset of " + offsetMs + "ms (current: " + _offset +
                                       "ms)\n* Would increase peer clock skew from " +
                                       currentPeerClockSkew +
                                       "ms to " + predictedPeerClockSkew + "ms (Stratum: " + stratum + ")");
                        return;
                    } else {
                        if (log.shouldInfo())
                            log.info("Approving clock offset of " + offsetMs + "ms (current: " + _offset +
                                       "ms)\n* Will decrease peer clock skew from " +
                                       currentPeerClockSkew +
                                       "ms to " + predictedPeerClockSkew + "ms (Stratum: " + stratum + ")");
                    }
            } // check sanity
        }

        // In first minute, allow a lower (better) stratum to do a step adjustment after
        // a previous step adjustment.
        // This allows NTP to trump a peer offset after a soft restart
        if (_alreadyChanged &&
            (stratum >= _lastStratum || systemNow - _startedOn > 60*1000)) {
            // Update the target offset, slewing will take care of the rest
            if (delta > 15*1000)
                getLog().logAlways(Log.WARN, "Warning - Updating target clock offset to " + offsetMs + "ms from " + _offset + "ms (Stratum: " + stratum + ")");
            else if (getLog().shouldInfo())
                getLog().info("Updating target clock offset to " + offsetMs + "ms from " + _offset + "ms (Stratum: " + stratum + ")");

            _context.statManager().addRateData("clock.skew", delta);
            if (_context.getBooleanProperty(PROP_DISABLE_ADJUSTMENT)) {
                getLog().error("Clock adjustment disabled", new Exception());
            } else {
                _desiredOffset = offsetMs;
            }
        } else {
            Log log = getLog();
            // For setting the clock based on peer skew (DEFAULT_STRATUM)
            // we require a simple consensus of two consecutive peers
            // to be within 1 minute of each other, and take the average.
            if (stratum < DEFAULT_STRATUM ||
                (_lastProposedOffset != 0 && Math.abs(_lastProposedOffset - offsetMs) < 60*1000)) {
                if (stratum >= DEFAULT_STRATUM && _lastProposedOffset != 0) {
                    // within 30 sec of each other, take the average
                    offsetMs = (_lastProposedOffset + offsetMs) / 2;
                    delta = offsetMs - _offset;
                }
                if (log.shouldInfo())
                    log.info("Initializing clock offset to " + offsetMs + "ms (Stratum: " + stratum + ")");
                _alreadyChanged = true;
               _lastProposedOffset = 0;
                if (_context.getBooleanProperty(PROP_DISABLE_ADJUSTMENT)) {
                    log.error("Clock adjustment disabled -> Keeping the offset at zero");
                } else {
                    _offset = offsetMs;
                    _desiredOffset = offsetMs;
                    // this is used by the JobQueue
                   fireOffsetChanged(delta);
                }
            } else {
                if (log.shouldInfo())
                    log.info("Pending clock offset " + offsetMs + "ms (Stratum: " + stratum + ")");
                    // so we know we were here
                if (offsetMs == 0)
                    _lastProposedOffset = 1;
                else
                    _lastProposedOffset = offsetMs;
                return;
            }
        }
        _lastChanged = systemNow;
        _lastStratum = stratum;

    }

    /**
     * <p>The current time, used by the timestamper when synchronizing.
     *
     * @param realTime the current time from the time source
     * @param stratum the stratum level
     */
    @Override
    public void setNow(long realTime, int stratum) {
        if (realTime < BuildTime.getEarliestTime() || realTime > BuildTime.getLatestTime()) {
            Log log = getLog();
            String msg = "Invalid time received: " + new Date(realTime);
            if (log.shouldWarn())
                log.warn(msg);
            else
                log.logAlways(Log.WARN, msg);
            return;
        }
        long diff = realTime - System.currentTimeMillis();
        setOffset(diff, stratum);
    }

    /**
     * <p>Retrieve the current time synchronized with whatever reference clock is in use.
     * Do really simple clock slewing, like NTP but without jitter prevention.
     * Slew the clock toward the desired offset, but only up to a maximum slew rate,
     * and never let the clock go backwards because of slewing.
     * <p>
     * Take care to only access the volatile variables once for speed and to
     * avoid having another thread change them
     * <p>
     * This is called about a zillion times a second, so we can do the slewing right
     * here rather than in some separate thread to keep it simple.
     * Avoiding backwards clocks when updating in a thread would be hard too.
     */
    @Override
    public long now() {
        long systemNow = System.currentTimeMillis();
        // copy the global, so two threads don't both increment or decrement _offset
        long offset = _offset;
        long sinceLastSlewed = systemNow - _lastSlewed;
        if (sinceLastSlewed >= MASSIVE_SHIFT_FORWARD ||
            sinceLastSlewed <= 0 - MASSIVE_SHIFT_BACKWARD) {
            _lastSlewed = systemNow;
            notifyMassive(sinceLastSlewed);
        } else if (sinceLastSlewed >= MAX_SLEW) {
            // copy the global
            long desiredOffset = _desiredOffset;
            if (desiredOffset > offset) {
                // slew forward
                offset += Math.min(10, sinceLastSlewed / MAX_SLEW);
                _offset = offset;
            } else if (desiredOffset < offset) {
                // slew backward, but don't let the clock go backward
                // this should be the first call since systemNow
                // was greater than lastSled + MAX_SLEW, i.e. different
                // from the last systemNow, thus we won't let the clock go backward,
                // no need to track when we were last called.
                _offset = --offset;
            }
            _lastSlewed = systemNow;
        }
        return offset + systemNow;
    }

    /**
     * <p>Notifies the listeners of a massive shift.
     *
     * @param shift the size of the shift, in milliseconds
     */
    private synchronized void notifyMassive(long shift) {
        long nowNanos = System.nanoTime();
        // try to prevent dups, not guaranteed
        // nanoTime() isn't guaranteed to be monotonic either :(
        if (nowNanos < _lastShiftNanos + (MASSIVE_SHIFT_FORWARD * 1000*1000L))
            return;
        _lastShiftNanos = nowNanos;

        // reset these so the offset can be reset by the timestamper again
        _startedOn = System.currentTimeMillis();
        _alreadyChanged = false;
        getTimestamper().timestampNow();

        if (shift > 0)
            getLog().log(Log.CRIT, "Large clock shift forward by " + DataHelper.formatDuration(shift));
        else
            getLog().log(Log.CRIT, "Large clock shift backward by " + DataHelper.formatDuration(0 - shift));

        for (ClockShiftListener lsnr : _shiftListeners) {
            lsnr.clockShift(shift);
        }
    }

    /**
     * <p>Add a listener to be notified of massive system clock shifts.
     * These are shifts of one minute or more.
     *
     * @param lsnr the listener to add
     * @since 0.8.8
     */
    public void addShiftListener(ClockShiftListener lsnr) {
            _shiftListeners.add(lsnr);
    }

    /**
     * <p>Remove a clock shift listener.
     *
     * @param lsnr the listener to remove
     * @since 0.8.8
     */
    public void removeShiftListener(ClockShiftListener lsnr) {
            _shiftListeners.remove(lsnr);
    }

    /**
     * <p>Listener interface for receiving notifications when the router clock shifts.
     * Implementations can respond to significant time adjustments in the router's clock.
     */
    public interface ClockShiftListener {

        /**
         * <p>Notifies the listener that the router clock shifted.
         *
         * @param delta The system clock and adjusted clock just changed by this much,
         *              in milliseconds (approximately)
         */
        public void clockShift(long delta);
    }

}
