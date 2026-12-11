package org.rrd4j.core.jrrd;

import java.nio.ByteBuffer;
import java.nio.ByteOrder;

/**
 * <p>
 * This class is used to read a unival from a file unival is a rrdtool type, defined in rrd_format.h
 *
 */
class UnivalArray {
    /** <p>The buffer holding the array's values. */
    private final ByteBuffer buffer;
    /** <p>Size in bytes of one native long. */
    private final int sizeoflong;

    /**
     * <p>Read an UnivalArray from a rrd native file at the current position
     *
     * @param file the RRdFile, read from its current position after aligning
     * @param size the numer of elements in the array
     */
    public UnivalArray(RRDFile file, int size) {
        sizeoflong = file.getBits();
        buffer = ByteBuffer.allocate(size * 8);
        if (file.isBigEndian()) buffer.order(ByteOrder.BIG_ENDIAN);
        else buffer.order(ByteOrder.LITTLE_ENDIAN);
        file.align();
        file.read(buffer);
    }

    /**
     * <p>Reads the long stored at the slot the enum's ordinal selects.
     *
     * @param e a {@link java.lang.Enum} object.
     * @return the value from that slot, widened to 64 bits when the file uses
     *         32-bit longs
     */
    public long getLong(Enum<?> e) {
        buffer.position(8 * e.ordinal());
        if (sizeoflong == 64) return buffer.getLong();
        else return buffer.getInt();
    }

    /**
     * <p>Reads the double stored at the slot the enum's ordinal selects.
     *
     * @param e a {@link java.lang.Enum} object.
     * @return the eight-byte floating point value stored at that slot
     */
    public double getDouble(Enum<?> e) {
        buffer.position(8 * e.ordinal());
        return buffer.getDouble();
    }
}
