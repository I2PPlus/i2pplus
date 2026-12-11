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
import net.i2p.data.Payload;

import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;

/**
 * <p>Defines the payload message a router sends to the client.
 *
 */
public class MessagePayloadMessage extends I2CPMessageImpl {
    /**
     * <p>I2CP message type code for a payload message.
     */
    public static final int MESSAGE_TYPE = 31;
    /** <p>The session the payload is for. */
    private int _sessionId;
    /** <p>The message the payload belongs to. */
    private long _messageId;
    /** <p>The message contents. */
    private Payload _payload;

    /**
     * <p>For reading.
     * Deprecated for writing, use 3-arg constructor.
     */
    public MessagePayloadMessage() {
        _sessionId = -1;
        _messageId = -1;
    }

    /**
     * <p>For writing.
     *
     * @param sessID the session the message belongs to, stored truncated to 32 bits
     * @param msgID the message ID used to correlate the payload with its reply
     * @param payload the payload to deliver to the session
     * @since 0.9.54
     */
    public MessagePayloadMessage(long sessID, long msgID, Payload payload) {
        synchronized (this) {
            _sessionId = (int) sessID;
            _messageId = msgID;
            _payload = payload;
        }
    }

    /**
     * <p>Get the session this message was sent on.
     *
     * @return the session ID
     */
    public synchronized long getSessionId() {
        return _sessionId;
    }

    /**
     * <p>Return the SessionId for this message.
     *
     * @since 0.9.21
     */
    @Override
    public synchronized SessionId sessionId() {
        return _sessionId >= 0 ? new SessionId(_sessionId) : null;
    }

    /**
     * <p>Get the message ID, unique within the session.
     *
     * @return the message ID
     */
    public synchronized long getMessageId() {
        return _messageId;
    }

    /**
     * <p>Get the payload carried by this message.
     *
     * @return the payload to deliver to the session, or null if not yet set
     */
    public synchronized Payload getPayload() {
        return _payload;
    }

    /** <p>{@inheritDoc} */
    @Override
    protected synchronized void doReadMessage(InputStream in, int size) throws I2CPMessageException, IOException {
        try {
            _sessionId = (int) DataHelper.readLong(in, 2);
            _messageId = DataHelper.readLong(in, 4);
            _payload = new Payload();
            _payload.readBytes(in);
        } catch (DataFormatException dfe) {
            throw new I2CPMessageException("Unable to load the message data", dfe);
        }
    }

    /**
     * <p>Write the message body to the output stream.
     *
     * @throws UnsupportedOperationException always, as this message is read-only
              once constructed
     */
    @Override
    protected byte[] doWriteMessage() throws I2CPMessageException, IOException {
        throw new UnsupportedOperationException();
    }

    /**
     * <p>Write out the full message to the stream, including the 4 byte size and 1
     * byte type header.
     *
     * @throws IOException if there's an error writing to the stream
     */
    @Override
    public synchronized void writeMessage(OutputStream out) throws I2CPMessageException, IOException {
        if (_sessionId < 0) throw new I2CPMessageException("Cannot write message -> Session ID not defined");
        if (_messageId < 0) throw new I2CPMessageException("Cannot write message -> Message ID not defined");
        if (_payload == null) throw new I2CPMessageException("Cannot write message -> Payload not defined");

        int size = 2 + 4 + 4 + _payload.getSize();
        try {
            DataHelper.writeLong(out, 4, size);
            out.write((byte) MESSAGE_TYPE);
            DataHelper.writeLong(out, 2, _sessionId);
            DataHelper.writeLong(out, 4, _messageId);
            DataHelper.writeLong(out, 4, _payload.getSize());
            out.write(_payload.getEncryptedData());
        } catch (DataFormatException dfe) {
            throw new I2CPMessageException("Cannot write message length or type", dfe);
        }
    }

    /** <p>{@inheritDoc} */
    @Override
    public int getType() {
        return MESSAGE_TYPE;
    }

    /**
     * <p>A string representation of this message, as a log entry: the class on the
     * first line, then one {@code " * "} bullet carrying the identifiers and the
     * payload size. The values are labelled, not wrapped in hash brackets - the
     * console linkifier parses {@code [xxxxxx]} as a router hash, so a bracketed
     * {@code MsgID} reads as a broken link.
     */
    @Override
    public String toString() {
        StringBuilder buf = new StringBuilder(); // NOPMD - AvoidUnnecessaryStringBuilderCreation
        buf.append("MessagePayloadMessage").append("\n* MsgID: ").append(_messageId)
           .append(" * SessionID: ").append(_sessionId)
           .append(" * ").append(_payload);
        return buf.toString();
    }
}
