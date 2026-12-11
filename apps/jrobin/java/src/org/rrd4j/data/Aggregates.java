package org.rrd4j.data;

/**
 * <p>Holds aggregated statistical values (MIN, MAX, FIRST, LAST, AVERAGE, TOTAL).<br>
 * Returned from getAggregates() methods in FetchData and DataProcessor classes.
 *
 * <p>You don't need to create objects of this class directly.
 *
 * @deprecated Use {@link org.rrd4j.data.Variable} with {@link
 *             org.rrd4j.data.DataProcessor#addDatasource(String, String, Variable)} instead.
 */
@Deprecated
public class Aggregates {
    /** <p>Minimal value */
    double min = Double.NaN, max = Double.NaN;

    /** <p>First and last values */
    double first = Double.NaN, last = Double.NaN;

    /** <p>Average and total values */
    double average = Double.NaN, total = Double.NaN;

    public Aggregates() {}

    /**
     * <p>Returns minimal value
     *
     * @return Minimal value
     */
    public double getMin() {
        return min;
    }

    /**
     * <p>Returns maximum value
     *
     * @return Maximum value
     */
    public double getMax() {
        return max;
    }

    /**
     * <p>Returns first value
     *
     * @return First value
     */
    public double getFirst() {
        return first;
    }

    /**
     * <p>Returns last value
     *
     * @return Last value
     */
    public double getLast() {
        return last;
    }

    /**
     * <p>Returns average value
     *
     * @return Average value
     */
    public double getAverage() {
        return average;
    }

    /**
     * <p>Returns total value
     *
     * @return Total value
     */
    public double getTotal() {
        return total;
    }

    /**
     * <p>Sets minimal value
     *
     * @param min Minimal value
     */
    public void setMin(double min) {
        this.min = min;
    }

    /**
     * <p>Sets maximum value
     *
     * @param max Maximum value
     */
    public void setMax(double max) {
        this.max = max;
    }

    /**
     * <p>Sets first value
     *
     * @param first the value to aggregate.
     */
    public void setFirst(double first) {
        this.first = first;
    }

    /**
     * <p>Sets last value
     *
     * @param last the value to aggregate.
     */
    public void setLast(double last) {
        this.last = last;
    }

    /**
     * <p>Sets average value
     *
     * @param average the value to aggregate.
     */
    public void setAverage(double average) {
        this.average = average;
    }

    /**
     * <p>Sets total value
     *
     * @param total the value to aggregate.
     */
    public void setTotal(double total) {
        this.total = total;
    }
}
