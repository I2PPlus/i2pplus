package net.i2p.client.streaming.impl;

import java.text.SimpleDateFormat;
import java.util.Date;
import java.util.Locale;
import net.i2p.I2PAppContext;
import net.i2p.I2PException;
import net.i2p.data.ByteArray;
import net.i2p.data.DataHelper;
import net.i2p.data.Destination;
import net.i2p.data.SigningPublicKey;
import net.i2p.util.ByteCache;
import net.i2p.util.Log;

/**
 * <p>Handles incoming packets by dispatching them to the appropriate connection,
 * server socket, or responding with a reset (RST) packet if no valid connection is found.
 * <p>
 * Packet flow:
 * I2PSession -&gt; MessageHandler -&gt; PacketHandler -&gt; ConnectionPacketHandler -&gt; MessageInputStream.
 */
class PacketHandler {
    /** <p>The manager whose packets are handled. */
    private final ConnectionManager manager;
    /** <p>The context the handler runs in. */
    private final I2PAppContext context;
    /** <p>Logger for this class. */
    private final Log log;
    /**
     * <p>Pooled buffers for signature-verify scratch. 4 KiB is enough for the SYN
     * and PING rebuilds done here, which carry no payload, and
     * {@link Packet#verifyWithKey} allocates its own array when a rebuild is
     * larger, so nothing is lost by sizing the pool to the common case.
     * {@link ByteCache} keys its caches by entry size, so this one is shared
     * with the connection-level verify caches; the 32 KiB pool this replaces
     * could hold up to 4 MB of idle buffers on its own.
     */
    private final ByteCache cache = ByteCache.getInstance(128, 4 * 1024);

    /**
     * <p>Property limiting the number of inbound packet receive workers per
     * connection manager.  Unset or invalid values fall back to the platform
     * core count.
     * @since 0.9.71
     */
    static final String PROP_RECEIVE_WORKERS = "i2p.streaming.receiveWorkerThreads";

    /**
     * <p>Upper bound on inbound receive workers per manager.
     * @since 0.9.71
     */
    static final int MAX_RECEIVE_WORKERS = 8;

    /**
     * <p>Per-shard inbound queue capacity.  A full queue back-pressures the
     * session notifier thread rather than dropping or reordering packets.
     * @since 0.9.71
     */
    static final int RECEIVE_QUEUE_CAPACITY = 64;

    /**
     * <p>Sharded dispatcher for known-connection packets, created lazily on the
     * first inbound packet and shut down with the manager.  Guarded by the
     * volatile field + double-checked locking in {@link #getDispatcher}.
     */
    private volatile PacketDispatcher _dispatcher;

    /** <p>Formatter for the date in packet options. */
    private static final ThreadLocal<SimpleDateFormat> DATE_FORMAT = ThreadLocal.withInitial(
        () -> new SimpleDateFormat("HH:mm:ss.SSS", Locale.US));

    /**
     * <p>Stores the context and manager, and opens the logger for the class.
     *
     * @param ctx the app context used for logging, properties and packet verification
     * @param mgr the connection manager whose connections dispatch inbound packets
     */
    public PacketHandler(I2PAppContext ctx, ConnectionManager mgr) {
        this.manager = mgr;
        this.context = ctx;
        this.log = ctx.logManager().getLog(PacketHandler.class);
    }

    /**
     * <p>Receives a packet and dispatches it to the appropriate handler.
     *
     * @param packet the packet to process
     */
    void receivePacket(Packet packet) {
        receivePacketDirect(packet, true);
    }

