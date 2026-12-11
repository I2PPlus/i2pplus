package net.i2p.client.streaming.impl;

import java.io.IOException;
import net.i2p.I2PAppContext;
import net.i2p.client.streaming.I2PSocketOptions;
import net.i2p.data.ByteArray;
import net.i2p.data.DataHelper;
import net.i2p.util.ByteCache;
import net.i2p.util.Log;

/**
 * <p>Receive data from the MessageOutputStream, build a packet,
 * and send it through a connection.  The write calls on this
 * do NOT block, but they also do not necessarily imply immediate
 * delivery, or even the generation of a new packet.  This class
 * is the only one that builds useful outbound Packet objects.
 * <p>
 * MessageOutputStream -&gt; ConnectionDataReceiver -&gt; Connection -&gt; PacketQueue -&gt; I2PSession
 * <p>
 * There's one of these per MessageOutputStream.
 * It stores no state. It sends everything to the Connection unless
 * the Connection is closed.
 */
class ConnectionDataReceiver implements MessageOutputStream.DataReceiver {
    /** <p>Application context. */
    private final I2PAppContext _context;
    /** <p>Class logger. */
    private final Log _log;
    /** <p>Streaming connection. */
    private final Connection _connection;
    /** <p>Dummy status. */
    private static final MessageOutputStream.WriteStatus _dummyStatus = new DummyStatus();
    /** <p>Payload cache. */
    private static final ByteCache _payloadCache = ByteCache.getInstance(128, Packet.MAX_PAYLOAD_SIZE);
    /**
     * <p>Reusable empty payload -- avoids per-packet ByteArray allocation for ACK-only packets.
     * Shared across all instances via _dataLock in {@link MessageOutputStream}.
     */
    private static final ByteArray EMPTY_PAYLOAD = new ByteArray(new byte[0]);

    /**
     * <p>Create a data receiver for the given connection.
     * @param ctx application context, used to look up this class's logger
     * @param con non-null
     */
    public ConnectionDataReceiver(I2PAppContext ctx, Connection con) {
        _context = ctx;
        _log = ctx.logManager().getLog(ConnectionDataReceiver.class);
        _connection = con;
    }

    /**
     * <p>This tells the flusher in MessageOutputStream whether to flush.
     * It won't flush if this returns true.
     * <p>
     * It was: return con.getUnackedPacketsSent() &gt; 0 (i.e. Nagle)
     * But then, for data that fills more than one packet, the last part of
     * the data isn't sent until all the previous packets are acked. Which is very slow.
     * The poor interaction of Nagle and Delayed Acknowledgements is well-documented.
     * <p>
     * So let's send data along unless the outbound window is full.
     * (i.e. no-Nagle or TCP_NODELAY)
     * <p>
     * Probably should have a configuration option for this.
     *
     * @return true while the outbound window is full, so nothing should be flushed yet
     */
    public boolean writeInProcess() {
        return _connection.getUnackedPacketsSent() >= _connection.getOptions().getWindowSize();
    }

