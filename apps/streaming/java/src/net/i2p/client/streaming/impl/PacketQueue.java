package net.i2p.client.streaming.impl;

import java.io.Closeable;
import java.io.IOException;
import java.util.ArrayList;
import java.util.Iterator;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import net.i2p.I2PAppContext;
import net.i2p.client.I2PSession;
import net.i2p.client.I2PSessionException;
import net.i2p.client.SendMessageOptions;
import net.i2p.client.SendMessageStatusListener;
import net.i2p.client.streaming.I2PSocketException;
import net.i2p.data.ByteArray;
import net.i2p.data.DataHelper;
import net.i2p.data.i2cp.MessageStatusMessage;
import net.i2p.util.ByteCache;
import net.i2p.util.Log;
import net.i2p.util.SimpleTimer2;

/**
 * <p>Queue out packets to be sent through the session.
 * Well, that's the theory at least... in practice we just
 * send them immediately with no blocking, since the
 * mode=bestEffort doesn't block in the SDK.
 * <p>
 * MessageOutputStream -&gt; ConnectionDataReceiver -&gt; Connection -&gt; PacketQueue -&gt; I2PSession.
 */
class PacketQueue implements SendMessageStatusListener, Closeable {
    /** <p>The app context. */
    private final I2PAppContext _context;
    /** <p>Logger for the packet queue. */
    private final Log _log;
    /** <p>Cache supplying the packet buffers. */
    private final ByteCache _cache = ByteCache.getInstance(128, 64*1024);
    /**
     * <p>Connections awaiting status, by message id. Each entry carries the
     * time it was added so the expiry sweep prunes by ENTRY age — pruning by
     * connection lifetime used to drop mappings for messages sent seconds
     * ago just because the connection was older than the threshold, and a
     * terminal failure status arriving afterwards then hit the unknown-
     * connection branch and skipped its soft-failure handling.
     */
    private final Map<Long, StatusEntry> _messageStatusMap;
    /** <p>True once the queue is shut down. */
    private volatile boolean _dead;

    /** <p>Flags of the first tags packet. */
    private static final int FLAGS_INITIAL_TAGS = Packet.FLAG_SYNCHRONIZE;
    /** <p>Flags of the final tags packet. */
    private static final int FLAGS_FINAL_TAGS = Packet.FLAG_CLOSE | Packet.FLAG_RESET | Packet.FLAG_ECHO;
    /** <p>Tags sent in the first packet. */
    private static final int INITIAL_TAGS_TO_SEND = 32;
    /** <p>Tags kept in hand before sending more. */
    private static final int MIN_TAG_THRESHOLD = 10;
    /** <p>Window share of the tags sent per packet. */
    private static final int TAG_WINDOW_FACTOR = 8;
    /** <p>Tags sent in the final packet. */
    private static final int FINAL_TAGS_TO_SEND = 4;
    /** <p>Tags left before the final packet. */
    private static final int FINAL_TAG_THRESHOLD = 2;
    /** <p>Interval of the expired message cleanup. */
    private static final long REMOVE_EXPIRED_TIME = (long) 67*1000;
    /**
     * <p>How long a message-status mapping stays in the map before the sweep
     * drops it, measured from the entry's own registration. Four sweep
     * intervals: I2CP reports terminal statuses for streaming sends well
     * inside that window, and an entry older than that can no longer expect
     * a status worth acting on.
     */
    private static final long STATUS_ENTRY_TTL_MS = 4 * REMOVE_EXPIRED_TIME;
    /** <p>True to request the send status callbacks. */
    private static final boolean ENABLE_STATUS_LISTEN = true;
    /** <p>Latitude allowed on the I2CP expiration times. */
    private static final long I2CP_EXPIRATION_ADJUST = Math.min(25, Connection.getMinResendDelay() / 4);

    /**
     * <p>Record every Nth send-size stat sample. Per-packet RateStat updates lock
     * each period's Rate; these size stats are display-only telemetry, so only
     * every Nth send is recorded, and the value is recorded unscaled. A uniform
     * sample has the same mean as the full series; scaling the value by the period
     * multiplied {@code getAverageValue()} by 16 while the event count stayed at
     * 1/16 of the sends, and the Tuner compares that mean against byte thresholds.
     * A ratio built from two of these counters is unaffected by the period, since
     * both sides are sampled the same way.
     */
    private static final int TELEMETRY_SAMPLE_PERIOD = 16;

    /**
     * <p>Messages a stream must have sent before its sends count toward the
     * data-phase loss stats.
     * <p>{@code stream.con.sendDuplicateSize / sendMessageSize} is the Tuner's
     * streaming loss input, and it gates 16 parameters. Measured on a live router
     * 2026-12-21 it read 134 / 604 = 0.222 against a {@code STREAM_LOSSY_RATE} of
     * 0.20, so every one of those decisions was on continuously - while the streams
     * producing it were not transfers. The router closed 1,484 connections a minute
     * having sent 2.412 messages each, 1.377 of them third-or-later transmissions:
     * handshakes and 2 KB fetches, retransmitting at 57 %. The long-lived streams
     * that were actually carrying data retransmitted 312 of 6,561 sends, 4.8 %.
     * <p>32 messages is two full initial windows at the shipped 16, so a stream that
     * has sent that many has had a round trip acknowledged and is transferring
     * something. It excludes the measured population of 2.4-message closes by a
     * factor of thirteen while keeping every fetch large enough for a
     * retransmission ratio to describe.
     */
    static final int DATA_PHASE_MIN_MESSAGES = 32;

