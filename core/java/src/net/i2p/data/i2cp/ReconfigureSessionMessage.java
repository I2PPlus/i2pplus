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

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;

/**
 * <p>Defines the message a client sends to a router when
 * updating the config on an existing session.
 *
 */
public class ReconfigureSessionMessage extends I2CPMessageImpl {
    /**
     * <p>I2CP message type number identifying a session reconfiguration request.
     */
    public static final int MESSAGE_TYPE = 2;
    /** <p>The session being reconfigured. */
    private SessionId _sessionId;
    /** <p>The new options for that session. */
    private SessionConfig _sessionConfig;

    /**
     * <p>Creates an empty message, for I2CP deserialization.
     */
    public ReconfigureSessionMessage() { /* required for I2CP deserialization */ }

    /**
     * <p>Session being reconfigured.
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
     * @param id session to which this reconfiguration applies
     */
    public void setSessionId(SessionId id) {
        _sessionId = id;
    }

    /**
     * <p>New configuration to apply to the session.
     * @return the session config, null until set or read
     */
    public SessionConfig getSessionConfig() {
        return _sessionConfig;
    }

    /**
     * <p>Session config for this message.
     *
     * @param config new settings to apply to the client session
     */
    public void setSessionConfig(SessionConfig config) {
        _sessionConfig = config;
    }

    /**
     * <p>Read the message body from the input stream.
     */
    @Override
    protected void doReadMessage(InputStream in, int size) throws I2CPMessageException, IOException {
        try {
            _sessionId = new SessionId();
            _sessionId.readBytes(in);
            _sessionConfig = new SessionConfig();
            _sessionConfig.readBytes(in);
        } catch (DataFormatException dfe) {
            throw new I2CPMessageException("Unable to load the message data", dfe);
        }
    }

    /**
     * <p>Write the message body to the output stream.
     */
    @Override
    protected byte[] doWriteMessage() throws I2CPMessageException, IOException {
        if (_sessionId == null || _sessionConfig == null) throw new I2CPMessageException("Unable to write out the message as there is not enough data");
        ByteArrayOutputStream os = new ByteArrayOutputStream(1024);
        try {
            _sessionId.writeBytes(os);
            _sessionConfig.writeBytes(os);
        } catch (DataFormatException dfe) {
            throw new I2CPMessageException("Error writing out the message data", dfe);
        }
        return os.toByteArray();
    }

    /**
     * <p>Reports this message's I2CP type number.
     * @return ReconfigureSessionMessage's I2CP type number, for dispatch
     */
    @Override
    public int getType() {
        return MESSAGE_TYPE;
    }
/** <p>Returns a string representation of this message. */
    @Override
    public String toString() {
        StringBuilder buf = new StringBuilder(); // NOPMD - AvoidUnnecessaryStringBuilderCreation
        buf.append("[ReconfigureSessionMessage: ");
        buf.append("\n\tSessionId: ").append(_sessionId);
        buf.append("\n\tSessionConfig: ").append(_sessionConfig);
        buf.append("]");
        return buf.toString();
    }
}
