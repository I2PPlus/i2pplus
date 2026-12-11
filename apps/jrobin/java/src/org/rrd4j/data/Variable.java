package org.rrd4j.data;

import java.io.Serializable;
import java.util.Comparator;
import java.util.Locale;
import java.util.SortedSet;
import java.util.TreeSet;
import org.rrd4j.core.Util;

/**
 * <p>Abstract class for extracting single values from data sets (VDEF in rrdtool).<br>
 * Provides statistical calculations on RRD values and supports custom computation methods for
 * advanced data processing.
 *
 * <p>Can be used to add new statistical calculations with RRD values.
 */
public abstract class Variable {

    /**
     * <p>Base constructor for Variable subclasses
     */
    protected Variable() {}

    /** <p>This class store both the value and the time stamp It will be used by graph rendering legend */
    public static final class Value {
        /** <p>value. */
        public final double value;
        /** <p>timestamp. */
        public final long timestamp;

        /**
         * <p>Pairs a computed value with the timestamp of the point it came from.
         *
         * @param timestamp seconds since epoch, or 0 to mark the value as not time stamped
         * @param value computed value, NaN when nothing could be computed
         */
        Value(long timestamp, double value) {
            this.value = value;
            this.timestamp = timestamp;
        }

        /** <p>toString. */
        @Override
        public String toString() {
            return "Value [value=" + value + ", timestamp=" + timestamp + "]";
        }
    }

    /** <p>Represents an invalid value with NaN (Not a Number) value. */
    public static final Value INVALIDVALUE = new Value(0, Double.NaN);
    /** <p>The computed value, null until the value has been filled in. */
    private Value val = null;

    /**
     * <p>
     * Used to calculate the needed value from a source, this method call the abstract method {@link
     * #fill(long[], double[], long, long)}.
     *
     * <p>Only the points whose step interval overlaps the window are passed on; a {@link VDef}
     * source is instead kept or discarded as a whole, based on where its value is stamped.
     *
     * @param s source supplying the timestamped values to compute over
     * @param start lower bound of the window, in seconds since epoch
     * @param end upper bound of the window, in seconds since epoch
     */
    void calculate(Source s, long start, long end) {
        long step = s.timestamps[1] - s.timestamps[0];
        int first = -1;
        int last = -1;
        // Iterate over array, stop then end cursor reach start or when both start and end has been
        // found
        // It also stop if cursor cross other side boundary
        for (int i = 0, j = s.timestamps.length - 1; i < s.timestamps.length && j >= 0; i++, j--) {
            if (first == -1) {
                long leftdown = Math.max(s.timestamps[i] - step, start);
                long rightdown = Math.min(s.timestamps[i], end);
                if (rightdown > leftdown) {
                    first = i;
                }
            }

            if (last == -1) {
                long leftup = Math.max(s.timestamps[j] - step, start);
                long rightup = Math.min(s.timestamps[j], end);
                if (rightup > leftup) {
                    last = j;
                }
            }
            if (((last != -1 || j <= first) && (first != -1 || (last != -1 && i >= last)))) {
                break;
            }
        }
        if (first == -1 || last == -1) {
            val = INVALIDVALUE;
        } else if (s instanceof VDef) {
            // Already a variable, just check if it fits
            Value v = ((VDef) s).getValue();
            // No time stamp, or not time stamped value, keep it
            if (v.timestamp == 0) {
                val = v;
            } else {
                if (v.timestamp < end && v.timestamp > start) {
                    val = v;
                } else {
                    val = new Value(0, Double.NaN);
                }
            }
        } else {
            long[] timestamps = new long[last - first + 1];
            System.arraycopy(s.timestamps, first, timestamps, 0, timestamps.length);
            double[] values = new double[last - first + 1];
            System.arraycopy(s.getValues(), first, values, 0, values.length);
            val = fill(timestamps, values, start, end);
        }
    }

    /**
     * <p>Returns the value left by the last {@link #calculate} call.
     *
     * @return the computed value, {@link #INVALIDVALUE} if the source held no point in the window
     */
    public Value getValue() {
        assert val != null : "Used before calculation";
        return val;
    }

    /**
     * <p>This method is call with the needed values, extracted from the datasource to do the
     * calculation.
     *
     * <p>Value is to be filled with both the double value and a possible timestamp, when it's used
     * to find a specific point
     *
     * @param timestamps the timestamps for the value
     * @param values the actual values
     * @param start the start of the period
     * @param end the end of the period
     * @return a filled Value object
     */
    protected abstract Value fill(long[] timestamps, double[] values, long start, long end);

