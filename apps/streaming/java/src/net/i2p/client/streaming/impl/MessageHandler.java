package net.i2p.client.streaming.impl;

import java.util.Set;
import java.util.concurrent.CopyOnWriteArraySet;
import java.util.concurrent.atomic.AtomicBoolean;
import net.i2p.I2PAppContext;
import net.i2p.client.I2PSession;
import net.i2p.client.I2PSessionException;
import net.i2p.client.I2PSessionMuxedListener;
import net.i2p.client.streaming.I2PSocketManager;
import net.i2p.data.DataHelper;
import net.i2p.stat.RateConstants;
import net.i2p.stat.StatManager;
import net.i2p.util.Log;

/**
 * <p>Receive raw information from the I2PSession and turn it into
 * Packets, if we can.
 * <p>
 * I2PSession -&gt; MessageHandler -&gt; PacketHandler -&gt; ConnectionPacketHandler -&gt; MessageInputStream.
 */
class MessageHandler implements I2PSessionMuxedListener {
    /** <p>The manager whose messages are handled. */
    private final ConnectionManager _manager;
    /** <p>The context the handler runs in. */
    private final I2PAppContext _context;
    /** <p>Logger for this class. */
    private final Log _log;
    /** <p>Notified when a destination disconnects. */
    private final Set<I2PSocketManager.DisconnectListener> _listeners;
    /** <p>True while a session restart is queued. */
    private final AtomicBoolean _restartPending = new AtomicBoolean();

    /**
     * <p>Creates a new MessageHandler.
     *
     * @param ctx the I2P app context
     * @param mgr the connection manager
     */
    public MessageHandler(I2PAppContext ctx, ConnectionManager mgr) {
        _manager = mgr;
        _context = ctx;
        _listeners = new CopyOnWriteArraySet<>();
        _log = ctx.logManager().getLog(MessageHandler.class);
        registerStats(ctx.statManager());
    }

    /**
     * <p>Register the stat this class reports. Out of the constructor so
     * {@link StreamStats} can register the whole streaming family from the router,
     * before any client app starts - a stat manager consumer that enumerates the
     * stats once sees only the families registered by then.
     *
     * @param sm stat manager to register with, non-null
     * @since 0.9.72+
     */
    static void registerStats(StatManager sm) {
        sm.createRateStat("stream.packetReceiveFailure",
                          "Packets we failed to decrypt or otherwise receive (count)",
                          "Stream", new long[] { RateConstants.ONE_MINUTE, RateConstants.ONE_HOUR });
    }

    /** <p>Instruct the client that the given session has received a message with
     * size # of bytes.
     * This shouldn't be called anymore since we are registering as a muxed listener.
     * @param session session to notify
     * @param msgId message number available
     * @param size size of the message
     */
    @Override
    public void messageAvailable(I2PSession session, int msgId, long size) {
        messageAvailable(session, msgId, size, I2PSession.PROTO_UNSPECIFIED,
                         I2PSession.PORT_UNSPECIFIED, I2PSession.PORT_UNSPECIFIED);
    }

    /** <p>Instruct the client that the given session has received a message with
     * size # of bytes.
     * @param session session to notify
     * @param msgId message number available
     * @param size compressed size of the message, in bytes
     */
    public void messageAvailable(I2PSession session, int msgId, long size, int proto, int fromPort, int toPort) {
        // A packet bigger than the maximum we advertise cannot fit the payload
        // buffers downstream, so drop it before receiveMessage() allocates for it.
        if (oversizedCompressed(size)) {
            session.discardMessage(msgId);
            _context.statManager().addRateData("stream.packetReceiveFailure", 1);
            if (_log.shouldWarn())
                _log.warn(oversizedPacketRow(destTag(session), size, true));
            return;
        }
        byte[] data;
        try {
            data = session.receiveMessage(msgId);
        } catch (I2PSessionException ise) {
            _context.statManager().addRateData("stream.packetReceiveFailure", 1);
            if (_log.shouldWarn())
                _log.warn("Error receiving the message -> " + DataHelper.messageOf(ise));
            return;
        }
        if (data == null) {
            _log.warnThrottled("streaming-null-data",
                               "Received null data for [" + destTag(session) +
                               "] -> Dropped" +
                               "\n* Protocol: " + proto + " * From port: " + fromPort +
                               " * To port: " + toPort);
            return;
        }
        // The compressed size above is a hint; this is the message that actually
        // arrived, and it is the size the parser and the payload caches see.
        if (oversized(data.length)) {
            _context.statManager().addRateData("stream.packetReceiveFailure", 1);
            if (_log.shouldWarn())
                _log.warn(oversizedPacketRow(destTag(session), data.length, false));
            return;
        }
        if (_log.shouldDebug())
            _log.debug("Received " + data.length + " bytes on " + session +
                       "\n* " + _manager +
                       "\n* Protocol: " + proto +
                       " fromPort: " + fromPort + " toPort: " + toPort);
        Packet packet = new Packet(session);
        try {
            packet.readPacket(data, 0, data.length);
            packet.setRemotePort(fromPort);
            packet.setLocalPort(toPort);
            _manager.getPacketHandler().receivePacket(packet);
        } catch (IndexOutOfBoundsException | IllegalArgumentException e) {
            _context.statManager().addRateData("stream.packetReceiveFailure", 1);
            // Throttled per destination, because the same malformed shape arrives over
            // and over: one row per burst with the collapsed count, while the stat
            // above counts every packet.
            String dest = destTag(session);
            _log.warnThrottled("streaming-bad-packet-" + dest,
                               invalidPacketRow(dest, data.length, DataHelper.messageOf(e)));
        }
    }

