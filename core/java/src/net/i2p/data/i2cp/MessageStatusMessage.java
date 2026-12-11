package net.i2p.data.i2cp;

/*
 * free (adj.): unencumbered; not under the control of others
 * Written by jrandom in 2003 and released into the public domain
 * with no warranty of any kind, either expressed or implied.
 * It probably won't make your computer catch on fire, or eat
 * your children, but it might.  Use at your own risk.
 */

import net.i2p.data.DataFormatException;
import net.i2p.data.DataHelper;

import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;

/**
 * <p>Defines the message a router sends to a client about a single message.
 * For incoming messages, it tells the client that a new message is available.
 * For outgoing messages, it tells the client whether the message was delivered.
 *
 */
public class MessageStatusMessage extends I2CPMessageImpl {
    /**
     * <p>I2CP message type ID written to the wire header.
     */
    public static final int MESSAGE_TYPE = 22;
    /** <p>The session the message belongs to. */
    private int _sessionId;
    /** <p>The message being reported on. */
    private long _messageId;
    /** <p>The nonce the message was sent with. */
    private long _nonce;
    /** <p>Size of the message, in bytes. */
    private long _size;
    /** <p>What happened to the message. */
    private int _status;

    /**
     * <p>For incoming messages. All the rest are for outgoing.
     */
    public static final int STATUS_AVAILABLE = 0;

    /**
     * <p>The router accepted the message for delivery, without guaranteeing success.
     */
    public static final int STATUS_SEND_ACCEPTED = 1;

    /** <p>Unused best-effort success status code. */
    public static final int STATUS_SEND_BEST_EFFORT_SUCCESS = 2;

    /**
     * <p>A probable failure, but we don't know for sure.
     */
    public static final int STATUS_SEND_BEST_EFFORT_FAILURE = 3;

    /**
     * <p>Generic success.
     * May not really be guaranteed, as the best-effort
     * success code is unused.
     */
    public static final int STATUS_SEND_GUARANTEED_SUCCESS = 4;

    /**
     * <p>Generic failure, specific cause unknown.
     * May not really be a guaranteed failure, as the best-effort
     * failure code is unused.
     */
    public static final int STATUS_SEND_GUARANTEED_FAILURE = 5;

    /**
     * <p>The far-end destination is local and we are pretty darn sure
     * the delivery succeeded.
     *
     * @since 0.9.5
     */
    public static final int STATUS_SEND_SUCCESS_LOCAL = 6;

    /**
     * <p>The far-end destination is local but delivery failed for some reason.
     * This is a guaranteed failure.
     *
     * @since 0.9.5
     */
    public static final int STATUS_SEND_FAILURE_LOCAL = 7;

    /**
     * <p>The router is not ready, has shut down, or has major problems.
     * This is a guaranteed failure.
     *
     * @since 0.9.5
     */
    public static final int STATUS_SEND_FAILURE_ROUTER = 8;

    /**
     * <p>The PC apparently has no network connectivity at all.
     * This is a guaranteed failure.
     *
     * @since 0.9.5
     */
    public static final int STATUS_SEND_FAILURE_NETWORK = 9;

    /**
     * <p>The session is invalid or closed.
     * This is a guaranteed failure.
     *
     * @since 0.9.5
     */
    public static final int STATUS_SEND_FAILURE_BAD_SESSION = 10;

    /**
     * <p>The message payload is invalid or zero-length or too big.
     * This is a guaranteed failure.
     *
     * @since 0.9.5
     */
    public static final int STATUS_SEND_FAILURE_BAD_MESSAGE = 11;

    /**
     * <p>Something is invalid in the message options, or the expiration
     * is too far in the future.
     * This is a guaranteed failure.
     *
     * @since 0.9.5
     */
    public static final int STATUS_SEND_FAILURE_BAD_OPTIONS = 12;

    /**
     * <p>Some queue or buffer in the router is full and the message was dropped.
     * This is a guaranteed failure.
     *
     * @since 0.9.5
     */
    public static final int STATUS_SEND_FAILURE_OVERFLOW = 13;

    /**
     * <p>Message expired before it could be sent.
     * This is a guaranteed failure.
     *
     * @since 0.9.5
     */
    public static final int STATUS_SEND_FAILURE_EXPIRED = 14;

    /**
     * <p>Local leaseset problems. The client has not yet signed
     * a leaseset, or the local keys are invalid, or it has expired,
     * or it does not have any tunnels in it.
     * This is a guaranteed failure.
     *
     * @since 0.9.5
     */
    public static final int STATUS_SEND_FAILURE_LOCAL_LEASESET = 15;

    /**
     * <p>Local problems - no outbound tunnel to send through,
     * or no inbound tunnel if a reply is required.
     * This is a guaranteed failure.
     *
     * @since 0.9.5
     */
    public static final int STATUS_SEND_FAILURE_NO_TUNNELS = 16;