    /** <p>Find the first valid data point and it's timestamp */
    public static class FIRST extends Variable {
        /**
         * <p>
         * Creates a selector for the earliest non-NaN point inside the window, with its timestamp.
         */
        public FIRST() {}

        @Override
        protected Value fill(long[] timestamps, double[] values, long start, long end) {
            for (int i = 0; i < values.length; i++) {
                if (timestamps[i] > start && timestamps[i] < end && !Double.isNaN(values[i])) {
                    return new Value(timestamps[i], values[i]);
                }
            }
            return new Value(0, Double.NaN);
        }
    }

    /** <p>Find the first last valid point and it's timestamp */
    public static class LAST extends Variable {
        /** <p>Creates a selector for the last non-NaN point, with its timestamp. */
        public LAST() {}

        @Override
        protected Value fill(long[] timestamps, double[] values, long start, long end) {
            for (int i = values.length - 1; i >= 0; i--) {
                if (!Double.isNaN(values[i])) {
                    return new Value(timestamps[i], values[i]);
                }
            }
            return new Value(0, Double.NaN);
        }
    }

    /** <p>The smallest of the data points, stamped with the latest point attaining it. */
    public static class MIN extends Variable {
        /**
         * <p>Creates a selector for the smallest point, stamped with the latest point attaining it.
         */
        public MIN() {}

        @Override
        protected Value fill(long[] timestamps, double[] values, long start, long end) {
            long timestamp = 0;
            double value = Double.NaN;
            for (int i = values.length - 1; i >= 0; i--) {
                if (!Double.isNaN(values[i]) && Double.isNaN(value)) {
                    timestamp = timestamps[i];
                    value = values[i];
                } else if (!Double.isNaN(values[i]) && value > values[i]) {
                    timestamp = timestamps[i];
                    value = values[i];
                }
            }
            return new Value(timestamp, value);
        }
    }

    /** <p>The biggest of the data points, stamped with the latest point attaining it. */
    public static class MAX extends Variable {
        /**
         * <p>Creates a selector for the biggest point, stamped with the latest point attaining it.
         */
        public MAX() {}

        @Override
        protected Value fill(long[] timestamps, double[] values, long start, long end) {
            long timestamp = 0;
            double value = Double.NaN;
            for (int i = values.length - 1; i >= 0; i--) {
                if (!Double.isNaN(values[i]) && Double.isNaN(value)) {
                    timestamp = timestamps[i];
                    value = values[i];
                } else if (!Double.isNaN(values[i]) && value < values[i]) {
                    timestamp = timestamps[i];
                    value = values[i];
                }
            }
            return new Value(timestamp, value);
        }
    }

    /** <p>Calculate the sum of the data points. */
    public static class TOTAL extends Variable {
        /**
         * <p>Creates a selector for the total: the points summed and scaled by the interval between
         * the first two timestamps.
         */
        public TOTAL() {}

        @Override
        protected Value fill(long[] timestamps, double[] values, long start, long end) {
            double value = Double.NaN;

            for (double tempVal : values) {
                value = Util.sum(value, tempVal);
            }
            return new Value(0, value * (timestamps[1] - timestamps[0]));
        }
    }

    /** <p>Calculate the average of the data points. */
    public static class AVERAGE extends Variable {
        /** <p>Creates a selector for the arithmetic mean of the non-NaN points. */
        public AVERAGE() {}

        @Override
        protected Value fill(long[] timestamps, double[] values, long start, long end) {
            double value = 0;
            int count = 0;
            for (int i = values.length - 1; i >= 0; i--) {
                if (!Double.isNaN(values[i])) {
                    count++;
                    value = Double.isNaN(value) ? values[i] : values[i] + value;
                }
            }
            if (!Double.isNaN(value) && count > 0) {
                value = value / count;
            } else {
                value = Double.NaN;
            }
            return new Value(0, value);
        }
    }

    /** <p>Calculate the standard deviation for the data point. */
    public static class STDDEV extends Variable {
        /** <p>Creates a selector for the sample standard deviation of the non-NaN points. */
        public STDDEV() {}

