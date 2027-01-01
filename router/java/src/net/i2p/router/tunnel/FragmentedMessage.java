package net.i2p.router.tunnel;

import net.i2p.I2PAppContext;
import net.i2p.data.ByteArray;
import net.i2p.data.DataHelper;
import net.i2p.data.Hash;
import net.i2p.data.TunnelId;
import net.i2p.util.ByteCache;
import net.i2p.util.Log;
import net.i2p.util.SimpleTimer2;

import java.util.concurrent.atomic.AtomicIntegerFieldUpdater;

/**
 * <p>Gather fragments of I2NPMessages at a tunnel endpoint, making them available
 * for reading when complete.
 * <p>
 * Warning - this is all unsynchronized here - receivers must implement synchronization.
 *
 */
class FragmentedMessage {
    /** <p>The app context. */
    private final I2PAppContext _context;
    /** <p>Logger for the fragmented message. */
    private final Log _log;
    /** <p>Id of the message being reassembled. */
    private final long _messageId;
    /** <p>The router the message goes to. */
    private Hash _toRouter;
    /** <p>The tunnel the message goes through. */
    private TunnelId _toTunnel;
    /** <p>The fragments received so far. */
    private final ByteArray[] _fragments;
    /**
     * <p>True once the final fragment arrived. Set, never cleared, and written
     * only as a plain {@code true} — a read-modify-write here could drop the
     * flag when two pump threads handle fragments of one message at once, and
     * {@link #isComplete()} would then wait for a last fragment that has
     * already been seen.
     */
    private volatile boolean _lastReceived;
    /**
     * <p>Highest fragment number received, -1 before the first. Raised through
     * {@link #HIGH_FRAGMENT_UPDATER}: fragments of one message are handled by
     * whichever message-pump thread picks their job up, so a plain
     * read-modify-write can lose a raise, and the completion scan then stops
     * below a fragment that arrived and hands on a truncated message.
     */
    private volatile int _highFragmentNum;

    /**
     * <p>CAS accessor for {@link #_highFragmentNum}, so a raise from one pump
     * thread cannot clobber another's.
     *
     * @since 0.9.72+
     */
    private static final AtomicIntegerFieldUpdater<FragmentedMessage> HIGH_FRAGMENT_UPDATER =
        AtomicIntegerFieldUpdater.newUpdater(FragmentedMessage.class, "_highFragmentNum");
    /** <p>When the reassembly started. */
    private final long _createdOn;
    /** <p>True once all fragments are in. */
    private volatile boolean _completed;
    /** <p>Lifetime in ms at which the fragments were released, 0 or less while
     * they are still held. */
    private volatile long _releasedAfter;
    /** <p>Timer dropping the incomplete reassembly. */
    private SimpleTimer2.TimedEvent _expireEvent;

    /** <p>Cache supplying the fragment buffers. */
    private static final ByteCache _cache = ByteCache.getInstance(512, TrivialPreprocessor.PREPROCESSED_SIZE);
    /** <p>Most fragments in one message, even 32 is unlikely. */
    private static final int MAX_FRAGMENTS = 64;
    /** <p>Largest fragment, in bytes. */
    private static final int MAX_FRAGMENT_SIZE = 996;

    /**
     * <p>Starts an empty reassembly buffer for one message id.
     *
     * @param ctx the context supplying the clock and log used by this message
     * @param messageId the id that ties the fragments of one message together
     */
    public FragmentedMessage(I2PAppContext ctx, long messageId) {
        _context = ctx;
        _log = ctx.logManager().getLog(FragmentedMessage.class);
        _messageId = messageId;
        _fragments = new ByteArray[MAX_FRAGMENTS];
        _highFragmentNum = -1;
        _releasedAfter = -1;
        _createdOn = ctx.clock().now();
    }