    /**
     * <p>The certs or options in the destination or leaseset indicate that
     * it uses an encryption format that we don't support, so we can't talk to it.
     * This is a guaranteed failure.
     *
     * @since 0.9.5
     */
    public static final int STATUS_SEND_FAILURE_UNSUPPORTED_ENCRYPTION = 17;

    /**
     * <p>Something strange is wrong with the far-end destination.
     * Bad format, unsupported options, certificates, etc.
     * This is a guaranteed failure.
     *
     * @since 0.9.5
     */
    public static final int STATUS_SEND_FAILURE_DESTINATION = 18;

    /**
     * <p>We got the far-end leaseset but something strange is wrong with it.
     * Unsupported options or certificates, no tunnels, etc.
     * This is a guaranteed failure.
     *
     * @since 0.9.5
     */
    public static final int STATUS_SEND_FAILURE_BAD_LEASESET = 19;

    /**
     * <p>We got the far-end leaseset but it's expired and can't get a new one.
     * This is a guaranteed failure.
     *
     * @since 0.9.5
     */
    public static final int STATUS_SEND_FAILURE_EXPIRED_LEASESET = 20;

    /**
     * <p>Could not find the far-end destination's lease set.
     * This is a common failure, equivalent to a DNS lookup fail.
     * This is a guaranteed failure.
     *
     * @since 0.9.5
     */
    public static final int STATUS_SEND_FAILURE_NO_LEASESET = 21;

    /**
     * <p>The far-end destination's lease set was a meta lease set,
     * and cannot be sent to. The client should request the meta
     * lease set's contents with a HostLookupMessage, and select
     * one of the hashes contained within to lookup and send to.
     * This is a guaranteed failure.
     *
     * @since 0.9.41
     */
    public static final int STATUS_SEND_FAILURE_META_LEASESET = 22;

    /**
     * <p>Message was attempted to be sent to the same Destination.
     * This is a guaranteed failure.
     *
     * @since 0.9.62
     */
    public static final int STATUS_SEND_FAILURE_LOOPBACK = 23;

    /**
     * <p>NOTE: Add any new status codes to handlers in:
     * net.i2p.client.impl.MessageState
     * net.i2p.client.impl.MessageStatusMessageHandler
     * net.i2p.client.streaming.I2PSocketException
     * net.i2p.client.streaming.impl.PacketQueue
     * net.i2p.i2ptunnel.I2PTunnelHTTPClientBase
     * and update http://i2p-projekt.i2p/spec/i2cp
     */
    public MessageStatusMessage() {
        _sessionId = -1;
        _status = -1;
        _messageId = -1;
        _size = -1;
        _nonce = -1;
    }

    /**
     * <p>Session the status applies to.
     * @return the session id 0-65535, or -1 if not set
     */
    public long getSessionId() {
        return _sessionId;
    }

    /**
     * <p>Return the SessionId for this message.
     *
     * @since 0.9.21
     */
    @Override
    public SessionId sessionId() {
        return _sessionId >= 0 ? new SessionId(_sessionId) : null;
    }

    /**
     * <p>Session ID for this message.
     *
     * @param id 0-65535
     */
    public void setSessionId(long id) {
        _sessionId = (int) id;
    }

    /**
     * <p>Status code describing what happened to the message.
     * @return one of the STATUS_* constants
     */
    public int getStatus() {
        return _status;
    }

    /**
     * <p>Status code for this message.
     *
     * @param status 0-255
     */
    public void setStatus(int status) {
        _status = status;
    }

    /**
     * <p>Is the status code a success status code?
     *
     * @return true for STATUS_SEND_GUARANTEED_SUCCESS, STATUS_SEND_BEST_EFFORT_SUCCESS,
     *         STATUS_SEND_SUCCESS_LOCAL, STATUS_SEND_ACCEPTED or STATUS_AVAILABLE
     * @since 0.9.5
     */
    public boolean isSuccessful() {
        return isSuccessful(_status);
    }

    /**
     * <p>Is the status code a success status code?
     *
     * @param status one of the STATUS_* constants to classify
     * @return true for the five STATUS_* success codes, false otherwise
     * @since 0.9.5
     */
    public static boolean isSuccessful(int status) {
        return status == STATUS_SEND_GUARANTEED_SUCCESS || status == STATUS_SEND_BEST_EFFORT_SUCCESS || status == STATUS_SEND_SUCCESS_LOCAL || status == STATUS_SEND_ACCEPTED || status == STATUS_AVAILABLE;
    }

    /**
     * <p>This is the router's ID for the message.
     * @return the message id
     */
    public long getMessageId() {
        return _messageId;
    }