    /**
     * <p>The destination a session was opened for, in the eight-character base32 form
     * the console linkifier parses. Package-visible and static so the rows written
     * before and after a packet is parsed name it the same way.
     *
     * @param session the session the packet arrived on, never null
     * @return the destination's short base32 hash, {@code "unknown"} before the
     *         session has a destination
     * @since 0.9.72+
     */
    static String destTag(I2PSession session) {
        return session.getMyDestination() != null
               ? session.getMyDestination().calculateHash().toShortBase32()
               : "unknown";
    }

    /**
     * <p>The row for a packet the parser refused, always on one line.
     * <p>It names the destination the packet arrived on and the size the packet
     * claimed, because the parser stopped before it could read the stream IDs: the
     * remote peer is not knowable, and a manager running several streaming
     * destinations cannot tell which one a peer is sending garbage to. The reason is
     * the parser's own words.
     *
     * @param dest the destination as its short base32 hash, never null
     * @param size the packet's declared length, in bytes
     * @param reason why the parser refused the packet, never null
     * @return the row, event and reason on one line
     * @since 0.9.72+
     */
    static String invalidPacketRow(String dest, int size, String reason) {
        return "Dropping a " + size + "B streaming packet for [" + dest + "] -> " + reason;
    }

    /**
     * <p>Whether a packet of this many bytes is past the maximum this router
     * advertises in the handshake, and therefore cannot be read into the payload
     * buffers it would be handed to. Both the compressed size the session reports and
     * the bytes that actually arrive are checked against it.
     *
     * @param size the size to check, in bytes
     * @return true if the packet is larger than {@link Packet#DEFAULT_MAX_SIZE}
     * @since 0.9.72+
     */
    static boolean oversized(long size) {
        return size > Packet.DEFAULT_MAX_SIZE;
    }

    /**
     * <p>Slack on a compressed size before it counts as oversized. Every I2CP message
     * is gzip-framed, and framing an incompressible packet costs a header, a trailer
     * and a stored-block header, so a packet exactly at the maximum we advertise
     * arrives a few dozen bytes larger than it is.
     */
    static final int COMPRESSED_SLACK = 128;

    /**
     * <p>Whether a compressed size can only belong to a packet past the advertised
     * maximum. The framing overhead above is allowed for, so a legitimate packet at
     * the maximum is not dropped for the bytes gzip adds to it.
     *
     * @param size the compressed size the session reported, in bytes
     * @return true if the packet it stands for must be larger than we accept
     * @since 0.9.72+
     */
    static boolean oversizedCompressed(long size) {
        return size > Packet.DEFAULT_MAX_SIZE + COMPRESSED_SLACK;
    }

    /**
     * <p>The row for a packet dropped on its size alone, before it is parsed. The
     * ceiling is {@link Packet#DEFAULT_MAX_SIZE}, the maximum we advertise in the
     * handshake, and anything past it cannot fit the payload buffers the packet
     * would be read into. Which of the two sizes is named matters: the compressed
     * one is what the session reported, the uncompressed one is what actually
     * arrived, and a peer may inflate the second from the first.
     *
     * @param dest the destination the packet arrived for, as its short base32 hash,
     *             never null
     * @param size the size that tripped the ceiling, in bytes
     * @param compressed true for the compressed size the session reported, false
     *                   for the bytes received
     * @return the row, event and reason on one line
     * @since 0.9.72+
     */
    static String oversizedPacketRow(String dest, long size, boolean compressed) {
        return "Dropping a streaming packet for [" + dest + "] -> " +
               (compressed ? "Compressed size: " : "Uncompressed size: ") + size + 'B';
    }

    /** <p>Instruct the client that the session specified seems to be under attack
     * and that the client may wish to move its destination to another router.
     * @param session session to report abuse to
     * @param severity how bad the abuse is
     */
    @Override
    public void reportAbuse(I2PSession session, int severity) {
        if (_log.shouldError()) {
            _log.error("Abuse reported with severity " + severity);
        }
        _manager.disconnectAllHard();
    }

    /**
     * <p>Notify the client that the session has been terminated.
     * <p>
     * The listeners are not cleared here, so they are notified again after a
     * subsequent connection and disconnection.
     *
     * @param session that has been terminated
     */
    public void disconnected(I2PSession session) {
        if (_log.shouldInfo()) {
            _log.info("I2PSession disconnected for destination [" + destTag(session) + "]");
        }
        _manager.disconnectAllHard();
        // kill anybody waiting in accept()
        if (_restartPending.compareAndSet(true, false)) {
            _manager.getConnectionHandler().setRestartPending();
        } else {
            _manager.getConnectionHandler().setActive(false);
        }

        for (I2PSocketManager.DisconnectListener lsnr : _listeners) {
            lsnr.sessionDisconnected();
        }
    }

    /**
     * <p>Notify the client that some error occurred.
     *
     * @param session of the client
     * @param message to send to the client about the error
     * @param error the actual error
     */
    public void errorOccurred(I2PSession session, String message, Throwable error) {
        _restartPending.set(message.contains("restart"));
        if (_log.shouldWarn()) {_log.warn("Error occurred: " + message, error);}
    }

    /**
     * <p>Add a disconnect listener.
     *
     * @param lsnr the listener to add
     */
    public void addDisconnectListener(I2PSocketManager.DisconnectListener lsnr) {
            _listeners.add(lsnr);
    }

    /**
     * <p>Remove a disconnect listener.
     *
     * @param lsnr the listener to remove
     */
    public void removeDisconnectListener(I2PSocketManager.DisconnectListener lsnr) {
            _listeners.remove(lsnr);
    }
}