    /**
     * <p>Send some data through the connection, or if there is no new data, this
     * may generate a packet with a plain ACK/NACK or CLOSE, or nothing whatsoever
     * if there's nothing new to send.
     * <p>
     * This is called from MessageOutputStream, i.e. data from the client.
     *
     * @param buf data to be sent - may be null
     * @param off offset into the buffer to start writing from
     * @param size how many bytes of the buffer to write (may be 0)
     * @return an object to allow optional blocking for data acceptance or delivery.
     */
    public MessageOutputStream.WriteStatus writeData(byte[] buf, int off, int size) {
        Connection con = _connection;
        if (con == null) {
            if (_log.shouldWarn()) {
                _log.warn("Connection is null -> Dropping the write of " + size + " bytes");
            }
            return _dummyStatus;
        }

        boolean doSend = true;

        if ((size <= 0) && (con.getLastSendId() >= 0)) {
            if (con.getOutputStream().getClosed()) {
                if (con.getCloseSentOn() <= 0) {
                    doSend = true;
                } else {
                    doSend = false;
                }
            } else {
                doSend = false;
            }
        }

        if (con.getUnackedPacketsReceived() > 0) {
            doSend = true;
        }

        if (_log.shouldDebug()) {
            long closeSentOn = con.getCloseSentOn();
            _log.debug("Writing data -> Size: " + size + " bytes" + " * " + (doSend ? "Sending" : "Not sending") +
                       " * Output " + (con.getOutputStream().getClosed() ? "closed" : "open") +
                       "\n* Close sent: " + (closeSentOn > 0
                                            ? DataHelper.formatDuration(_context.clock().now() - closeSentOn)
                                              + " ago"
                                            : "Not sent") +
                       " * Unacked packets: " + con.getUnackedPacketsReceived());
        }

        if (doSend) {
            PacketLocal packet = send(buf, off, size);
            if ((packet.getSequenceNum() > 0) || packet.isFlagSet(Packet.FLAG_SYNCHRONIZE)) {
                if (packet.isEnqueued()) {
                    return packet;
                } else {
                    return new FailedWriteStatus(new IOException("Send failed: queue full"));
                }
            } else {
                return _dummyStatus;
            }
        } else {
            return _dummyStatus;
        }
    }

    /** <p>Failed write status. */
    private static class FailedWriteStatus implements MessageOutputStream.WriteStatus {
        /** <p>The I/O error that caused the failure. */
        private final IOException _error;

        /**
         * <p>Holds the I/O error to rethrow from the wait methods.
         *
         * @param error the io error to rethrow
         */
        public FailedWriteStatus(IOException error) {
            _error = error;
        }

        /**
         * <p>Wait for the write to complete.
         */
        public void waitForCompletion(int maxWaitMs) throws IOException {
            throw _error;
        }

        /**
         * <p>Wait for the write to be accepted.
         */
        public void waitForAccept(int maxWaitMs) throws IOException {
            throw _error;
        }

        /**
         * <p>Whether the write was accepted.
         */
        public boolean writeAccepted() { return false; }
        /**
         * <p>Whether the write failed.
         */
        public boolean writeFailed() { return true; }
    }

    /**
     * <p>Send some data through the connection, attaching any appropriate flags
     * onto the packet.
     * <p>
     * Called externally from Connection with args (null, 0, 0) to send an ack.
     *
     * @param buf data to be sent - may be null
     * @param off offset into the buffer to start writing from
     * @param size how many bytes of the buffer to write (may be 0)
     * @return the packet sent
     */
    public PacketLocal send(byte[] buf, int off, int size) {
        return send(buf, off, size, false);
    }

    /**
     * <p>
     * Called externally from Connection with args (null, 0, 0, true) to send an empty data packet.
     *
     * @param buf data to be sent - may be null
     * @param off offset into the buffer to start writing from
     * @param size how many bytes of the buffer to write (may be 0)
     * @param forceIncrement even if the buffer is empty, increment the packetId
     * so we get an ACK back
     * @return the packet sent
     */
    public PacketLocal send(byte[] buf, int off, int size, boolean forceIncrement) {
        PacketLocal packet = buildPacket(buf, off, size, forceIncrement);
        _connection.sendPacket(packet);
        return packet;
    }

    /**
     * <p>Whether the packet carries no data and only serves to elicit an ACK.
     *
     * @param size the payload size in bytes, 0 or less meaning no data
     * @return true if there is no data, this is not a SYN, and it is not the
     *         first CLOSE packet
     */
    private boolean isAckOnly(int size) {
        return size <= 0 && // no data
                          _connection.getLastSendId() >= 0 && // not a SYN
                          (!_connection.getOutputStream().getClosed() || // not a CLOSE
                           _connection.getCloseSentOn() > 0); // or it is a dup CLOSE
    }

