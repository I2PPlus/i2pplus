package i2p.susi.util;

/**
 * <p>Interface for counting bytes read or skipped.
 *
 * @since 0.9.34
 */
public interface ReadCounter {

    /**
     * <p>The total number of bytes that have been read or skipped.
     * @return the cumulative byte count
     */
    public long getRead();
}
