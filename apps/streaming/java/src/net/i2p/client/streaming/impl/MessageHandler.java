package net.i2p.client.streaming.impl;

import java.util.Set;
import java.util.concurrent.CopyOnWriteArraySet;
import java.util.concurrent.atomic.AtomicBoolean;
import net.i2p.I2PAppContext;
import net.i2p.client.I2PSession;
import net.i2p.client.I2PSessionException;
import net.i2p.client.I2PSessionMuxedListener;
import net.i2p.client.streaming.I2PSocketManager;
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
                          "Number of times we fail to decrypt or otherwise receive a packet sent to us",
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
     * @param size size of the message
     */
    public void messageAvailable(I2PSession session, int msgId, long size, int proto, int fromPort, int toPort) {
        byte[] data;
        try {
            data = session.receiveMessage(msgId);
        } catch (I2PSessionException ise) {
            _context.statManager().addRateData("stream.packetReceiveFailure", 1);
            if (_log.shouldWarn())
                _log.warn("Error receiving the message -> " + ise.getMessage());
            return;
        }
        if (data == null) {
            _log.warnThrottled("streaming-null-data",
                               "Received null data for [" +
                               (session.getMyDestination() != null ?
                                session.getMyDestination().calculateHash().toShortBase32() : "unknown") +
                               "] -> Dropped" +
                               "\n* Protocol: " + proto + " * From port: " + fromPort +
                               " * To port: " + toPort);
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
        } catch (IndexOutOfBoundsException ioobe) {
            _context.statManager().addRateData("stream.packetReceiveFailure", 1);
            if (_log.shouldWarn())
                _log.warn("Received an invalid packet -> " + ioobe.getMessage());
        } catch (IllegalArgumentException iae) {
            _context.statManager().addRateData("stream.packetReceiveFailure", 1);
            if (_log.shouldWarn())
                _log.warn("Received an invalid packet -> " + iae.getMessage());
        }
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
            String destInfo = session.getMyDestination() != null ?
                              session.getMyDestination().calculateHash().toShortBase32() :
                              "unknown";
            _log.info("I2PSession disconnected for destination [" + destInfo + "]");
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