    /**
     * <p>Processes the packet immediately, optionally queuing if no connection is found.
     *
     * @param packet          the packet to process
     * @param queueIfNoConn   queue the packet if no matching connection exists
     */
    void receivePacketDirect(Packet packet, boolean queueIfNoConn) {
        long sendId = packet.getSendStreamId();
        Connection con = (sendId > 0) ? manager.getConnectionByInboundId(sendId) : null;

        if (con != null) {
            if (log.shouldDebug())
                displayPacket(packet, "RECV", "WSIZE " + con.getOptions().getWindowSize() + "; RTO " + con.getOptions().getRTO());
            dispatchKnownConnection(con, packet, sendId);
        } else {
            if (log.shouldDebug())
                displayPacket(packet, "UNKN", null);
            receiveUnknownConnection(packet, sendId, queueIfNoConn);
        }
    }

    /**
     * <p>Offload (con, packet) to the shard owning the connection.  Per-connection
     * FIFO ordering is preserved (a connection always maps to one worker) while
     * packets for different connections run in parallel, so a slow connection or
     * signature work no longer stalls the session notifier thread for all other
     * connections on the same destination.  If the shard's queue is full the
     * notifier waits for space (the same blocking behaviour as processing the
     * packet synchronously), so a packet is never dropped for want of queue
     * space, and a connection always maps to the same shard, so it is never
     * reordered.
     * <p>
     * Two exits do drop a packet, both rare and both releasing the payload
     * rather than leaking it: the interrupt handled below, and a worker-set
     * resize - an entry handed to a worker between that worker idling out and
     * being retired is freed when the retiring worker drains its queue. The peer
     * recovers either way by retransmission.
     *
     * @param con the connection, indexed by sendId
     * @param packet the packet; ownership passes to the receiving shard
     * @param sendId the connection's inbound stream id (shard key)
     */
    private void dispatchKnownConnection(Connection con, Packet packet, long sendId) {
        try {
            getDispatcher().dispatch(sendId, con, packet);
        } catch (InterruptedException ie) {
            Thread.currentThread().interrupt();
            packet.releasePayload();
        }
    }

    /**
     * <p>Lazily create the sharded dispatcher.  Worker count comes from the
     * Tuner's global default ({@link ConnectionOptions#getReceiveWorkerThreads})
     * when armed, else {@link #PROP_RECEIVE_WORKERS} when set, else the
     * platform core count, all clamped to {@link #MAX_RECEIVE_WORKERS}.
     *
     * @return the shared dispatcher, never null
     * @since 0.9.71
     */
    private PacketDispatcher getDispatcher() {
        PacketDispatcher d = _dispatcher;
        if (d == null) {
            synchronized (this) {
                d = _dispatcher;
                if (d == null) {
                    d = new PacketDispatcher(
                            workerCountFor(Runtime.getRuntime().availableProcessors(),
                                           context.getProperty(PROP_RECEIVE_WORKERS),
                                           ConnectionOptions.getReceiveWorkerThreads()),
                            RECEIVE_QUEUE_CAPACITY,
                            (con, packet) -> receiveKnownConnection(con, packet),
                            context);
                    _dispatcher = d;
                }
            }
        }
        return d;
    }

    /**
     * <p>Shut down the receive workers, if any were created, releasing queued
     * packets.  Called from {@link net.i2p.client.streaming.impl.ConnectionManager#shutdown}; idempotent.
     *
     * @since 0.9.71
     */
    void shutdownDispatcher() {
        PacketDispatcher d = _dispatcher;
        if (d != null)
            d.shutdown();
    }

    /**
     * <p>Clamped inbound receive worker count for a manager.
     * <p>
     * The Tuner's live default wins when positive, so runtime tuning applies
     * to managers created after the adjustment; otherwise a positive configured
     * property value wins (capped at {@link #MAX_RECEIVE_WORKERS}); otherwise
     * the platform core count is used, floored at 2 for low-core hosts.
     * Package-visible for unit tests.
     *
     * @param cores available processors at startup
     * @param configured raw property value, may be null
     * @param override Tuner global default, 0 = not armed
     * @return the worker count, in 1..MAX_RECEIVE_WORKERS
     * @since 0.9.71
     */
    static int workerCountFor(int cores, String configured, int override) {
        if (override > 0)
            return Math.min(override, MAX_RECEIVE_WORKERS);
        if (configured != null) {
            try {
                int n = Integer.parseInt(configured.trim());
                if (n > 0)
                    return Math.min(n, MAX_RECEIVE_WORKERS);
            } catch (NumberFormatException nfe) {
                // fall through to default if configured value is not a valid int
            }
        }
        return Math.min(Math.max(2, cores), MAX_RECEIVE_WORKERS);
    }

