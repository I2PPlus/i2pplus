package net.i2p.router.tunnel;

import java.util.List;
import net.i2p.router.RouterContext;
import net.i2p.stat.StatManager;
import net.i2p.util.Log;
import net.i2p.util.SystemVersion;

/**
 * <p>Batching preprocessor that will briefly delay the sending of a message if it
 * doesn't fill up a full tunnel message, in which case it queues up an additional
 * flush task.  This is a very simple threshold algorithm - as soon as there is
 * enough data for a full tunnel message, it is sent. If after the delay there still
 * isn't enough data, what is available is sent and padded.
 * <p>
 * As explained in the tunnel document, the preprocessor has a lot of potential
 * flexibility in delay, padding, or even reordering. We keep things relatively
 * simple for now.
 * <p>
 * However much of the efficiency results from the clients selecting the correct MTU
 * in the streaming lib such that the maximum-size streaming lib message fits in an
 * integral number of tunnel messages.
 * See ConnectionOptions in the streaming lib for details.
 * <p>
 * Aside from obvious goals of minimizing delay and padding, we also want to minimize
 * the number of tunnel messages a message occupies, to minimize the impact of a router
 * dropping a tunnel message. So there is some benefit in starting a message in a new
 * tunnel message, especially if it will fit perfectly if we do that (a 964 or 1956 byte
 * message, for example).
 * <p>
 * An idea for the future...
 * <p>
 * If we are in the middle of a tunnel msg and starting a new i2np msg, and this one won't
 * fit, let's look to see if we have something that would fit instead by reordering:
 * if (allocated &gt; 0 &amp;&amp; msg.getFragment == 0) {
 * for (j = i+1, j &lt; pending.size(); j++) {
 * if it will fit and it is fragment 0 {
 * msg = pending.remove(j)
 * pending.add(0, msg)
 * }
 * }
 * }.
 */
class BatchedPreprocessor extends TrivialPreprocessor {
    /** <p>When the first unsent message was queued, 0 if none. */
    private long _pendingSince;
    /** <p>How long the current batch may still wait, in ms. */
    private long _pendingDelay;
    /** <p>Name shown in the logs for this preprocessor. */
    private final String _name;

    /**
     * <p>Fragment number of each flushed message, accumulated over the flush and
     * reported as one mean sample.  Both stats here were sampled per
     * fragment, which is two stat lookups and two monitors per rate period
     * for every fragment leaving the gateway. Both are means, so one sample
     * per flush reports the same quantity.
     * @since 0.9.71+
     */
    private final RateStatMeanBatch _fragmentationBatch = new RateStatMeanBatch();
    /** <p>Gateway lifetime of each flushed message, weight = its byte length. */
    private final RateStatMeanBatch _writeDelayBatch = new RateStatMeanBatch();

    /** <p>Switch for the verbose batching logs. */
    private static final boolean DEBUG = false;

    /** <p>Minimum delay even under full pressure (ms) -- avoids busy-wait retry storms. */
    static final long MIN_FLUSH_DELAY = 2L;

    /** <p>Send batches built in one preprocess pass, recorded only when there was more than one. */
    static final String STAT_BATCH_COUNT = "tunnel.batchCount";
    /** <p>Messages still queued because a preprocess pass chose not to flush. */
    static final String STAT_BATCH_DELAY = "tunnel.batchDelay";
    /** <p>Time left before the delayed flush is due. */
    static final String STAT_BATCH_DELAY_AMOUNT = "tunnel.batchDelayAmount";
    /** <p>Messages flushed after waiting, with the time waited as the event duration. */
    static final String STAT_BATCH_DELAY_SENT = "tunnel.batchDelaySent";
    /** <p>Messages left queued behind a flush, with the flushed count as the event duration. */
    static final String STAT_BATCH_FLUSH_REMAINING = "tunnel.batchFlushRemaining";
    /** <p>Tunnel messages sent filled within the batching window. */
    static final String STAT_BATCH_FULL = "tunnel.batchFullFragments";
    /** <p>Messages carried together in one multi-message batch. */
    static final String STAT_BATCH_MULTIPLE = "tunnel.batchMultipleCount";
    /** <p>Flush delay chosen for the messages then queued. */
    static final String STAT_BATCH_PENDING_DELAY = "tunnel.batchPendingDelay";
    /** <p>Buffer and queue pressure the flush delay is scaled by. */
    static final String STAT_BATCH_PRESSURE = "tunnel.batchPressure";
    /** <p>Bytes of the tunnel message left unused when a short flush was padded out. */
    static final String STAT_BATCH_SMALL = "tunnel.batchSmallFragments";

