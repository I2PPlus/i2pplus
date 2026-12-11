package net.i2p.data;

/*
 * free (adj.): unencumbered; not under the control of others
 * Released into the public domain
 * with no warranty of any kind, either expressed or implied.
 */

import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.time.Instant;
import java.util.Date;

/**
 * <p>A six-byte Date and 2 bytes of flags, since a Date won't encroach
 * on the top two bytes until the year 10889.
 * <p>
 * The flag format is not specified here. The bits may be used in
 * an application-specific manner. The application should
 * be designed so that a flags value of 0 is the default, for
 * compatibility with an 8-byte Date.
 * <p>
 * See extending class net.i2p.client.SendMessageOptions for more info.
 * <p>
 * If we really need some more bits we could use the first few bits
 * of the third byte.
 *
 * @since 0.8.4
 */
public class DateAndFlags extends DataStructureImpl {
    /** <p>Application-specific flags (bottom 16 bits). */
    protected int _flags;
    /** <p>Date in milliseconds since epoch. */
    private long _date;

    /**
     * <p>Create an empty date and zeroed flags; callers must call readDate()
     * or set the fields before writing.
     */
    public DateAndFlags() {}

    /**
     * <p>Date in milliseconds since epoch.
     * @param date the date in milliseconds since epoch
     * @param flags 0 - 65535
     */
    public DateAndFlags(long date, int flags) {
        if (flags < 0 || flags > 65535) throw new IllegalArgumentException();
        _flags = flags;
        _date = date;
    }

    /**
     * <p>Stores the date as milliseconds since the epoch.
     * @param date the date, truncated to the six wire bytes by writeDate()
     * @param flags 0 - 65535
     */
    public DateAndFlags(Date date, int flags) {
        if (flags < 0 || flags > 65535) throw new IllegalArgumentException();
        _flags = flags;
        _date = date.getTime();
    }

    /**
     * <p>0 - 65535.
     * @return 0 - 65535
     */
    public int getFlags() {
        return _flags;
    }

    /**
     * <p>Replace the 16-bit flags field.
     *
     * @param flags 0 - 65535
     */
    public void setFlags(int flags) {
        if (flags < 0 || flags > 65535) throw new IllegalArgumentException();
        _flags = flags;
    }

    /**
     * <p>The Date object is created here, it is not cached.
     * Use {@link #getTime()} if you only need the long value.
     * @return a fresh Date, built from the millisecond timestamp on each call
     */
    public Date getDate() {
        return Date.from(Instant.ofEpochMilli(_date));
    }

    /**
     * <p>Date in milliseconds since epoch.
     * @return the date in milliseconds since epoch
     */
    public long getTime() {
        return (_date);
    }

    /**
     * <p>Set the date from a long timestamp.
     *
     * @param date the date in milliseconds since epoch
     */
    public void setDate(long date) {
        _date = date;
    }

    /**
     * <p>Set the date from a Date object.
     *
     * @param date the Date to take the milliseconds from
     */
    public void setDate(Date date) {
        _date = date.getTime();
    }

    /** <p>{@inheritDoc} */
    @Override
    public void readBytes(InputStream in) throws DataFormatException, IOException {
        _flags = (int) DataHelper.readLong(in, 2);
        _date = DataHelper.readLong(in, 6);
    }

    /** <p>{@inheritDoc} */
    @Override
    public void writeBytes(OutputStream out) throws DataFormatException, IOException {
        DataHelper.writeLong(out, 2, _flags);
        DataHelper.writeLong(out, 6, _date);
    }

    /**
     * <p>Overridden for efficiency.
     */
    @Override
    public byte[] toByteArray() {
        byte[] rv = DataHelper.toLong(8, _date);
        rv[0] = (byte) ((_flags >> 8) & 0xff);
        rv[1] = (byte) (_flags & 0xff);
        return rv;
    }

    /**
     * <p>Overridden for efficiency.
     *
     * @param data non-null
     * @throws DataFormatException if null or wrong length
     */
    @Override
    public void fromByteArray(byte[] data) throws DataFormatException {
        if (data == null) throw new DataFormatException("Null data passed in");
        if (data.length != 8) throw new DataFormatException("Bad data length");
        _flags = (int) DataHelper.fromLong(data, 0, 2);
        _date = DataHelper.fromLong(data, 2, 6);
    }

    /** <p>{@inheritDoc} */
    @Override
    public boolean equals(Object object) {
        if (object == this) return true;
        if ((object == null) || !(object instanceof DateAndFlags)) return false;
        DateAndFlags daf = (DateAndFlags) object;
        return _date == daf._date && _flags == daf._flags;
    }

    /** <p>{@inheritDoc} */
    @Override
    public int hashCode() {
        return _flags + (int) _date;
    }

    /** <p>{@inheritDoc} */
    @Override
    public String toString() {
        StringBuilder buf = new StringBuilder(64); // NOPMD - AvoidUnnecessaryStringBuilderCreation
        buf.append("[DateAndFlags: ");
        buf.append("\n\tDate: ").append(Instant.ofEpochMilli(_date));
        buf.append("\n\tFlags: 0x").append(Integer.toHexString(_flags));
        buf.append("]");
        return buf.toString();
    }
}