    /**
     * <p>Receive a followup fragment, though one of these may arrive at the endpoint
     * prior to the fragment # 0.
     *
     * @param fragmentNum sequence number within the message (1 - 63)
     * @param payload data for the fragment non-null
     * @param offset index into the payload where the fragment data starts (past headers/etc)
     * @param length how much past the offset should we snag?
     * @param isLast is this the last fragment in the message?
     * @return true if the fragment was stored, false if the number, the length or
     *         the offset range was out of bounds
     */
    public boolean receive(int fragmentNum, byte[] payload, int offset, int length, boolean isLast) {
        if (fragmentNum <= 0 || fragmentNum >= MAX_FRAGMENTS) {
            if (_log.shouldWarn())
                _log.warn("Bad followon fragment # == " + fragmentNum + " for messageId " + _messageId);
            return false;
        }
        if (length <= 0 || length > MAX_FRAGMENT_SIZE) {
            if (_log.shouldWarn())
                _log.warn("Length is impossible (" + length + ") for messageId " + _messageId);
            return false;
        }
        if (offset + length > payload.length) {
            if (_log.shouldWarn())
                _log.warn("Length is impossible -> " + length + '/' + offset + " out of " + payload.length +
                          " bytes (MsgID " + _messageId + ')');
            return false;
        }
        if (_log.shouldDebug())
            _log.debug("Received a fragment -> MsgID: " + _messageId + " * Fragment: " + fragmentNum
                       + "\n* Size: " + length + " bytes * Offset: " + offset + " bytes"
                       + (isLast ? " * Last: true" : ""));
        // we should just use payload[] and use an offset/length on it
        ByteArray ba = _cache.acquire(); //new ByteArray(payload, offset, length); //new byte[length]);
        System.arraycopy(payload, offset, ba.getData(), 0, length);
        ba.setValid(length);
        ba.setOffset(0);
        _fragments[fragmentNum] = ba;
        if (isLast)
            _lastReceived = true;
        raiseHighFragment(fragmentNum);
        return true;
    }

    /**
     * <p>Receive the first fragment (#0) and related metadata.  This may not be the first
     * one to arrive at the endpoint however.
     *
     * @param payload data for the fragment non-null
     * @param offset index into the payload where the fragment data starts (past headers/etc)
     * @param length how much past the offset should we snag?
     * @param isLast is this the last fragment in the message?
     * @param toRouter what router is this destined for (may be null)
     * @param toTunnel what tunnel is this destined for (may be null)
     * @return true if the fragment was stored, false if the length or the offset
     *         range was out of bounds
     */
    public boolean receive(byte[] payload, int offset, int length, boolean isLast, Hash toRouter, TunnelId toTunnel) {
        if (length <= 0 || length > MAX_FRAGMENT_SIZE) {
            if (_log.shouldWarn())
                _log.warn("Invalid length -> " + length + " bytes (MsgID " + _messageId + ')');
            return false;
        }
        if (offset + length > payload.length) {
            if (_log.shouldWarn())
                _log.warn("Invalid length -> " + length + '/' + offset + " out of " + payload.length +
                          " bytes (MsgID " + _messageId + ')');
            return false;
        }
        if (_log.shouldDebug())
            _log.debug("Receiving " + (isLast ? "last ": "") + length + " bytes message (MsgID " + _messageId + ")" +
                       (toRouter != null ? "\n* Target Router: [" + toRouter.toShortBase64() + "]" : "") +
                       " on tunnel: " + toTunnel + " with " + offset + " bytes offset");
        ByteArray ba = _cache.acquire(); // new ByteArray(payload, offset, length); // new byte[length]);
        System.arraycopy(payload, offset, ba.getData(), 0, length);
        ba.setValid(length);
        ba.setOffset(0);
        _fragments[0] = ba;
        if (isLast)
            _lastReceived = true;
        _toRouter = toRouter;
        _toTunnel = toTunnel;
        raiseHighFragment(0);
        return true;
    }

    /**
     * <p>Raise the high-water fragment number, without losing a raise made by
     * another thread while this one read the field. The number only ever grows
     * after the constructor, so a failed CAS means the winner already recorded a
     * fragment at least as high and the retry settles on the next round.
     *
     * @param fragmentNum the fragment number just received, 0 or more
     * @since 0.9.72+
     */
    private void raiseHighFragment(int fragmentNum) {
        int high = _highFragmentNum;
        while (!HIGH_FRAGMENT_UPDATER.compareAndSet(this, high, Math.max(high, fragmentNum))) {
            high = _highFragmentNum;
        }
    }

    /**
     * <p>The unique ID of this fragmented message.
     *
     * @return the message id
     */
    public long getMessageId() { return _messageId; }
    /**
     * <p>The router this message is being sent to.
     *
     * @return the target router
     */
    public Hash getTargetRouter() { return _toRouter; }
    /**
     * <p>The tunnel this message is being sent to.
     *
     * @return the target tunnel
     */
    public TunnelId getTargetTunnel() { return _toTunnel; }

    /**
     * <p>The number of fragments received so far.
     *
     * @return the fragment count
     */
    public int getFragmentCount() {
        return countFragments(_fragments, _highFragmentNum);
    }