    /**
     * <p>Register the batching counters this class writes, so
     * {@code addRateData()} records real rates instead of discarding the write.
     * <p>
     * {@link net.i2p.stat.StatManager#addRateData(String, long)} looks the name
     * up and drops the write when no such stat was created, so a counter written
     * without its registration reports nothing while looking like a working one.
     * All ten here were in that state: the constructor's comment claimed the
     * registrations had moved to TunnelDispatcher, and TunnelDispatcher had never
     * created any of them, so the batching path - how long messages wait, how
     * full the messages come out, how much is spent on padding - was entirely
     * unmeasured on a live router. The names are constants shared by the write
     * sites and the registration so the two cannot drift apart again.
     * <p>
     * They are declared as required, not plain: {@code createRateStat()} is a
     * no-op unless <code>stat.full</code> is set, and its default is false, so a
     * plain declaration would leave the batching path dark on a stock router for
     * the second time.
     * <p>
     * Units: the delay counters are ms, pressure is a percent, padding is bytes,
     * and the rest count messages or batches. The two counters carrying an event
     * duration ({@code batchDelaySent}, {@code batchFlushRemaining}) hold message
     * counts as the value and ms or message counts as the duration, so their
     * averages are per-message, not per-event.
     *
     * @param stats the context's stat manager, never null
     * @param periods the rate periods to record on, never null
     * @since 0.9.72+
     */
    static void registerStats(StatManager stats, long[] periods) {
        stats.createRequiredRateStat(STAT_BATCH_COUNT,
                             "Send batches built in one preprocess pass (batches)",
                             "Tunnels", periods);
        stats.createRequiredRateStat(STAT_BATCH_DELAY,
                             "Messages left queued when a preprocess pass did not flush (messages)",
                             "Tunnels", periods);
        stats.createRequiredRateStat(STAT_BATCH_DELAY_AMOUNT,
                             "Time left before a delayed flush is due (ms)",
                             "Tunnels", periods);
        stats.createRequiredRateStat(STAT_BATCH_DELAY_SENT,
                             "Messages flushed after waiting, event duration is the time waited (messages)",
                             "Tunnels", periods);
        stats.createRequiredRateStat(STAT_BATCH_FLUSH_REMAINING,
                             "Messages still queued after a flush, event duration is the messages flushed (messages)",
                             "Tunnels", periods);
        stats.createRequiredRateStat(STAT_BATCH_FULL,
                             "Tunnel messages filled within the batching window (messages)",
                             "Tunnels", periods);
        stats.createRequiredRateStat(STAT_BATCH_MULTIPLE,
                             "Messages carried in one multi-message batch (messages)",
                             "Tunnels", periods);
        stats.createRequiredRateStat(STAT_BATCH_PENDING_DELAY,
                             "Flush delay chosen for the queued messages (ms)",
                             "Tunnels", periods);
        stats.createRequiredRateStat(STAT_BATCH_PRESSURE,
                             "Buffer and queue pressure driving the flush delay (percent)",
                             "Tunnels", periods);
        stats.createRequiredRateStat(STAT_BATCH_SMALL,
                             "Bytes of the tunnel message left unused by padding (bytes)",
                             "Tunnels", periods);
    }

    /**
     * <p>Create a new preprocessor for batched tunnel messages.
     *
     * @param ctx the router context
     * @param name the preprocessor name
     */
    public BatchedPreprocessor(RouterContext ctx, String name) {
        super(ctx);
        _name = name;
        // Stats are registered once per router by TunnelDispatcher.initializeStats(),
        // which calls registerStats() - one instance of this class per tunnel role.
    }

