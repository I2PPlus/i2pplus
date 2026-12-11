package net.i2p.data;

/*
 * free (adj.): unencumbered; not under the control of others
 * Written by jrandom in 2003 and released into the public domain
 * with no warranty of any kind, either expressed or implied.
 * It probably won't make your computer catch on fire, or eat
 * your children, but it might.  Use at your own risk.
 */

import java.io.Serializable;

/**
 * <p>Wrap up an array of bytes so that they can be compared and placed in hashes,
 * maps, and the like.
 */
public class ByteArray implements Serializable, Comparable<ByteArray> {
    /** <p>Underlying byte array data. */
    private byte[] _data;
    /** <p>Number of valid bytes in the array. */
    private int _valid;
    /** <p>Offset into the byte array where valid data begins. */
    private int _offset;

    /**
     * <p>Creates an empty ByteArray.
     */
    public ByteArray() {}

    /**
     * <p>Sets valid = data.length, unless data is null
     * Sets offset = 0.
     *
     * @param data the byte array, may be null
     */
    public ByteArray(byte[] data) {
        _data = data;
        _valid = (data != null ? data.length : 0);
    }

    /**
     * <p>Wrap the given range of a byte array.
     *
     * @param data the byte array, may be null but why would you do that
     * @param offset the starting offset
     * @param length the valid length
     */
    public ByteArray(byte[] data, int offset, int length) {
        _data = data;
        _offset = offset;
        _valid = length;
    }

    /**
     * <p>Returns the underlying byte array.
     *
     * @return the backing array itself, not a copy; mutating it changes what
     *         this object holds
     */
    public byte[] getData() {
        return _data;
    }

    /**
     * <p>Sets the underlying byte array.
     * Warning, does not set valid.
     *
     * @param data the new byte array
     */
    public void setData(byte[] data) {
        _data = data;
    }

    /**
     * <p>Count how many of the bytes in the array are 'valid'.
     * this property does not necessarily have meaning for all byte
     * arrays.
     *
     * @return the number of valid bytes
     */
    public int getValid() {
        return _valid;
    }

    /**
     * <p>Number of valid bytes.
     *
     * @param valid the new valid count
     */
    public void setValid(int valid) {
        _valid = valid;
    }

    /**
     * <p>Returns the offset into the byte array.
     *
     * @return the index of the first live byte within {@link #getData}
     */
    public int getOffset() {
        return _offset;
    }

    /**
     * <p>Offset into the byte array.
     *
     * @param offset the new offset
     */
    public void setOffset(int offset) {
        _offset = offset;
    }

    /**
     * <p>Compares this ByteArray with another object for equality.
     */
    @Override
    public final boolean equals(Object o) {
        if (o == this) return true;
        if (o == null) return false;
        if (o instanceof ByteArray) {
            ByteArray ba = (ByteArray) o;
            return compare(getData(), _offset, _valid, ba.getData(), ba.getOffset(), ba.getValid());
        }

        // Removed byte array compatibility check as it violates equals() contract
        // ByteArray.equals() should only compare with ByteArray objects

        return false;
    }

    /**
     * <p>True when the two ranges hold the same bytes.
     *
     * @param lhs the first array
     * @param loff where its range starts
     * @param llen its range length
     * @param rhs the second array
     * @param roff where its range starts
     * @param rlen its range length
     * @return true if the ranges are equal
     */
    private static final boolean compare(byte[] lhs, int loff, int llen, byte[] rhs, int roff, int rlen) {
        return (llen == rlen) && DataHelper.eq(lhs, loff, rhs, roff, llen);
    }

    /**
     * <p>Compares this ByteArray with another ByteArray.
     */
    @Override
    public final int compareTo(ByteArray ba) {
        return DataHelper.compareTo(_data, ba.getData());
    }

    /**
     * <p>Hash code based on the underlying byte array data.
     */
    @Override
    public final int hashCode() {
        return DataHelper.hashCode(getData());
    }

    /**
     * <p>Returns a string representation of this ByteArray.
     */
    @Override
    public String toString() {
        return super.toString() + "/" + DataHelper.toString(getData(), 32) + "." + _valid;
    }

    /**
     * <p>Returns this ByteArray as a Base64 encoded string.
     *
     * @return the Base64 encoded string
     */
    public final String toBase64() {
        return Base64.encode(_data, _offset, _valid);
    }
}
