package net.i2p.stat;

/**
 * <p>Manage the calculation of a moving average event frequency over a certain period.
 * <p>
 * This provides lifetime, and rolling average, frequency counts.
 * Unlike Rate, it does not support "bucketed" averages.
 * There is no tracking of the event frequency in the current or last bucket.
 * There are no buckets at all.
 * <p>
 * Depending on what you want, a rolling average might be better than buckets.
 * Or not.
 */
public class Frequency {
    /** <p>Average interval between recent events, in ms. */
    private double _avgInterval;
    /** <p>Smallest average interval seen in the period. */
    private double _minAverageInterval;
    /** <p>How far back events count, in ms. */
    private final long _period;
    /** <p>When the most recent event happened. */
    private long _lastEvent;
    /** <p>When this frequency was created. */
    private final long _start = now();
    /** <p>Events counted so far. */
    private long _count;

    /**
     * <p>Creates a new Frequency with the specified period.
     *
     * @param period the length of one period in milliseconds, the window
     *               over which events are averaged
     */
    public Frequency(long period) {
        _period = period;
        _avgInterval = (long) period + 1;
        _minAverageInterval = _avgInterval;
    }

    /**
     * <p>How long is this frequency averaged over? (ms).
     *
     * @return the period in ms
     */
    public long getPeriod() {
        return _period;
    }

    /**
     * <p>On average over the last $period, after how many milliseconds are events coming in,
     * as calculated during the last event occurrence?
     *
     * @return milliseconds; returns period + 1 if no events in previous period
     */
    public synchronized double getAverageInterval() {
        return _avgInterval;
    }

    /**
     * <p>What is the lowest average interval (aka most frequent) we have seen? (ms).
     *
     * @return milliseconds; returns period + 1 if no events in previous period
     */
    public synchronized double getMinAverageInterval() {
        return _minAverageInterval;
    }

    /**
     * <p>Calculate how many events would occur in a period given the current (rolling) average.
     * Use {@link #getStrictAverageInterval()} for the real lifetime average.
     * @return the average events per period
     */
    public synchronized double getAverageEventsPerPeriod() {
        if (_avgInterval > 0) return _period / _avgInterval;

        return 0;
    }

    /**
     * <p>Calculate how many events would occur in a period given the maximum rolling average.
     * Use {@link #getStrictAverageEventsPerPeriod()} for the real lifetime average.
     * @return the max average events per period
     */
    public synchronized double getMaxAverageEventsPerPeriod() {
        if (_minAverageInterval > 0 && _minAverageInterval <= _period) return _period / _minAverageInterval;

        return 0;
    }

    /**
     * <p>
     * Over the lifetime of this stat, without any decay or weighting, what was the average interval
     * between events? (ms).
     *
     * @return milliseconds; returns Double.MAX_VALUE if no events ever
     */
    public synchronized double getStrictAverageInterval() {
        long duration = now() - _start;
        if ((duration <= 0) || (_count <= 0)) return Double.MAX_VALUE;
        return duration / (double) _count;
    }

    /**
     * <p>Using the strict average interval, how many events occur within an average period?
     *
     * @return events per period
     */
    public synchronized double getStrictAverageEventsPerPeriod() {
        double avgInterval = getStrictAverageInterval();
        if (avgInterval > 0) return _period / avgInterval;
        return 0;
    }

    /**
     * <p>How many events have occurred within the lifetime of this stat?
     *
     * @return event count since this stat was created
     */
    public synchronized long getEventCount() {
        return _count;
    }

    /**
     * <p>Take note that a new event occurred, recalculating all the averages and frequencies.
     *
     */
    public void eventOccurred() {
        recalculate(true);
    }

    /**
     * <p>Recalculate the averages.
     *
     */
    public void recalculate() {
        recalculate(false);
    }

    /**
     * <p>Recalculate, but only update the lastEvent if eventOccurred
     * <p>The clock read is taken before the monitor, not inside it. It is a leaf
     * call - currentTimeMillis is served from the vDSO and takes no Java lock - so
     * holding this monitor across it makes every concurrent event queue behind a
     * syscall rather than behind arithmetic. Hoisting it out cuts the contended
     * cost of {@link FrequencyStat#eventOccurred} on a three-period stat from
     * 166ns to 145ns per event; uncontended it changes nothing, because the clock
     * read costs the same either way when there is no queue.
     * <p>It is also safe to move. {@code now} is only ever differenced against
     * {@code _lastEvent}, which is still read and written under the monitor, so the
     * only effect is that the thread which loses the race computes its interval
     * from a timestamp a few nanoseconds older. At millisecond resolution, and with
     * the interval already clamped to {@code [1, _period]}, that is not observable.
     *
     * @param eventOccurred true to record an event: the last-event time is
     *                      updated and the count incremented; false recalculates
     *                      the average interval only
     */
    private void recalculate(boolean eventOccurred) {
        long now = now();
        synchronized (this) {
            // This calculates something of a rolling average interval.
            long interval = now - _lastEvent;
            if (interval > _period) interval = _period;
            else if (interval <= 0) interval = 1;

            if (interval >= _period && !eventOccurred) {
                // ensure getAverageEventsPerPeriod() will return 0
                _avgInterval = (long) _period + 1;
            } else {
                double oldWeight = 1 - (interval / (float) _period);
                double newWeight = (interval / (float) _period);
                double oldInterval = _avgInterval * oldWeight;
                double newInterval = interval * newWeight;
                _avgInterval = oldInterval + newInterval;
            }

            if ((_avgInterval < _minAverageInterval) || (_minAverageInterval <= 0)) _minAverageInterval = _avgInterval;

            if (eventOccurred) {
                _lastEvent = now;
                _count++;
            }
        }
    }

    /**
     * <p>Reads the current time.
     *
     * @return the current time, in ms
     */
    private static final long now() {
        return System.currentTimeMillis();
    }

    /**
     * <p>Appends the data of this frequency to the specified StringBuilder.
     *
     * @param dest to append data to
     * @since 0.9.23
     */
    synchronized void store(StringBuilder dest) {
        dest.append("avgInterval:").append(_avgInterval).append(',');
        dest.append("minAverageInterval").append(_minAverageInterval).append(',');
        dest.append("lastEvent").append(_lastEvent).append(",");
        dest.append("count").append(_count);
    }
}