    /** <p>Full preprocessed message size in bytes (1003). */
    private static final int FULL_SIZE = PREPROCESSED_SIZE
                                         - IV_SIZE
                                         - 1  // 0x00 ending the padding
                                         - 4; // 4 byte checksum

    /** <p>Not final or private so the test code can adjust. */
    static long DEFAULT_DELAY = SystemVersion.isSlow() ? 100 : 20;
    /**
     * <p>Wait up to this long before sending (flushing) a small tunnel message
     * Warning - overridden in {@link BatchedRouterPreprocessor}.
     *
     * @return the send delay in ms
     */
    protected long getSendDelay() { return DEFAULT_DELAY; }

    /**
     * <p>If we have this many messages queued that are too small, flush them anyway
     * Even small messages take up about 200 bytes or so.
     */
    private static final int FORCE_BATCH_FLUSH = 5;

    /**
     * <p>If we have this much allocated, flush anyway.
     * Tune this to trade off padding vs. fragmentation.
     * The lower the value, the more we are willing to send off
     * a tunnel msg that isn't full so the next message can start
     * in a new tunnel msg to minimize fragmentation.
     * <p>
     * This should be at most FULL_SIZE - (39 + a few), since
     * you want to at least fit in the instructions and a few bytes.
     */
    private static final int FULL_ENOUGH_SIZE = (FULL_SIZE * 80) / 100;

    /** <p>How long to wait before flushing a queued message. */
    @Override
    public long getDelayAmount() { return getDelayAmount(true); }
    /**
     * <p>Chooses how long the current batch may wait.
     *
     * @param shouldStat true to record the delay in the statistics
     * @return the remaining delay, in ms
     */
    private long getDelayAmount(boolean shouldStat) {
        long rv;
        if (_pendingSince > 0 && _pendingDelay > 0) {
            rv = _pendingSince + _pendingDelay - _context.clock().now();
            if (rv > _pendingDelay)
                rv = _pendingDelay;
        } else {
            rv = getSendDelay();
        }
        if (shouldStat)
            _context.statManager().addRateData(STAT_BATCH_DELAY_AMOUNT, Math.max(0, rv));
        return rv;
    }

    /**
     * <p>Scale the flush delay inversely with buffer pressure so that
     * near-full buffers flush almost immediately (low latency) while
     * near-empty buffers wait longer (better aggregation).
     * <p>
     * Pressure is the max of buffer fullness (allocated/FULL_SIZE)
     * and queue pressure (pending.size/FORCE_BATCH_FLUSH), bounded [0,1].
     * <p>
     * delay = MIN_FLUSH_DELAY + ({@link #getSendDelay()} - MIN_FLUSH_DELAY) * (1 - pressure).
     *
     * @param allocated bytes allocated in the current tunnel message
     * @param pendingSize number of messages waiting to be batched
     * @return the flush delay in ms, from MIN_FLUSH_DELAY up to the configured
     *         send delay, lower the higher the buffer pressure
     */
    private long computePendingDelay(long allocated, int pendingSize) {
        int fullnessPct = (int) (allocated * 100L / FULL_SIZE);
        int queuePct = pendingSize * 100 / FORCE_BATCH_FLUSH;
        int pressure = Math.min(100, Math.max(fullnessPct, queuePct));
        _context.statManager().addRateData(STAT_BATCH_PRESSURE, pressure);
        long maxDelay = getSendDelay();
        long delay = MIN_FLUSH_DELAY + (maxDelay - MIN_FLUSH_DELAY) * (100L - pressure) / 100;
        if (delay < MIN_FLUSH_DELAY)
            delay = MIN_FLUSH_DELAY;
        if (delay > maxDelay)
            delay = maxDelay;
        _context.statManager().addRateData(STAT_BATCH_PENDING_DELAY, delay);
        return delay;
    }

