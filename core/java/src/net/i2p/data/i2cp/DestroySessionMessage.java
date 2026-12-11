package net.i2p.data.i2cp;

/*
 * free (adj.): unencumbered; not under the control of others
 * Written by jrandom in 2003 and released into the public domain
 * with no warranty of any kind, either expressed or implied.
 * It probably won't make your computer catch on fire, or eat
 * your children, but it might.  Use at your own risk.
 *
 */

import net.i2p.data.DataFormatException;
import net.i2p.util.ByteArrayStream;

import java.io.IOException;
import java.io.InputStream;

/**
 * <p>Defines the message a client sends to a router when destroying
 * existing session.
 *
 */
public class DestroySessionMessage extends I2CPMessageImpl {
    /**
     * <p>I2CP message type code for a session teardown request.
     */
    public static final int MESSAGE_TYPE = 3;
    /** <p>The session the client is closing. */
    private SessionId _sessionId;

    /**
     * <p>Creates an empty message, needed by I2CP deserialization.
     */
    public DestroySessionMessage() { /* required for I2CP deserialization */ }

    /**
     * <p>Session being closed.
     * @return the session id, null until set or read
     */
    public SessionId getSessionId() {
        return _sessionId;
    }

    /**
     * <p>Return the SessionId for this message.
     *
     * @since 0.9.21
     */
    @Override
    public SessionId sessionId() {
        return _sessionId;
    }

    /**
     * <p>Session ID for this message.
     *
     * @param id the session to terminate, which this message will be sent on
     */
    public void setSessionId(SessionId id) {
        _sessionId = id;
    }

    /**
     * <p>Read the message body from the input stream.
     */
    @Override
    protected void doReadMessage(InputStream in, int size) throws I2CPMessageException, IOException {
        SessionId id = new SessionId();
        try {
            id.readBytes(in);
        } catch (DataFormatException dfe) {
            throw new I2CPMessageException("Unable to load the message data", dfe);
        }
        setSessionId(id);
    }

    /**
     * <p>Write the message body to the output stream.
     */
    @Override
    protected byte[] doWriteMessage() throws I2CPMessageException, IOException {
        if (_sessionId == null) throw new I2CPMessageException("Unable to write out the message as there is not enough data");
        ByteArrayStream os = new ByteArrayStream(2);
        try {
            _sessionId.writeBytes(os);
        } catch (DataFormatException dfe) {
            throw new I2CPMessageException("Error writing out the message data", dfe);
        }
        return os.toByteArray();
    }

    /**
     * <p>Returns the I2CP message type code for this message.
     * @return {@link #MESSAGE_TYPE}, 3
     */
    @Override
    public int getType() {
        return MESSAGE_TYPE;
    }
/** <p>Returns a string representation of this message. */
    @Override
    public String toString() {
        StringBuilder buf = new StringBuilder(); // NOPMD - AvoidUnnecessaryStringBuilderCreation
        buf.append("[DestroySessionMessage: ");
        buf.append("\n\tSessionId: ").append(_sessionId);
        buf.append("]");
        return buf.toString();
    }
}
