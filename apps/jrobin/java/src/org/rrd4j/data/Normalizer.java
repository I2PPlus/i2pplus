package org.rrd4j.data;

import java.util.Arrays;
import org.rrd4j.core.Util;

/**
 * <p>Normalizes RRD data timestamps and values to consistent intervals.<br>
 * Handles alignment of time-series data to ensure regular sampling intervals and proper
 * chronological ordering.
 */
class Normalizer {
    /** <p>Array of timestamps for the data series */
    private final long[] timestamps;
    /** <p>Number of data points in the series */
    final int count;
    /** <p>Time step in seconds between data points */
    final long step;

    /**
     * <p>Derives the target sample count and step from the grid timestamps.
     * @param timestamps timestamps defining the target grid
     */
    Normalizer(long[] timestamps) {
        this.timestamps = timestamps;
        this.step = timestamps[1] - timestamps[0];
        this.count = timestamps.length;
    }
    /**
     * <p>Normalize timestamps and values to the target interval
     * @param rawTimestamps the source sample times in seconds, evenly spaced at their own step
     * @param rawValues the source sample values, one per entry of rawTimestamps
     * @return the source values resampled onto this grid, NaN where no source sample overlaps
     */
    double[] normalize(long[] rawTimestamps, double[] rawValues) {
        int rawCount = rawTimestamps.length;
        long rawStep = rawTimestamps[1] - rawTimestamps[0];
        // check if we have a simple match
        if (rawCount == count && rawStep == step && rawTimestamps[0] == timestamps[0]) {
            return getCopyOf(rawValues);
        }
        // reset all normalized values to NaN
        double[] values = new double[count];
        Arrays.fill(values, Double.NaN);
        double[] weights = new double[count];
        Arrays.fill(weights, Double.NaN);
        for (int rawSeg = 0, seg = 0; rawSeg < rawCount && seg < count; rawSeg++) {
            double rawValue = rawValues[rawSeg];
            if (!Double.isNaN(rawValue)) {
                long rawLeft = rawTimestamps[rawSeg] - rawStep;
                while (seg < count && rawLeft >= timestamps[seg]) {
                    seg++;
                }
                boolean overlap = true;
                for (int fillSeg = seg; overlap && fillSeg < count; fillSeg++) {
                    long left = timestamps[fillSeg] - step;
                    long t1 = Math.max(rawLeft, left);
                    long t2 = Math.min(rawTimestamps[rawSeg], timestamps[fillSeg]);
                    if (t1 < t2) {
                        values[fillSeg] = Util.sum(values[fillSeg], (t2 - t1) * rawValues[rawSeg]);
                        weights[fillSeg] = Util.sum(weights[fillSeg], (t2 - t1));
                    } else {
                        overlap = false;
                    }
                }
            }
        }
        for (int seg = 0; seg < count; seg++) {
            if (!Double.isNaN(weights[seg])) {
                values[seg] /= weights[seg];
            }
        }
        return values;
    }

    /**
     * <p>Copy of the values, NaN for missing.
     *
     * @param rawValues the values to copy, left unmodified
     * @return a copy of rawValues
     */
    private static double[] getCopyOf(double[] rawValues) {
        int n = rawValues.length;
        double[] values = new double[n];
        System.arraycopy(rawValues, 0, values, 0, n);
        return values;
    }
}