    /**
     * <p>Count the non-null fragment slots from 0 through the high-water mark.
     * <p>
     * Slots above {@code highFragmentNum} cannot be non-null: both
     * {@link #receive} overloads raise the mark to at least the index they store
     * into, and the mark is never lowered, so scanning past it cannot add to the
     * count. Bounding the scan therefore costs nothing in accuracy while
     * skipping the unused tail of the array, and it makes this accessor agree
     * with {@link #isComplete}, {@link #getCompleteSize},
     * {@link #writeComplete} and {@link #releaseFragments}, all of which already
     * stop at the mark.
     * <p>
     * Static and driven by its parameters so the scan can be exercised without
     * an I2PAppContext. The high-water mark is passed in rather than read in the
     * loop condition: it is only ever increased, and passing it as an argument
     * reads the volatile field exactly once instead of on every iteration.
     *
     * @param fragments fragment slots, indexed by fragment number; not null
     * @param highFragmentNum highest fragment number received, or -1 if none received
     * @return the number of non-null slots in 0..highFragmentNum, zero if none received
     * @throws NullPointerException if {@code fragments} is null and the range to scan is non-empty
     * @since 0.9.71+
     */
    static int countFragments(ByteArray[] fragments, int highFragmentNum) {
        int found = 0;
        for (int i = 0; i <= highFragmentNum; i++)
            if (fragments[i] != null)
                found++;
        return found;
    }

    /**
     * <p>Used in the fragment handler so we can cancel the expire event on success.
     *
     * @return the scheduled expiry event, or null if none has been set
     */
    public SimpleTimer2.TimedEvent getExpireEvent() { return _expireEvent; }

    /**
     * <p>The expire event to cancel when this message completes.
     *
     * @param evt the timer event to cancel on completion
     */
    public void setExpireEvent(SimpleTimer2.TimedEvent evt) { _expireEvent = evt; }

    /**
     * <p>Have we received all of the fragments?
     *
     * @return true if the last fragment has been seen and no slot up to the
     *         high-water mark is still empty
     */
    public boolean isComplete() {
        if (!_lastReceived)
            return false;
        for (int i = 0; i <= _highFragmentNum; i++)
            if (_fragments[i] == null)
                return false;
        return true;
    }
    /**
     * <p>The size of the complete message, in bytes.
     *
     * @return the complete size
     */
    public int getCompleteSize() {
        if (!_lastReceived)
            throw new IllegalStateException("don't get the completed size when we're not complete!");
        if (_releasedAfter > 0) {
            RuntimeException e = new RuntimeException("use after free in FragmentedMessage");
            _log.error("Reading completed size of a released FragmentedMessage", e);
            throw e;
        }
        int size = 0;
        for (int i = 0; i <= _highFragmentNum; i++) {
            ByteArray ba = _fragments[i];
            // NPE seen here, root cause unknown
            if (ba == null)
                throw new IllegalStateException("don't get the completed size when we're not complete! - null fragment i=" + i + " of " + _highFragmentNum);
            size += ba.getValid();
        }
        return size;
    }

    /**
     * <p>How long has this fragmented message been alive?
     *
     * @return the milliseconds elapsed since construction
     */
    public long getLifetime() { return _context.clock().now() - _createdOn; }
    /**
     * <p>Whether this message has been released after completion.
     *
     * @return true once every fragment has been written out to the caller's buffer, after
     *         which this message must not be read again
     */
    public boolean getReleased() { return _completed; }

    /**
     * <p>Writes the reassembled message to the buffer.
     *
     * @param target the buffer to write into
     * @param offset where to start writing
     */
    private void writeComplete(byte[] target, int offset) {
        if (_releasedAfter > 0) {
            RuntimeException e = new RuntimeException("use after free in FragmentedMessage");
            _log.error("Writing out a released FragmentedMessage", e);
            throw e;
        }
        for (int i = 0; i <= _highFragmentNum; i++) {
            ByteArray ba = _fragments[i];
            if (ba == null)
                throw new IllegalStateException("null fragment i=" + i + " of " + _highFragmentNum);
            System.arraycopy(ba.getData(), ba.getOffset(), target, offset, ba.getValid());
            offset += ba.getValid();
        }
        _completed = true;
    }

    /**
     * <p>The complete reassembled message data, freeing the fragments.
     *
     * @return the concatenated fragment data, or null if the fragments have
     *         already been released
     */
    public byte[] toByteArray() {
        synchronized (this) {
            if (_releasedAfter > 0) return null;
            byte[] rv = new byte[getCompleteSize()];
            writeComplete(rv, 0);
            releaseFragments();
            return rv;
        }
    }

    /**
     * <p>The lifetime at which the fragments were released, in ms since the
     * reassembly began, or a value below one while they are still held.
     *
     * @return the released after
     */
    public synchronized long getReleasedAfter() { return _releasedAfter; }
    /**
     * <p>Releases the fragments, marking the message as failed. The expiry timer
     * watching this message is disarmed first and its handle dropped, so it
     * cannot fire afterwards and release the same cache buffers a second time;
     * a later fragment for this id then arms a fresh timer instead of cancelling
     * one that has already done its work.
     */
    public void failed() {
        synchronized (this) {
            if (_expireEvent != null) {
                _expireEvent.cancel();
                _expireEvent = null;
            }
            releaseFragments();
        }
    }

