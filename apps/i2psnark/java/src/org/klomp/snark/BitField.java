/* BitField - Container of a byte array representing set and unset bits.
   Copyright (C) 2003 Mark J. Wielaard
   This file is part of Snark.
   Licensed under the GPL version 2 or later.
*/

package org.klomp.snark;

import java.util.Arrays;

/**
 * <p>Container of a byte array representing set and unset bits for torrent piece availability.
 *
 * <p>This class manages a bit field where each bit represents whether a particular piece of a
 * torrent is available (set) or not available (unset). It's used to:
 *
 * <ul>
 * <li>Track which pieces a peer has available
 * <li>Track which pieces the local client has downloaded
 * <li>Determine which pieces are still needed
 * <li>Optimize piece selection strategies
 * </ul>
 *
 * <p>The bit field is stored efficiently in a byte array, with 8 bits per byte.
 */
public class BitField {

    /** <p>The bits, packed into bytes. */
    private final byte[] data;
    /** <p>Number of bits this field spans, one per piece of the torrent. */
    protected final int size;
    /** <p>How many bits are set. */
    private int count;

    /**
     * <p>Creates a new BitField that represents the given number of unset bits.
     *
     * @param size the number of bits in the bit field
     */
    public BitField(int size) {
        this.size = size;
        int arraysize = ((size - 1) / 8) + 1;
        data = new byte[arraysize];
    }

    /**
     * <p>
     * Creates a new BitField that represents the given number of bits as set by the given byte array.
     * This will make a copy of the array. Extra bytes will be ignored.
     *
     * @param bitfield the byte array containing the bit field data
     * @param size the number of bits represented
     * @throws IndexOutOfBoundsException if the byte array is not large enough
     */
    public BitField(byte[] bitfield, int size) {
        this.size = size;
        int arraysize = ((size - 1) / 8) + 1;
        this.data = new byte[arraysize];

        // XXX - More correct would be to check that unused bits are
        // cleared or clear them explicitly ourselves.
        System.arraycopy(bitfield, 0, this.data, 0, arraysize);

        for (int i = 0; i < size; i++) if (get(i)) this.count++;
    }

    /**
     * <p>For CompleteBitField. All methods except {@link #size()} must be overridden.
     *
     * @param size the number of bits in the bit field
     * @param dummy an ignored marker, here only to tell this constructor
     *              apart from the one taking a byte array
     * @since 0.9.71
     */
    protected BitField(int size, int dummy) {
        this.size = size;
        data = null;
    }

    /**
     * <p>Returns the actual byte array used. Changes to this array affect this BitField. Note
     * that some bits at the end of the byte array are supposed to be always unset if they represent
     * bits bigger then the size of the bitfield.
     *
     * <p>Caller should synchronize on this and copy!
     *
     * @return the internal byte array representing the bit field
     */
    public byte[] getFieldBytes() {
        return data;
    }

    /**
     * <p>Returns the size of the BitField. The returned value is one bigger then the last valid bit
     * number (since bit numbers are counted from zero).
     *
     * @return the number of bits in the bit field
     */
    public int size() {
        return size;
    }

    /**
     * <p>Mark the given bit true.
     *
     * @param bit the zero-based piece index to flip, in the range 0 to size-1
     * @throws IndexOutOfBoundsException if bit is smaller then zero or bigger then or equal to size
     */
    public void set(int bit) {
        if (bit < 0 || bit >= size) throw new IndexOutOfBoundsException(Integer.toString(bit));
        int index = bit / 8;
        int mask = 128 >> (bit % 8);
        synchronized (this) {
            if ((data[index] & mask) == 0) {
                count++;
                data[index] |= mask;
            }
        }
    }

    /**
     * <p>Mark the given bit false.
     *
     * @param bit the zero-based piece index to flip, in the range 0 to size-1
     * @throws IndexOutOfBoundsException if bit is smaller then zero or bigger then or equal to size
     * @since 0.9.22
     */
    public void clear(int bit) {
        if (bit < 0 || bit >= size) throw new IndexOutOfBoundsException(Integer.toString(bit));
        int index = bit / 8;
        int mask = 128 >> (bit % 8);
        synchronized (this) {
            if ((data[index] & mask) != 0) {
                count--;
                data[index] &= ~mask;
            }
        }
    }

    /**
     * <p>Mark all bits true.
     *
     * @since 0.9.21
     */
    public void setAll() {
        Arrays.fill(data, (byte) 0xff);
        count = size;
    }

    /**
     * <p>Returns true if the bit is set or false if it is not.
     *
     * @param bit the zero-based piece index to flip, in the range 0 to size-1
     * @return true if the bit is set, false otherwise
     * @throws IndexOutOfBoundsException if bit is smaller then zero or bigger then or equal to size
     */
    public boolean get(int bit) {
        if (bit < 0 || bit >= size) throw new IndexOutOfBoundsException(Integer.toString(bit));

        int index = bit / 8;
        int mask = 128 >> (bit % 8);
        return (data[index] & mask) != 0;
    }

    /**
     * <p>Returns the number of set bits.
     *
     * @return the count of bits that are set to true
     */
    public int count() {
        return count;
    }

    /**
     * <p>Returns true if all bits are set.
     *
     * @return true if all bits are set (bit field is complete), false otherwise
     */
    public boolean complete() {
        return count >= size;
    }

    /**
     * <p>Returns a hash code value for this BitField.
     *
     * @return a hash code value for this BitField
     * @since 0.9.33
     */
    @Override
    public int hashCode() {
        return (count << 16) ^ size;
    }

    /**
     * <p>Compares this BitField to another object for equality.
     *
     * @param o the object to compare with
     * @return true if the objects are equal, false otherwise
     * @since 0.9.33
     */
    @Override
    public boolean equals(Object o) {
        if (o == null || !(o instanceof BitField)) return false;
        BitField bf = (BitField) o;
        return count == bf.count()
                && size == bf.size()
                && (count == size || Arrays.equals(data, bf.getFieldBytes()));
    }

    /**
     * <p>Compact range representation - "BitField(128)[0-4 9 22-30]" instead
     * of enumerating every set bit. Piece counts run into the thousands,
     * and this is called from logging on hot paths.
     */
    @Override
    public String toString() {
        StringBuilder sb = new StringBuilder("BitField(");
        sb.append(size).append(")[");
        int base = sb.length();
        // open run start, or -1 when no run is open; the loop sentinel
        // i == size closes any run that reaches the end of the field
        int runStart = -1;
        for (int i = 0; i <= size; i++) {
            boolean set = i < size && get(i);
            if (set) {
                if (runStart < 0) {runStart = i;}
            } else if (runStart >= 0) {
                // lazy separator keeps spacing exact regardless of what ends the run
                if (sb.length() > base) {sb.append(' ');}
                sb.append(runStart);
                if (i - 1 > runStart) {sb.append('-').append(i - 1);}
                runStart = -1;
            }
        }
        sb.append(']');
        return sb.toString();
    }
}