    /**
     * <p>Compose a packet.
     * Most flags are set here; however, some are set in {@link net.i2p.client.streaming.impl.Connection#sendPacket}
     * and {@link net.i2p.client.streaming.impl.Connection.ResendPacketEvent#retransmit()}.
     * Take care not to set the same options both here and in Connection.
     *
     * @param buf data to be sent - may be null
     * @param off offset into the buffer to start writing from
     * @param size how many bytes of the buffer to write (may be 0)
     * @param forceIncrement even if the buffer is empty, increment the packetId
     * so we get an ACK back
     * @return the packet to be sent
     */
    private PacketLocal buildPacket(byte[] buf, int off, int size, boolean forceIncrement) {
        if (size > Packet.MAX_PAYLOAD_SIZE) throw new IllegalArgumentException("size is too large (" + size + ")");
        boolean ackOnly = isAckOnly(size);
        boolean isFirst = (_connection.getAckedPackets() <= 0) && (_connection.getUnackedPacketsSent() <= 0);

        PacketLocal packet = new PacketLocal(_context, _connection.getRemotePeer(), _connection);
        ByteArray data;
        if (size > 0) {
            data = _payloadCache.acquire();
            System.arraycopy(buf, off, data.getData(), 0, size);
        } else {
            data = EMPTY_PAYLOAD;
        }
        data.setValid(size);
        data.setOffset(0);
        packet.setPayload(data);
        if ((ackOnly && !forceIncrement) && (!isFirst)) {packet.setSequenceNum(0);}
        else {packet.setSequenceNum(_connection.getNextOutboundPacketNum());}
        packet.setSendStreamId(_connection.getSendStreamId());
        packet.setReceiveStreamId(_connection.getReceiveStreamId());

        // Do not set optional delay here, set in Connection.sendPacket()

        // bugfix release 0.7.8, we weren't dividing by 1000
        packet.setResendDelay(_connection.getOptions().getResendDelay() / 1000);

        if (isFirst) {
            packet.setFlag(Packet.FLAG_SYNCHRONIZE);
            packet.setOptionalFrom();
            packet.setOptionalMaxSize(_connection.getOptions().getMaxMessageSize());
            if (!_connection.isInbound()) {
                byte[] h = _connection.getRemotePeer().calculateHash().getData();
                long[] fakeNacks = new long[8];
                for (int i = 0; i < 8; i++) {fakeNacks[i] = DataHelper.fromLong(h, i << 2, 4);}
                packet.setNacks(fakeNacks);
            }
        }
        packet.setLocalPort(_connection.getLocalPort());
        packet.setRemotePort(_connection.getPort());
        if (_connection.getSendStreamId() == Packet.STREAM_ID_UNKNOWN) {
            packet.setFlag(Packet.FLAG_NO_ACK);
        }

        // don't set the closed flag if this is a plain ACK and there are outstanding
        // packets sent, otherwise the other side could receive the CLOSE prematurely,
        // since this ACK could arrive before the unacked payload message.
        if (_connection.getOutputStream().getClosed() &&
            ((size > 0) || (_connection.getUnackedPacketsSent() <= 0) || (packet.getSequenceNum() > 0)) ) {
            packet.setFlag(Packet.FLAG_CLOSE);
            _connection.notifyCloseSent();
        }
        if (_connection.getOptions().getProfile() == I2PSocketOptions.PROFILE_INTERACTIVE) {
            packet.setFlag(Packet.FLAG_PROFILE_INTERACTIVE);
        }
        if (_log.shouldDebug()) {
            _log.debug("New Outbound packet (ACKs not yet filled in): " + packet + " on " + _connection);
        }
        return packet;
    }

    /**
     * <p>Used if no new packet was sent.
     */
    private static final class DummyStatus implements MessageOutputStream.WriteStatus {
        /** <p>A write status that records nothing. */
        private DummyStatus() {}

        /**
         * <p>Wait for the write to be accepted.
         */
        public final void waitForAccept(int maxWaitMs) { /* no-op */ }
        /**
         * <p>Wait for the write to complete.
         */
        public final void waitForCompletion(int maxWaitMs) { /* no-op */ }
        /**
         * <p>Whether the write was accepted.
         */
        public final boolean writeAccepted() { return true; }
        /**
         * <p>Whether the write failed.
         */
        public final boolean writeFailed() { return false; }
    }

    /** <p>Release resources held by this receiver. */
    void destroy() { /* no-op */ }
}