        @Override
        protected Value fill(long[] timestamps, double[] values, long start, long end) {
            double value = Double.NaN;
            int count = 0;
            double M = 0.0;
            double S = 0.0;
            // See Knuth TAOCP vol 2, 3rd edition, page 232 and
            // http://www.johndcook.com/standard_deviation.html
            for (double cursVal : values) {
                if (Double.isNaN(cursVal)) continue;
                count++;
                if (count == 1) {
                    M = cursVal;
                    S = 0;
                } else {
                    double dM = cursVal - M;
                    M += dM / count;
                    S += dM * (cursVal - M);
                }
            }
            if (count > 1) {
                value = Math.sqrt(S / (count - 1));
            }
            return new Value(0, value);
        }
    }

    /** <p>Store all the informations about a datasource point, for predictive and consistent sorting */
    static final class PercentElem {
        /** <p>Timestamp of the data point */
        final long timestamp;
        /** <p>Value of the data point */
        final double value;

        /**
         * <p>Stores one data point's timestamp and value, to be ranked for percentile calculations.
         *
         * @param pos currently unused, kept for the historical signature; ordering comes from
         *            {@link ComparPercentElemen}
         * @param timestamp seconds since epoch of the sampled point
         * @param value sampled value; NaN sorts below every finite value
         */
        PercentElem(int pos, long timestamp, double value) {
            this.timestamp = timestamp;
            this.value = value;
        }

        /** <p>equals. */
        @Override
        public boolean equals(Object obj) {
            if (this == obj) return true;
            if (obj == null) return false;
            if (getClass() != obj.getClass()) return false;
            PercentElem other = (PercentElem) obj;
            if (timestamp != other.timestamp) return false;
            return true;
        }

        /** <p>hashCode. */
        @Override
        public int hashCode() {
            return Long.valueOf(timestamp).hashCode();
        }

        /** <p>toString. */
        @Override
        public String toString() {
            // ROOT: %f takes the decimal separator from the locale, and a locale that
            // writes 1,5 turns the pair into three fields.
            return String.format(Locale.ROOT, "[%d, %f]", timestamp, value);
        }
    }

    /** <p>The sort used by rrdtool for percent, where NaN &lt; -INF &lt; finite values &lt; INF */
    static final class ComparPercentElemen implements Comparator<PercentElem>, Serializable {

        /** <p>Creates a comparator; no state is held between comparisons. */
        ComparPercentElemen() {}

        @Override
        public int compare(PercentElem arg0, PercentElem arg1) {
            if (Double.isNaN(arg0.value) && Double.isNaN(arg1.value))
                return Long.signum(arg0.timestamp - arg1.timestamp);
            else if (Double.isNaN(arg0.value)) return -1;
            else if (Double.isNaN(arg1.value)) return +1;
            else {
                int compared = Double.compare(arg0.value, arg1.value);
                if (compared == 0) {
                    compared = Long.signum(arg0.timestamp - arg1.timestamp);
                }
                return compared;
            }
        }
    }

    /** <p>Find the point at the n-th percentile. */
    public static class PERCENTILE extends Variable {
        /** <p>Percentile threshold (0-100) */
        private final float percentile;
        /** <p>Whether to include NaN values in calculation */
        private final boolean withNaN;

        /**
         * <p>Creates a percentile calculation.
         *
         * @param percentile rank to report, 0 for the smallest point through 100 for the largest
         * @param withNaN whether gap entries take part in the ranking; being ranked below every
         *                finite point, they push the reported value up when included
         */
        protected PERCENTILE(float percentile, boolean withNaN) {
            this.percentile = percentile;
            this.withNaN = withNaN;
        }

        /**
         * <p>Creates a percentile calculation that lets gap entries count in the ranking.
         *
         * @param percentile rank to report, 0 for the smallest point through 100 for the largest
         */
        public PERCENTILE(double percentile) {
            this((float) percentile, true);
        }

        /**
         * <p>Creates a percentile calculation that lets gap entries count in the ranking.
         *
         * @param percentile rank to report, 0 for the smallest point through 100 for the largest
         */
        public PERCENTILE(float percentile) {
            this(percentile, true);
        }
        @Override
        protected Value fill(long[] timestamps, double[] values, long start, long end) {
            // valuesSet will be a set with NaN packet at the start
            SortedSet<PercentElem> valuesSet = new TreeSet<>(new ComparPercentElemen());
            for (int i = 0; i < values.length; i++) {
                valuesSet.add(new PercentElem(i, timestamps[i], values[i]));
            }

            // If not with nan, just drop all nan (inferior to min value)
            if (!withNaN) {
                valuesSet = valuesSet.tailSet(new PercentElem(0, 0, Double.NEGATIVE_INFINITY));
            }

            PercentElem[] element = valuesSet.toArray(new PercentElem[0]);
            int pos = Math.round(percentile * (element.length - 1) / 100);
            // if we have anything left...
            if (pos >= 0) {
                double value = element[pos].value;
                long timestamp = element[pos].timestamp;
                return new Value(timestamp, value);
            }
            return new Value(0, Double.NaN);
        }
    }
    /** <p>Percentile calculation that leaves gap entries out of the ranking. */
    public static class PERCENTILENAN extends PERCENTILE {

