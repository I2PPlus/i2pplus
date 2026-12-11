package org.rrd4j.core;

import java.io.IOException;
import java.util.Arrays;

/**
 * <p>Class to represent archive values for a single datasource. Robin class is the heart of the
 * so-called "round robin database" concept. Basically, each Robin object is a fixed length array of
 * double values. Each double value represents consolidated, archived value for the specific
 * timestamp. When the underlying array of double values gets completely filled, new values will
 * replace the oldest ones.
 *
 * <p>Robin object does not hold values in memory - such object could be quite large. Instead of it,
 * Robin reads them from the backend I/O only when necessary.
 *
 */
class RobinArray implements Robin {
    /** <p>The archive whose values are stored. */
    private final Archive parentArc;
    /** <p>Where the next value is written. */
    private final RrdInt<Robin> pointer;
    /** <p>The stored values, in a ring. */
    private final RrdDoubleArray<Robin> values;
    /** <p>How many values the ring holds. */
    private final int rows;

    /**
     * <p>Create robin array
     *
     * @param parentArc the archive whose single datasource this array stores
     * @param rows the number of rows the array holds, which fixes its size
     * @param shouldInitialize true to zero the pointer and fill the rows with
     *                         NaN, false to leave whatever the storage already holds
     * @throws java.io.IOException if the underlying storage cannot be written
     */
    RobinArray(Archive parentArc, int rows, boolean shouldInitialize) throws IOException {
        this.parentArc = parentArc;
        this.pointer = new RrdInt<>(this);
        this.values = new RrdDoubleArray<>(this, rows);
        this.rows = rows;
        if (shouldInitialize) {
            pointer.set(0);
            values.set(0, Double.NaN, rows);
        }
    }

    /**
     * <p>Getter for the field <code>values</code>.
     *
     * @return an array of double.
     * @throws java.io.IOException if the backing file cannot be read.
     */
    public double[] getValues() throws IOException {
        return getValues(0, rows);
    }

    /** <p>{@inheritDoc} */
    public void store(double newValue) throws IOException {
        int position = pointer.get();
        values.set(position, newValue);
        pointer.set((position + 1) % rows);
    }

    /** <p>{@inheritDoc} */
    public void bulkStore(double newValue, int bulkCount) throws IOException {
        assert bulkCount <= rows : "Invalid number of bulk updates: " + bulkCount + " rows=" + rows;

        int position = pointer.get();

        // update tail
        int tailUpdateCount = Math.min(rows - position, bulkCount);

        values.set(position, newValue, tailUpdateCount);
        pointer.set((position + tailUpdateCount) % rows);

        // do we need to update from the start?
        int headUpdateCount = bulkCount - tailUpdateCount;
        if (headUpdateCount > 0) {
            values.set(0, newValue, headUpdateCount);
            pointer.set(headUpdateCount);
        }
    }

    /**
     * <p>Writes a full row of values into the archive.
     *
     * @param newValues an array of double.
     * @throws java.io.IOException if the backing file cannot be read.
     */
    public void update(double[] newValues) throws IOException {
        assert rows == newValues.length
                : "Invalid number of robin values supplied ("
                        + newValues.length
                        + "), exactly "
                        + rows
                        + " needed";
        pointer.set(0);
        values.writeDouble(0, newValues);
    }

    /** <p>{@inheritDoc} */
    public void setValues(double... newValues) throws IOException {
        if (rows != newValues.length) {
            throw new IllegalArgumentException(
                    "Invalid number of robin values supplied ("
                            + newValues.length
                            + "), exactly "
                            + rows
                            + " needed");
        }
        update(newValues);
    }

    /** <p>{@inheritDoc} */
    public void setValues(double newValue) throws IOException {
        double[] values = new double[rows];
        Arrays.fill(values, newValue);
        update(values);
    }

    /**
     * <p>Renders the current row and values as text.
     *
     * @return a {@link java.lang.String} object.
     * @throws java.io.IOException if the backing file cannot be read.
     */
    public String dump() throws IOException {
        StringBuilder buffer = new StringBuilder("Robin " + pointer.get() + "/" + rows + ": ");
        double[] values = getValues();
        for (double value : values) {
            buffer.append(Util.formatDouble(value, true)).append(" ");
        }
        buffer.append("\n");
        return buffer.toString();
    }

    /** <p>{@inheritDoc} */
    public double getValue(int index) throws IOException {
        int arrayIndex = (pointer.get() + index) % rows;
        return values.get(arrayIndex);
    }

    /** <p>{@inheritDoc} */
    public void setValue(int index, double value) throws IOException {
        int arrayIndex = (pointer.get() + index) % rows;
        values.set(arrayIndex, value);
    }

    /** <p>{@inheritDoc} */
    public double[] getValues(int index, int count) throws IOException {
        assert count <= rows : "Too many values requested: " + count + " rows=" + rows;

        int startIndex = (pointer.get() + index) % rows;
        int tailReadCount = Math.min(rows - startIndex, count);
        double[] tailValues = values.get(startIndex, tailReadCount);
        if (tailReadCount < count) {
            int headReadCount = count - tailReadCount;
            double[] headValues = values.get(0, headReadCount);
            double[] values = new double[count];
            int k = 0;
            for (double tailValue : tailValues) {
                values[k++] = tailValue;
            }
            for (double headValue : headValues) {
                values[k++] = headValue;
            }
            return values;
        } else {
            return tailValues;
        }
    }

    /**
     * <p>Fetches the archive this array belongs to.
     *
     * @return a {@link org.rrd4j.core.Archive} object.
     */
    public Archive getParent() {
        return parentArc;
    }

    /**
     * <p>Counts the rows this array stores.
     *
     * @return the fixed capacity, so that valid row indexes run from 0 to this
     *         value exclusive
     */
    public int getSize() {
        return rows;
    }

    /** <p>{@inheritDoc} */
    public void copyStateTo(Robin robin) throws IOException {
        int rowsDiff = rows - robin.getSize();
        for (int i = 0; i < robin.getSize(); i++) {
            int j = i + rowsDiff;
            robin.store(j >= 0 ? getValue(j) : Double.NaN);
        }
    }

    /** <p>{@inheritDoc} */
    public void filterValues(double minValue, double maxValue) throws IOException {
        for (int i = 0; i < rows; i++) {
            double value = values.get(i);
            if (!Double.isNaN(minValue) && !Double.isNaN(value) && minValue > value) {
                values.set(i, Double.NaN);
            }
            if (!Double.isNaN(maxValue) && !Double.isNaN(value) && maxValue < value) {
                values.set(i, Double.NaN);
            }
        }
    }

    /**
     * <p>Fetches the parent archive's backend.
     *
     * @return a {@link org.rrd4j.core.RrdBackend} object.
     */
    public RrdBackend getRrdBackend() {
        return parentArc.getRrdBackend();
    }

    /**
     * <p>Fetches the parent archive's allocator.
     *
     * @return a {@link org.rrd4j.core.RrdAllocator} object.
     */
    public RrdAllocator getRrdAllocator() {
        return parentArc.getRrdAllocator();
    }
}
