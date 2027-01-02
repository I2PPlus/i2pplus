package net.i2p.client.streaming.impl;

import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicLong;
import net.i2p.I2PAppContext;
import net.i2p.I2PException;
import net.i2p.stat.RateConstants;
import net.i2p.stat.StatManager;
import net.i2p.data.ByteArray;
import net.i2p.data.DataHelper;
import net.i2p.data.Destination;
import net.i2p.data.SigningPublicKey;
import net.i2p.util.ByteCache;
import net.i2p.util.Log;

/**
 * <p>Receive a packet for a particular connection - placing the data onto the
 * queue, marking packets as acked, updating various fields, etc.
 * <p>
 * I2PSession -&gt; MessageHandler -&gt; PacketHandler -&gt; ConnectionPacketHandler -&gt; MessageInputStream
 * <p>
 * One of these is instantiated per-Destination
 * (i.e. per-ConnectionManager, not per-Connection).
 * It doesn't store any state.
 */
class ConnectionPacketHandler {
    /** <p>Application context. */
    private final I2PAppContext _context;
    /** <p>Class logger. */
    private final Log _log;
    /** <p>Byte cache for packet buffers. */
    private final ByteCache _cache = ByteCache.getInstance(32, 4*1024);

    /**
     * <p>Record every Nth receive-size stat sample. Per-packet RateStat updates
     * lock each period's Rate; these size stats are display-only telemetry, so
     * sampling the aggregate (scaling the recorded value by the period)
     * preserves the graph with a fraction of the monitor traffic.
     */
    private static final int TELEMETRY_SAMPLE_PERIOD = 16;

    /**
     * <p>Packets dropped because they arrived after we closed the connection,
     * counted per remote destination since the last tally row. Keyed by the peer's
     * truncated hash so the row can name the destinations that do this, which a
     * per-packet line throttled to one a minute cannot: 513,062 of them in 6h22m
     * came out as 528 rows naming one destination each, out of 94 seen.
     */
    private final ConcurrentHashMap<String, AtomicLong> _afterCloseDrops =
        new ConcurrentHashMap<String, AtomicLong>(16);

    /** <p>Connections this branch ended with a RESET since the last tally row. */
    private final AtomicLong _afterCloseResets = new AtomicLong();

    /** <p>Wall clock of the last data-after-close tally row, 0 before the first one. */
    private final AtomicLong _lastAfterCloseTally = new AtomicLong();

    /** <p>At most one data-after-close tally row a minute, whatever the rate. */
    static final long AFTER_CLOSE_TALLY_INTERVAL_MS = 60 * 1000L;

    /**
     * <p>Destinations named on a tally row before the rest are collapsed into one.
     * Three is what fits on the one line the breakdown gets, alongside the
     * collapsed remainder and the reset count.
     */
    private static final int AFTER_CLOSE_TALLY_TOP_N = 3;

    /**
     * <p>How long the destination line may run before the remaining destinations
     * are collapsed into it — the house limit for an emitted line.
     */
    private static final int AFTER_CLOSE_TALLY_LINE_MAX = 90;

    /** <p>The segment that carries the destinations too many or too small to name. */
    private static final String AFTER_CLOSE_TALLY_REMAINDER = "Others: ";

    /**
     * <p>Register the counter behind the data-after-close tally.
     * <p>Required, not {@code createRateStat()}: that form is a no-op in the router
     * unless {@code stat.full} is set, and {@code addRateData()} drops the sample
     * for a name nobody created. One sample per tally window, not per packet — at
     * the measured rate of 1,350 packets a second, a per-packet {@code Rate} update
     * is contention on the receive path for a number the window already has.
     *
     * @param sm stat manager to register with, non-null
     * @since 0.9.72+
     */
    static void registerAfterCloseStats(StatManager sm) {
        sm.createRequiredRateStat(STAT_AFTER_CLOSE_PACKETS,
                "Packets after we closed (count)", "Stream", RATES);
    }

    /**
     * <p>Name of the data-after-close packet counter, a constant so the write site
     * and the registration above cannot drift apart.
     *
     * @since 0.9.72+
     */
    static final String STAT_AFTER_CLOSE_PACKETS = "stream.con.dataAfterClose";

    /**
     * <p>Is the data-after-close tally row due?
     * <p>Pure, so the cadence can be pinned without a clock or a logger. The first
     * drop after startup is always reported; after that, one a minute.
     *
     * @param lastTallyMs wall clock of the previous row, 0 when none has been written
     * @param nowMs current wall clock in ms
     * @return true if a row should be written now
     * @since 0.9.72+
     */
    static boolean afterCloseTallyDue(long lastTallyMs, long nowMs) {
        return lastTallyMs == 0 || nowMs - lastTallyMs >= AFTER_CLOSE_TALLY_INTERVAL_MS;
    }

    /**
     * <p>A packet count with its unit, singular or plural, so a tally line does not
     * read "1 packets" at a glance.
     *
     * @param n the count, non-negative
     * @return the count and its unit, e.g. {@code 1 packet} or {@code 1200 packets}
     * @since 0.9.72+
     */
    static String packets(long n) {
        return n + (n == 1 ? " packet" : " packets");
    }

    /**
     * <p>Build the one row that reports a window's data-after-close drops.
     * <p>The peer keeps sending at a connection we have already closed, and the
     * branch used to log every packet that did it, throttled to one a minute. The
     * throttle kept the volume out of the log and threw the rest of the finding
     * away with it: the row named one destination out of the 94 that did this in
     * 6h22m, and it claimed a RESET on every one of the 513,062 packets, when
     * {@link Connection#disconnect(boolean)} is a compare-and-set that only sends
     * one the first time a connection hits it. This names the total, the
     * destinations behind it, and how many connections were actually ended.
     * <p>The busiest destination is always named however long its segment is — a
     * tally that names nothing is not a tally. When one destination is behind the
     * whole window, its segment names it without a count: the head has already
     * printed that number, and repeating it is a value spent twice.
     *
     * @param drops destination tag to packets dropped, non-empty
     * @param resets connections ended with a RESET in the same window
     * @return the row to log, never null
     * @since 0.9.72+
     */
    static String afterCloseTally(Map<String, Long> drops, long resets) {
        List<Map.Entry<String, Long>> sorted = new ArrayList<Map.Entry<String, Long>>(drops.entrySet());
        Collections.sort(sorted, new Comparator<Map.Entry<String, Long>>() {
            @Override
            public int compare(Map.Entry<String, Long> a, Map.Entry<String, Long> b) {
                int rv = Long.compare(b.getValue().longValue(), a.getValue().longValue());
                return rv != 0 ? rv : a.getKey().compareTo(b.getKey());
            }
        });
        long total = 0;
        for (Map.Entry<String, Long> e : sorted) {total += e.getValue().longValue();}
        StringBuilder peers = new StringBuilder(128);
        long unnamed = 0;
        long namedTotal = 0;
        int named = 0;
        for (Map.Entry<String, Long> e : sorted) {
            long n = e.getValue().longValue();
            String seg = "From [" + e.getKey() + "]: " + packets(n);
            // Room for the remainder this destination may end up in, counted before
            // the destination is named rather than appended after it - the line the
            // reader gets is the one that has to fit, collapsed segment included.
            long rest = total - namedTotal - n;
            int tail = rest > 0 ?
                       AFTER_CLOSE_TALLY_REMAINDER.length() + packets(rest).length() + 3 : 0;
            if (named < AFTER_CLOSE_TALLY_TOP_N &&
                (named == 0 || peers.length() + seg.length() + 3 + tail <= AFTER_CLOSE_TALLY_LINE_MAX)) {
                if (named++ > 0) {peers.append(" * ");}
                peers.append(seg);
                namedTotal += n;
            } else {
                unnamed += n;
            }
        }
        if (unnamed > 0) {
            if (named > 0) {peers.append(" * ");}
            peers.append(AFTER_CLOSE_TALLY_REMAINDER).append(packets(unnamed));
        } else if (named == 1) {
            // One destination behind the whole window: the head line has already
            // printed that count, so the segment repeats it - 701 of the 2,108
            // tally rows in a 264-minute ring read "Dropping 1 packet" then
            // "From [x]: 1 packet". The destination is the news; the number is not.
            peers.setLength(0);
            peers.append("From [").append(sorted.get(0).getKey()).append(']');
        }
        // The connections ended go on the head, beside the packets dropped: they are
        // the two totals of the window, and putting them on the breakdown line is how
        // that line came back at 109 characters for a house limit of 90.
        return "Data received after we closed the connection -> Dropping " + packets(total) +
               " * Connections reset: " + resets + "\n* " + peers;
    }