    /**
     * <p>Pure decision: has this stream sent enough messages for its retransmission
     * rate to describe a transfer rather than a handshake?
     *
     * @param messagesSent distinct messages the stream has sent, so a stream that
     *                     has sent nothing is 0
     * @return true once the stream is past {@link #DATA_PHASE_MIN_MESSAGES}
     * @since 0.9.72+
     */
    static boolean isDataPhase(long messagesSent) {
        return messagesSent >= DATA_PHASE_MIN_MESSAGES;
    }

    /** <p>Sample counters for the per-packet size stats (one per call site). */
    private int _sendMsgSizeCnt;
    /** <p>Times a duplicate message size was seen. */
    private int _sendDupMsgSizeCnt;
    /**
     * <p>Send-time telemetry sample counter. The send parks while the I2CP write
     * queue is full, and a caller that holds the stream data lock across the
     * send blocks every writer on that stream for the whole of it, so the wait
     * has to be visible in the stats, not only in a warn line.
     */
    private int _sendTimeCnt;

    /**
     * <p>Opens the log, creates the status map and starts expiring old entries.
     *
     * @param context the application context, used for logging
     * @param timer timer used to schedule removal of expired status entries
     */
    public PacketQueue(I2PAppContext context, SimpleTimer2 timer) {
        _context = context;
        _log = context.logManager().getLog(PacketQueue.class);
        _messageStatusMap = new ConcurrentHashMap<>(16);
        new RemoveExpired(timer);
        // all createRateStats in ConnectionManager
    }

    /**
     * <p>Cannot be restarted.
     *
     * @since 0.9.14
     */
    public void close() {
        _dead = true;
        _messageStatusMap.clear();
    }

