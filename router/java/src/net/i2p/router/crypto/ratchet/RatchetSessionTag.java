package net.i2p.router.crypto.ratchet;

import net.i2p.data.Base64;
import net.i2p.data.DataHelper;

/**
 * <p>
 * 8-byte session tag for ratchet protocol messages with efficient long-based storage representation for memory optimization
 * Does not extend SessionTag or DataStructure to save space.
 *
 * @since 0.9.44
 */
public class RatchetSessionTag {
    /** <p>Length of the tag in bytes. */
    public static final int LENGTH = 8;

    /** <p>The 64-bit session tag value. */
    private final long _data;
    /**
     * <p>Tag from a long value for compact 8-byte storage.
     *
     * @param val the 64-bit tag value, stored as-is
     */

    public RatchetSessionTag(long val) {
        _data = val;
    }

    /**
     * <p>First 8 bytes of the given value are copied; the reference is not kept.
     *
     * @param val will copy the first 8 bytes. Reference will not be kept.
     */
    public RatchetSessionTag(byte[] val) {
        if (val.length < LENGTH)
            throw new IllegalArgumentException();
        _data = DataHelper.fromLong8(val, 0);
    }

    /**
     * <p>The tag as a byte array.
     *
     * @return data as a byte array
     */
    public byte[] getData() {
        byte[] rv = new byte[LENGTH];
        DataHelper.toLong8(rv, 0, _data);
        return rv;
    }

    /**
     * <p>The tag as a long value.
     *
     * @return data as a long value
     * @since 0.9.46
     */
    public long getLong() {
        return _data;
    }
    /**
     * <p>Return the fixed length of the tag.
     *
     * @return 8, the same as {@link #LENGTH}
     */
    public int length() { // NOSONAR S1845 length() is standard Java naming
        return LENGTH;
    }

    /**
     * <p>12 chars.
     * @return the tag encoded with the I2P base64 alphabet, 12 characters ending in '='
     */
    public String toBase64() {
        // for efficiency
        StringBuilder buf = new StringBuilder(12);
        for (int i = 58; i > 0; i -= 6) {
            buf.append(Base64.ALPHABET_I2P.charAt(((int) (_data >> i)) & 0x3f));
        }
        buf.append(Base64.ALPHABET_I2P.charAt(((int) (_data << 2)) & 0x3c));
        buf.append('=');
        return buf.toString();
    }

    /**
     * <p>The tag as eight characters of its Base 64, enough to match one tag across
     * log lines. Use this instead of the tag itself: the tag is the symmetric
     * key of a single message, so all twelve characters of it in a log line put
     * a live key where anyone with console access can read it.
     * <p>
     * Unbracketed, deliberately: the I2P Base 64 alphabet is the same 32
     * characters as I2P Base 32, so eight characters of a tag is exactly the
     * shape the console log viewer parses as a lease-set hash, and the link it
     * produces points at a destination that does not exist.
     *
     * @return the eight-character tag prefix, never null
     * @since 0.9.72+
     */
    public String fingerprint() {
        return toBase64().substring(0, 8);
    }

    /**
     * <p>We assume the data has enough randomness in it, so use 4 bytes for speed.
     * @return the hash code
     */
    @Override
    public int hashCode() {
        return (int) _data;
    }

    /** <p>Compares by long value for fast identity. */
    @Override
    public boolean equals(Object obj) {
        if (obj == this) return true;
        if (!(obj instanceof RatchetSessionTag)) return false;
        return _data == ((RatchetSessionTag) obj)._data;
    }

    /**
     * <p>Describe the tag for log messages.
     *
     * @return "RatchetSessionTag: " followed by the 12-character base64 tag
     */
    @Override
    public String toString() {
        return "RatchetSessionTag: " + toBase64();
    }

}