    /**
     * <p>Count one packet dropped after a local close, and write the tally row if
     * the window is over.
     * <p>The packet being counted belongs to the window being reported, so the
     * count happens before the drain. A drop that lands during the drain can be
     * removed mid-increment and lost — a packet or two a minute out of thousands,
     * in exchange for not holding a lock across the receive path.
     *
     * @param con the connection the packet was for, non-null
     * @since 0.9.72+
     */
    private void recordAfterCloseDrop(Connection con) {
        String tag = con.remoteTag();
        _afterCloseDrops.computeIfAbsent(tag, k -> new AtomicLong()).incrementAndGet();
        long now = _context.clock().now();
        long last = _lastAfterCloseTally.get();
        if (!afterCloseTallyDue(last, now) || !_lastAfterCloseTally.compareAndSet(last, now)) {
            return;
        }
        Map<String, Long> window = new HashMap<String, Long>(_afterCloseDrops.size());
        for (String key : new ArrayList<String>(_afterCloseDrops.keySet())) {
            AtomicLong c = _afterCloseDrops.remove(key);
            if (c != null) {window.put(key, Long.valueOf(c.get()));}
        }
        long resets = _afterCloseResets.getAndSet(0);
        if (window.isEmpty()) {return;}
        long total = 0;
        for (Long n : window.values()) {total += n.longValue();}
        _context.statManager().addRateData(STAT_AFTER_CLOSE_PACKETS, total);
        if (_log.shouldWarn())
            _log.warn(afterCloseTally(window, resets));
    }

    /**
     * <p>Register the live stream RTT and send-window stats.
     * <p>Separated from the constructor so a test can register against a fresh
     * {@link StatManager} without building a whole handler — the same shape as
     * {@link ConnectionManager#registerRtxRatioStats(StatManager)}.
     * <p>Both are {@code createRequiredRateStat} because StatManager silently
     * discards data for a name it was never told about. That failure mode is
     * invisible from the console: the stat reads "not present" rather than
     * wrong, which is how {@code transport.banlistOnUsupportedSigType} sat at
     * zero through every signature-type banlisting.
     *
     * @param sm stat manager to register with, non-null
     * @since 0.9.71+
     */
    static void registerLiveStreamStats(StatManager sm) {
        sm.createRequiredRateStat("stream.rtt",
                "Current smoothed round trip time of a live stream (ms)", "Stream", RATES);
        sm.createRequiredRateStat("stream.sendWindowSize",
                "Current send window of a live stream (messages)", "Stream", RATES);
    }

    /**
     * <p>Whether this received message is the one that samples the receive-side
     * size stat and, from it, the live stream RTT and send window.
     * <p>One predicate for all three, because the live RTT and window are
     * deliberately written inside the same block as the existing size sample:
     * the cost stays two extra stat writes per sampled message rather than two
     * per packet. Sharing the predicate is what stops the cadences drifting
     * apart later — the mask alone would let a change to one silently leave the
     * other per-packet.
     * <p>Pure predicate — no state, no router, safe for unit tests.
     *
     * @param receiveMsgCount monotonically increasing count of messages this
     *                        handler has accepted, 1-based
     * @return true when this message is a sampling point
     * @since 0.9.71+
     */
    static boolean shouldSampleLiveStreamStats(int receiveMsgCount) {
        // TELEMETRY_SAMPLE_PERIOD is a power of two, so this is a single mask and
        // cannot divide by zero or go negative. The power-of-two requirement is
        // pinned by LiveStreamStatsCadenceTest; a non-power-of-two would silently
        // make the cadence wrong rather than fail loudly.
        // Guarded against non-positive input: the mask alone accepts 0 and every
        // negative multiple of the period, which would emit on the very first packet
        // and put a per-packet write on the hot path. The live path only ever passes
        // a pre-incremented 1-based counter, so this costs one comparison on a
        // branch that is never taken in practice.
        return receiveMsgCount > 0
                && (receiveMsgCount & (TELEMETRY_SAMPLE_PERIOD - 1)) == 0;
    }
    /** <p>Sample counters for the per-packet size stats (one per call site). */
    private int _receiveMsgSizeCnt;
    /**
     * <p>Messages received with a payload size already seen in this
     * connection
     */
    private int _receiveDupMsgSizeCnt;

    /**
     * <p>Maximum slow start window size.
     * Tunable via {@code i2p.streaming.maxSlowStartWindow} (default: 32).
     * @param ctx the I2P application context, unused by this static lookup
     * @return the max slow start window
     */
    public static int getMaxSlowStartWindow(I2PAppContext ctx) {
        return ConnectionOptions.getMaxSlowStartWindowStatic();
    }

    /**
     * <p>Immediate ACK delay in ms, applied as min(this, rtt/8) so it can only
     * ever delay an immediate ACK by a fraction of the measured RTT.
     */
    static final String PROP_IMMEDIATE_ACK_DELAY = "i2p.streaming.immediateAckDelay";

    /** <p>Period for rates. */
    private static final long[] RATES = new long[] { RateConstants.ONE_MINUTE, RateConstants.TEN_MINUTES, RateConstants.ONE_HOUR };

    /**
     * <p>Create a new ConnectionPacketHandler.
     *
     * @param context the I2P application context
     */
    public ConnectionPacketHandler(I2PAppContext context) {
        _context = context;
        _log = context.logManager().getLog(ConnectionPacketHandler.class);
        registerStats(_context.statManager());
    }