    /**
     * <p>Add a new packet to be sent out ASAP.
     * This updates the acks.
     * keys and tags disabled since dropped in {@link I2PSession}.
     *
     * @param packet the packet to send ahead of the queue, updating the acks
     * @return true if sent
     */
    public boolean enqueue(PacketLocal packet) {
         if (_dead) {return false;}

         if (packet.writeReleased()) {
             if (_log.shouldDebug()) {_log.debug("Not resending packet " + packet);}
             return false;
         }

         Connection con = packet.getConnection();
         if (con != null) {con.getInputStream().updateAcks(packet);} // this updates the ack/nack fields

         ByteArray ba = _cache.acquire();
         byte[] buf = ba.getData();

         long begin = 0;
         long end = 0;
         boolean sent = false;
         boolean isLogged = false;
         long enqueueStart = _context.clock().now();
         try {
             int size = 0;
             // The check and the serialize are one critical section on the
             // packet's monitor. releasePayload() hands the payload buffer back
             // to the shared pool, and a copy started after a separate check can
             // be overtaken by the buffer's next owner, which writes a different
             // payload into it mid-copy - a corrupted retransmit.
             synchronized (packet) {
                 if (packet.writeReleased()) {return false;}
                 if (packet.shouldSign()) {size = packet.writeSignedPacket(buf, 0);}
                 else {size = packet.writePacket(buf, 0);}
             }

             // last chance to short circuit...
              if (packet.writeReleased()) {return false;}

              // this should not block!
             begin = _context.clock().now();
             long expires = 0;
             int pktTimeout = packet.getTimeout();
             if (pktTimeout > 0) {
                 // we want the router to expire it a little before we do,
                 // so if we retransmit, it will use a new tunnel/lease combo
                 // If we are really close to the timeout already, give this packet
                 // a chance to be sent, but it's likely to be dropped on the
                 // router side if we're running this far behind.
                 expires = Math.max(begin + pktTimeout - I2CP_EXPIRATION_ADJUST, begin + 25);
             }
             SendMessageOptions options = new SendMessageOptions();
             if (expires > 0)
                 options.setDate(expires);
             boolean listenForStatus = false;
             // FINAL trumps INITIAL, in the case of SYN+CLOSE
             if (packet.isFlagSet(FLAGS_FINAL_TAGS)) {
                 if (packet.isFlagSet(Packet.FLAG_ECHO)) {
                     // Send LS for PING, not for PONG
                     if (packet.getSendStreamId() <= 0)  // pong
                         options.setSendLeaseSet(false);
                 } else {
                    options.setSendLeaseSet(false);
                }
                if (con != null) {
                    if (con.isInbound() && con.getLifetime() < 2*60*1000)
                        options.setSendLeaseSet(false);
                    else if (ENABLE_STATUS_LISTEN)
                        listenForStatus = true;
                }
                int sendTags = FINAL_TAGS_TO_SEND;
                int tagThresh = FINAL_TAG_THRESHOLD;
                if (con != null) {
                    ConnectionOptions copts = con.getOptions();
                    int cSendTags = copts.getTagsToSend();
                    int cTagThresh = copts.getTagThreshold();
                    if (cSendTags < sendTags)
                        sendTags = cSendTags;
                    if (cTagThresh < tagThresh)
                        tagThresh = cTagThresh;
                }
                options.setTagsToSend(sendTags);
                options.setTagThreshold(tagThresh);
                // CLOSE, RESET, and PING packets unlikely to have a large payload
                // and most of the rest of the packet is uncompressible: stream ids, signature
                options.setGzip(packet.getPayloadSize() > 50);
            } else if (packet.isFlagSet(FLAGS_INITIAL_TAGS)) {
                if (con != null) {
                    if (con.isInbound())
                        options.setSendLeaseSet(false);
                    else if (ENABLE_STATUS_LISTEN)
                        listenForStatus = true;
                }
                int sendTags = INITIAL_TAGS_TO_SEND;
                int tagThresh = MIN_TAG_THRESHOLD;
                if (con != null) {
                    ConnectionOptions copts = con.getOptions();
                    int cSendTags = copts.getTagsToSend();
                    int cTagThresh = copts.getTagThreshold();
                    if (cSendTags < sendTags)
                        sendTags = cSendTags;
                    if (cTagThresh < tagThresh)
                        tagThresh = cTagThresh;
                }
                options.setTagsToSend(sendTags);
                options.setTagThreshold(tagThresh);
                // SYN packets are likely to have compressible payload, even if
                // conn gzip option is false (e.g. snark bitfield, HTTP headers).
                // If they don't have a large payload, most of the rest of the packet
                // is uncompressible: stream ids, destination and signature
                options.setGzip(packet.getPayloadSize() > 50);
                // First transmission of an outbound SYN starts a new connection.
                // Ask the router to prefer a different outbound tunnel so a retry
                // does not ride the same (possibly sick) tunnel that stalled the
                // previous connection. Only the FIRST send carries the marker:
                // a retransmitted SYN (numSends > 1) reuses the already rotated
                // tunnel, so the handover settles before any data flows and an
                // in-flight download is never disturbed.
                if (con != null && !con.isInbound() && packet.getSequenceNum() == 0 && packet.getNumSends() <= 1)
                    options.setFreshConnection(true);
                options.setGzip(packet.getPayloadSize() > 50);
            } else {
                   if (con != null) {
                      if (con.isInbound() && con.getLifetime() < 2*60*1000)
                          options.setSendLeaseSet(false);
                      else if (ENABLE_STATUS_LISTEN)
                          listenForStatus = true;
                      // increase threshold with higher window sizes to prevent stalls
                    // after tag delivery failure
                    ConnectionOptions copts = con.getOptions();
                    int wdw = copts.getWindowSize();
                    int thresh = Math.max(MIN_TAG_THRESHOLD, wdw * TAG_WINDOW_FACTOR);
                    int cTagThresh = copts.getTagThreshold();
                    if (cTagThresh < thresh)
                        thresh = cTagThresh;
                    options.setTagThreshold(thresh);
                }
            }
            // After a soft failure (NO_TUNNELS, etc.), rotate the tunnel
            // on the next data send so the stalled download gets a fresh
            // outbound tunnel instead of retrying the same sick one.
            // Only the first packet triggers rotation; subsequent packets
            // reuse the already rotated tunnel (same as SYN semantics).
            if (con != null && con.consumeNextSendFreshConnection()) {
                options.setFreshConnection(true);
            }
            I2PSession session = packet.getSession();
            if (listenForStatus) {
                long id = session.sendMessage(packet.getTo(), buf, 0, size,
                                 I2PSession.PROTO_STREAMING, packet.getLocalPort(), packet.getRemotePort(),
                                 options, this);
                _messageStatusMap.put(Long.valueOf(id), new StatusEntry(con, _context.clock().now()));
                sent = true;
            } else {
                sent = session.sendMessage(packet.getTo(), buf, 0, size,
                                 I2PSession.PROTO_STREAMING, packet.getLocalPort(), packet.getRemotePort(),
                                 options);
            }
            end = _context.clock().now();

            if ((end-begin > 1000) && (_log.shouldWarn()))
                _log.warn("Slow message delivery in " + (end - begin) + "ms -> Sent to [" +
                          packet.getTo().calculateHash().toShortBase32() + ']' +
                          packet.formatAsString(false));

            // Sampled every TELEMETRY_SAMPLE_PERIOD sends to keep the hot path
            // cheap, and recorded unscaled. A uniform sample has the same average
            // as the full series; scaling the value by the period multiplied
            // getAverageValue() by 16, and the Tuner compares that against byte
            // thresholds - a "large message" is over 1000 bytes - so a 63-byte
            // message read as large and the small-message branch became
            // unreachable. The event count is 1/16 of the sends, which is what
            // the Tuner's loss-rate ratio needs: dupEvents / sendEvents, sampled
            // on both sides, so the sampling cancels out.
            if ((++_sendTimeCnt & (TELEMETRY_SAMPLE_PERIOD - 1)) == 0)
                _context.statManager().addRateData("stream.con.sendMessageTime", end - begin);

            // Phase gate for the loss pair the Tuner steers its streaming
            // parameters from - see DATA_PHASE_MIN_MESSAGES. Both halves of the
            // data-phase pair are gated and sampled identically, so their ratio is
            // the retransmission rate of streams that are transferring something.
            boolean dataPhase = con != null && isDataPhase(1 + con.getLastSendId());

            if ((++_sendMsgSizeCnt & (TELEMETRY_SAMPLE_PERIOD - 1)) == 0) {
                _context.statManager().addRateData("stream.con.sendMessageSize", size,
                                                   packet.getLifetime());
                if (dataPhase) {
                    _context.statManager().addRateData("stream.con.dataSendMessageSize", size,
                                                       packet.getLifetime());
                }
            }
            long lifetime = packet.getLifetime();
            // Deliberate, and the Tuner is calibrated to it: incrementSends()
            // runs after a successful send, so numSends is the count of
            // completed earlier sends, and > 1 means "third transmission on".
            // A packet resent exactly once is not counted, which makes
            // sendDuplicateSize / sendMessageSize a conservative estimate of
            // retransmission pressure — Tuner.streamingLossRate() says so, and
            // its STREAM_LOSSY_RATE threshold assumes that conservatism.
            // Loosening this gate to >= 1 retunes every streaming parameter
            // that reads the loss rate.
            if (packet.getNumSends() > 1) {
                if ((++_sendDupMsgSizeCnt & (TELEMETRY_SAMPLE_PERIOD - 1)) == 0) {
                    _context.statManager().addRateData("stream.con.sendDuplicateSize", size,
                                                       lifetime);
                    // The same sample split by phase, so the two event counts add
                    // up to the all-traffic count and the split can be checked
                    // against the old stat rather than trusted. A packet whose
                    // connection is already gone has no phase to read, and is left
                    // to the all-traffic stat rather than guessed into one half.
                    if (con != null) {
                        if (dataPhase) {
                            _context.statManager().addRateData(
                                "stream.con.dataSendDuplicateSize", size, lifetime);
                        } else {
                            _context.statManager().addRateData(
                                "stream.con.smallDuplicateSize", size, lifetime);
                        }
                    }
                }
            }

            if (con != null) {
                con.incrementBytesSent(size);
                // Same gate and same reason as the duplicate stat above.
                if (packet.getNumSends() > 1) {
                    con.incrementDupMessagesSent(1);
                    con.incrementDupBytesSent(packet.getPayloadSize());
                }
            }
        } catch (I2PSessionException ise) {
            // Counted on every drop, logged once per burst: a session that closed
            // while packets were queued drops its whole backlog through here, and
            // the throttle collapses the repeats into one line naming how many it
            // swallowed.
            _context.statManager().addRateData("stream.con.sendDropped", 1);
            // The bytes as well as the event. The count says a stream lost a
            // packet; the size says how much of the transfer was thrown away, and
            // a dropped 16 KB packet and a dropped 63-byte one are one event each.
            _context.statManager().addRateData("stream.con.sendDroppedBytes", packet.getPayloadSize());
            _log.warnThrottled("streaming-send-dropped",
                               "Unable to send a packet to [" +
                               packet.getTo().calculateHash().toShortBase32() +
                               "] -> Dropped" +
                               // The reason and the packet's own fields on one
                               // continuation line: the row leads with the event, and
                               // the breakdown follows it.
                               "\n* Error: " + DataHelper.messageOf(ise) + packet.formatInline());
            isLogged = true;
        } finally {
            // writePacket() overwrites every byte sendMessage() reads, so skip the memset
            _cache.release(ba, false);
        }

        long enqueueElapsed = _context.clock().now() - enqueueStart;
        // One row per SYN, and a SYN is every connect - 799 of them in one
        // 62-minute window, each carrying a packet dump. Guarded so a router at
        // the default level builds neither the timing nor the dump.
        if (packet.isFlagSet(Packet.FLAG_SYNCHRONIZE) && _log.shouldDebug()) {
            _log.debugThrottled("streaming-syn-enqueue",
                                "SYN packet enqueue -> Sent: " + sent + " * Elapsed: " +
                                enqueueElapsed + "ms" + packet.formatAsString(false));
        }

        if (!sent) {
            if (_log.shouldWarn() && !isLogged) {_log.warn("Packet send failed -> Not sent" + packet.formatAsString(false));}
            if (con != null) {
                con.setDisconnectCause(Connection.CAUSE_SEND_FAILED);
                con.disconnect(false);
            } // handle race on b0rk
        } else {
            packet.incrementSends();
            if (con != null && _log.shouldDebug()) {
                String suffix = "Window size: " + con.getOptions().getWindowSize() + " messages * RTO: " + con.getOptions().getRTO() + "ms";
                con.getConnectionManager().getPacketHandler().displayPacket(packet, "SEND", suffix);
            }
            if (I2PSocketManagerFull.pcapWriter != null &&
                _context.getBooleanProperty(I2PSocketManagerFull.PROP_PCAP))
                packet.logTCPDump();
        }

        if ( (packet.getSequenceNum() == 0) && (!packet.isFlagSet(Packet.FLAG_SYNCHRONIZE)) ) {
            // ack only, so release it asap
            packet.releasePayload();
        } else if (packet.isFlagSet(Packet.FLAG_ECHO) && !packet.isFlagSet(Packet.FLAG_SIGNATURE_INCLUDED) ) {
            // pong
            packet.releasePayload();
        } else if (packet.isFlagSet(Packet.FLAG_RESET)) {
            // reset
            packet.releasePayload();
        }
        return sent;
    }