    /**
     * <p>Logs the provided packet at debug level with a timestamp.
     *
     * @param packet the packet to log
     * @param prefix text prefix (e.g., "RECV" or "UNKN")
     * @param suffix additional info appended after the packet string, may be null
     */
    void displayPacket(Packet packet, String prefix, String suffix) {
        StringBuilder buf = new StringBuilder(256);
        buf.append(DATE_FORMAT.get().format(new Date()));
        buf.append(": ").append(prefix).append(" ").append(packet.toString());
        if (suffix != null) {
            buf.append(" ").append(suffix);
        }
        if (log.shouldDebug())
            log.debug(buf.toString());
    }

    /**
     * <p>Process a packet that matches a known connection.
     *
     * @param con    the connection this packet belongs to
     * @param packet the incoming packet, matched to an established connection
     */
    private void receiveKnownConnection(Connection con, Packet packet) {
        if (I2PSocketManagerFull.pcapWriter != null &&
            context.getBooleanProperty(I2PSocketManagerFull.PROP_PCAP)) {
            packet.logTCPDump(con);
        }

        if (packet.isFlagSet(Packet.FLAG_ECHO)) {
            handleEchoPacket(con, packet);
            return;
        }

        if (isValidMatch(con.getSendStreamId(), packet.getReceiveStreamId())) {
            try {
                con.getPacketHandler().receivePacket(packet, con);
            } catch (I2PException ie) {
                log.warnThrottled("streaming-forged-packet",
                                  "Received forged packet for " + con.shortLabel() +
                                  " -> Dropped: " + DataHelper.messageOf(ie));
            }
            return;
        }

        if (packet.isFlagSet(Packet.FLAG_RESET)) {
            try {
                con.getPacketHandler().receivePacket(packet, con);
            } catch (I2PException ie) {
                log.warnThrottled("streaming-forged-reset",
                                  "Received forged reset for " + con.shortLabel() +
                                  " -> Ignored: " + DataHelper.messageOf(ie));
            }
            return;
        }

        handleMisroutedPacket(con, packet);
    }

    /**
     * <p>Handles echo packets on known connections.
     *
     * @param con the connection the ECHO packet arrived on
     * @param packet the received ECHO packet
     */
    private void handleEchoPacket(Connection con, Packet packet) {
        if (packet == null || con == null) {return;}
        if (packet.getSendStreamId() > 0) {
            if (con.getOptions().getAnswerPings()) {receivePing(con, packet);}
            else {
                log.warnThrottled("streaming-echo-drop-ping",
                                  "Dropped ECHO packet for " + con.shortLabel() +
                                  " -> Pings are not answered" + packet.formatAsString(false));
            }
        } else if (packet.getReceiveStreamId() > 0) {receivePong(packet);}
        else {
            log.warnThrottled("streaming-echo-no-streamids",
                              "Received ECHO packet with no StreamIDs for " + con.shortLabel() +
                              " -> Dropped" + packet.formatAsString(false));
        }
        packet.releasePayload();
    }

