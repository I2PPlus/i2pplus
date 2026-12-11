package net.i2p.client;

import net.i2p.data.DateAndFlags;

/**
 * <p>Advanced options attached to a single outgoing I2CP message.
 * <p>
 * Note that the packing of options into the 16-bit flags field is
 * is subject to change. Therefore, for now, this is only recommended
 * within RouterContext.
 * <p>
 * Static methods are for OutboundClientMessageOneShotJob to decode the
 * flags field on the router side.
 * <p>
 * GzipOption flags are as of 0.9.36, are client-side only, and are
 * not included in the flags field or sent to the router.
 */
public class SendMessageOptions extends DateAndFlags {

    /**
     * <p>A message carrying default options: gzip is left at GzipOption.DEFAULT and the
     * inherited date and flag fields are unset.
     */
    public SendMessageOptions() {}

    /** <p>Gzip compression option for this message. */
    private GzipOption _gzip = GzipOption.DEFAULT;

    /** <p>1 means don't send, 0 means default. */
    private static final int LS_MASK = 0x0100;

    /** <p>Tags to send field, see below for possible values. */
    private static final int TAGS_SEND_MASK = 0x000f;

    /**
     * <p>Possible values. Configured values will be rounded down.
     * Note that ElGamalAESEngine enforces a max of 200 on receive.
     */
    private static final int[] TAGS_SEND = {
        0, 2, 4, 6, 8, 12, 16, 24,
        32, 40, 51, 64, 80, 100, 125, 160
    };

    /** <p>Tags threshold field, see below for possible values. */
    private static final int TAGS_REQD_MASK = 0x00f0;

    /** <p>Possible values. Configured values will be rounded down. */
    private static final int[] TAGS_REQD = {
        0, 2, 3, 6, 9, 14, 20, 27,
        35, 45, 57, 72, 92, 117, 147, 192
    };

    /** <p>Reliability bits 9-10. */
    public enum Reliability {
        /** <p>No reliability preference. */
        DEFAULT,
        /** <p>Best effort delivery, no acknowledgment. */
        BEST_EFFORT,
        /** <p>Guaranteed delivery with acknowledgment. */
        GUARANTEED,
        /** <p>Reliability not specified. */
        UNDEFINED
    }

    /** <p>Best effort delivery mask. */
    private static final int BEST_EFFORT_MASK = 0x0200;
    /** <p>Guaranteed delivery mask. */
    private static final int GUARANTEED_MASK = 0x0400;
    /** <p>Reliability mask. */
    private static final int RELIABILITY_MASK = BEST_EFFORT_MASK | GUARANTEED_MASK;

    /** <p>Mask for "first packet of a new connection" (streaming SYN first send). */
    private static final int FRESH_CONNECTION_MASK = 0x0800;

    /**
     * <p>Send the lease set with the message; defaults to true.
     * @param yes true to include the lease set, false to suppress it
     */
    public void setSendLeaseSet(boolean yes) {
        if (yes) _flags &= ~LS_MASK;
        else _flags |= LS_MASK;
    }

    /**
     * <p>Whether the lease set is sent with the message; defaults to true.
     * @return true unless the flag suppressing the lease set has been set
     */
    public boolean getSendLeaseSet() {
        return getSendLeaseSet(_flags);
    }

    /**
     * <p>Whether the lease set is sent with the message; defaults to true.
     *
     * @param flags the packed flags word
     * @return true unless the flag suppressing the lease set has been set
     */
    public static boolean getSendLeaseSet(int flags) {
        return (flags & LS_MASK) == 0;
    }

    /**
     * <p>If we are low on tags, send this many.
     * Power of 2 recommended - rounds down.
     * default 0, meaning unset, use the SKM config (default 40).
     *
     * @param tags 0 or 2 to 128
     */
    public void setTagsToSend(int tags) {
        if (tags < 0) throw new IllegalArgumentException();
        _flags &= ~TAGS_SEND_MASK;
        _flags |= valToCode(tags, TAGS_SEND);
    }

    /**
     * <p>If we are low on tags, send this many.
     *
     * @return default 0, meaning unset, use the SKM config (default 40)
     */
    public int getTagsToSend() {
        return getTagsToSend(_flags);
    }

    /**
     * <p>If we are low on tags, send this many.
     *
     * @param flags the packed flags word
     * @return default 0, meaning unset, use the SKM config (default 40)
     */
    public static int getTagsToSend(int flags) {
        int exp = (flags & TAGS_SEND_MASK);
        return codeToVal(exp, TAGS_SEND);
    }

    /**
     * <p>Low tag threshold. If less than this many, send more.
     * Power of 2 recommended - rounds down.
     * default 0, meaning unset, use the SKM config (default 30).
     *
     * @param tags 0 to 90
     */
    public void setTagThreshold(int tags) {
        if (tags < 0) throw new IllegalArgumentException();
        _flags &= ~TAGS_REQD_MASK;
        _flags |= valToCode(tags, TAGS_REQD) << 4;
    }