    /* See TunnelGateway.QueuePreprocessor for Javadoc */
    @Override
    public boolean preprocessQueue(List<PendingGatewayMessage> pending, TunnelGateway.Sender sender, TunnelGateway.Receiver rec) {
        // The flush has four exit points in the body below, so it is wrapped
        // rather than repeated: the batches are per-flush accumulators, and
        // anything left pending would be carried into the next flush and skew
        // that one.
        try {
            return preprocessAndSend(pending, sender, rec);
        } finally {
            _fragmentationBatch.flush(_context, "tunnel.batchFragmentation");
            _writeDelayBatch.flushWithEventDuration(_context, "tunnel.writeDelay");
        }
    }

    /**
     * <p>Body of {@link #preprocessQueue(List, TunnelGateway.Sender, TunnelGateway.Receiver)},
     * split out so the per-flush stat batches are flushed on every return path.
     *
     * @param pending the list of pending messages
     * @param sender the gateway callback that encrypts and forwards the preprocessed data
     * @param rec the receiver for preprocessed data
     * @return true if messages remain queued for a later flush
     */
    private boolean preprocessAndSend(List<PendingGatewayMessage> pending, TunnelGateway.Sender sender, TunnelGateway.Receiver rec) {
        // An empty queue is the normal state of a gateway pass and there is
        // nothing to report about it.
        if (_log.shouldDebug() && !pending.isEmpty())
            display(0, pending, "Starting the batching preprocessor");
        StringBuilder timingBuf;
        long start;
        if (_log.shouldDebug()) {
            _log.debug("Preprocessing queue with " + pending.size() + " messages to send");
            timingBuf = new StringBuilder(128);
            timingBuf.append("Preprocessing queue with ").append(pending.size()).append(" messages to send");
            start = System.currentTimeMillis();
        } else {
            timingBuf = null;
            start = 0;
        }

        int batchCount = 0;
        int beforeLooping = pending.size();

        while (!pending.isEmpty()) {
            int allocated = 0;
            long beforePendingLoop;
            if (timingBuf != null)
                beforePendingLoop = System.currentTimeMillis();
            else
                beforePendingLoop = 0;

            for (int i = 0; i < pending.size(); i++) {
                long pendingStart;
                if (timingBuf != null)
                    pendingStart = System.currentTimeMillis();
                else
                    pendingStart = 0;
                PendingGatewayMessage msg = pending.get(i);
                int instructionsSize = getInstructionsSize(msg);
                instructionsSize += getInstructionAugmentationSize(msg, allocated, instructionsSize);
                int curWanted = msg.getData().length - msg.getOffset() + instructionsSize;
                if (_log.shouldDebug())
                    _log.debug("Pending " + i + '/' + pending.size() + " messages -> Building the batch" +
                               " (MsgID " + msg.getMessageId() + ')' +
                               "\n* Wanted: " + curWanted + " * Instruction size: " + instructionsSize +
                               " * Allocated: " + allocated);
                allocated += curWanted;
                if (allocated >= FULL_SIZE) {
                    if (allocated - curWanted + instructionsSize >= FULL_SIZE) {
                        // the instructions alone exceed the size, so we won't get any
                        // of the message into it.  don't include it
                        i--;
                        msg = pending.get(i);
                        allocated -= curWanted;
                        if (_log.shouldDebug())
                            _log.debug("Pushback of " + curWanted + " (message " + (i+1) + " in " + pending + ")");
                    }
                    if (_pendingSince > 0) {
                        long waited = _context.clock().now() - _pendingSince;
                        _context.statManager().addRateData(STAT_BATCH_DELAY_SENT, pending.size(), waited);
                    }

                    // Send the message
                    long beforeSend;
                    if (timingBuf != null)
                        beforeSend = System.currentTimeMillis();
                    else
                        beforeSend = 0;
                    _pendingSince = 0;
                    send(pending, 0, i, sender, rec);
                    _context.statManager().addRateData(STAT_BATCH_FULL, 1);
                    long afterSend;
                    if (timingBuf != null)
                        afterSend = System.currentTimeMillis();
                    else
                        afterSend = 0;
                    if (_log.shouldDebug())
                        display(allocated, pending, "Flushed a full batch * Fragments: " + (i + 1));

                    // Remove what we sent from the pending queue. The list is
                    // the gateway's ArrayList, so remove(0) moves every entry
                    // behind it - one call per fragment made the flush quadratic
                    // in its own depth. Take the whole prefix in one shift.
                    for (int j = 0; j < i; j++) {
                        PendingGatewayMessage cur = pending.get(j);
                        if (cur.getOffset() < cur.getData().length)
                            throw new IllegalArgumentException("i=" + i + " j=" + j + " off=" + cur.getOffset()
                                                               + " len=" + cur.getData().length + " alloc=" + allocated);
                        if (timingBuf != null)
                            timingBuf.append(" sent ").append(cur);
                        if (DEBUG)
                            notePreprocessing(cur.getMessageId(), cur.getFragmentNumber(), cur.getData().length, cur.getMessageIds(), "flushed allocated");
                        _fragmentationBatch.add(cur.getFragmentNumber() + 1);
                        _writeDelayBatch.add(cur.getLifetime(), cur.getData().length);
                    }
                    int flushed = i;
                    if (msg.getOffset() >= msg.getData().length) {
                        // ok, this last message fit perfectly, remove it too
                        PendingGatewayMessage cur = pending.get(i);
                        if (timingBuf != null)
                            timingBuf.append(" sent perfect fit ").append(cur).append(".");
                        if (DEBUG)
                            notePreprocessing(cur.getMessageId(), cur.getFragmentNumber(), msg.getData().length, msg.getMessageIds(), "flushed tail, remaining: " + pending);
                        _fragmentationBatch.add(cur.getFragmentNumber() + 1);
                        _writeDelayBatch.add(cur.getLifetime(), cur.getData().length);
                        flushed++;
                    }
                    pending.subList(0, flushed).clear();
                    if (i > 0)
                        _context.statManager().addRateData(STAT_BATCH_MULTIPLE, (long) i+1);
                    allocated = 0;
                    batchCount++;
                    if (timingBuf != null) {
                        long pendingEnd = System.currentTimeMillis();
                        timingBuf.append("\n* After sending ").append(i+1).append("/").append(pending.size())
                                         .append(" in ").append(afterSend-beforeSend)
                                         .append("; After: ").append(beforeSend-pendingStart)
                                         .append("; Since: ").append(beforeSend-beforePendingLoop)
                                         .append("/").append(beforeSend-start)
                                         .append(" Pending current: ").append(pendingEnd-pendingStart);
                    }
                    break;
                }  // if >= full size
                if (timingBuf != null)
                    timingBuf.append("\n* After pending loop: ").append(System.currentTimeMillis()-beforePendingLoop);
            }  // for

            if (_log.shouldDebug())
                display(allocated, pending, "Finished a pass over the queue * Cleared: " +
                                            (beforeLooping - pending.size()) + " messages");
            long afterDisplayed;
            if (timingBuf != null)
                afterDisplayed = System.currentTimeMillis();
            else
                afterDisplayed = 0;
            if (allocated > 0) {
                // After going through the entire pending list, we have only a partial message.
                // We might flush it or might not, but we are returning either way.

                if ( (pending.size() > FORCE_BATCH_FLUSH) ||                    // enough msgs - or
                     ( (_pendingSince > 0) && (getDelayAmount() <= 0) ) ||      // time to flush - or
                     (allocated >= FULL_ENOUGH_SIZE)) {                         // full enough
                     //(pending.get(0).getFragmentNumber() > 0)) {                // don't delay anybody's last fragment,
                     //                                                           // which would be the first fragment in the message

                    // not even a full message, but we want to flush it anyway

                    if (pending.size() > 1)
                        _context.statManager().addRateData(STAT_BATCH_MULTIPLE, pending.size());
                    _context.statManager().addRateData(STAT_BATCH_DELAY_SENT, pending.size(), 0);

                    send(pending, 0, pending.size()-1, sender, rec);
                    _context.statManager().addRateData(STAT_BATCH_SMALL, (long) FULL_SIZE - allocated);

                    // Remove everything in the outgoing message from the pending
                    // queue - the same one bulk shift, taken only as far as the
                    // messages this flush consumed in full
                    int beforeSize = pending.size();
                    int flushed = 0;
                    while (flushed < beforeSize) {
                        PendingGatewayMessage cur = pending.get(flushed);
                        if (cur.getOffset() < cur.getData().length)
                            break;
                        if (DEBUG)
                            notePreprocessing(cur.getMessageId(), cur.getFragmentNumber(), cur.getData().length, cur.getMessageIds(), "flushed remaining");
                        _fragmentationBatch.add(cur.getFragmentNumber() + 1);
                        _writeDelayBatch.add(cur.getLifetime(), cur.getData().length);
                        flushed++;
                    }
                    pending.subList(0, flushed).clear();

                    if (!pending.isEmpty()) {
                        // rare — compute delay from buffer state before the flush
                        // as a proxy for current traffic pressure
                        _pendingSince = _context.clock().now();
                        _pendingDelay = computePendingDelay(allocated, pending.size());
                        _context.statManager().addRateData(STAT_BATCH_FLUSH_REMAINING, pending.size(), beforeSize);
                        if (_log.shouldDebug())
                            display(allocated, pending, "Flushed the buffer with messages left * Remaining: " +
                                                        pending.size());

                        if (timingBuf != null) {
                            long now = System.currentTimeMillis();
                            timingBuf.append("\n* Flushed messages in buffer, some remain (displayed to now: ").append(now - afterDisplayed).append(")");
                            timingBuf.append(" Total time: ").append(now - start);
                            if (_log.shouldDebug())
                                _log.debug(timingBuf.toString());
                        }
                        return true;
                    } else {
                        long delayAmount = 0;
                        if (_pendingSince > 0) {
                            delayAmount = _context.clock().now() - _pendingSince;
                            _pendingSince = 0;
                        }
                        if (batchCount > 1)
                            _context.statManager().addRateData(STAT_BATCH_COUNT, batchCount);
                        if (_log.shouldDebug())
                            display(allocated, pending, "Flushed the buffer after waiting * Messages: " +
                                                        beforeSize + " * Waited: " + delayAmount + "ms");

                        if (timingBuf != null) {
                            long now = System.currentTimeMillis();
                            timingBuf.append("\n* Flushed all messages in buffer, none remain (displayed to now: ").append(now - afterDisplayed).append(")");
                            timingBuf.append(" Total time: ").append(now - start);
                            if (_log.shouldDebug())
                                _log.debug(timingBuf.toString());
                        }
                        return false;
                    }
                    // won't get here, we returned
                } else {
                    // We didn't flush. Note that the messages remain on the pending list.
                    _context.statManager().addRateData(STAT_BATCH_DELAY, pending.size());
                    if (_pendingSince <= 0) {
                        _pendingSince = _context.clock().now();
                        _pendingDelay = computePendingDelay(allocated, pending.size());
                    }
                    if (batchCount > 1)
                        _context.statManager().addRateData(STAT_BATCH_COUNT, batchCount);
                    // not yet time to send the delayed flush
                    if (_log.shouldDebug())
                        display(allocated, pending, "Holding the pending messages until the flush timer");

                    if (timingBuf != null) {
                        long now = System.currentTimeMillis();
                        timingBuf.append(" Not flushing (displayed to now: ").append(now - afterDisplayed).append(")");
                        timingBuf.append(" Total time: ").append(now - start).append("ms");
                        if (_log.shouldDebug())
                            _log.debug(timingBuf.toString());
                    }
                    return true;
                }
                // won't get here, we returned
            } else {
                // ok, we sent some, but haven't gone back for another
                // pass yet.  keep looping

                if (timingBuf != null)
                    timingBuf.append("; Continuing to loop...");
            }  // if allocated
        }  // while

        if (_log.shouldDebug())
            _log.debug("Sent everything on the list (pending: " + pending.size() + ")");

        if (timingBuf != null)
            timingBuf.append("; Total time: ").append(System.currentTimeMillis()-start).append("ms");

        if (timingBuf != null)
            if (_log.shouldDebug()) {
                _log.debug(timingBuf.toString());
            }
        // sent everything from the pending list, no need to delayed flush
        return false;
    }