    /**
     * <p>Pure decision: does this router-side send failure mean the outbound tunnel
     * carrying the message is the thing to replace before retransmitting it?
     * <p>The retransmit path arms a fresh outbound tunnel along with the
     * retransmit, and for most soft failures that is the right guess: no tunnels,
     * an expired message and a local queue overflow are all about the tunnel or
     * the path into it. A missing LeaseSet is not - the router has no lease to
     * send to, and a different outbound tunnel reaches the same missing lease.
     * The fix is the LeaseSet fetch the router has already started.
     * <p>Measured live on 2026-12-04: 714 No-LeaseSet statuses in a 43-minute
     * window, the largest single send failure this router saw, each one spending
     * a tunnel rotation while its client pools timed out 245 builds in the same
     * window.
     *
     * @param status the status code, as defined in {@link MessageStatusMessage}
     * @return true if the retransmit should go out a different outbound tunnel
     * @since 0.9.72+
     */
    static boolean softFailureMeansBadTunnel(int status) {
        return status != MessageStatusMessage.STATUS_SEND_FAILURE_NO_LEASESET;
    }

    /**
     * <p>Pure decision: does this router-side send failure mean the packet has to go
     * again now, rather than whenever the retransmit timer next fires?
     * <p>The five unconditional codes are the ones where the router says the
     * message did not leave: a guaranteed-delivery failure, no tunnels, an
     * expired message, a local queue overflow, and a missing LeaseSet. Waiting a
     * full RTO to send another copy spends a whole round trip of a handshake on a
     * fact the router has already told us.
     * <p>A best-effort failure is only definite for a connection that is still
     * opening. Its next send is the SYN, and a SYN the router dropped is the same
     * event as a guaranteed failure of that SYN: measured live on 2026-12-06, 22
     * failed connects to one destination carried 7 of these statuses, each one
     * logged, dropped from the status map, and left to wait out the SYN interval
     * before another probe went out. An established stream keeps the old
     * behaviour - its next resend is already armed at the RTO, and rotating a
     * working tunnel on a report that guarantees nothing costs more than the wait.
     *
     * @param status the status code, as defined in {@link MessageStatusMessage}
     * @param connectPhase true while nothing has been acknowledged on the
     *                     connection yet, so the packet in question is a SYN
     * @return true if the connection should schedule a retransmit immediately
     * @since 0.9.72+
     */
    static boolean softFailureResendsNow(int status, boolean connectPhase) {
        switch (status) {
            case MessageStatusMessage.STATUS_SEND_GUARANTEED_FAILURE:
            case MessageStatusMessage.STATUS_SEND_FAILURE_NO_TUNNELS:
            case MessageStatusMessage.STATUS_SEND_FAILURE_EXPIRED:
            case MessageStatusMessage.STATUS_SEND_FAILURE_LOCAL:
            case MessageStatusMessage.STATUS_SEND_FAILURE_NO_LEASESET:
                return true;
            case MessageStatusMessage.STATUS_SEND_BEST_EFFORT_FAILURE:
                return connectPhase;
            default:
                return false;
        }
    }