    /**
     * <p>Low tag threshold. If less than this many, send more.
     *
     * @return default 0, meaning unset, use the SKM config (default 30)
     */
    public int getTagThreshold() {
        return getTagThreshold(_flags);
    }

    /**
     * <p>Low tag threshold. If less than this many, send more.
     *
     * @param flags the packed flags word
     * @return default 0, meaning unset, use the SKM config (default 30)
     */
    public static int getTagThreshold(int flags) {
        int exp = (flags & TAGS_REQD_MASK) >> 4;
        return codeToVal(exp, TAGS_REQD);
    }

    /**
     * <p>Round the value down to the nearest code in the array.
     *
     * @param val the value to round; a positive value at or below codes[1] rounds up to 1
     *            so it does not become the default
     * @param codes the ascending table of possible values, index 0 being the unset default
     * @return the index of the largest code not exceeding val, or the last index if val
     *         exceeds them all; 0 for a non-positive val
     */
    private static int valToCode(int val, int[] codes) {
        // special case, round up so we don't turn it into default
        if (val > 0 && val <= codes[1]) return 1;
        for (int i = 1; i < codes.length; i++) {
            if (val < codes[i]) return i - 1;
        }
        return codes.length - 1;
    }

    /**
     * <p>The priority value stored at an index of the options table.
     *
     * @param code the index to read
     * @param codes the table of values
     * @return the value at that index
     */
    private static int codeToVal(int code, int[] codes) {
        return codes[code];
    }

    /**
     * <p>Message delivery reliability.
     * @param r reliability (default DEFAULT)
     */
    public void setReliability(Reliability r) {
        _flags &= ~RELIABILITY_MASK;
        switch (r) {
            case BEST_EFFORT:
                _flags |= BEST_EFFORT_MASK;
                break;

            case GUARANTEED:
                _flags |= GUARANTEED_MASK;
                break;

            case UNDEFINED:
                _flags |= RELIABILITY_MASK;
                break;

            case DEFAULT:
            default:
                break;
        }
    }

    /**
     * <p>Message delivery reliability.
     * @return reliability (default DEFAULT)
     */
    public Reliability getReliability() {
        return getReliability(_flags);
    }

    /**
     * <p>Mark this message as the first packet of a brand-new connection
     * (the first transmission of a streaming SYN).  Router-side only:
     * OutboundClientMessageOneShotJob decodes it and prefers a different
     * outbound tunnel, so a retry does not ride whatever tunnel stalled the
     * previous connection.  Only meaningful when set by an in-process sender
     * (e.g. apps/streaming PacketQueue); see the class javadoc.
     *
     * @param yes true to mark the message as the first packet of a brand-new connection
     * @since 0.9.71+
     */
    public void setFreshConnection(boolean yes) {
        if (yes) _flags |= FRESH_CONNECTION_MASK;
        else _flags &= ~FRESH_CONNECTION_MASK;
    }

    /**
     * <p>Whether this message is the first packet of a new connection.
     *
     * @return true if this message opens a new connection
     * @since 0.9.71+
     */
    public boolean getFreshConnection() {
        return getFreshConnection(_flags);
    }

    /**
     * <p>Decode the fresh-connection marker from the raw flags field (router side).
     *
     * @param flags the raw flags field from the I2CP message header
     * @return true if the message opens a new connection
     * @since 0.9.71+
     */
    public static boolean getFreshConnection(int flags) {
        return (flags & FRESH_CONNECTION_MASK) != 0;
    }

    /**
     * <p>Message delivery reliability from raw flags.
     *
     * @param flags the raw flags field from the I2CP message header
     * @return reliability (default DEFAULT)
     */
    public static Reliability getReliability(int flags) {
        switch (flags & RELIABILITY_MASK) {
            case BEST_EFFORT_MASK:
                return Reliability.BEST_EFFORT;

            case GUARANTEED_MASK:
                return Reliability.GUARANTEED;

            default:
            case RELIABILITY_MASK:
                return Reliability.UNDEFINED;

            case 0:
                return Reliability.DEFAULT;
        }
    }

    /** <p>Overrides {@code i2cp.gzip} session option and size threshold for this message only. */
    public enum GzipOption {
        /** <p>Use the session's gzip setting. */
        DEFAULT,
        /** <p>Send without gzip compression. */
        GZIP_OFF,
        /** <p>Send with gzip compression. */
        GZIP_ON
    }

    /**
     * <p>Gzip compression setting.
     * @return non-null, DEFAULT unless {@link #setGzip} was called
     */
    public GzipOption getGzip() {
        return _gzip;
    }

    /**
     * <p>Enable or disable gzip compression.
     * @param yes GZIP_ON if true, GZIP_OFF if false
     */
    public void setGzip(boolean yes) {
        _gzip = yes ? GzipOption.GZIP_ON : GzipOption.GZIP_OFF;
    }
}