    /**
     * <p>Logs one pass through the send queue. Every caller reports what the pass
     * just did to a queue that is normally either empty or normally full, so
     * the whole trace is debug: the counts worth reading without the source
     * open are already in {@code tunnel.batchFull}, {@code tunnel.batchMultiple},
     * {@code tunnel.batchDelaySent}, {@code tunnel.batchSmall} and
     * {@code tunnel.batchFlushRemaining}.
     * <p>
     * The line is {@code hop -> event} with the measurements on the house
     * separator, then one segment per queued message.
     *
     * @param allocated bytes already allocated to the batch
     * @param pending the messages still queued
     * @param event what the pass just did, in the house event form
     */
    private void display(long allocated, List<PendingGatewayMessage> pending, String event) {
        if (_log.shouldDebug()) {
            _log.debug(statusLine(_name, event, allocated, pending.size(),
                                  _pendingSince > 0 ? getDelayAmount(false) : -1) +
                       pendingDump(pending));
        }
    }

    /**
     * <p>One queue-state line: the hop, an arrow, what the pass did, then the
     * measurements. Split out and package-visible so the presentation is
     * testable without a gateway running.
     *
     * @param name the hop this preprocessor serves
     * @param event what the pass just did, in the house event form
     * @param allocated bytes already allocated to the batch
     * @param pendingCount messages still queued
     * @param delayMs ms until the queued batch is flushed regardless of size,
     *                negative for no flush pending
     * @return the line to log
     * @since 0.9.72+
     */
    static String statusLine(String name, String event, long allocated, int pendingCount, long delayMs) {
        StringBuilder buf = new StringBuilder(128);
        buf.append(name).append(" -> ").append(event);
        buf.append("\n* Allocated: ").append(allocated).append(" bytes");
        buf.append(" * Pending messages: ").append(pendingCount);
        if (delayMs >= 0) {
            buf.append(" * Flush in: ").append(delayMs).append("ms");
        }
        return buf.toString();
    }