    /**
     * <p>
     * Handles a packet that appears on a known connection, but with stream ID mismatches or other anomalies.
     *
     * @param con the connection the packet arrived on
     * @param packet the misrouted packet to reclassify
     */
    private void handleMisroutedPacket(Connection con, Packet packet) {
        if (packet == null || con == null) {return;}
        long oldId = con.getSendStreamId();

        if ((con.getSendStreamId() <= 0) ||
            (con.getSendStreamId() == packet.getReceiveStreamId()) ||
            (packet.getSequenceNum() <= ConnectionOptions.MIN_WINDOW_SIZE)) {

            if (packet.isFlagSet(Packet.FLAG_SYNCHRONIZE)) {
                if (oldId <= 0) {
                    // first SYN packet on this connection - set stream ID and remote peer
                    // this fixes the race condition where verifyPacket() would also try to setRemotePeer()
                    con.setSendStreamId(packet.getReceiveStreamId());
                    Destination dest = packet.getOptionalFrom();
                    if (dest != null && con.getRemotePeer() == null)
                        con.setRemotePeer(dest);
                    SigningPublicKey spk = packet.getTransientSPK();
                    if (spk != null)
                        con.setRemoteTransientSPK(spk);
                } else if (oldId != packet.getReceiveStreamId()) {
                    log.warnThrottled("streaming-syn-wrong-ids",
                                      synWrongIdsRow(con.shortLabel(), oldId,
                                                     packet.getReceiveStreamId()));
                    sendReset(packet);
                    packet.releasePayload();
                    return;
                }
            }

            try {
                con.getPacketHandler().receivePacket(packet, con);
            } catch (I2PException ie) {
                log.warnThrottled("streaming-misrouted-signature-failed",
                                  "Signature verification failed for " + con.shortLabel() +
                                  " -> Dropped: " + DataHelper.messageOf(ie) + packet.formatAsString(false));
                if (packet.isFlagSet(Packet.FLAG_SYNCHRONIZE)) {
                    sendResetUnverified(packet);
                }
            }
        } else if (packet.isFlagSet(Packet.FLAG_SYNCHRONIZE)) {
            log.warnThrottled("streaming-syn-wrong-ids-reset",
                              synWrongIdsRow(con.shortLabel(), oldId,
                                             packet.getReceiveStreamId()));
            sendReset(packet);
            packet.releasePayload();
        } else {
            if (!con.getResetSent()) {
                log.warnThrottled("streaming-wrong-stream",
                                  "Received packet on the wrong stream for " + con.shortLabel() +
                                  " -> Dropped, no RESET sent" + packet.formatAsString(false));
            }
            packet.releasePayload();
        }
    }

    /**
     * <p>The row for a SYN that arrived with a receive-stream ID other than the one this
     * connection sends to.
     * <p>The two IDs are the finding and the row did not print either one, so a reader could
     * not tell a peer that reused an ID from a dead connection from one that sent a SYN for a
     * connection it never had. They also give the row a segment boundary: the collapsed-repeat
     * tally is placed on the line it fits on, and a row of nothing but a subject and an action
     * has no boundary to re-wrap at, so the tally ran the line past the column - 103 columns
     * on 23 rows of one 3h19m window, for a row already 90 columns on its own.
     *
     * @param label the two ends of the connection, from {@link Connection#shortLabel()}
     * @param ourId the send-stream ID this connection uses
     * @param packetId the receive-stream ID the packet carried instead
     * @return the row, every emitted line inside the column with a tally on it
     * @since 0.9.72+
     */
    static String synWrongIdsRow(String label, long ourId, long packetId) {
        return "Received SYN packet with wrong IDs for " + label + " -> Sending RESET" +
               "\n* Our send ID: " + ourId + " * Packet's ID: " + packetId;
    }

    /**
     * <p>Sends a reset packet back to the sender if the incoming packet is verified.
     *
     * @param packet the received packet to answer, whose FROM option names the peer
     */
    private void sendReset(Packet packet) {
        if (packet == null) {return;}
        Destination from = packet.getOptionalFrom();
        if (from == null) {return;}

        ByteArray ba = cache.acquire();
        boolean verified = packet.verifySignature(context, ba.getData());
        // verifySignature() hashes the received buffer in place, or rebuilds
        // the packet into this one, so no stale bytes are read - skip the memset
        cache.release(ba, false);

        if (!verified) {
            if (log.shouldWarn())
                log.warn("Cannot send reset due to spoofed packet -> " + packet);
            return;
        }
        sendResetUnverified(packet);
    }

