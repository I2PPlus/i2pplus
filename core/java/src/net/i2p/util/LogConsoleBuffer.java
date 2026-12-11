package net.i2p.util;

import net.i2p.I2PAppContext;

import java.util.List;

/**
 * <p>Offer a glimpse into the last few console messages generated.
 * Maintains two buffers, one normal and one critical.
 */
public class LogConsoleBuffer {
    /** <p>Most messages kept for the console. */
    private final int lim;
    /** <p>Messages shown to the user. */
    private final UIMessages _buffer;
    /** <p>Critical messages, kept even when the buffer is full. */
    private final UIMessages _critBuffer;

    /**
     * <p>Uses default limit from {@link LogManager}.
     * As of 0.8.8, limit is not checked at runtime.
     *
     * @param context unused; kept so callers can build this from a context
     *                without consulting LogManager themselves
     */
    public LogConsoleBuffer(I2PAppContext context) {
        this(LogManager.DEFAULT_CONSOLEBUFFERSIZE);
    }

    /**
     * <p>In theory the limit is configurable, but it isn't in the UI,
     * so set it at construction.
     *
     * @param limit max size of each buffer
     * @since 0.8.8
     */
    public LogConsoleBuffer(int limit) {
        lim = Math.max(limit, 4);
        // Add some extra room to minimize the chance of losing a message,
        // since we are doing offer() below.
        _buffer = new UIMessages(lim + 4);
        _critBuffer = new UIMessages(lim + 4);
    }

    /**
     * <p>Add a message to the buffer.
     *
     * @param msg the already-formatted log line, added without escaping
     */
    void add(String msg) {
        _buffer.addMessageNoEscape(msg);
    }

    /**
     * <p>Only adds to the critical buffer, not to both.
     *
     * @param msg the already-formatted log line, added without escaping
     */
    void addCritical(String msg) {
        _critBuffer.addMessageNoEscape(msg);
    }

    /**
     * <p>Retrieve the currently buffered messages, earlier values were generated...
     * earlier.  All values are strings with no formatting (as they are written
     * in the logs).
     *
     * @return the buffered lines, oldest first; empty if nothing is buffered
     */
    public List<String> getMostRecentMessages() {
        return _buffer.getMessageStrings();
    }

    /**
     * <p>Retrieve the currently buffered critical messages, earlier values were generated...
     * earlier.  All values are strings with no formatting (as they are written
     * in the logs).
     *
     * @return the buffered critical lines, oldest first; empty if none are buffered
     */
    public List<String> getMostRecentCriticalMessages() {
        return _critBuffer.getMessageStrings();
    }

    /**
     * <p>Retrieve the currently buffered messages, earlier values were generated...
     * earlier.  All values are strings with no formatting (as they are written
     * in the logs).
     *
     * @return the buffer itself, oldest first, for incremental reads by the UI
     * @since 0.9.46
     */
    public UIMessages getUIMessages() {
        return _buffer;
    }

    /**
     * <p>Retrieve the currently buffered critical messages, earlier values were generated...
     * earlier.  All values are strings with no formatting (as they are written
     * in the logs).
     *
     * @return the critical buffer itself, oldest first, for incremental reads
     * @since 0.9.46
     */
    public UIMessages getCriticalUIMessages() {
        return _critBuffer;
    }

    /**
     * <p>Clear all log entries from the buffer.
     *
     * @since 0.8.8
     */
    public void clear() {
        _buffer.clear();
        _critBuffer.clear();
    }
}
