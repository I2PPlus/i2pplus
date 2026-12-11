package net.i2p.stat;

/**
 * <p>Storage space for computations of various averages.
 *
 * @since 0.9.4
 */
public class RateAverages {

    /** <p>Create a new RateAverages. */
    public RateAverages() {}

    /** <p>Thread-local temp instance. */
    private static final ThreadLocal<RateAverages> TEMP = new ThreadLocal<RateAverages>() {
        /**
         * <p>Per-thread initial value.
         */
        @Override
        public RateAverages initialValue() {
            return new RateAverages();
        }
    };

    /**
     * <p>Thread-local temp instance.
     *
     * @return thread-local temp instance.
     * @since 0.9.4
     */
    public static RateAverages getTemp() {
        return TEMP.get();
    }

    /**
     * <p>Remove the thread-local temp instance.
     */
    public static void release() {
        TEMP.remove();
    }

    /** <p>Weighted average value. */
    private double average;
    /** <p>Current period average value. */
    private double current;
    /** <p>Last period average value. */
    private double last;
    /** <p>Sum of current and last total values. */
    private double totalValues;
    /** <p>Sum of current and last event counts. */
    private long totalEventCount;

    /** <p>Reset all fields to zero. */
    void reset() {
        average = 0;
        current = 0;
        last = 0;
        totalEventCount = 0;
        totalValues = 0;
    }

    /**
     * <p>The weighted average.
     *
     * @return one of several things:
     *         if there are any events (current or last) =&gt; weighted average
     *         otherwise if the useLifetime parameter to Rate.computeAverages was:
     *         true =&gt; the lifetime average value
     *         false =&gt; zero
     * @since 0.9.4
     */
    public double getAverage() {
        return average;
    }

    /**
     * <p>Stores the weighted average.
     *
     * @param average the combined period average, or the lifetime average if no events were recorded
     */
    void setAverage(double average) {
        this.average = average;
    }

    /**
     * <p>The current average.
     *
     * @return the current average == current value / current event count
     * @since 0.9.4
     */
    public double getCurrent() {
        return current;
    }

    /**
     * <p>Stores the current period average.
     *
     * @param current the current period's value total divided by its event count
     */
    void setCurrent(double current) {
        this.current = current;
    }

    /**
     * <p>The last average.
     *
     * @return the last average == last value / last event count
     * @since 0.9.4
     */
    public double getLast() {
        return last;
    }

    /**
     * <p>Stores the last period average.
     *
     * @param last the previous period's value total divided by its event count
     */
    void setLast(double last) {
        this.last = last;
    }

    /**
     * <p>The total event count.
     *
     * @return the total event count == current + last event counts
     * @since 0.9.4
     */
    public long getTotalEventCount() {
        return totalEventCount;
    }

    /**
     * <p>Stores the total event count.
     *
     * @param totalEventCount the current and previous periods' event counts added together
     */
    void setTotalEventCount(long totalEventCount) {
        this.totalEventCount = totalEventCount;
    }

    /**
     * <p>The total values.
     *
     * @return the total values == current + last values
     * @since 0.9.4
     */
    public double getTotalValues() {
        return totalValues;
    }

    /**
     * <p>Stores the total values sum.
     *
     * @param totalValues the current and previous periods' value totals added together
     */
    void setTotalValues(double totalValues) {
        this.totalValues = totalValues;
    }
}