    /**
     * <p>Sends a reset packet back to the sender without verifying the packet
     * signature. A packet without a FROM option, possible on a hostile or
     * pre-FROM SYN, has no return address and is skipped with a WARN —
     * callers reach this on failure paths where the FROM check cannot run
     * first.
     *
     * @param packet the received packet to answer; a FROM option is required
     *               to have anywhere to send the reset
     * @since 0.9.39, public since 0.9.71 for ConnectionManager
     */
    public void sendResetUnverified(Packet packet) {
        Destination from = packet.getOptionalFrom();
        if (from == null) {
            if (log.shouldWarn())
                log.warn("Cannot send unverified reset -> no FROM option in " + packet);
            return;
        }
        PacketLocal reply = new PacketLocal(context, from, packet.getSession());
        reply.setFlag(Packet.FLAG_RESET | Packet.FLAG_SIGNATURE_INCLUDED | Packet.FLAG_NO_ACK);
        reply.setSendStreamId(packet.getReceiveStreamId());
        reply.setReceiveStreamId(packet.getSendStreamId());
        reply.setLocalPort(packet.getLocalPort());
        reply.setRemotePort(packet.getRemotePort());

        manager.getPacketQueue().enqueue(reply);
    }

    /**
     * <p>Processes a packet that does not match any known connection.
     *
     * @param packet        the unmatched packet
     * @param sendId        stream ID of the sender
     * @param queueIfNoConn whether to queue the packet if connection is not found
     */
    private void receiveUnknownConnection(Packet packet, long sendId, boolean queueIfNoConn) {
        if (packet.isFlagSet(Packet.FLAG_ECHO)) {
            handleEchoOnUnknown(packet);
            return;
        }

        if (log.shouldInfo() && !packet.isFlagSet(Packet.FLAG_SYNCHRONIZE)) {
            log.info("Received packet on unknown stream (not ECHO/SYN) -> " + packet);
        }

        // SYN packets with sendId <= 0 are initial connection requests.
        // They must NOT be intercepted by stale connections from previous attempts.
        // Always route SYN packets to receiveNewSyn() to create a fresh connection.
        if (sendId <= 0 && !packet.isFlagSet(Packet.FLAG_SYNCHRONIZE)) {
            Connection con = manager.getConnectionByOutboundId(packet.getReceiveStreamId());
            if (con != null) {
                if ((con.getHighestAckedThrough() <= 5) && (packet.getSequenceNum() <= 5)) {
                    log.infoThrottled("streaming-post-syn-no-sendid",
                                      con.shortLabel() + " -> Post-SYN packet with no" +
                                      " SendStreamID, routed to the connection" +
                                      packet.formatAsString(false));
                } else {
                    log.warnThrottled("streaming-syn-ack-in-flight",
                                      con.shortLabel() + " -> Packet arrived during the SYN" +
                                      " ACK, routed to the connection" +
                                      "\n* ACKed: " + con.getAckedPackets() +
                                      packet.formatAsString(false));
                }
                // Route through the shard worker owning this connection.  The
                // outbound match finds the connection but the packet carries no
                // inbound send id, and processing it directly on the notifier
                // thread would race the dispatcher worker that owns this
                // connection's headed packets (same Connection processed
                // concurrently, unsynchronized
                // ConnectionPacketHandler.receivePacket).  Key on the
                // connection's local receive id — assigned at creation,
                // stable, and exactly the key the dispatcher uses for this
                // connection's headed packets, so ordering is preserved.
                dispatchKnownConnection(con, packet, con.getReceiveStreamId());
                return;
            }
        } else if (sendId > 0) {
            if (log.shouldDebug()) {
                boolean recent = manager.wasRecentlyClosed(packet.getSendStreamId());
                log.debug("Dropping packet with SendStreamID but no connection" + (recent ? " - Recently disconnected" : ""));
            }
            packet.releasePayload();
            return;
        }

        if (packet.isFlagSet(Packet.FLAG_SYNCHRONIZE)) {
            manager.getConnectionHandler().receiveNewSyn(packet);
        } else if (queueIfNoConn) {
            // route orphan (non-SYN) packets through the handler's queue too
            // Info, not warn: an orphan packet is normal while a connection is
            // being set up, and queueing it is the recovery, not a fault. The
            // packet bullet restated the flags and a zero delay.
            log.infoThrottled("streaming-orphan-syn-queue",
                              "Packet for an unknown connection -> Queued on the SYN queue");
            if (log.shouldDebug()) {
                StringBuilder buf = new StringBuilder(128);
                for (Connection c : manager.listConnections()) {
                    buf.append(c.toString()).append(" ");
                }
                log.debug("Connections: " + buf + " SendID: " + Packet.toId(sendId));
            }
            if (packet.isFlagSet(Packet.FLAG_CLOSE | Packet.FLAG_RESET)) {
                // A close/reset for a connection we don't know must not be
                // replayed as a new SYN
                if (log.shouldDebug())
                    log.debug("Close/reset on unknown connection -> " + packet);
                packet.releasePayload();
            } else {
                if (log.shouldDebug()) {
                    log.debug("PacketHandler queuing non-SYN packet to ConnectionHandler: " + packet);
                }
                manager.getConnectionHandler().receiveNewSyn(packet);
            }
        } else {
            if (I2PSocketManagerFull.pcapWriter != null &&
                context.getBooleanProperty(I2PSocketManagerFull.PROP_PCAP)) {
                packet.logTCPDump(null);
            }
            sendReset(packet);
            packet.releasePayload();
        }
    }