    /**
     * <p>Retransmit after a router-side send failure, replacing the outbound tunnel
     * first when the failure implicates the tunnel
     * ({@link #softFailureMeansBadTunnel(int)}).
     *
     * @param con the connection whose message failed, not null
     * @param status the status code that triggered the retransmit
     * @since 0.9.72+
     */
    private static void retransmitAfterSoftFailure(Connection con, int status) {
        con.scheduleSoftFailureRetransmit();
        if (!softFailureMeansBadTunnel(status)) {
            con.clearNextSendFreshConnection();
        }
    }

    /**
     * <p>SendMessageStatusListener interface
     * <p>
     * Tell the client of an update in the send status for a message
     * previously sent with {@link net.i2p.client.I2PSession#sendMessage}.
     * Multiple calls for a single message ID are possible.
     *
     * @param session the session reporting the new status, not otherwise consulted
     * @param msgId message number returned from a previous sendMessage() call
     * @param status of the message, as defined in {@link MessageStatusMessage} and this class.
     * @since 0.9.14
     */
    public void messageStatus(I2PSession session, long msgId, int status) {
         if (_dead) {return;}
         Long id = Long.valueOf(msgId);
         StatusEntry entry = _messageStatusMap.get(id);
         Connection con = entry != null ? entry._con : null;
         if (con == null) {
             // A status for a message already completed (its map entry was removed on the
             // prior terminal status) or never tracked locally. Benign under load — the
             // router may return a second status for a message we already resolved — so
             // INFO rather than WARN to avoid flooding the log with late duplicates.
             _log.infoThrottled("statusNoConnection",
                    statusRow("Status for a connection we no longer track", status,
                              msgId, null));
             return;
         }

         _log.infoThrottled("statusReceived",
                            statusRow("Message status received", status, msgId,
                                      con.shortLabel()));

          switch (status) {
             case MessageStatusMessage.STATUS_SEND_BEST_EFFORT_FAILURE:
                 // Best effort delivery failed — not guaranteed, may be transient
                 // Throttled: peers send these often enough to bury the log.
                 // The router guarantees nothing either way, so what the status
                 // means depends on the connection - see softFailureResendsNow().
                 final boolean connectPhase = con.getHighestAckedThrough() < 0;
                 _log.warnThrottled("statusBestEffortFail",
                                    statusRow("Best-effort delivery failed",
                                              connectPhase ? "Retransmit scheduled"
                                                           : "Left to the retransmit timer",
                                              status, msgId, con.shortLabel()));
                 _messageStatusMap.remove(id);
                 if (softFailureResendsNow(status, connectPhase)) {
                     retransmitAfterSoftFailure(con, status);
                 }
                 break;
             case MessageStatusMessage.STATUS_SEND_GUARANTEED_FAILURE:
                 // Guaranteed delivery failed — message definitely not sent, trigger retransmit
                 _log.warnThrottled("statusGuaranteedFail",
                                    statusRow("Guaranteed delivery failed", status, msgId,
                                              con.shortLabel()));
                 _messageStatusMap.remove(id);
                 retransmitAfterSoftFailure(con, status);
                 break;
            // no tunnels may fix itself, trigger immediate retransmit
            case MessageStatusMessage.STATUS_SEND_FAILURE_NO_TUNNELS:
            // probably took a long time to open the tunnel, trigger immediate retransmit
            case MessageStatusMessage.STATUS_SEND_FAILURE_EXPIRED:
            // overflow in router-side I2CP queue, sent as of 0.9.29, trigger immediate retransmit
            case MessageStatusMessage.STATUS_SEND_FAILURE_LOCAL:
                _log.warnThrottled("statusSoftFail",
                    statusRow("Soft failure, retransmit scheduled", status, msgId,
                              con.shortLabel()));
                _messageStatusMap.remove(id);
                retransmitAfterSoftFailure(con, status);
                break;

            case MessageStatusMessage.STATUS_SEND_FAILURE_NO_LEASESET:
                // Immediate retransmit so the message goes out on a new
                // tunnel/lease combo once the LS fetch completes, rather
                // than waiting for the full RTO (which can be 3-15s).
                // Routine for a first contact to a destination not yet in the
                // router netDB; the retransmit succeeds once the LeaseSet is
                // fetched, so INFO (not WARN) keeps observability without
                // treating expected network provisioning as an error.
                // Throttled per connection: a first contact to a destination the
                // router's netDB has not fetched yet retransmits on every pass,
                // and one destination produced 3,141 identical rows in 75 minutes.
                _log.infoThrottled("statusNoLeaseSet-" + con.shortLabel(),
                                   statusRow("No LeaseSet for the destination", status, msgId,
                                             con.shortLabel()));
                _messageStatusMap.remove(id);
                // Retransmit, but keep the outbound tunnel: the missing lease is
                // the failure, and another tunnel reaches the same missing lease.
                // The router now holds the message while its search runs, so a
                // second report means the search has failed again - a connect that
                // has been told so repeatedly is not going to be rescued by a
                // third SYN, and 56% of the failed connects in one 62-minute
                // window were this, at 9.4 SYNs and 16-61s each.
                if (!con.reportNoLeaseSetStatus()) {
                    retransmitAfterSoftFailure(con, status);
                }
                break;

            case MessageStatusMessage.STATUS_SEND_FAILURE_ROUTER:
            case MessageStatusMessage.STATUS_SEND_FAILURE_NETWORK:
            case MessageStatusMessage.STATUS_SEND_FAILURE_BAD_SESSION:
            case MessageStatusMessage.STATUS_SEND_FAILURE_BAD_MESSAGE:
            case MessageStatusMessage.STATUS_SEND_FAILURE_BAD_OPTIONS:
            case MessageStatusMessage.STATUS_SEND_FAILURE_OVERFLOW:
            case MessageStatusMessage.STATUS_SEND_FAILURE_LOCAL_LEASESET:
            case MessageStatusMessage.STATUS_SEND_FAILURE_UNSUPPORTED_ENCRYPTION:
            case MessageStatusMessage.STATUS_SEND_FAILURE_DESTINATION:
            case MessageStatusMessage.STATUS_SEND_FAILURE_BAD_LEASESET:
            case MessageStatusMessage.STATUS_SEND_FAILURE_EXPIRED_LEASESET:
            case MessageStatusMessage.STATUS_SEND_FAILURE_LOOPBACK:
            case SendMessageStatusListener.STATUS_CANCELLED:
                if (con.getHighestAckedThrough() >= 0) {
                    // a retxed SYN succeeded before the first SYN failed
                    _log.warnThrottled("statusHardFailConnected",
                                       statusRow("Hard failure while already connected",
                                                 status, msgId, con.shortLabel()));
                } else if (!con.getIsConnected() || con.getHighestAckedThrough() < 0) {
                    _log.warnThrottled("statusHardFailClosed",
                                       statusRow("Hard failure while already closed",
                                                 status, msgId, con.shortLabel()));
                } else {
                    _log.warnThrottled("statusHardFail",
                        statusRow("Hard failure", status, msgId, con.shortLabel()));
                    _messageStatusMap.remove(id);
                    IOException ioe = new I2PSocketException(status);
                    con.getOutputStream().streamErrorOccurred(ioe);
                    con.getInputStream().streamErrorOccurred(ioe);
                    con.setConnectionError(ioe.getLocalizedMessage());
                    con.disconnect(false);
                }
                break;

            case MessageStatusMessage.STATUS_SEND_FAILURE_META_LEASESET:
                // Meta-leaseset unavailable: treat as transport failure, disconnect
                _messageStatusMap.remove(id);
                IOException ioe = new I2PSocketException(status);
                con.getOutputStream().streamErrorOccurred(ioe);
                con.getInputStream().streamErrorOccurred(ioe);
                con.setConnectionError(ioe.getLocalizedMessage());
                con.disconnect(false);
                break;

            case MessageStatusMessage.STATUS_SEND_BEST_EFFORT_SUCCESS:
            case MessageStatusMessage.STATUS_SEND_GUARANTEED_SUCCESS:
            case MessageStatusMessage.STATUS_SEND_SUCCESS_LOCAL:
                _log.infoThrottled("statusSuccess",
                    statusRow("Delivery succeeded", status, msgId, con.shortLabel()));
                _messageStatusMap.remove(id);
                break;

            case MessageStatusMessage.STATUS_SEND_ACCEPTED:
                _log.infoThrottled("statusAccepted",
                    statusRow("Send accepted", status, msgId, con.shortLabel()));
                break;

            default:
                _log.warnThrottled("statusUnknown",
                    statusRow("Unrecognized status", status, msgId, con.shortLabel()));
                _messageStatusMap.remove(id);
                break;
        }
    }