    /**
     * <p>The queued messages, one house segment each, so a reader can see how much
     * of each message the batch took and how long it has been waiting. The
     * bracketed {@code [0] - 0 / 1400 / 1234} form it replaces named nothing.
     *
     * @param pending the messages still queued
     * @return the segments to append, empty if nothing is queued
     * @since 0.9.72+
     */
    static String pendingDump(List<PendingGatewayMessage> pending) {
        StringBuilder buf = new StringBuilder(pending.size() * 48);
        for (int i = 0; i < pending.size(); i++) {
            PendingGatewayMessage curPending = pending.get(i);
            buf.append(" * Message ").append(i).append(": sent ").append(curPending.getOffset())
               .append(" of ").append(curPending.getData().length)
               .append(" bytes, waiting ").append(curPending.getLifetime()).append("ms");
        }
        return buf.toString();
    }

    /**
     * <p>A batch that came back with nothing written to it. The range is dropped -
     * the caller removes it from the pending list after send() returns - so the
     * line says that, then names the range and the messages it lost. The old
     * line opened with "uh?" and named nothing.
     *
     * @param startAt first pending entry the batch was built from
     * @param sendThrough last pending entry the batch was built from
     * @param written bytes writeFragments() reported
     * @param pending the entries the batch covered
     * @return the line to log
     * @since 0.9.72+
     */
    static String emptyBatchLine(int startAt, int sendThrough, int written,
                                 List<PendingGatewayMessage> pending) {
        return "Batching wrote no fragments -> Dropping the batch" +
               "\n* Range: " + startAt + " through " + sendThrough +
               " * Bytes written: " + written +
               pendingDump(pending);
    }