    /**
     * <p>Register the stats this class reports. Out of the constructor so
     * {@link StreamStats} can register the whole streaming family from the router,
     * before any client app starts.
     *
     * @param sm stat manager to register with, non-null
     * @since 0.9.72+
     */
    static void registerStats(StatManager sm) {
        sm.createFrequencyStat("stream.ack.dup.immediate", "How often duplicate packets get ACKed immediately", "Stream", RATES);
        sm.createRateStat("stream.ack.dup.sent", "Duplicate-packet ACKs sent as scheduled (count)", "Stream", RATES);
        sm.createRequiredRateStat("stream.con.initialRTT.in", "RTT for the first packet of an inbound connection (ms)", "Stream", RATES);
        sm.createRequiredRateStat("stream.con.initialRTT.out", "RTT for the first packet of an outbound connection (ms)", "Stream", RATES);
        sm.createRateStat("stream.con.receiveDuplicateSize", "Size of a duplicate message received on a connection (bytes)", "Stream", RATES);
        sm.createRateStat("stream.con.receiveMessageSize", "Size of a message received on a connection (bytes)", "Stream", RATES);
        // Live per-connection views of the two quantities the congestion tuner has to
        // steer by, and previously could not see. Both are sampled on the existing
        // receive telemetry gate rather than per packet, so the added cost is two stat
        // writes per sixteen messages - the same order as the receiveMessageSize write
        // directly above.
        //
        // stream.rtt exists because the only RTTs published were the setup samples
        // (initialRTT.in / initialRTT.out) and lifetimeRTT, which is written once, when
        // a stream closes. That left eleven tuner params steering off whichever figure
        // happened to be published at setup.
        //
        // stream.sendWindowSize exists because lifetimeSendWindowSize is also a
        // close-time figure, so whether window tuning was working could not be observed
        // while a stream was live.
        registerLiveStreamStats(sm);
        registerAfterCloseStats(sm);
        sm.createRequiredRateStat("stream.resetReceived", "Messages sent before a RESET was received (messages)", "Stream", RATES);
        sm.createRequiredRateStat("stream.sendsBeforeAck", "Number of times a message was sent before it was ACKed (count)", "Stream", RATES);
    }