    /**
     * <p>What a message-status number means, in words, for the row that reports it.
     * <p>The status is one byte off the wire and every row used to print it as
     * {@code status (20)}: the reader had to know that 20 is
     * {@link MessageStatusMessage#STATUS_SEND_FAILURE_EXPIRED_LEASESET}, and the
     * number says nothing at all to anyone who does not. The words carry the
     * finding; the number stays beside them, as {@code (Status: 20)}, so a row is
     * still greppable by code.
     * <p>Each phrase is the condition the constant documents, not its name -
     * {@code "The destination's LeaseSet has expired"}, not "EXPIRED LEASESET",
     * which is a constant a reader would have to look up.
     *
     * @param status the {@link MessageStatusMessage} STATUS_ constant received
     * @return the condition in words, capitalized to follow an arrow, never empty
     * @since 0.9.72+
     */
    static String statusWords(int status) {
        switch (status) {
            case MessageStatusMessage.STATUS_AVAILABLE: return "The destination is available";
            case MessageStatusMessage.STATUS_SEND_ACCEPTED: return "The router took the message";
            case MessageStatusMessage.STATUS_SEND_BEST_EFFORT_SUCCESS:
                return "Best-effort delivery succeeded";
            case MessageStatusMessage.STATUS_SEND_GUARANTEED_SUCCESS:
                return "Guaranteed delivery succeeded";
            case MessageStatusMessage.STATUS_SEND_BEST_EFFORT_FAILURE:
                return "Best-effort delivery failed";
            case MessageStatusMessage.STATUS_SEND_GUARANTEED_FAILURE:
                return "Delivery failed, cause unknown";
            case MessageStatusMessage.STATUS_SEND_SUCCESS_LOCAL:
                return "A local destination received it";
            case MessageStatusMessage.STATUS_SEND_FAILURE_LOCAL:
                return "A local destination refused it";
            case MessageStatusMessage.STATUS_SEND_FAILURE_ROUTER:
                return "The router is not ready or has shut down";
            case MessageStatusMessage.STATUS_SEND_FAILURE_NETWORK:
                return "The peer has no network connectivity";
            case MessageStatusMessage.STATUS_SEND_FAILURE_BAD_SESSION:
                return "The destination has no such session";
            case MessageStatusMessage.STATUS_SEND_FAILURE_BAD_MESSAGE:
                return "The message payload is invalid";
            case MessageStatusMessage.STATUS_SEND_FAILURE_BAD_OPTIONS:
                return "The message options are invalid";
            case MessageStatusMessage.STATUS_SEND_FAILURE_OVERFLOW:
                return "A router queue was full";
            case MessageStatusMessage.STATUS_SEND_FAILURE_EXPIRED:
                return "The message expired before it was sent";
            case MessageStatusMessage.STATUS_SEND_FAILURE_LOCAL_LEASESET:
                return "Our own LeaseSet is not usable";
            case MessageStatusMessage.STATUS_SEND_FAILURE_NO_TUNNELS:
                return "No tunnel was available to send on";
            case MessageStatusMessage.STATUS_SEND_FAILURE_UNSUPPORTED_ENCRYPTION:
                return "The destination uses encryption we cannot speak";
            case MessageStatusMessage.STATUS_SEND_FAILURE_DESTINATION:
                return "The destination is not usable";
            case MessageStatusMessage.STATUS_SEND_FAILURE_BAD_LEASESET:
                return "The destination's LeaseSet is not usable";
            case MessageStatusMessage.STATUS_SEND_FAILURE_EXPIRED_LEASESET:
                return "The destination's LeaseSet has expired";
            case MessageStatusMessage.STATUS_SEND_FAILURE_NO_LEASESET:
                return "The destination's LeaseSet was not found";
            case MessageStatusMessage.STATUS_SEND_FAILURE_META_LEASESET:
                return "The destination has only a meta LeaseSet";
            case MessageStatusMessage.STATUS_SEND_FAILURE_LOOPBACK:
                return "We sent the message to ourselves";
            default: return "A status this version does not know";
        }
    }