    /**
     * <p>Preprocess the messages from the pending list, grouping items startAt
     * through sendThrough (though only part of the last one may be fully
     * sent), delivering them through the sender/receiver.
     *
     * @param pending the list of pending messages
     * @param startAt first index in pending to send (inclusive)
     * @param sendThrough last index in pending to send (inclusive)
     * @param sender the gateway callback that encrypts and forwards the preprocessed data
     * @param rec the receiver for preprocessed data
     */
    protected void send(List<PendingGatewayMessage> pending, int startAt, int sendThrough, TunnelGateway.Sender sender, TunnelGateway.Receiver rec) {
        if (_log.shouldDebug())
            _log.debug("Sending " + startAt + ":" + sendThrough + " out of " + pending);

        // Might as well take a buf from the cache;
        // However it will never be returned to the cache.
        // (TunnelDataMessage will not wrap the buffer in a new ByteArray and release() it)
        // See also TDM for more discussion.
        byte[] preprocessed = _dataCache.acquire().getData();

        int offset = 0;
        offset = writeFragments(pending, startAt, sendThrough, preprocessed, offset);
        // preprocessed[0:offset] now contains the fragments from the pending,
        // so we need to format, pad, and rearrange according to the spec to
        // generate the final preprocessed data

        if (offset <= 0) {
            // The caller removes this range from the pending list whatever
            // send() did, so an empty batch is a dropped batch, not a retry.
            _log.log(Log.CRIT, emptyBatchLine(startAt, sendThrough, offset,
                                              pending.subList(startAt, sendThrough + 1)));
            return;
        }

        try {
            preprocess(preprocessed, offset);
        } catch (ArrayIndexOutOfBoundsException aioobe) {
            if (_log.shouldError())
                _log.error("Preprocessing the messages failed -> Offset: " + offset + " bytes"
                           + " * Start: " + startAt + " bytes"
                           + "\n* Through: " + sendThrough + " bytes * Pending messages: " + pending.size()
                           + " * Preprocessed: " + preprocessed.length + " bytes", aioobe);
            return;
        }

        long msgId = sender.sendPreprocessed(preprocessed, rec);
        if (DEBUG) {
            // creates a list in PGM
            for (int i = 0; i < pending.size(); i++) {
                PendingGatewayMessage cur = pending.get(i);
                cur.addMessageId(msgId);
            }
        }
        if (_log.shouldDebug())
            _log.debug("Sent " + startAt + ":" + sendThrough + " out of " + pending + " messages (MsgID " + msgId + ")");
    }