    /**
     * <p>Takes ownership of the packet and calls packet.releasePayload() unless
     * it is passed to the MessageInputStream.
     *
     * @param packet the received packet
     * @param con the connection the packet belongs to
     * @throws I2PException if the packet fails verification
     */
    void receivePacket(Packet packet, Connection con) throws I2PException {
        boolean ok = verifyPacket(packet, con);
        if (!ok) {
            boolean isTooFast = con.getSendStreamId() <= 0;
            // Apparently an i2pd bug... see verifyPacket()
            if ((!packet.isFlagSet(Packet.FLAG_RESET)) && (!isTooFast))
                _log.warnThrottled("streaming-packet-verify-fail",
                                   "Received packet that failed verification on " + con.shortLabel() +
                                   " -> Dropped" + packet.formatAsString(false));
            packet.releasePayload();
            return;
        }

        // Seq num.
        final long seqNum = packet.getSequenceNum();
        // Whether the packet has the SYN flag set.
        final boolean isSYN = packet.isFlagSet(Packet.FLAG_SYNCHRONIZE);
        if (isSYN && seqNum != 0) {
            // The spec requires a SYN's sequence number to be zero. A nonzero one
            // would be keyed on by the input stream's accept check as if it named
            // a block already queued, which it cannot.
            _log.warnThrottled("streaming-syn-bad-seq",
                               ConnectionHandler.badSynLine(seqNum, con.getRemotePeer()));
            packet.releasePayload();
            return;
        }
        // The wire carries only 32 bits of the sequence space; resolve the
        // value into our receive space before it is compared against anything
        // we track locally (message ids, ready blocks). Sequence 0 means
        // "ack-only" - or the SYN's first block - and needs no resolving.
        final long msgNum = (seqNum > 0 && !isSYN) ? con.unwrapReceiveSeq(seqNum) : seqNum;
        if (con.getHardDisconnected()) {
            if ((seqNum > 0) || (packet.getPayloadSize() > 0) ||
                 (packet.isFlagSet(Packet.FLAG_SYNCHRONIZE | Packet.FLAG_CLOSE))) {
                if (_log.shouldDebug())
                    _log.debug(con.shortLabel() + " -> Data packet after hard disconnect, sending RESET");
                // the following will send a RESET
                con.disconnect(false);
            } else {
                if (_log.shouldDebug())
                    _log.debug(con.shortLabel() + " -> Packet after hard disconnect, ignoring");
            }
            packet.releasePayload();
            return;
        }

        if ((con.getCloseSentOn() > 0) && (con.getUnackedPacketsSent() <= 0) &&
             (seqNum > 0) && (packet.getPayloadSize() > 0)) {
            _log.infoThrottled("streaming-data-after-half-close",
                               "Received new data after all of our data was ACKed on " + con.shortLabel() +
                               " -> Half-close, accepted");
            // this is fine, half-close
            // Major bug before 0.9.9, packets were dropped here and a reset sent
            // If we are fully closed, will handle that in the canAccept test below
        }

        if (packet.isFlagSet(Packet.FLAG_MAX_PACKET_SIZE_INCLUDED)) {
            // inbound SYN handled in ConnectionManager.receiveConnection()
            if (!(con.isInbound() && packet.isFlagSet(Packet.FLAG_SYNCHRONIZE))) {
                int size = packet.getOptionalMaxSize();
                if (size < ConnectionOptions.MIN_MESSAGE_SIZE) {
                    // log.error? connection reset?
                    size = ConnectionOptions.MIN_MESSAGE_SIZE;
                }
                int mtu = con.getOptions().getMaxMessageSize();
                if (size < mtu) {
                    if (_log.shouldInfo())
                        _log.info("Reducing MTU to " + size + " bytes from " + mtu);
                    con.getOptions().setMaxMessageSize(size);
                    con.getOutputStream().setBufferSize(size);
                } else if (size > con.getOptions().getMaxInitialMessageSize()) {
                    if (size > mtu)
                        size = mtu;
                    if (_log.shouldInfo())
                        _log.info("Increasing MTU to " + size
                                  + " bytes from " + con.getOptions().getMaxInitialMessageSize());
                    if (size != mtu)
                        con.getOptions().setMaxMessageSize(size);
                    con.getOutputStream().setBufferSize(size);
                }
            }
        } else if (!con.isInbound() && packet.isFlagSet(Packet.FLAG_SYNCHRONIZE)) {
            // SYN ACK w/o MAX_PACKET_SIZE?
            // specs not clear if this is allowed
            // Default MTU when SYN lacks size option.
            final int size = ConnectionOptions.DEFAULT_MAX_MESSAGE_SIZE;
            if (size < con.getOptions().getMaxMessageSize()) {
                if (_log.shouldInfo())
                    _log.info("Received SYN ACK without MTU -> Reducing MTU to " + size
                              + " bytes (Max: " + con.getOptions().getMaxMessageSize() + ")");
                con.getOptions().setMaxMessageSize(size);
                con.getOutputStream().setBufferSize(size);
            }
        }

        con.packetReceived();

        boolean choke = false;
        boolean delayReq = packet.isFlagSet(Packet.FLAG_DELAY_REQUESTED);
        if (delayReq) {
            if (packet.getOptionalDelay() >= Packet.MIN_DELAY_CHOKE) {
                // requested choke
                choke = true;
                _log.infoThrottled("streaming-choke-received",
                                   con.shortLabel() + " -> Peer is choking us, slowing the send rate");
            }
            // Only call this if the flag is set
            con.setChoked(choke);
        }

        if (packet.isFlagSet(Packet.FLAG_PROFILE_INTERACTIVE)) {
            MessageOutputStream os = con.getOutputStream();
            int current = os.getPassiveFlushDelay();
            int reduced = Math.max(10, current / 2);
            if (reduced < current) {
                _log.infoThrottled("streaming-flush-delay-reduce",
                                   Log.packRow(con.shortLabel() +
                                               " -> Interactive profile, cutting the flush delay",
                                               "Passive flush delay: " + current + "ms",
                                               "Cut to: " + reduced + "ms"));
                os.setPassiveFlushDelay(reduced);
            }
        }

        if (!con.getInputStream().ensureCanAccept(msgNum, packet.getPayloadSize())) {
            if (con.getInputStream().isLocallyClosed()) {
                // Counted and tallied, not logged per packet: the peer keeps
                // sending at a connection we have already closed, and 513,062 of
                // them in 6h22m came out of the one-a-minute throttle as 528 rows
                // naming one destination each, out of the 94 that did it.
                recordAfterCloseDrop(con);
                if (_log.shouldDebug())
                    _log.debug("Dropped a packet after local close -> " +
                               packet.streamTag() + packet.formatInline());
                con.setDisconnectCause(Connection.CAUSE_DATA_AFTER_LOCAL_CLOSE);
                // The RESET goes out once per connection - disconnect() is a
                // compare-and-set on the connected flag, so every later packet for
                // the same connection only drops the packet. The old row claimed
                // "Sending reset" on all 513,062 of them. Read before the call, so
                // the tally is an estimate: a connection disconnected
                // concurrently is counted here even though the CAS lost.
                boolean reset = con.getIsConnected();
                con.disconnect(false);
                if (reset) {
                    _afterCloseResets.incrementAndGet();
                }
            } else {
                _log.warnThrottled("streaming-inbound-buffer-exceeded",
                                   con.shortLabel() + " -> Inbound buffer exceeded"
                                   + " * Action: dropping packet, choking peer");
                con.setChoking(true);
            }
            packet.releasePayload();
            return;
        } // else we will call setChoking(false) below

        if (shouldSampleLiveStreamStats(++_receiveMsgSizeCnt)) {
            _context.statManager().addRateData("stream.con.receiveMessageSize",
                                               packet.getPayloadSize() * (long) TELEMETRY_SAMPLE_PERIOD);
            // Sampled on the same gate, so this adds nothing to the hot path beyond the
            // two writes themselves.
            //
            // Gated on isRTTEstablished() for the reason removeConnection() documents: a
            // connection still inside its first RTT would otherwise report the options
            // default rather than a measurement, dragging the live figure toward the
            // floor and making the tuner's observed value look healthy when it is
            // merely unmeasured.
            //
            // opts is null-checked because getOptions() is a plain accessor and a
            // connection torn down between packets would make the whole read path throw
            // for the sake of a metric.
            ConnectionOptions opts = con.getOptions();
            if (opts != null && opts.isRTTEstablished()) {
                _context.statManager().addRateData("stream.rtt", opts.getRTT());
                _context.statManager().addRateData("stream.sendWindowSize", opts.getWindowSize());
                // Same sample, one more use: the connection's own high water mark.
                // The pin ceiling and the bytes-in-flight figure published at close
                // are both taken from it, and an ACK is the only moment the window
                // is known to have been held - a 10s timer sample misses a window
                // that grew and was cut back in between.
                con.noteWindowHighWater(opts.getWindowSize());
            }
        }

        boolean allowAck = true;

        // We allow the SendStreamID to be 0 so that the originator can send
        // multiple packets before he gets the first ACK back.
        // If we want to limit the number of packets we receive without a
        // SendStreamID, do it in PacketHandler.receiveUnknownCon().
        if ((!isSYN) && (packet.getReceiveStreamId() <= 0)) {allowAck = false;}

        // Receive the message.
        // Note that this is called even for empty packets, including CLOSE packets, so the
        // MessageInputStream will know the last sequence number.
        // But not ack-only packets!
        boolean isNew;
        if (seqNum > 0 || isSYN) {
            isNew = con.getInputStream().messageReceived(msgNum, packet.getPayload()) && allowAck;
        } else {isNew = false;}

        if (packet.getPayloadSize() > 512 && !shouldRemainChoked(con, msgNum, packet.getPayloadSize())) {
            con.setChoking(false);
        }

        if (_log.shouldDebug()) {
            // The hottest line in the streaming log: a live router wrote 47,506
            // two-line records of this shape in 8.7 min. Appending the packet and
            // the connection opened a continuation line for each, so a fact of
            // under 90 characters took three. The connection names the stream pair,
            // so the stream IDs go too.
            //
            // The labels do not say "inbound": shortLabel() already reads
            // `Connection [peer] to [us]`, ordered by who opened the stream, and the
            // extra word pushed the longest of these lines, a duplicate with a
            // payload, to 101 characters.
            String what = inboundPacketLabel(allowAck, isNew, seqNum, isSYN,
                                             packet.getPayloadSize());
            // streamTag() carries the sequence number as well as the stream
            // pair, so neither is spelled out here. The pair used to be missing,
            // and an ACK-only packet was then written a second time further down
            // this same method to add it — 48,566 duplicate pairs in the 25
            // minutes the log ring holds.
            _log.debug(con.shortLabel() + " -> " + what + " * " +
                       packet.streamTag() + packet.formatInline());
        }

        boolean ackOnly = false;

        if (isNew) {
            con.incrementUnackedPacketsReceived();
            con.incrementBytesReceived(packet.getPayloadSize());

            if (delayReq && packet.getOptionalDelay() <= 0) {
                // The packet itself was described one line earlier, on this same
                // thread and at this same level - the inbound-packet report above
                // carries the sequence, the flags and the payload size. Repeating
                // the dump here doubled every accepted packet in the log: a live
                // router wrote 39,665 of these beside 39,665 inbound reports.
                if (_log.shouldDebug())
                    _log.debug("Scheduling immediate ACK -> " + packet.streamTag());
                // honor request "almost" immediately
                // Note: the delay below _may_ be a big limiter in how fast local "loopback" connections
                // can go, however if it goes too fast then we start choking which causes
                // frequent stalls anyway.
                con.setNextSendTime(_context.clock().now() + Math.min(ConnectionOptions.getImmediateAckDelayStatic(), con.getOptions().getRTT() / 8));
            } else {
                int delay;
                if (delayReq) // delayed ACK requested
                    delay = packet.getOptionalDelay();
                else
                    delay = ConnectionOptions.cappedAckDelay(con.getOptions().getSendAckDelay(),
                                                             con.getOptions().getRTT(),
                                                             ConnectionOptions.getAckDelayRttDivisorStatic());
                con.setNextSendTime(delay + _context.clock().now());
                if (_log.shouldDebug())
                    _log.debug("Scheduling ACK in " + delay + "ms -> " + packet.streamTag());
            }
        } else {
            if ((seqNum > 0) || (packet.getPayloadSize() > 0) || isSYN) {
                if ((++_receiveDupMsgSizeCnt & (TELEMETRY_SAMPLE_PERIOD - 1)) == 0)
                    _context.statManager().addRateData("stream.con.receiveDuplicateSize",
                                                       packet.getPayloadSize() * (long) TELEMETRY_SAMPLE_PERIOD);
                con.incrementDupMessagesReceived(1);

                // take note of congestion

                // Congestion timing is judged against these three.
                final long now = _context.clock().now();
                final int ackDelay = con.getOptions().getSendAckDelay();
                final long lastSendTime = con.getLastSendTime();

                // formatAsString() emits its own "\n* " bullet, so the values go on
                // the first line to keep this at two. The ACK delay is the stream's
                // configured constant, not a fact about this packet, so it is not shown.
                _log.infoThrottled("streaming-duplicate-packet",
                                   "Duplicate packet on " + con.shortLabel() + " -> Congestion, last send " +
                                   DataHelper.formatDuration(now - lastSendTime) + " ago" +
                                   packet.formatAsString(false));

                // If this is longer than his RTO, he will always retransmit, and
                // will be stuck at a window size of 1 forever. So we take the minimum
                // of the ackDelay and half our estimated RTT to be sure.
                // Next send time.
                final long nextSendTime = lastSendTime + Math.min(ackDelay, con.getOptions().getRTT() / 2);
                if (nextSendTime <= now) {
                    _log.infoThrottled("streaming-dup-ack-immediate",
                                       "Duplicate packet on " + con.shortLabel() + " -> Immediate ACK");
                    con.ackImmediately();
                    _context.statManager().updateFrequency("stream.ack.dup.immediate");
                } else {
                    // Calculated delay for ACK scheduling.
                    final long delay = nextSendTime - now;
                    _log.infoThrottled("streaming-dup-ack-scheduled",
                                       "Duplicate packet on " + con.shortLabel() +
                                       " -> ACK scheduled in " + delay + "ms");
                    Connection.AckDupEvent ackDup = con.getAckDupEvent();
                    ackDup.mark();
                    ackDup.forceReschedule(delay);
                }

                if (isSYN) {
                    con.setNextSendTime(_context.clock().now() + con.getOptions().getSendAckDelay());
                }
            } else {
                // No line here. The inbound-packet report above already names
                // this packet's stream pair, sequence, flags and payload size,
                // and it runs for every packet that reaches here — the pair of
                // lines was 97,132 in the 25 minutes the log ring holds, the
                // largest duplicate in the streaming log.
                ackOnly = true;
            }
        }

        boolean fastAck;
        if (isSYN && (packet.getSendStreamId() <= 0)) {
            // don't honor the ACK 0 in SYN packets received when the other side
            // has obviously not seen our messages
            // and ignore NACKs
            fastAck = false;
        } else {
            fastAck = ack(con, packet.getAckThrough(), packet.getNacks(), packet, isNew, choke);
        }
        con.eventOccurred();
        if (fastAck && !choke) {
            if (!isNew) {
                // if we're congested (fastAck) but this is also a new packet,
                // we've already scheduled an ack above, so there is no need to schedule
                // a fast ack (we can wait a few ms)
            } else {
                long timeSinceSend = _context.clock().now() - con.getLastSendTime();
                if (timeSinceSend >= 2000) {
                    if (_log.shouldDebug())
                        _log.debug("Fast ACK for DUP " + packet);
                    con.ackImmediately();
                } else {
                    if (_log.shouldDebug())
                        _log.debug("Not fast ACKing DUP " + packet + " since we last sent " + timeSinceSend + "ms ago");
                }
            }
        }

        // close *after* receiving the data, as well as after verifying the signatures / etc
        // update the TCB Cache now that we've processed the acks and updated our rtt etc.
        if (packet.isFlagSet(Packet.FLAG_CLOSE) && packet.isFlagSet(Packet.FLAG_SIGNATURE_INCLUDED)) {
            con.closeReceived();
            if (isNew)
                con.updateShareOpts();
        }

        if (ackOnly || !isNew) {
            // non-ack message payloads are queued in the MessageInputStream
            packet.releasePayload();
        }
    }