    /**
     * <p>The row every {@code messageStatus()} report writes: what happened, what the
     * router's status code means, the code itself for grepping, and who it was about.
     * <p>Hand-joined, the status words and the code sat in the head's sentence and the
     * message ID and the connection always started a line of their own, even when the
     * whole row fit on one - a soft-failure row under 30 characters cost two lines, and
     * the 161-character best-effort row put its reason in the middle of nothing.
     *
     * @param head the finding up to the arrow, never null
     * @param status the status code the router reported, as defined in
     *               {@link MessageStatusMessage}
     * @param msgId the message the router reported on
     * @param connection the connection labelled as {@code Connection.shortLabel()}
     *                   renders it, null when no connection is known
     * @return the row, packed onto as few lines as the column holds, never null
     * @since 0.9.72+
     */
    static String statusRow(String head, int status, long msgId, String connection) {
        return statusRow(head, statusWords(status), status, msgId, connection);
    }

    /**
     * <p>The same row with the outcome written by the caller in place of the words the
     * status code maps to. A report whose head already names the status - the
     * best-effort failure row says which kind it is - would otherwise print the same
     * phrase twice in one row, once in the head and once as the first segment.
     *
     * @param head the finding up to the arrow, never null
     * @param outcome what this router did about the status, as the segment after the
     *                arrow, never null
     * @param status the status code the router reported, as defined in
     *               {@link MessageStatusMessage}
     * @param msgId the message the router reported on
     * @param connection the connection labelled as {@code Connection.shortLabel()}
     *                   renders it, null when no connection is known
     * @return the row, packed onto as few lines as the column holds, never null
     * @since 0.9.72+
     */
    static String statusRow(String head, String outcome, int status, long msgId,
                            String connection) {
        List<String> segs = new ArrayList<>(4);
        segs.add(outcome);
        segs.add("Status: " + status);
        segs.add("MsgID: " + msgId);
        if (connection != null && !connection.isEmpty())
            segs.add(connection);
        return Log.packRow(head + " ->", segs);
    }

