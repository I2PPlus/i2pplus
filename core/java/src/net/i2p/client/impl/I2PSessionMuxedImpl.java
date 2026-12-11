package net.i2p.client.impl;

/*
 * public domain
 */

import net.i2p.I2PAppContext;
import net.i2p.client.I2PSessionException;
import net.i2p.client.I2PSessionListener;
import net.i2p.client.I2PSessionMuxedListener;
import net.i2p.client.SendMessageOptions;
import net.i2p.client.SendMessageStatusListener;
import net.i2p.data.DataHelper;
import net.i2p.data.Destination;
import net.i2p.data.SessionKey;
import net.i2p.data.SessionTag;
import net.i2p.data.i2cp.MessagePayloadMessage;
import net.i2p.stat.RateConstants;
import net.i2p.stat.StatManager;
import net.i2p.util.Log;

import java.io.InputStream;
import java.util.Properties;
import java.util.Set;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * <p>I2PSession with protocol and ports
 * <p>
 * Streaming lib has been modified to send I2PSession.PROTO_STREAMING but
 * still receives all. It sends with fromPort and toPort = 0, and receives on all ports.
 * <p>
 * No datagram apps have been modified yet.
 * <p>
 * Therefore the compatibility situation is as follows:
 * <p>
 * Compatibility:
 * old streaming -&gt; new streaming: sends proto anything, rcvs proto anything
 * new streaming -&gt; old streaming: sends PROTO_STREAMING, ignores rcvd proto
 * old datagram -&gt; new datagram: sends proto anything, rcvs proto anything
 * new datagram -&gt; old datagram: sends PROTO_DATAGRAM, ignores rcvd proto
 * In all the above cases, streaming and datagram receive traffic for the other
 * protocol, same as before.
 * <p>
 * old datagram -&gt; new muxed: doesn't work because the old sends proto 0 but the udp side
 * of the mux registers with PROTO_DATAGRAM, so the datagrams
 * go to the streaming side, same as before.
 * old streaming -&gt; new muxed: works
 * <p>
 * Typical Usage:
 * Streaming + datagrams:
 * I2PSocketManager sockMgr = getSocketManager();
 * I2PSession session = sockMgr.getSession();
 * session.addMuxedSessionListener(myI2PSessionMuxedListener, I2PSession.PROTO_DATAGRAM, I2PSession.PORT_ANY);
 * or
 * session.addSessionListener(myI2PSessionListener, I2PSession.PROTO_DATAGRAM, I2PSession.PORT_ANY);
 * session.sendMessage(dest, payload, I2PSession.PROTO_DATAGRAM, fromPort, toPort);
 * <p>
 * Datagrams only, with multiple ports:
 * I2PClient client = {@link net.i2p.client.I2PClientFactory#createClient};
 * ...
 * I2PSession session = client.createSession(...);
 * session.addMuxedSessionListener(myI2PSessionMuxedListener, I2PSession.PROTO_DATAGRAM, I2PSession.PORT_ANY);
 * or
 * session.addSessionListener(myI2PSessionListener, I2PSession.PROTO_DATAGRAM, I2PSession.PORT_ANY);
 * session.sendMessage(dest, payload, I2PSession.PROTO_DATAGRAM, fromPort, toPort);
 * <p>
 * Multiple streaming ports:
 * Needs some streaming lib hacking.
 *
 * @since 0.7.1
 */
class I2PSessionMuxedImpl extends I2PSessionImpl2 {

    /**
     * <p>Stat name for the payload size as it leaves the session, in bytes - after
     * compression when compression was applied, and the same size when it was
     * not. Paired with {@link #STAT_TX_MSG_EXPANDED} so the ratio between them
     * is the compression the session actually got.
     */
    static final String STAT_TX_MSG_COMPRESSED = "i2cp.tx.msgCompressed";

    /**
     * <p>Stat name for the payload size the caller handed the session, in bytes,
     * before any compression - the denominator of the ratio against
     * {@link #STAT_TX_MSG_COMPRESSED}.
     */
    static final String STAT_TX_MSG_EXPANDED = "i2cp.tx.msgExpanded";

    /**
     * <p>The rate periods the two outbound-size counters record on - the same three
     * the other <code>i2cp.</code> counters in the ClientMessages group carry.
     */
    private static final long[] TX_RATES = {
        RateConstants.ONE_MINUTE, RateConstants.TEN_MINUTES, RateConstants.ONE_HOUR
    };

    /**
     * <p>Create the two outbound-message size counters this class writes.
     * <p>
     * {@link net.i2p.stat.StatManager#addRateData(String, long)} looks the name
     * up and drops the write when no such stat was created, so a counter written
     * without its registration reports nothing while looking like a working one.
     * Both of these were in that state: every I2CP message reported its size,
     * and neither number survived, so how much compression an application's
     * traffic actually got was unmeasurable. The names are constants shared by
     * the write sites and the registration so the two cannot drift apart.
     * <p>
     * They are declared as required, not plain: {@code createRateStat()} is a
     * no-op unless <code>stat.full</code> is set, and its default is false, so a
     * plain declaration would leave the same path dark on a stock router.
     * <p>
     * Registration runs from the session constructors rather than once at router
     * startup, because these counters are written by the client library, which
     * also runs in a standalone client's JVM where no router component exists to
     * register anything. {@code createRequiredRateStat()} is a map probe, so
     * running it on every session open costs nothing it has not already paid.
     *
     * @param stats the context's stat manager, never null
     * @param periods the rate periods to record on, never null
     * @since 0.9.72+
     */
    static void registerStats(StatManager stats, long[] periods) {
        stats.createRequiredRateStat(STAT_TX_MSG_COMPRESSED,
                                     "I2CP message payload size after compression (bytes)",
                                     "ClientMessages", periods);
        stats.createRequiredRateStat(STAT_TX_MSG_EXPANDED,
                                     "I2CP message payload size before compression (bytes)",
                                     "ClientMessages", periods);
    }

    /** <p>The demultiplexer delivering the messages. */
    private final I2PSessionDemultiplexer _demultiplexer;

    /**
     * <p>Create a new muxed session.
     *
     * @param ctx the application context whose router is to be used
     * @param destKeyStream stream containing the private key data,
     *                      format is specified in {@link net.i2p.data.PrivateKeyFile PrivateKeyFile}
     *
     * @param options set of options to configure the router with, if null will use System properties
     * @throws I2PSessionException if there is a problem loading the private keys
     */
    public I2PSessionMuxedImpl(I2PAppContext ctx, InputStream destKeyStream, Properties options) throws I2PSessionException {
        super(ctx, destKeyStream, options);
        // also stored in _sessionListener but we keep it in _demultipexer
        // as well so we don't have to keep casting
        _demultiplexer = new I2PSessionDemultiplexer(ctx);
        super.setSessionListener(_demultiplexer);
        // discards the one in super(), sorry about that... (no it wasn't started yet)
        _availabilityNotifier = new MuxedAvailabilityNotifier();
        registerStats(ctx.statManager(), TX_RATES);
    }

    /**
     * <p>For extension by {@link SubSession}.
     *
     * @param primary the SubSession this one multiplexes alongside, or null
     * @param destKeyStream stream containing the private key data,
     *                      format is specified in {@link net.i2p.data.PrivateKeyFile PrivateKeyFile}
     *
     * @param options set of options to configure the router with, if null will use System properties
     * @throws I2PSessionException if there is a problem loading the private keys
     * @since 0.9.21
     */
    protected I2PSessionMuxedImpl(I2PSessionImpl primary, InputStream destKeyStream, Properties options) throws I2PSessionException {
        super(primary, destKeyStream, options);
        // also stored in _sessionListener but we keep it in _demultipexer
        // as well so we don't have to keep casting
        _demultiplexer = new I2PSessionDemultiplexer(primary.getContext());
        super.setSessionListener(_demultiplexer);
        // discards the one in super(), sorry about that... (no it wasn't started yet)
        _availabilityNotifier = new MuxedAvailabilityNotifier();
        registerStats(primary.getContext().statManager(), TX_RATES);
    }

    /** <p>Listen on all protocols and ports. */
    @Override
    public void setSessionListener(I2PSessionListener lsnr) {
        _demultiplexer.addListener(lsnr, PROTO_ANY, PORT_ANY);
    }

    /**
     * <p>Listen on specified protocol and port.
     * <p>
     * An existing listener with the same proto and port is replaced.
     * Only the listener with the best match is called back for each message.
     *
     * @param lsnr the listener to add
     * @param proto 1-254 or PROTO_ANY (0) for all; recommended:
     *              I2PSession.PROTO_STREAMING
     *              I2PSession.PROTO_DATAGRAM
     *              255 disallowed
     *
     * @param port 1-65535 or PORT_ANY (0) for all
     */
    @Override
    public void addSessionListener(I2PSessionListener lsnr, int proto, int port) {
        _demultiplexer.addListener(lsnr, proto, port);
    }

    /**
     * <p>Listen on specified protocol and port, and receive notification
     * of proto, fromPort, and toPort for every message.
     *
     * @param l the listener to add
     * @param proto 1-254 or PROTO_ANY (0) for all; 255 disallowed
     * @param port 1-65535 or PORT_ANY (0) for all
     */
    @Override
    public void addMuxedSessionListener(I2PSessionMuxedListener l, int proto, int port) {
        _demultiplexer.addMuxedListener(l, proto, port);
    }

    /**
     * <p>Remove the specified listener (only).
     *
     * @param proto the protocol the listener was added for
     * @param port the port the listener was added for
     */
    @Override
    public void removeListener(int proto, int port) {
        _demultiplexer.removeListener(proto, port);
    }

    /**
     * <p>Send an I2CP message, with the protocol and ports unset.
     *
     * @return true if the router accepted the message, false if it was refused
     */
    @Override
    public boolean sendMessage(Destination dest, byte[] payload) throws I2PSessionException {
        return sendMessage(dest, payload, 0, payload.length, null, null, 0, PROTO_UNSPECIFIED, PORT_UNSPECIFIED, PORT_UNSPECIFIED);
    }

    /**
     * <p>Send an I2CP message.
     *
     * @return true if the router accepted the message, false if it was refused
     */
    @Override
    public boolean sendMessage(Destination dest, byte[] payload, int proto, int fromport, int toport) throws I2PSessionException {
        return sendMessage(dest, payload, 0, payload.length, null, null, 0, proto, fromport, toport);
    }

    /**
     * <p>Send a message with session key and tags.
     *
     * @param keyUsed unused - no end-to-end crypto
     * @param tagsSent unused - no end-to-end crypto
     * @return true unless the router reported a failed send status
     */
    @Override
    public boolean sendMessage(Destination dest, byte[] payload, int offset, int size, SessionKey keyUsed, Set<SessionTag> tagsSent, long expires) throws I2PSessionException {
        return sendMessage(dest, payload, offset, size, keyUsed, tagsSent, 0, PROTO_UNSPECIFIED, PORT_UNSPECIFIED, PORT_UNSPECIFIED);
    }

    /**
     * <p>Send a message with session key and tags.
     *
     * @param keyUsed unused - no end-to-end crypto
     * @param tagsSent unused - no end-to-end crypto
     * @return true unless the router reported a failed send status
     */
    @Override
    public boolean sendMessage(Destination dest, byte[] payload, int offset, int size, SessionKey keyUsed, Set<SessionTag> tagsSent, int proto, int fromport, int toport) throws I2PSessionException {
        return sendMessage(dest, payload, offset, size, keyUsed, tagsSent, 0, proto, fromport, toport);
    }

    /**
     * <p>Send a message with protocol and port information.
     *
     * @param keyUsed unused - no end-to-end crypto
     * @param tagsSent unused - no end-to-end crypto
     * @param proto 1-254 or 0 for unset; recommended:
     *              I2PSession.PROTO_UNSPECIFIED
     *              I2PSession.PROTO_STREAMING
     *              I2PSession.PROTO_DATAGRAM
     *              255 disallowed
     *
     * @param fromPort 1-65535 or 0 for unset
     * @param toPort 1-65535 or 0 for unset
     * @return true unless the router reported a failed send status
     * @since 0.7.1
     */
    @Override
    public boolean sendMessage(Destination dest, byte[] payload, int offset, int size, SessionKey keyUsed, Set<SessionTag> tagsSent, long expires, int proto, int fromPort, int toPort) throws I2PSessionException {
        return sendMessage(dest, payload, offset, size, keyUsed, tagsSent, 0, proto, fromPort, toPort, 0);
    }

    /**
     * <p>Send a message with protocol, port, and flags.
     *
     * @param keyUsed unused - no end-to-end crypto
     * @param tagsSent unused - no end-to-end crypto
     * @param proto 1-254 or 0 for unset; recommended:
     *              I2PSession.PROTO_UNSPECIFIED
     *              I2PSession.PROTO_STREAMING
     *              I2PSession.PROTO_DATAGRAM
     *              255 disallowed
     *
     * @param fromPort 1-65535 or 0 for unset
     * @param toPort 1-65535 or 0 for unset
     * @param flags to be passed to the router
     * @return true unless the router reported a failed send status
     * @since 0.8.4
     */
    @Override
    public boolean sendMessage(Destination dest, byte[] payload, int offset, int size, SessionKey keyUsed, Set<SessionTag> tagsSent, long expires, int proto, int fromPort, int toPort, int flags) throws I2PSessionException {
        payload = prepPayload(payload, offset, size, proto, fromPort, toPort, SendMessageOptions.GzipOption.DEFAULT);
        if (_noEffort) return sendNoEffort(dest, payload, expires, flags);
        else return sendBestEffort(dest, payload, expires, flags);
    }

    /**
     * <p>See SendMessageOptions for option details.
     * <p>
     * Always uses sendNoEffort for now.
     *
     * @param proto 1-254 or 0 for unset; recommended:
     *              I2PSession.PROTO_UNSPECIFIED
     *              I2PSession.PROTO_STREAMING
     *              I2PSession.PROTO_DATAGRAM
     *              255 disallowed
     *
     * @param fromPort 1-65535 or 0 for unset
     * @param toPort 1-65535 or 0 for unset
     * @param options to be passed to the router
     * @return true always
     * @since 0.9.2
     */
    @Override
    public boolean sendMessage(Destination dest, byte[] payload, int offset, int size, int proto, int fromPort, int toPort, SendMessageOptions options) throws I2PSessionException {
        payload = prepPayload(payload, offset, size, proto, fromPort, toPort, options.getGzip());
        sendNoEffort(dest, payload, options);
        return true;
        // } else {
        // unimplemented
    }

    /**
     * <p>Send a message and request an asynchronous notification of delivery status.
     * <p>
     * See I2PSessionMuxedImpl for proto/port details.
     * See SendMessageOptions for option details.
     *
     * @return the message ID to be used for later notification to the listener
     * @throws I2PSessionException on all errors
     * @since 0.9.14
     */
    @Override
    public long sendMessage(Destination dest, byte[] payload, int offset, int size, int proto, int fromPort, int toPort, SendMessageOptions options, SendMessageStatusListener listener) throws I2PSessionException {
        payload = prepPayload(payload, offset, size, proto, fromPort, toPort, options.getGzip());
        long nonce = _sendMessageNonce.incrementAndGet();
        long expires = Math.max(_context.clock().now() + 60 * 1000L, options.getTime());
        MessageState state = new MessageState(_context, nonce, this, expires, listener);
        _sendingStates.put(Long.valueOf(nonce), state);
        _producer.sendMessage(this, dest, nonce, payload, options);
        return nonce;
    }

    /**
     * <p>Prepare the payload for sending.
     *
     * @param payload the message data to wrap
     * @param offset start of the message data within payload
     * @param size number of message bytes to take from offset
     * @param proto protocol written to the gzip OS byte, 1-254 or 0 for unset
     * @param fromPort source port written to the MTIME field, 1-65535 or 0 for unset
     * @param toPort destination port written to the MTIME field, 1-65535 or 0 for unset
     * @param gzo gzip selection; DEFAULT compresses by size heuristic,
     *            GZIP_ON forces compression
     * @return gzip compressed payload, ready to send
     * @throws I2PSessionException if the session is not open
     * @since 0.9.14
     */
    private byte[] prepPayload(byte[] payload, int offset, int size, int proto, int fromPort, int toPort, SendMessageOptions.GzipOption gzo) throws I2PSessionException {
        verifyOpen();
        updateActivity();

        boolean docompress;
        if (gzo == SendMessageOptions.GzipOption.DEFAULT) docompress = shouldCompress(size);
        else docompress = gzo == SendMessageOptions.GzipOption.GZIP_ON;

        if (docompress) payload = DataHelper.compress(payload, offset, size);
        else payload = DataHelper.compress(payload, offset, size, DataHelper.NO_COMPRESSION);

        setProto(payload, proto);
        setFromPort(payload, fromPort);
        setToPort(payload, toPort);

        _context.statManager().addRateData(STAT_TX_MSG_COMPRESSED, payload.length);
        _context.statManager().addRateData(STAT_TX_MSG_EXPANDED, size);
        return payload;
    }

    /**
     * <p>Send a message without expecting a response.
     *
     * @param dest the destination to deliver the message to
     * @param payload the already-prepared message data
     * @param options delivery options, expiration and flags applied to the message
     * @throws I2PSessionException if the message cannot be queued to the router,
     *                             e.g. the write queue is full or the session closed
     * @since 0.9.2
     */
    private void sendNoEffort(Destination dest, byte[] payload, SendMessageOptions options) throws I2PSessionException {
        // nonce always 0
        _producer.sendMessage(this, dest, 0, payload, options);
    }

    /**
     * <p>Store a received payload message and notify the client that it is
     * available, including the protocol and ports it arrived on.
     *
     * @param msg the received payload, whose data must be at least 10 bytes for
     *            the gzip header
     */
    @Override
    public void addNewMessage(MessagePayloadMessage msg) {
        Long mid = Long.valueOf(msg.getMessageId());
        _availableMessages.put(mid, msg);
        long id = msg.getMessageId();
        byte[] data = msg.getPayload().getUnencryptedData();
        if ((data == null) || (data.length <= 0)) {
            if (_log.shouldLog(Log.CRIT))
                _log.log(Log.CRIT, getName() + " -> Message with no unencrypted data * ID: " + id);
            return;
        }
        int size = data.length;
        if (size < 10) {
            _log.error(getPrefix() + "-> Gzip header is too short * Size: " + size + " bytes");
            return;
        }
        ((MuxedAvailabilityNotifier) _availabilityNotifier).available(id, size, getProto(msg), getFromPort(msg), getToPort(msg));
    }

    /**
     * <p>MuxedAvailabilityNotifier Extends AvailabilityNotifier.
     */
    protected class MuxedAvailabilityNotifier extends AvailabilityNotifier {
        /** <p>The messages waiting to be delivered. */
        private final LinkedBlockingQueue<MsgData> _msgs;
        /** <p>True while the queue runs. */
        private volatile boolean _alive;
        /** <p>The poison size that ends the queue. */
        private static final int POISON_SIZE = -99999;
        /** <p>True once stopping was asked. */
        private final AtomicBoolean stopping = new AtomicBoolean();

        /**
         * <p>Create a notifier with an empty pending queue.
         */
        public MuxedAvailabilityNotifier() {
            _msgs = new LinkedBlockingQueue<>();
        }

        /**
         * <p>Stop availability notifications.
         */
        @Override
        public void stopNotifying() {
            if (!stopping.getAndSet(true)) {
                _msgs.clear();
                if (_alive) {
                    boolean again = true;
                    while (again) {
                        try {
                            _msgs.put(new MsgData(0, POISON_SIZE, 0, 0, 0));
                            again = false;
                        } catch (InterruptedException ie) {
                            continue;
                        }
                    }
                    _alive = false;
                }
                stopping.set(false);
            }
        }

        @Override
        public void available(long msgId, int size) {
            throw new IllegalArgumentException("no");
        }

        /**
         * <p>Notify that data is available.
         *
         * @param msgId the message id the data arrived for
         * @param size the size of the message in bytes
         * @param proto the I2CP protocol number the message was received on
         * @param fromPort the origin port at the remote router that sent it
         * @param toPort the destination port at this router it was sent to
         */
        public void available(long msgId, int size, int proto, int fromPort, int toPort) {
            try {
                _msgs.put(new MsgData((int) (msgId & 0xffffffff), size, proto, fromPort, toPort));
            } catch (InterruptedException ie) { /* ignored */ }
            if (!_alive && _log.shouldWarn()) _log.warn(getPrefix() + "-> Message available while the notifier is not running");
        }

        /**
         * <p>Notify the client thread of available messages, until {@link #stopNotifying()}
         * is called.
         */
        @Override
        public void run() {
            if (_log.shouldDebug()) _log.debug(getPrefix() + "-> Starting the muxed availability notifier");
            _msgs.clear();
            _alive = true;
            while (_alive) {
                MsgData msg;
                try {
                    msg = _msgs.take();
                } catch (InterruptedException ie) {
                    if (_log.shouldDebug()) _log.debug("I2PSessionMuxedImpl.run() InterruptedException " + String.valueOf(_msgs.size()) + " Messages, Alive " + _alive);
                    continue;
                }
                if (msg.size == POISON_SIZE) {
                    break;
                }
                try {
                    _demultiplexer.messageAvailable(I2PSessionMuxedImpl.this, msg.id, msg.size, msg.proto, msg.fromPort, msg.toPort);
                } catch (RuntimeException e) {
                    _log.error("Error notifying app of message availability", e);
                }
            }
        }
    }

    /** <p>Keep this simple. */
    private static class MsgData {
        /** <p>Message ID. */
        public final int id;
        /** <p>Message size. */
        public final int size;
        /** <p>Protocol number. */
        public final int proto;
        /** <p>Origin port. */
        public final int fromPort;
        /** <p>Destination port. */
        public final int toPort;

        /**
         * <p>Carries the message id, size, protocol and port fields hidden in the gzip header.
         *
         * @param i the message ID from the I2CP message
         * @param s the message size in bytes
         * @param p the protocol number from the gzip OS byte
         * @param f the origin port from the upper MTIME bytes
         * @param t the destination port from the lower MTIME bytes
         */
        public MsgData(int i, int s, int p, int f, int t) {
            id = i;
            size = s;
            proto = p;
            fromPort = f;
            toPort = t;
        }
    }


    /** <p>OS byte in gzip header. */
    private static final int PROTO_BYTE = 9;

    /** <p>Upper two bytes of MTIME in gzip header. */
    private static final int FROMPORT_BYTES = 4;

    /** <p>Lower two bytes of MTIME in gzip header. */
    private static final int TOPORT_BYTES = 6;

    /**
     * <p>Non-muxed sets the OS byte to 0xff.
     *
     * @param msg the received payload message to read the header from
     * @return the protocol 0-254, or PROTO_UNSPECIFIED when the OS byte is 0xff
     */
    private static int getProto(MessagePayloadMessage msg) {
        int rv = getByte(msg, PROTO_BYTE) & 0xff;
        return rv == 0xff ? PROTO_UNSPECIFIED : rv;
    }

    /**
     * <p>Non-muxed sets the MTIME bytes to 0.
     *
     * @param msg the received payload message to read the header from
     * @return the source port 0-65535 from the upper two MTIME bytes, 0 if unset
     */
    private static int getFromPort(MessagePayloadMessage msg) {
        return (((getByte(msg, FROMPORT_BYTES) & 0xff) << 8) | (getByte(msg, FROMPORT_BYTES + 1) & 0xff));
    }

    /**
     * <p>Non-muxed sets the MTIME bytes to 0.
     *
     * @param msg the received payload message to read the header from
     * @return the destination port 0-65535 from the lower two MTIME bytes, 0 if unset
     */
    private static int getToPort(MessagePayloadMessage msg) {
        return (((getByte(msg, TOPORT_BYTES) & 0xff) << 8) | (getByte(msg, TOPORT_BYTES + 1) & 0xff));
    }

    /**
     * <p>Reads one payload byte of the message.
     *
     * @param msg the message to read
     * @param i the index of the byte
     * @return the payload byte
     */
    private static int getByte(MessagePayloadMessage msg, int i) {
        return msg.getPayload().getUnencryptedData()[i] & 0xff;
    }

    /**
     * <p>Sets the protocol byte of the payload.
     *
     * @param payload the payload to change
     * @param p the protocol to set
     */
    private static void setProto(byte[] payload, int p) {
        payload[PROTO_BYTE] = (byte) (p & 0xff);
    }

    /**
     * <p>Sets the from port of the payload.
     *
     * @param payload the payload to change
     * @param p the port to set
     */
    private static void setFromPort(byte[] payload, int p) {
        payload[FROMPORT_BYTES] = (byte) ((p >> 8) & 0xff);
        payload[FROMPORT_BYTES + 1] = (byte) (p & 0xff);
    }

    /**
     * <p>Sets the to port of the payload.
     *
     * @param payload the payload to change
     * @param p the port to set
     */
    private static void setToPort(byte[] payload, int p) {
        payload[TOPORT_BYTES] = (byte) ((p >> 8) & 0xff);
        payload[TOPORT_BYTES + 1] = (byte) (p & 0xff);
    }
}
