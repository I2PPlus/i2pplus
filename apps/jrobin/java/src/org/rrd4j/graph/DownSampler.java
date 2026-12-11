package org.rrd4j.graph;

import java.util.Arrays;

/**
 * <p>A class that implement a downsampler, used to reduce the number of point to display.
 *
 */
public interface DownSampler {

    /**
     * <p>Represents a dataset containing timestamps and corresponding values. Used to store
     * downsampled data for graph rendering.
     */
    class DataSet {
        /** <p>Timestamps for each data point. */
        public final long[] timestamps;
        /** <p>Values corresponding to each timestamp. */
        public final double[] values;

        /**
         * <p>Create a new DataSet.
         *
         * @param timestamps the timestamps, parallel to values
         * @param values the sampled values, parallel to timestamps
         */
        public DataSet(long[] timestamps, double[] values) {
            this.timestamps = timestamps;
            this.values = values;
        }

        @Override
        public String toString() {
            return "{\n  "
                    + Arrays.toString(timestamps)
                    + ",\n  "
                    + Arrays.toString(values)
                    + "}\n";
        }
    }

    /**
     * <p>Downsample the given data.
     *
     * @param timestamps the timestamps, parallel to values
     * @param values the values, parallel to timestamps
     * @return the downsampled data set
     */
    DataSet downsize(long[] timestamps, double[] values);
}