    /**
     * <p>Check for expired message states, without wastefully setting a timer for each.
     * @since 0.9.14
     */
    private class RemoveExpired extends SimpleTimer2.TimedEvent {

        /**
         * <p>Timer for the scheduled removal.
         * @param timer the scheduler this task registers with
         */
        public RemoveExpired(SimpleTimer2 timer) {
             super(timer, REMOVE_EXPIRED_TIME);
        }

        /**
         * <p>Remove expired message status entries and reschedule. Entries are
         * pruned by their own age, not by the connection's lifetime — a
         * long-lived connection's recent sends must keep their status
         * mapping until the status arrives or the entry itself ages out.
         */
        public void timeReached() {
            if (_dead)
                return;
            if (!_messageStatusMap.isEmpty()) {
                long now = _context.clock().now();
                for (Iterator<StatusEntry> iter = _messageStatusMap.values().iterator(); iter.hasNext(); ) {
                    StatusEntry se = iter.next();
                    Connection con = se._con;
                    if (!con.getIsConnected() || now - se._addedOn > STATUS_ENTRY_TTL_MS)
                        iter.remove();
                }
            }
            schedule(REMOVE_EXPIRED_TIME);
        }
    }

    /**
     * <p>One entry in {@link #_messageStatusMap}: the connection awaiting a
     * send status, plus the clock time the mapping was created so the expiry
     * sweep can age out the entry itself.
     */
    private static class StatusEntry {
        /** <p>The connection that sent the message. */
        final Connection _con;
        /** <p>Context clock ms when the mapping was registered. */
        final long _addedOn;

        /**
         * <p>Wrap a connection with its registration time.
         *
         * @param con the connection awaiting the send status
         * @param addedOn context clock ms when the mapping was registered
         */
        StatusEntry(Connection con, long addedOn) {
            _con = con;
            _addedOn = addedOn;
        }
    }
}
