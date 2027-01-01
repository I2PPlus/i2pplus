package net.i2p.i2ptunnel.irc;

import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;

import net.i2p.data.DataHelper;
import net.i2p.util.Log;

/**
 * <p>One IRC client session's shared bookkeeping: what its two filters carried, and
 * which of them ended the session.
 * <p>An IRC session is two filter threads over one socket, and whichever notices
 * the break first closes that socket, so the other filter always fails
 * afterwards with "Socket closed". Before this, both failures were logged as
 * separate cause-free teardown rows, and the row that named the reason could not
 * be told from its own echo. Only the first {@link #end} writes a row, and that
 * row names the reason, the peer, and how much traffic the session carried.
 *
 * @since 0.9.72+
 */
public class IrcSession {

    /** <p>When the session's socket was opened, in ms. */
    private final long _startedOn;

    /** <p>The IRC server's destination as a truncated base32 tag, null when unknown. */
    private final String _peerTag;

    /** <p>Logger the single teardown row is written to. */
    private final Log _log;

    /** <p>Protocol lines read from the IRC server over this session. */
    private final AtomicLong _linesIn = new AtomicLong();

    /** <p>Protocol lines written to the IRC server over this session. */
    private final AtomicLong _linesOut = new AtomicLong();

    /** <p>Whether the teardown row has been written, so only the first end logs. */
    private final AtomicBoolean _ended = new AtomicBoolean();

    /**
     * <p>Start tracking one session. Public because the IRC client tunnel creates the
     * record and hands it to both filters.
     *
     * @param log the logger the teardown row is written to, never null
     * @param peerTag the IRC server's truncated base32 tag, null when the
     *                session's peer is not known
     */
    public IrcSession(Log log, String peerTag) {
        _log = log;
        _peerTag = peerTag;
        _startedOn = System.currentTimeMillis();
    }

    /** <p>Count one protocol line received from the IRC server. */
    void lineIn() {
        _linesIn.incrementAndGet();
    }

    /** <p>Count one protocol line sent to the IRC server. */
    void lineOut() {
        _linesOut.incrementAndGet();
    }

    /**
     * <p>End the session, writing the one teardown row if this is the first call.
     *
     * @param reason what ended the session, in words, e.g. "IRC server closed
     *               the stream"
     * @param idleMs how long before the end the session last carried a line
     * @return true if this call wrote the row, meaning this caller saw the break
     */
    boolean end(String reason, long idleMs) {
        if (!_ended.compareAndSet(false, true))
            return false;
        if (_log.shouldWarn())
            _log.warn(endLine(reason, _peerTag, System.currentTimeMillis() - _startedOn,
                              _linesIn.get(), _linesOut.get(), idleMs));
        return true;
    }

    /**
     * <p>The single teardown row: the reason after the arrow, then the session's
     * size and quiet period as segments. The segments go on a continuation line
     * because the first line plus all four runs past the house width.
     * <p>The idle figure is what separates a server that hung up on an idle
     * client from a stream that died mid-conversation, and the line counts say
     * whether the session ever carried traffic at all.
     *
     * @param reason what ended the session, in words
     * @param peerTag the IRC server's truncated base32 tag, null when unknown
     * @param durationMs how long the session ran
     * @param linesIn protocol lines received from the server
     * @param linesOut protocol lines sent to the server
     * @param idleMs how long before the end the session last carried a line
     * @return the row, with one continuation line
     * @since 0.9.72+
     */
    static String endLine(String reason, String peerTag, long durationMs,
                          long linesIn, long linesOut, long idleMs) {
        StringBuilder buf = new StringBuilder(128);
        buf.append("[IRC Client] Session ended");
        if (peerTag != null)
            buf.append(" with [").append(peerTag).append(']');
        buf.append(" -> ").append(reason)
           .append("\n* Duration: ").append(DataHelper.formatDuration(durationMs))
           .append(" * Idle: ").append(DataHelper.formatDuration(idleMs))
           .append(" * Lines in: ").append(linesIn)
           .append(" * Lines out: ").append(linesOut);
        return buf.toString();
    }
}