    /**
     * <p>This is the router's ID for the message.
     *
     * @param id the router-assigned identifier of the message this status describes
     */
    public void setMessageId(long id) {
        _messageId = id;
    }

    /**
     * <p>Size of the message payload as counted by the router.
     * @return the payload size in bytes
     */
    public long getSize() {
        return _size;
    }

    /**
     * <p>Size of the message data.
     *
     * @param size the payload size in bytes as counted by the router
     */
    public void setSize(long size) {
        _size = size;
    }

    /**
     * <p>This is the client's ID for the message.
     * @return the client-chosen nonce for this message
     */
    public long getNonce() {
        return _nonce;
    }

    /**
     * <p>This is the client's ID for the message.
     *
     * @param nonce the client-chosen identifier the router echoes back in this status
     */
    public void setNonce(long nonce) {
        _nonce = nonce;
    }

    /**
     * <p>Human-readable name of a status constant.
     * @param status the STATUS_* constant to translate
     * @return an upper-case string such as AVAILABLE, or SEND FAILURE CODE: n
     *         for unrecognized values
     */
    public static final String getStatusString(int status) {
        switch (status) {
            case STATUS_AVAILABLE: return "AVAILABLE";
            case STATUS_SEND_ACCEPTED: return "SEND ACCEPTED";
            case STATUS_SEND_BEST_EFFORT_SUCCESS: return "BEST EFFORT SUCCESS";
            case STATUS_SEND_GUARANTEED_SUCCESS: return "GUARANTEED SUCCESS";
            case STATUS_SEND_SUCCESS_LOCAL: return "LOCAL SUCCESS";
            case STATUS_SEND_BEST_EFFORT_FAILURE: return "PROBABLE FAILURE";
            case STATUS_SEND_FAILURE_NO_TUNNELS: return "NO LOCAL TUNNELS";
            case STATUS_SEND_FAILURE_NO_LEASESET: return "LEASESET NOT FOUND";
            default: return "SEND FAILURE CODE: " + status;
        }
    }

    /**
     * <p>Read the message body from the input stream.
     */
    @Override
    protected void doReadMessage(InputStream in, int size) throws I2CPMessageException, IOException {
        try {
            _sessionId = (int) DataHelper.readLong(in, 2);
            _messageId = DataHelper.readLong(in, 4);
            _status = in.read();
            // EOF will be caught below
            _size = DataHelper.readLong(in, 4);
            _nonce = DataHelper.readLong(in, 4);
        } catch (DataFormatException dfe) {
            throw new I2CPMessageException("Unable to load the message data", dfe);
        }
    }

    /**
     * <p>Override to reduce mem churn.
     *
     * @throws IOException if the stream rejects the written fields
     */
    @Override
    public void writeMessage(OutputStream out) throws I2CPMessageException, IOException {
        int len = 2 + // sessionId
                        4 + // messageId
                        1 + // status
                        4 + // size
                        4; // nonce

        try {
            DataHelper.writeLong(out, 4, len);
            out.write((byte) MESSAGE_TYPE);
            DataHelper.writeLong(out, 2, _sessionId);
            DataHelper.writeLong(out, 4, _messageId);
            out.write((byte) _status);
            DataHelper.writeLong(out, 4, _size);
            DataHelper.writeLong(out, 4, _nonce);
        } catch (DataFormatException dfe) {
            throw new I2CPMessageException("Unable to write the message length or type", dfe);
        }
    }

    /**
     * <p>Write the message body to the output stream.
     */
    @Override
    protected byte[] doWriteMessage() throws I2CPMessageException, IOException {
        throw new UnsupportedOperationException("This shouldn't be called... use writeMessage(out)");
    }

    /**
     * <p>I2CP message type sent for this message.
     * @return the fixed MESSAGE_TYPE of this class
     */
    @Override
    public int getType() {
        return MESSAGE_TYPE;
    }
    /**
     * <p>A string representation of this message, as a log entry: the class on the
     * first line, then one {@code " * "} bullet with the status and the
     * identifiers. The status is the words for the code, with the number beside
     * them for grepping. No arrow - a toString() is the subject, and the message
     * that interpolates it owns the `Event -&gt; Result` spine.
     */
    @Override
    public String toString() {
        StringBuilder buf = new StringBuilder();
        buf.append("MessageStatusMessage");
        buf.append("\n* Status: ").append(getStatusString(_status)).append(" (").append(_status).append(')');
        buf.append(" * MsgID: ").append(_messageId);
        buf.append(" * SessionID: ").append(_sessionId);
        buf.append(" * Nonce: ").append(_nonce);
        if (_size > 0) {
            buf.append(" * Size: ").append(_size).append(" bytes");
        }
        return buf.toString();
    }
}