    /**
     * <p>Handles an echo packet received on an unknown connection.
     *
     * @param packet the echo packet
     */
    private void handleEchoOnUnknown(Packet packet) {
        if (packet.getSendStreamId() > 0) {
            if (manager.answerPings()) {
                receivePing(null, packet);
            } else {
                log.warnThrottled("streaming-echo-drop-unknown-ping",
                                  "Dropped ECHO packet on an unknown connection -> Pings are not answered" +
                                  packet.formatAsString(false));
            }
        } else if (packet.getReceiveStreamId() > 0) {
            receivePong(packet);
        } else {
            log.warnThrottled("streaming-echo-no-streamids-unknown",
                              "Received ECHO packet without StreamIDs -> Dropped" +
                              packet.formatAsString(false));
        }
        packet.releasePayload();
    }

    /**
     * <p>Verifies and processes an incoming ping packet.
     *
     * @param con    the connection from which ping originated, or null if unknown
     * @param packet the ping packet
     */
    private void receivePing(Connection con, Packet packet) {
        SigningPublicKey spk = (con != null) ? con.getRemoteSPK() : null;
        ByteArray ba = cache.acquire();
        boolean verified = packet.verifySignature(context, spk, ba.getData());
        // verifySignature() hashes the received buffer in place, or rebuilds
        // the packet into this one, so no stale bytes are read - skip the memset
        cache.release(ba, false);

        if (!verified) {
            log.warnThrottled("streaming-ping-signature-failed",
                              "Signature verification failed on a ping -> Dropped" +
                              packet.formatAsString(false));
            return;
        }

        manager.receivePing(con, packet);
    }

    /**
     * <p>Processes an incoming pong packet.
     *
     * @param packet the pong packet
     */
    private void receivePong(Packet packet) {
        manager.receivePong(packet.getReceiveStreamId(), packet.getPayload());
    }

    /**
     * <p>Validates that the connection's stream ID matches the packet's stream ID and is non-zero.
     *
     * @param conStreamId    the connection's send stream ID
     * @param packetStreamId the packet's receive stream ID
     * @return true if stream IDs match and are non-zero, false otherwise
     */
    private static boolean isValidMatch(long conStreamId, long packetStreamId) {
        return (conStreamId == packetStreamId) && (conStreamId != 0);
    }
}