    /**
     * <p>What the inbound-packet row calls a packet, given what the handler did with it.
     * <p>Pure decision - no connection access, safe for unit tests. The last three cases
     * follow the same test the ACK scheduling below uses, so the row cannot name a state
     * the packet did not take. It used to: the label was chosen on payload size alone, so
     * a packet that carried a sequence number and no bytes - a retransmitted CLOSE, for
     * one, which is a legal and routine packet - read as an ACK while the handler had
     * already counted it as a duplicate and scheduled an ACK for it. A reader comparing
     * the row against the duplicate counters found a row that did not belong to them.
     *
     * @param allowAck false when the packet arrived before the SYN and cannot be ACKed
     * @param isNew true when the input stream took the block as new
     * @param seqNum the sequence number off the wire, 0 meaning "ack-only"
     * @param isSYN true when the SYN flag is set, a SYN being a block of its own
     * @param payloadSize payload bytes carried, 0 for a packet that holds nothing
     * @return the label to print, capitalized, never null
     * @since 0.9.72+
     */
    static String inboundPacketLabel(boolean allowAck, boolean isNew, long seqNum,
                                     boolean isSYN, int payloadSize) {
        if (!allowAck) {return "Non-SYN packet before the SYN";}
        if (isNew) {return "New packet";}
        boolean carriesBlock = seqNum > 0 || isSYN;
        if (payloadSize > 0) {return "Duplicate packet";}
        // A sequence number means the packet named a block, so it is not an ACK even
        // with nothing in it - say what it is instead of what it is missing.
        return carriesBlock ? "Duplicate empty packet" : "ACK-only packet";
    }