    /**
     * <p>Called as one of the endpoints for the tunnel cache pipeline (see TunnelDataMessage).
     *
     */
    private void releaseFragments() {
        if (_releasedAfter > 0) {
            RuntimeException e = new RuntimeException("double free in FragmentedMessage");
            _log.error("Releasing fragments of an already released FragmentedMessage", e);
            throw e;
        }
        // A message released in the same millisecond it was created has a zero
        // lifetime, and every guard below reads a positive value as "released",
        // so floor it: a zero here would leave the buffers readable after they
        // have gone back to the cache.
        _releasedAfter = Math.max(1, getLifetime());
        for (int i = 0; i <= _highFragmentNum; i++) {
            ByteArray ba = _fragments[i];
            if ( (ba != null) && (ba.getData().length == TrivialPreprocessor.PREPROCESSED_SIZE) ) {
                _cache.release(ba);
                _fragments[i] = null;
            }
        }
    }

    /**
     * <p>The message id as a log segment, for a caller that puts it beside the
     * finding: {@code -> Dropping it * MsgID: 12345}. Unbracketed: brackets are
     * the one form the console log viewer parses as a hash, and a message id is
     * not one. The id is the handle every related log line is grepped by, so it
     * stays on the same line as the event, not on a continuation of its own.
     *
     * @return the segment, with its leading separator, never null
     * @since 0.9.72+
     */
    String idString() {
        return " * " + idSegment();
    }

    /**
     * <p>The same message id as a bare segment, {@code MsgID: 12345}, for a caller that
     * lays its row out with {@link net.i2p.util.Log#packRow} - the packer writes the
     * separators itself, and a segment that arrives carrying one is written twice.
     *
     * @return the segment with no leading separator, never null
     * @since 0.9.72+
     */
    String idSegment() {
        return "MsgID: " + _messageId;
    }

    /**
     * <p>Who the message was addressed to, for a caller that wants it on its own
     * line: the target router, and the tunnel it arrived on.
     * <p>The router hash keeps its brackets because it is the one value here the
     * log linkifier resolves; the tunnel id does not, because it is not a hash.
     *
     * @return the target, e.g. {@code Target: [AbC123] * Tunnel: 12345}, or null
     *         if no target was recorded
     * @since 0.9.72+
     */
    String targetString() {
        if (_toRouter == null) {return null;}
        StringBuilder buf = new StringBuilder(40);
        buf.append("Target: [").append(_toRouter.toShortBase64()).append(']');
        if (_toTunnel != null) {
            buf.append(" * Tunnel: ").append(_toTunnel.getTunnelId());
        }
        return buf.toString();
    }

    /**
     * <p>The reassembly state: which fragments are held, how the message stands, and
     * how long it has been open.
     * <p>Read the fragment tally as the state at the moment of the call, not the
     * state the message was received in: {@link #toByteArray()} releases the
     * fragments it has assembled, so a caller that logs after consuming the
     * payload sees the slots empty. That is why the sites that drop a completed
     * message log this only at debug, and lead with the reason at warn.
     *
     * @return the state, as one {@code * }-separated line, with the target on a
     *         continuation line
     * @since 0.9.72+
     */
    String detailString() {
        StringBuilder buf = new StringBuilder(128);
        for (int i = 0; i <= _highFragmentNum; i++) {
            ByteArray ba = _fragments[i];
            if (ba != null) {
                buf.append("Fragment ").append(i).append(": ").append(ba.getValid()).append(" bytes * ");
            } else {
                buf.append("Fragment ").append(i).append(": missing * ");
            }
        }
        buf.append("Highest received: ").append(_highFragmentNum);
        buf.append(" * Last received: ").append(_lastReceived);
        buf.append(" * Lifetime: ").append(DataHelper.formatDuration(_context.clock().now() - _createdOn));
        String target = targetString();
        if (target != null) {
            buf.append("\n* ").append(target);
        }
        if (_completed) {buf.append(" * Completed");}
        if (_releasedAfter > 0) {
            buf.append(" * Released after ").append(DataHelper.formatDuration(_releasedAfter));
        }
        return buf.toString();
    }

    /**
     * <p>Debug description of the message ID and the received fragments, the ID on
     * its own line.
     */
    @Override
    public String toString() {
        return "MsgID: " + _messageId + "\n* " + detailString();
    }
}