    /**
     * <p>Write the fragments out of the pending list onto the target, updating
     * each of the Pending message's offsets accordingly.
     *
     * @param pending the list of pending messages
     * @param startAt first index in pending to write (inclusive)
     * @param sendThrough last index in pending to write (inclusive)
     * @param target the preprocessed buffer to write the fragments into
     * @param offset where in target to start writing
     * @return new offset into the target for further bytes to be written
     */
    private int writeFragments(List<PendingGatewayMessage> pending, int startAt, int sendThrough, byte[] target, int offset) {
        for (int i = startAt; i <= sendThrough; i++) {
            PendingGatewayMessage msg = pending.get(i);
            int prevOffset = offset;
            if (msg.getOffset() == 0) {
                offset = writeFirstFragment(msg, target, offset);
                if (_log.shouldDebug())
                    _log.debug("MsgID " + msg.getMessageId() + " writing fragment 0"
                               + " -> Ending at offset: " + offset + " * Previous offset: " + prevOffset
                               + "\n* Leaving " + (msg.getData().length - msg.getOffset()) + " bytes for later");
            } else {
                offset = writeSubsequentFragment(msg, target, offset);
                if (_log.shouldDebug()) {
                    int frag = msg.getFragmentNumber();
                    int later = msg.getData().length - msg.getOffset();
                    if (later > 0)
                        frag--;
                    if (_log.shouldDebug())
                        _log.debug("MsgID " + msg.getMessageId() + " writing fragment " + frag +
                                   " -> Ending at offset: " + offset + " * Previous offset: " + prevOffset
                                   + "\n* Leaving " + later + " bytes for later");
                }
            }
        }
        return offset;
    }
}
