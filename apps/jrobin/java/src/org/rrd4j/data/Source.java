package org.rrd4j.data;

/**
 * <p>Abstract base class for RRD data sources.<br>
 * Provides common functionality for storing and managing time-series data with timestamps and
 * values.
 */
abstract class Source {
    /** <p>Name other definitions use to refer to this source. */
    private final String name;

    /** <p>data values */
    protected double[] values;
    /** <p>timestamps corresponding to data values */
    protected long[] timestamps;

    /**
     * <p>Creates a new Source with the given name.
     *
     * @param name the source name
     */
    Source(String name) {
        this.name = name;
    }

    /**
     * <p>Returns the source name.
     *
     * @return the source name, as passed to the constructor
     */
    String getName() {
        return name;
    }

    /**
     * <p>Sets the data values.
     *
     * @param values the data values array
     */
    void setValues(double[] values) {
        this.values = values;
    }

    /**
     * <p>Sets the timestamps.
     *
     * @param timestamps the timestamps array
     */
    void setTimestamps(long[] timestamps) {
        this.timestamps = timestamps;
    }

    /**
     * <p>Returns the data values.
     *
     * @return the values array
     */
    double[] getValues() {
        return values;
    }

    /**
     * <p>The time, in seconds since the epoch, of each recorded value.
     *
     * @return the array of timestamps, index-aligned with {@link #getValues}
     */
    long[] getTimestamps() {
        return timestamps;
    }

    /**
     * <p>Compute the aggregate values over the window.
     *
     * @param tStart start of the aggregation window, in seconds since the epoch
     * @param tEnd end of the aggregation window, in seconds since the epoch
     * @return the Aggregates computed over the window
     * @deprecated This method is deprecated. Uses instance of {@link org.rrd4j.data.Variable}, used
     * with {@link org.rrd4j.data.DataProcessor#addDatasource(String, String, Variable)}
     */
    @Deprecated
    Aggregates getAggregates(long tStart, long tEnd) {
        Aggregator agg = new Aggregator(timestamps, values);
        return agg.getAggregates(tStart, tEnd);
    }
}
