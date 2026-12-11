package net.i2p.data;

/*
 * free (adj.): unencumbered; not under the control of others
 * Written by jrandom in 2003 and released into the public domain
 * with no warranty of any kind, either expressed or implied.
 * It probably won't make your computer catch on fire, or eat
 * your children, but it might.  Use at your own risk.
 */

import net.i2p.util.RandomSource;
import net.i2p.util.SimpleByteCache;
import net.i2p.util.SipHash;

import java.util.Arrays;

/**
 * <p>32 bytes, usually of random data.
 * <p>
 * Not recommended for external use, subject to change.
 * <p>
 * As of 0.9.44, does NOT extend SimpleDataStructure, to save space.
 */
public class SessionTag {
    /** <p>Tag length in bytes (32). */
    public static final int BYTE_LENGTH = 32;
    /** <p>Hash of the tag, computed once at construction. */
    private final int _cachedHashCode;
    /** <p>The 32 bytes of the tag. */
    private final byte[] _data;

    /**
     * <p>Instantiate the data array and fill it with random data.
     */
    public SessionTag() {
        _data = SimpleByteCache.acquire(BYTE_LENGTH);
        RandomSource.getInstance().nextBytes(_data);
        _cachedHashCode = SipHash.hashCode(_data);
    }

    /**
     * <p>Instantiate the data array and fill it with random data.
     *
     * @param create ignored as of 0.9.44, assumed true
     */
    public SessionTag(boolean create) {
        this();
    }

    /**
     * <p>Create a tag over a caller-supplied value, which must be exactly
     * BYTE_LENGTH bytes long.
     * @param val as of 0.9.44, non-null
     */
    public SessionTag(byte[] val) {
        if (val.length != BYTE_LENGTH) {
            throw new IllegalArgumentException();
        }
        _data = val;
        _cachedHashCode = SipHash.hashCode(val);
    }

    /**
     * <p>Session tag data.
     * @return a copy of the internal data to prevent callers from mutating the tag
     */
    public byte[] getData() {
        return _data.clone();
    }

    /**
     * <p>Length of the session tag.
     * @return 32, the tag length in bytes
     */
    public int length() {
        return BYTE_LENGTH;
    }

    /** <p>SessionTags are generated both locally and by peers, in quantity,
     * and are used as keys in several datastructures (see TransientSessionKeyManager),
     * so we use a secure hashCode function. */
    @Override
    public int hashCode() {
        return _cachedHashCode;
    }

    /** <p>Compares this session tag with another object for equality. */
    @Override
    public boolean equals(Object obj) {
        if (obj == this) {
            return true;
        }
        if ((obj == null) || !(obj instanceof SessionTag)) {
            return false;
        }
        return Arrays.equals(_data, ((SessionTag) obj)._data);
    }

    /**
     * <p>The tag as eight characters of its Base 64, enough to match one tag across
     * log lines. Use this in a log message instead of the tag itself: 44
     * characters of Base 64 on a line is both unreadable and the whole tag, and
     * the tag is what the peer presents to identify the session.
     * <p>
     * Unbracketed, deliberately: the console log viewer turns any bracketed
     * eight characters into a lease-set link, and a session tag is not a lease
     * set, so the bracketed form links to a destination that does not exist.
     *
     * @return the first eight characters of the tag's Base 64, never null
     * @since 0.9.72+
     */
    public String fingerprint() {
        return Base64.encode(_data).substring(0, 8);
    }

    /** <p>Returns a string representation of this session tag. */
    @Override
    public String toString() {
        StringBuilder buf = new StringBuilder(64);
        if (_data == null) {
            buf.append("null");
        } else {
            buf.append(Base64.encode(_data));
        }
        return buf.toString();
    }
}