    /**
     * <p>Process the acks in a received packet, and adjust our window and RTT.
     *
     * @param con the connection whose window and RTT are adjusted; may be null
     * @param ackThrough the highest ACKed sequence number
     * @param nacks the NACKed sequence numbers, may be null
     * @param packet the received packet
     * @param isNew was it a new packet? false for ack-only
     * @param choke did we get a choke in the packet?
     * @return true if congested
     */
    private boolean ack(Connection con, long ackThrough, long[] nacks, Packet packet, boolean isNew, boolean choke) {
        if (ackThrough < 0) return false;
        if (con == null) return false;

        boolean firstAck = isNew && con.getHighestAckedThrough() < 0;
        int numResends = 0;
        List<PacketLocal> acked = null;
        // if we don't know the streamIds for both sides of the connection, there's no way we
        // could actually be acking data (this fixes the buggered up ack of packet 0 problem).
        // this is called after packet verification, which places the stream IDs as necessary if
        // the SYN verifies (so if we're acking w/out stream IDs, no SYN has been received yet)
        //
        // For SYN-ACK packets on outbound connections, packet.getReceiveStreamId() is 0
        // (echoed from the client's SYN sendStreamId=0), so the full guard would block
        // ackPackets(). Allow it when we have at least one valid ID pair (sendStreamId > 0
        // on the packet and receiveStreamId > 0 on the connection).
        if ((packet != null) && (con != null) && (packet.getSendStreamId() > 0) &&
             (con.getReceiveStreamId() > 0) &&
             (packet.getSendStreamId() != Packet.STREAM_ID_UNKNOWN) &&
             (con.getReceiveStreamId() != Packet.STREAM_ID_UNKNOWN) &&
             ((packet.getReceiveStreamId() > 0 && packet.getReceiveStreamId() != Packet.STREAM_ID_UNKNOWN &&
               con.getSendStreamId() > 0 && con.getSendStreamId() != Packet.STREAM_ID_UNKNOWN) ||
              packet.isFlagSet(Packet.FLAG_SYNCHRONIZE)))
            acked = con.ackPackets(ackThrough, nacks);
        else
            return false;

        boolean lastPacketAcked = false;
        // Received ack.
        final boolean receivedAck = con.getOptions().receivedAck();
        if ((acked != null) && (!acked.isEmpty())) {
            // use the highest RTT, since these would likely be bunched together,
            // and the highest rtt lets us set our resend delay properly
            // RFC 6298 part 3 dictates only use packets that haven't been re-sent.
            int highestRTT = -1;
            int lowestRTT = -1;
            for (int i = 0; i < acked.size(); i++) {
                PacketLocal p = acked.get(i);

                // Num sends.
                final int numSends = p.getNumSends();
                // Send-based RTT sample: time between the packet's last
                // transmission and its ACK, excluding queueing delay that would
                // otherwise poison SRTT on choked/paced connections (RFC 6298
                // section 3). Resent packets are excluded for RTT but still
                // counted below. Lifetime since creation is kept for the stat.
                final int rttTime = p.getRttTime();

                if (numSends > 1 && receivedAck) {
                    numResends++;
                } else {
                    if (rttTime > highestRTT)
                        highestRTT = rttTime;
                    if (lowestRTT < 0 || rttTime < lowestRTT)
                        lowestRTT = rttTime;
                }

                _context.statManager().addRateData("stream.sendsBeforeAck", numSends, p.getAckTime());
            }
            // One line per ACK batch rather than one per packet: the batch is what
            // the RTT update and the window adjustment act on, and the per-packet
            // lines were the loudest output on a busy connection.
            if (_log.shouldDebug()) {
                _log.debug(con.shortLabel() + " -> ACKed " + packets(acked.size()) +
                           " * Resends: " + numResends +
                           (highestRTT > 0 ? " * RTT: " + lowestRTT + "ms - " + highestRTT + "ms" : ""));
            }
            if (highestRTT > 0) {
                int oldrtt = con.getOptions().getRTT();
                int oldrto = con.getOptions().getRTO();
                int olddev = con.getOptions().getRTTDev();
                con.getOptions().updateRTT(highestRTT);
                int newrtt = con.getOptions().getRTT();
                int newrto = con.getOptions().getRTO();
                int newdev = con.getOptions().getRTTDev();
                // Worth a line only when the sample actually moved a timer, since
                // this path runs for every ACK on every connection.
                if (_log.shouldDebug() && (newrtt != oldrtt || newrto != oldrto || newdev != olddev)) {
                    _log.debug(con.shortLabel() + " -> RTT updated: " + highestRTT + "ms" +
                               "\n* RTT: " + oldrtt + "ms to " + newrtt + "ms" +
                               " * RTO: " + oldrto + "ms to " + newrto + "ms" +
                               " * Deviation: " + olddev + "ms to " + newdev + "ms");
                }
                if (firstAck) {
                    if (con.isInbound())
                        _context.statManager().addRateData("stream.con.initialRTT.in", highestRTT);
                    else
                        _context.statManager().addRateData("stream.con.initialRTT.out", highestRTT);
                }
            }
            if (con.getCloseSentOn() > 0 && con.getUnackedPacketsSent() <= 0)
                lastPacketAcked = true;
        }

        boolean rv = adjustWindow(con, isNew, packet.getSequenceNum(), numResends, (acked != null ? acked.size() : 0), choke);
        if (lastPacketAcked)
            con.notifyLastPacketAcked();
        return rv;
    }

    /**
     * <p>Adjust the congestion window based on ACKs received.
     * This either does nothing or increases the window; it never decreases it.
     * Decreasing is done in {@link net.i2p.client.streaming.impl.Connection.ResendPacketEvent#retransmit()}.
     *
     * @param con the connection whose window is adjusted
     * @param isNew was it a new packet? false for ack-only
     * @param sequenceNum 0 for ack-only
     * @param numResends number of resent packets in this ACK
     * @param acked number of packets ACKed
     * @param choke did we get a choke in the packet?
     * @return true if congested
     */
    private boolean adjustWindow(Connection con, boolean isNew, long sequenceNum, int numResends, int acked, boolean choke) {
        // Per-stream ceiling: the tuner global floor lifted by this stream's
        // BDP + headroom (capped at ABSOLUTE_MAX_WINDOW),
        // sampled once per adjustment (250ms cache) OUTSIDE windowLock:
        // getWindowCeiling() may take the estimator's monitor, and sampling
        // inside would hold windowLock → estimator nested across the whole
        // adjustment. The only other nesting of these locks is
        // _outboundPacketsLock → estimator (Connection.retransmit()/send()),
        // so estimator is never the outer lock.
        final int ceiling = con.getWindowCeiling();
        synchronized(con.getWindowLock()) {
            boolean congested;
            if (choke || (!isNew && sequenceNum > 0) || con.isChoked()) {
                congested = true;
            } else {
                congested = false;
            }

            long lowest = con.getHighestAckedThrough();
            // RFC 2581
            // Why wait until we get a whole cwin to start updating the window?
            // That means we don't start increasing the window until after 1 RTT.
            // And whether we increase the window or not (probably not since 1/N),
            // we reset the CongestionWindowEnd and have to wait another RTT.
            // So we add the acked > 1 and UnackedPacketsSent > 0 cases,
            // so we almost always go through the window adjustment code,
            // unless we're just sending a single packet now and then.
            // This keeps the window size from going sky-high from  ping traffic alone.
            // Since we don't adjust the window down after idle? (RFC 2581 sec. 4.1)
            if (lowest >= con.getCongestionWindowEnd() ||
                acked > 1 ||
                con.getUnackedPacketsSent() > 0) {
                // new packet that ack'ed uncongested data, or an empty ack
                int oldWindow = con.getOptions().getWindowSize();
                int newWindowSize = oldWindow;
                // Which growth rule applied, for the one result line below;
                // null means neither ran (congested, or nothing ACKed).
                String growth = null;

                if ((!congested) && (acked > 0)) {
                    int ssthresh = con.getSSThresh();
                    if (newWindowSize < ssthresh) {
                        // slow start - exponential growth
                        // grow acked/N times (where N = the slow start factor)
                        // always grow at least 1
                        growth = "slow start";
                        int factor = con.getOptions().getSlowStartGrowthRateFactor();
                        if (factor <= 1) {
                            // above a certain point, don't grow exponentially
                            // as it often leads to a big packet loss (30-50) all at once that
                            // takes quite a while (a minute or more) to recover from,
                            // especially if crypto tags are lost
                            newWindowSize = Math.min(ssthresh, newWindowSize + acked);
                        } else if (acked < factor)
                            newWindowSize++;
                        else
                            newWindowSize += acked / factor;
                    // this is too fast since we mostly disabled the CongestionWindowEnd test above
                    } else {
                        // congestion avoidance
                        // linear growth - increase window 1/N per RTT
                        growth = "congestion avoidance";
                        // we can't use newWindowSize += acked/(oldWindow*N) (where N = the cong. avoid. factor), since we're
                        // integers, so lets use a random distribution instead
                        int caFactor = con.getOptions().getCongestionAvoidanceGrowthRateFactor();
                        int maxWin = ceiling;
                        if (newWindowSize < maxWin) {
                            // Deficit-driven growth: grow faster when well below max window
                            // so large windows recover quickly after a loss. Tapers to 1/RTT
                            // as the window fills, preventing overshoot at the plateau.
                            // At maxWindow: 1x (TCP Reno, 1/RTT).
                            // At 50% maxWindow: ~9x.
                            // At 25% maxWindow: ~13x.
                            int deficit = maxWin - newWindowSize;
                            int multiplier = 1 + (16 * deficit) / Math.max(1, maxWin);
                            int effAcked = Math.max(acked, acked * multiplier);
                            // Deterministic fixed-point ratchet instead of the old
                            // per-ACK random draw: accumulate credit proportional to
                            // effAcked / (caFactor * window) and harvest only the whole
                            // increments. Same expected growth rate as the probabilistic
                            // gate, but reproducible and free of RNG noise. Uses a 20-bit
                            // fixed-point accumulator for finer granularity at low window
                            // sizes, so trickle ACKs still produce whole-packet increments.
                            // At max window the accumulator holds its remainder while the
                            // window is capped, so capacity granted at the plateau is not
                            // lost.
                            long accum = con._caWindowAccumulator;
                            accum = caGrowthCredit(accum, effAcked, caFactor, newWindowSize);
                            newWindowSize += caWindowIncrements(accum);
                            con._caWindowAccumulator = caWindowRemainder(accum);
                        }
                    }
                }

                if (newWindowSize <= 0)
                    newWindowSize = 1;
                // Clamp to the per-stream ceiling before applying, so the
                // congestion-window-end bookkeeping matches the real window
                // and a shrunken ceiling (memory/loss) takes effect on ACK.
                if (newWindowSize > ceiling)
                    newWindowSize = ceiling;

                con.getOptions().setWindowSize(newWindowSize);
                con.setCongestionWindowEnd(newWindowSize + lowest);

                // One line per adjustment instead of a growth-mode line plus a
                // result line. Growth names the rule that ran; when none did,
                // Congested says why beside it - one short clause does not earn
                // its own continuation line. The window is a count of messages in
                // flight, not a byte size, and the full connection snapshot goes:
                // this line ran 36,095 times in two log files at ~380 characters
                // each, three quarters of that the snapshot.
                if (_log.shouldDebug()) {
                    _log.debug(con.shortLabel() + " -> Window adjusted: " + newWindowSize + " messages" +
                               " * Previous: " + oldWindow + " messages" +
                               "\n* Growth: " + (growth != null ? growth : "none") +
                               " * ACKed: " + packets(acked) + " * Resends: " + numResends +
                               (growth != null ? "" : " * Congested: " + congested));
                }
            } else {
                if (_log.shouldDebug()) {
                    _log.debug(con.shortLabel() + " -> No window adjustment" +
                               " * Window: " + con.getOptions().getWindowSize() + " messages" +
                               " * ACKed: " + packets(acked) +
                               "\n* UnACKed sent: " + con.getUnackedPacketsSent() +
                               " * Highest ACKed through: " + lowest +
                               " * Congestion window end: " + con.getCongestionWindowEnd());
                }
            }

            con.windowAdjusted();
            return congested;
        }
    }

