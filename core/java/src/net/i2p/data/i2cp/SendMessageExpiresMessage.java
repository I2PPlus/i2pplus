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
import net.i2p.data.DateAndFlags;
import net.i2p.data.Destination;
import net.i2p.data.Payload;

import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.util.Date;

/**
 * <p>Same as SendMessageMessage, but with an expiration to be passed to the router
 * <p>
 * As of 0.8.4, retrofitted to use {@link DateAndFlags}. Backwards compatible.
 *
 */
public class SendMessageExpiresMessage extends SendMessageMessage {
    /**
     * <p>The I2CP message type number for an expiry-timed send request.
     */
    public static final int MESSAGE_TYPE = 36;
    /** <p>When the message expires, together with its flags. */
    private final DateAndFlags _daf;

    /**
     * <p>For reading.
     * Deprecated for writing, use 4-arg constructor.
     */
    public SendMessageExpiresMessage() {
        super();
        _daf = new DateAndFlags();
    }

    /**
     * <p>For writing.
     *
     * @param options the date and flags to write in the message
     * @deprecated use 5-arg constructor
     * @since 0.9.2
     */
    @Deprecated
    public SendMessageExpiresMessage(DateAndFlags options) {
        super();
        _daf = options;
    }

    /**
     * <p>For writing.
     *
     * @param sessID the session the message is sent under
     * @param dest the destination the message is addressed to
     * @param payload the message payload to send
     * @param nonce the transaction nonce the reply must echo
     * @since 0.9.54
     */
    public SendMessageExpiresMessage(SessionId sessID, Destination dest, Payload payload, long nonce) {
        super(sessID, dest, payload, nonce);
        _daf = new DateAndFlags();
    }

    /**
     * <p>For writing.
     *
     * @param sessID the session the message is sent under
     * @param dest the destination the message is addressed to
     * @param payload the message payload to send
     * @param nonce the transaction nonce the reply must echo
     * @param options the DateAndFlags wrapping the expiration timestamp and the message flags
     * @since 0.9.54
     */
    public SendMessageExpiresMessage(SessionId sessID, Destination dest, Payload payload, long nonce, DateAndFlags options) {
        super(sessID, dest, payload, nonce);
        _daf = options;
    }

    /**
     * <p>The Date object is created here, it is not cached.
     * Use {@link #getExpirationTime()} if you only need the long value.
     * @return the absolute date after which the message should be discarded,
     *         built fresh from the wire timestamp on every call and never null
     */
    public Date getExpiration() {
        return _daf.getDate();
    }

    /**
     * <p>Use this instead of {@link #getExpiration()}.getTime().
     *
     * @return the expiration time
     * @since 0.8.4
     */
    public long getExpirationTime() {
        return _daf.getTime();
    }

    /**
     * <p>Expiration time of the message.
     *
     * @param d the absolute expiration date, replacing any previously set one
     */
    public void setExpiration(Date d) {
        _daf.setDate(d);
    }

    /**
     * <p>Message expiration time in ms.
     *
     * @param d milliseconds since the epoch, replacing any previously set expiration
     * @since 0.8.4
     */
    public void setExpiration(long d) {
        _daf.setDate(d);
    }

    /**
     * <p>Message flags.
     *
     * @return the application-specific flag bitmask from the trailing two wire
     *         bytes, in the range 0 to 65535
     * @since 0.8.4
     */
    public int getFlags() {
        return _daf.getFlags();
    }

    /**
     * <p>Message flags.
     *
     * @param f the flag bitmask to store, replacing any previously set flags
     * @since 0.8.4
     */
    public void setFlags(int f) {
        _daf.setFlags(f);
    }

    /**
     * <p>Read the body into the data structures.
     *
     * @throws IOException if there's an error reading from the stream
     */
    @Override
    public synchronized void readMessage(InputStream in, int length, int type) throws I2CPMessageException, IOException {
        super.readMessage(in, length, type);

        try {
            _daf.readBytes(in);
        } catch (DataFormatException dfe) {
            throw new I2CPMessageException("Unable to load the message data", dfe);
        }
    }

    /**
     * <p>Write out the full message to the stream, including the 4 byte size and 1
     * byte type header.  Override the parent so we can be more mem efficient.
     *
     * @throws IOException if there's an error writing to the stream
     */
    @Override
    public synchronized void writeMessage(OutputStream out) throws I2CPMessageException, IOException {
        if (_sessionId == null) throw new I2CPMessageException("No session ID");
        if (_destination == null) throw new I2CPMessageException("No dest");
        if (_payload == null) throw new I2CPMessageException("No payload");
        if (_nonce < 0) throw new I2CPMessageException("No nonce");
        int len = 2 + _destination.size() + _payload.getSize() + 4 + 4 + DataHelper.DATE_LENGTH;

        try {
            DataHelper.writeLong(out, 4, len);
            out.write((byte) MESSAGE_TYPE);
            _sessionId.writeBytes(out);
            _destination.writeBytes(out);
            _payload.writeBytes(out);
            DataHelper.writeLong(out, 4, _nonce);
            _daf.writeBytes(out);
        } catch (DataFormatException dfe) {
            throw new I2CPMessageException("Error writing the msg", dfe);
        }
    }

    /**
     * <p>Returns the I2CP message type number for this message.
     * @return the I2CP message type number 36 assigned to this message class
     */
    @Override
    public int getType() {
        return MESSAGE_TYPE;
    }
/** <p>Returns a string representation of this message. */
    @Override
    public String toString() {
        StringBuilder buf = new StringBuilder(); // NOPMD - AvoidUnnecessaryStringBuilderCreation
        buf.append("[SendMessageExpiresMessage: ");
        buf.append("\n\tSessionId: ").append(_sessionId);
        buf.append("\n\tNonce: ").append(_nonce);
        buf.append("\n\tDestination: ").append(_destination);
        buf.append("\n\tExpiration: ").append(getExpiration());
        buf.append("\n\tPayload: ").append(_payload);
        buf.append("]");
        return buf.toString();
    }
}
