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
class RobinMatrix implements Robin {
    /** <p>The archive whose values are stored. */
    private final Archive parentArc;
    /** <p>Where the next row is written. */
    private final RrdInt<Archive> pointer;
    /** <p>The stored rows, in a ring. */
    private final RrdDoubleMatrix<Archive> values;
    /** <p>How many rows the ring holds. */
    private final int rows;
    /** <p>Which column of the archive this matrix holds. */
    private final int column;

    /**
     * <p>Create robin matrix
     * @param parentArc the archive this matrix is bound to, holding the rows to be consolidated
     * @param values the backend matrix of archived values, whose row count sets the number of slots
     * @param pointer the shared rotating index of the slot to overwrite with the next stored value
     * @param column the zero-based datasource column this matrix reads and writes
     */
    RobinMatrix(
            Archive parentArc,
            RrdDoubleMatrix<Archive> values,
            RrdInt<Archive> pointer,
            int column) {
        this.parentArc = parentArc;
        this.pointer = pointer;
        this.values = values;
        this.rows = values.getRows();
        this.column = column;
    }

    /**
     * <p>Fetches all archived values.
     *
     * @return Array of double archive values, starting from the oldest one.
     * @throws java.io.IOException Thrown in case of I/O specific error.
     */
    public double[] getValues() throws IOException {
        return getValues(0, rows);
    }

    /** <p>{@inheritDoc} */
    public void store(double newValue) throws IOException {
        int position = pointer.get();
        values.set(column, position, newValue);
        pointer.set((position + 1) % rows);
    }

    /** <p>{@inheritDoc} */
    public void bulkStore(double newValue, int bulkCount) throws IOException {
        assert bulkCount <= rows : "Invalid number of bulk updates: " + bulkCount + " rows=" + rows;

        int position = pointer.get();

        // update tail
        int tailUpdateCount = Math.min(rows - position, bulkCount);

        values.set(column, position, newValue, tailUpdateCount);
        pointer.set((position + tailUpdateCount) % rows);

        // do we need to update from the start?
        int headUpdateCount = bulkCount - tailUpdateCount;
        if (headUpdateCount > 0) {
            values.set(column, 0, newValue, headUpdateCount);
            pointer.set(headUpdateCount);
        }
    }

    /**
     * <p>Stores one complete set of row values and rewinds the write pointer.
     *
     * @param newValues an array of double.
     * @throws java.io.IOException Thrown in case of I/O error
     */
    public void update(double[] newValues) throws IOException {
        assert rows == newValues.length
                : "Invalid number of robin values supplied ("
                        + newValues.length
                        + "), exactly "
                        + rows
                        + " needed";
        pointer.set(0);
        values.set(column, 0, newValues);
    }

    /**
     * <p>{@inheritDoc}
     *
     * <p>Updates archived values in bulk.
     */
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

    /**
     * <p>{@inheritDoc}
     *
     * <p>(Re)sets all values in this archive to the same value.
     */
    public void setValues(double newValue) throws IOException {
        double[] values = new double[rows];
        Arrays.fill(values, newValue);
        update(values);
    }

    /**
     * <p>Renders the stored rows as a single line of formatted values.
     *
     * @return a {@link java.lang.String} object.
     * @throws java.io.IOException Thrown in case of I/O error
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

    /**
     * <p>{@inheritDoc}
     *
     * <p>Returns the i-th value from the Robin archive.
     */
    public double getValue(int index) throws IOException {
        int arrayIndex = (pointer.get() + index) % rows;
        return values.get(column, arrayIndex);
    }

    /**
     * <p>{@inheritDoc}
     *
     * <p>Sets the i-th value in the Robin archive.
     */
    public void setValue(int index, double value) throws IOException {
        int arrayIndex = (pointer.get() + index) % rows;
        values.set(column, arrayIndex, value);
    }

    /** <p>{@inheritDoc} */
    public double[] getValues(int index, int count) throws IOException {
        assert count <= rows : "Too many values requested: " + count + " rows=" + rows;

        int startIndex = (pointer.get() + index) % rows;
        int tailReadCount = Math.min(rows - startIndex, count);
        double[] tailValues = values.get(column, startIndex, tailReadCount);
        if (tailReadCount < count) {
            int headReadCount = count - tailReadCount;
            double[] headValues = values.get(column, 0, headReadCount);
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
     * <p>Returns the Archive object to which this Robin object belongs.
     *
     * @return Parent Archive object
     */
    public Archive getParent() {
        return parentArc;
    }

    /**
     * <p>Returns the size of the underlying array of archived values.
     *
     * @return Number of stored values
     */
    public int getSize() {
        return rows;
    }

    /**
     * <p>{@inheritDoc}
     *
     * <p>Copies object's internal state to another Robin object.
     */
    public void copyStateTo(Robin robin) throws IOException {
        int rowsDiff = rows - robin.getSize();
        for (int i = 0; i < robin.getSize(); i++) {
            int j = i + rowsDiff;
            robin.store(j >= 0 ? getValue(j) : Double.NaN);
        }
    }

    /**
     * <p>{@inheritDoc}
     *
     * <p>Filters values stored in this archive based on the given boundary. Archived values found
     * to be outside of <code>[minValue, maxValue]</code> interval (inclusive) will be silently
     * replaced with <code>NaN</code>.
     */
    public void filterValues(double minValue, double maxValue) throws IOException {
        for (int i = 0; i < rows; i++) {
            double value = values.get(column, i);
            if (!Double.isNaN(minValue) && !Double.isNaN(value) && minValue > value) {
                values.set(column, i, Double.NaN);
            }
            if (!Double.isNaN(maxValue) && !Double.isNaN(value) && maxValue < value) {
                values.set(column, i, Double.NaN);
            }
        }
    }

    /**
     * <p>
     * Returns the underlying storage (backend) object which actually performs all I/O operations.
     *
     * @return I/O backend object
     */
    public RrdBackend getRrdBackend() {
        return parentArc.getRrdBackend();
    }

    /**
     * <p>Required to implement RrdUpdater interface. You should never call this method directly.
     *
     * @return Allocator object
     */
    public RrdAllocator getRrdAllocator() {
        return parentArc.getRrdAllocator();
    }
}