    /**
     * <p>Credit increment for the deterministic congestion-avoidance ratchet.
     * Accumulated in 20-bit fixed-point; each whole unit corresponds to one
     * packet-in-flight increment on the congestion window.
     * <p>The expected value equals {@code effAcked / (caFactor * windowSize)},
     * which is the probability that the old random gate would have
     * incremented.
     *
     * @param accum the 20-bit fixed-point accumulator so far
     * @param effAcked effective number of packets ACKed this round
     * @param caFactor congestion-avoidance growth divisor
     * @param windowSize current congestion window
     * @return the accumulator including this round's credit
     * @since 0.9.71+
     */
    static long caGrowthCredit(long accum, int effAcked, int caFactor, int windowSize) {
        long denom = (long) Math.max(1, caFactor) * Math.max(1, windowSize);
        return accum + (((long) effAcked) << 20) / Math.max(1, denom);
    }

    /**
     * <p>Whole-packet increments harvested from the fixed-point accumulator.
     *
     * @param accum the fixed-point credit accumulated so far
     * @return number of whole window increments
     * @since 0.9.71+
     */
    static int caWindowIncrements(long accum) {
        return (int) Math.min(Integer.MAX_VALUE, accum >> 20);
    }

    /**
     * <p>Fractional remainder after harvesting whole increments; carries
     * over into the next ACK event.
     *
     * @param accum the fixed-point credit accumulated so far
     * @return fractional remainder in [0, 1048575]
     * @since 0.9.71+
     */
    static long caWindowRemainder(long accum) {
        return accum & 0xFFFFFL;
    }

    /**
     * <p>Growth credit carried across a congestion-window cut.
     * <p>A cut takes the window, not the credit already earned by ACKs of data the
     * peer has already acknowledged. Zeroing it threw that progress away, so a path
     * that loses every few seconds restarted its linear growth from nothing on every
     * loss and never regained the size it had just held. The growth path harvests
     * whole increments on every ACK event, so what reaches a cut is normally a
     * sub-increment remainder; the cap is the bound on what a cut may carry, so a
     * cut is answered with the start of one increment of regrowth and never with a
     * jump from credit harvested at the ceiling edge, where the window clamp
     * discards whole increments.
     *
     * @param accum the fixed-point credit accumulated before the cut
     * @return the credit to carry into recovery, in [0, 1048576]
     * @since 0.9.72+
     */
    static long caCreditAfterCut(long accum) {
        return Math.min(accum, 1L << 20);
    }

    /**
     * <p>Make sure this packet is ok and that we can continue processing its data.
     * <p>
     * SIDE EFFECT:
     * Sets the SendStreamId and RemotePeer for the con,
     * using the packet's ReceiveStreamId and OptionalFrom,
     * If this is a SYN packet and the con's SendStreamId is not set.
     *
     * @param packet the incoming packet to verify
     * @param con the connection the packet is being processed on
     * @return true if the packet is ok for this connection, false if we shouldn't
     *         continue processing.
     * @throws I2PException if the packet is from the wrong destination, or a
     *                      required signature is missing or forged
     */
    private boolean verifyPacket(Packet packet, Connection con) throws I2PException {
        if (packet.isFlagSet(Packet.FLAG_RESET)) {
            verifyReset(packet, con);
            return false;
        } else {
            verifySignature(packet, con);

            if (con.getSendStreamId() <= 0) {
                if (packet.isFlagSet(Packet.FLAG_SYNCHRONIZE)) {
                    // this is an incoming connection.
                    con.setSendStreamId(packet.getReceiveStreamId());
                    Destination dest = packet.getOptionalFrom();
                    if (dest == null) {
                        _log.warnThrottled("streaming-syn-without-from",
                                           "Received SYN packet without FROM on " + con.shortLabel() +
                                           " -> Dropped");
                        packet.releasePayload();
                        return false;
                    }
                    // check for duplicate setRemotePeer() calls from handleMisroutedPacket
                    // which may have already set the remote peer
                    if (con.getRemotePeer() == null) {
                        con.setRemotePeer(dest);
                    }
                    SigningPublicKey spk = packet.getTransientSPK();
                    if (spk != null) {con.setRemoteTransientSPK(spk);}
                    packet.releasePayload();
                    return true;
                } else {
                    // neither RST nor SYN and we don't have the stream id yet?
                    if (packet.getSequenceNum() < ConnectionOptions.getInitialWindowSize()) {
                        packet.releasePayload();
                        return true;
                    } else {
                        _log.warnThrottled("streaming-unknown-streamid",
                                           "Received packet with an unknown StreamID, no RESET or SYN on " +
                                           con.shortLabel() + " -> Dropped" + packet.formatAsString(false));
                        packet.releasePayload();
                        return false;
                    }
                }
            } else {
                // Apparently an i2pd bug...
                if (con.getSendStreamId() != packet.getReceiveStreamId()) {
                    _log.warnThrottled("streaming-wrong-reply-streamid",
                                       "Reply StreamID does not match " + con.shortLabel() +
                                       " -> Dropped" + packet.formatAsString(false));
                    packet.releasePayload();
                    return false;
                } else {
                    packet.releasePayload();
                    return true;
                }
            }
        }
    }

