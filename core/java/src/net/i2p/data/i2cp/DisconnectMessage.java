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
import net.i2p.data.DataHelper;
import net.i2p.util.ByteArrayStream;

import java.io.IOException;
import java.io.InputStream;

/**
 * <p>Defines the message a client sends to a router when destroying
 * existing session.
 *
 */
public class DisconnectMessage extends I2CPMessageImpl {
    /**
     * <p>I2CP message type ID written to the wire header.
     */
    public static final int MESSAGE_TYPE = 30;
    /** <p>Why the router closed the connection, as shown to the client. */
    private String _reason;

    /**
     * <p>Builds the disconnect with no reason; used by I2CP deserialization.
     */
    public DisconnectMessage() { /* required for I2CP deserialization */ }

    /**
     * <p>Reason the client gave for closing the session.
     * @return the reason text, or null if the message was built without one
     */
    public String getReason() {
        return _reason;
    }

    /**
     * <p>Reason for the disconnect.
     * @param reason the reason the client is closing the session, written into the message body and shown by the router in its session logs; null when no reason is given
     */
    public void setReason(String reason) {
        _reason = reason;
    }

    /**
     * <p>Read the message body from the input stream.
     */
    @Override
    protected void doReadMessage(InputStream in, int size) throws I2CPMessageException, IOException {
        _reason = DataHelper.readString(in);
    }

    /**
     * <p>Write the message body to the output stream.
     */
    @Override
    protected byte[] doWriteMessage() throws I2CPMessageException, IOException {
        int len = 1;
        if (_reason != null) len += _reason.length();
        ByteArrayStream os = new ByteArrayStream(len);
        try {
            DataHelper.writeString(os, _reason);
        } catch (DataFormatException dfe) {
            throw new I2CPMessageException("Error writing out the message data", dfe);
        }
        return os.toByteArray();
    }

    /**
     * <p>I2CP message type sent for this message.
     * @return the I2CP message type ID, always {@link #MESSAGE_TYPE}
     */
    @Override
    public int getType() {
        return MESSAGE_TYPE;
    }
/** <p>Returns a string representation of this message. */
    @Override
    public String toString() {
        StringBuilder buf = new StringBuilder(); // NOPMD - AvoidUnnecessaryStringBuilderCreation
        buf.append("[DisconnectMessage: ");
        buf.append("\n\tReason: ").append(getReason());
        buf.append("]");
        return buf.toString();
    }
}