        /**
         * <p>Creates a percentile calculation that ignores gap entries.
         *
         * @param percentile rank to report, 0 for the smallest point through 100 for the largest
         */
        public PERCENTILENAN(float percentile) {
            super(percentile, false);
        }

        /**
         * <p>Creates a percentile calculation that ignores gap entries.
         *
         * @param percentile rank to report, 0 for the smallest point through 100 for the largest
         */
        public PERCENTILENAN(double percentile) {
            super((float) percentile, false);
        }
    }

    /** <p>Calculate the slop of the least squares line. */
    public static class LSLSLOPE extends Variable {
        /** <p>Creates a selector for the slope of a least squares line, in units per interval. */
        public LSLSLOPE() {}

        @Override
        protected Value fill(long[] timestamps, double[] values, long start, long end) {
            int cnt = 0;
            int lslstep = 0;
            double SUMx = 0.0;
            double SUMy = 0.0;
            double SUMxy = 0.0;
            double SUMxx = 0.0;
            double lslslope;

            for (double value : values) {
                if (!Double.isNaN(value)) {
                    cnt++;

                    SUMx += lslstep;
                    SUMxx += lslstep * lslstep;
                    SUMy += value;
                    SUMxy += lslstep * value;
                }
                lslstep++;
            }
            double divisor = (SUMx * SUMx - cnt * SUMxx);
            if (divisor != 0) {
                /* Bestfit line by linear least squares method */
                lslslope = (SUMx * SUMy - cnt * SUMxy) / divisor;
                return new Value(0, lslslope);
            } else {
                return new Value(0, Double.NaN);
            }
        }
    }

    /** <p>Calculate the y-intercept of the least squares line. */
    public static class LSLINT extends Variable {
        /** <p>Creates a selector for the y-intercept of a least squares line. */
        public LSLINT() {}

        @Override
        protected Value fill(long[] timestamps, double[] values, long start, long end) {
            int cnt = 0;
            int lslstep = 0;
            double SUMx = 0.0;
            double SUMy = 0.0;
            double SUMxy = 0.0;
            double SUMxx = 0.0;
            double lslslope;
            double lslint;

            for (double value : values) {
                if (!Double.isNaN(value)) {
                    cnt++;

                    SUMx += lslstep;
                    SUMxx += lslstep * lslstep;
                    SUMy += value;
                    SUMxy += lslstep * value;
                }
                lslstep++;
            }
            double divisor = (SUMx * SUMx - cnt * SUMxx);
            if (cnt > 0 && divisor != 0) {
                /* Bestfit line by linear least squares method */
                lslslope = (SUMx * SUMy - cnt * SUMxy) / divisor;
                lslint = (SUMy - lslslope * SUMx) / cnt;
                return new Value(0, lslint);
            } else {
                return new Value(0, Double.NaN);
            }
        }
    }

    /** <p>Calculate the correlation coefficient of the least squares line. */
    public static class LSLCORREL extends Variable {
        /** <p>Creates a selector for the correlation coefficient of a least squares line. */
        public LSLCORREL() {}

        @Override
        protected Value fill(long[] timestamps, double[] values, long start, long end) {
            int cnt = 0;
            int lslstep = 0;
            double SUMx = 0.0;
            double SUMy = 0.0;
            double SUMxy = 0.0;
            double SUMxx = 0.0;
            double SUMyy = 0.0;
            double lslcorrel;

            for (double value : values) {
                if (!Double.isNaN(value)) {
                    cnt++;

                    SUMx += lslstep;
                    SUMxx += lslstep * lslstep;
                    SUMy += value;
                    SUMxy += lslstep * value;
                    SUMyy += value * value;
                }
                lslstep++;
            }
            if (cnt > 0) {
                /* Bestfit line by linear least squares method */
                lslcorrel =
                        (SUMxy - (SUMx * SUMy) / cnt)
                                / Math.sqrt(
                                        (SUMxx - (SUMx * SUMx) / cnt)
                                                * (SUMyy - (SUMy * SUMy) / cnt));
                return new Value(0, lslcorrel);
            }
            return new Value(0, Double.NaN);
        }
    }
}