    /**
     * <p>Make sure this RST packet is valid, and if it is, act on it.
     * The destination is verified against the connection's own remote peer, so
     * a reset arriving on an established stream is checked against the peer we
     * actually negotiated with, not against a FROM field in the packet.
     * <p>A reset whose stream IDs match neither direction of this connection is
     * dropped, and dropping it cannot strand the live connection: a reset meant
     * for this connection carries our receive stream ID as its send stream ID,
     * which is the test below, and one meant for a stream we no longer have has
     * nothing left to wait for it. Measured on a live router, all 83 of these
     * drops were one tunnel peer resetting a connect attempt it had just NACKed,
     * delivered against the tunnel's next live connection to the same peer.
     *
     * @param packet the RST packet to validate and act on
     * @param con non-null
     */
    private void verifyReset(Packet packet, Connection con) {
        if (resetForThisConnection(con.getReceiveStreamId(),
                                   packet.getSendStreamId())) {
            // check dest. match
            Destination d1 = con.getRemotePeer();
            Destination d2 = packet.getOptionalFrom();
            if (d1 != null && d2 != null && !d1.equals(d2)) {
                _log.warnThrottled("streaming-reset-wrong-destination",
                                   "Received RESET packet from a destination that does not match " +
                                   con.shortLabel() + " -> Ignored");
                packet.releasePayload();
                return;
            }
            SigningPublicKey spk = con.getRemoteSPK();
            ByteArray ba = _cache.acquire();
            boolean ok = packet.verifySignature(_context, spk, ba.getData());
            // verifySignature() hashes the received buffer in place, or rebuilds
            // the packet into this one, so no stale bytes are read - skip the memset
            _cache.release(ba, false);
            if (!ok) {
                _log.warnThrottled("streaming-reset-signature-failed",
                                   "Received RESET packet with a failed signature for " + con.shortLabel() +
                                   " -> Ignored");
                packet.releasePayload();
                return;
            } else {
                _log.infoThrottled("streaming-reset-received",
                                   "Received RESET packet for " + con.shortLabel() + " -> Connection reset");
                // ok, valid RST
                con.resetReceived();
                con.eventOccurred();
                _context.statManager().addRateData("stream.resetReceived", con.getHighestAckedThrough(), con.getLifetime());
                packet.releasePayload();
                // no further processing
                return;
            }
        } else {
            // The IDs are the finding: without them the line says only that a
            // reset was dropped, and the reader cannot tell a stale reset for a
            // dead stream from a forged one against a live connection.
            _log.warnThrottled("streaming-reset-wrong-connection",
                               "Received RESET packet for another connection " + con.shortLabel() +
                               " -> Ignored" + resetStreamClause(packet.getSendStreamId(),
                                                                 con.getReceiveStreamId()));
            packet.releasePayload();
            return;
        }
    }

    /**
     * <p>Whether a received RST packet belongs to this connection.
     * <p>A peer resets the stream it knows about, so the packet carries our
     * receive stream ID in its send stream ID field. Anything else is for a
     * different stream with the same peer - a connect attempt that was NACKed
     * and torn down, whose reset arrives late - and must not reset a live
     * connection that happens to be the one the packet is routed to.
     *
     * @param ourReceiveStreamId the stream ID this connection expects replies
     *                           on, 0 while the connection is still being built
     * @param packetSendStreamId the stream ID the RST packet was sent for
     * @return true to act on the packet, false to ignore it
     * @since 0.9.72+
     */
    static boolean resetForThisConnection(long ourReceiveStreamId,
                                          long packetSendStreamId) {
        return ourReceiveStreamId == packetSendStreamId;
    }

    /**
     * <p>The two stream IDs behind an ignored reset, as log segments.
     * <p>Both IDs are rendered in the same base64 form the packet dump lines
     * use, so a reader can match the dropped reset against the SYN or data line
     * it belongs to. They are not bracketed: the console linkifier reads a
     * bracketed token as a hash.
     *
     * @param packetSendStreamId the stream ID the RST packet was sent for
     * @param ourReceiveStreamId the stream ID this connection expects replies on
     * @return {@code "\n* "} continuation lines, never null
     * @since 0.9.72+
     */
    static String resetStreamClause(long packetSendStreamId,
                                    long ourReceiveStreamId) {
        return "\n* Packet send stream: " + Packet.toId(packetSendStreamId) +
               " * Our receive stream: " + Packet.toId(ourReceiveStreamId);
    }

    /**
     * <p>Verify the signature if necessary.
     *
     * @param packet the packet whose signature is checked
     * @param con the connection the packet arrived on; supplies the remote peer and key
     * @throws I2PException if the signature was necessary and it was invalid
     */
    private void verifySignature(Packet packet, Connection con) throws I2PException {
        // a packet claiming a different FROM than the connection's remote peer
        // is dropped before the signature is even considered
        Destination d1 = con.getRemotePeer();
        Destination d2 = packet.getOptionalFrom();
        if (d1 != null && d2 != null && !d1.equals(d2)) {
            packet.releasePayload();
            throw new I2PException("Received packet from WRONG destination on " + con);
        }
        // verify the signature if necessary
        if (con.getOptions().getRequireFullySigned() ||
            packet.isFlagSet(Packet.FLAG_SYNCHRONIZE | Packet.FLAG_CLOSE | Packet.FLAG_SIGNATURE_INCLUDED)) {
            // we need a valid signature
            SigningPublicKey spk = con.getRemoteSPK();
            // inbound SYNs are now verifed in ConnectionManager; Packet caches the result
            ByteArray ba = _cache.acquire();
            boolean sigOk = packet.verifySignature(_context, spk, ba.getData());
            // verifySignature() hashes the received buffer in place, or rebuilds
            // the packet into this one, so no stale bytes are read - skip the memset
            _cache.release(ba, false);
            if (!sigOk) {
                throw new I2PException("Received unsigned / forged packet: " + packet);
            }
        }
    }

    /**
     * <p>Determine if a packet should keep the connection choked.
     * Used for testing the unchoking decision logic.
     *
     * @param con the connection whose choked state is being decided
     * @param seqNum the packet sequence number
     * @param payloadSize the packet payload size
     * @return true if the connection should remain choked
     * @since 0.9.71+
     */
    static boolean shouldRemainChoked(Connection con, long seqNum, int payloadSize) {
        if (payloadSize <= 512)
            return true;
        long highestReady = con.getInputStream().getHighestReadyBlockId();
        boolean isContiguous = (seqNum == highestReady + 1);
        boolean enoughData = (con.getInputStream().getTotalReadySize() >= 512);
        return !(isContiguous || enoughData);
    }

}
