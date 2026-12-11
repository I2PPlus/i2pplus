package net.i2p.data.i2cp;

/*
 * Released into the public domain
 * with no warranty of any kind, either expressed or implied.
 */

import net.i2p.data.DataFormatException;
import net.i2p.data.DataHelper;
import net.i2p.data.Destination;
import net.i2p.util.ByteArrayStream;

import java.io.EOFException;
import java.io.IOException;
import java.io.InputStream;
import java.util.Properties;

/**
 * <p>Response to HostLookupMessage. Replaces DestReplyMessage.
 *
 * @since 0.9.11
 */
public class HostReplyMessage extends I2CPMessageImpl {
    /**
     * <p>The I2CP message type number for this message.
     */
    public static final int MESSAGE_TYPE = 39;

    /** <p>The destination being replied with. */
    private Destination _dest;
    /** <p>The request this answers, as a number. */
    private long _reqID;
    /** <p>Result of the lookup. */
    private int _code;
    /** <p>The session the reply belongs to. */
    private SessionId _sessionId;
    /** <p>Options for opening the session. */
    private Properties _options;

    /**
     * <p>The reply succeeded and the destination was accepted.
     */
    public static final int RESULT_SUCCESS = 0;

    /** <p>Generic fail, other codes TBD. */
    public static final int RESULT_FAILURE = 1;

    /**
     * <p>Request secret required result code.
     *
     * @since 0.9.41
     */
    public static final int RESULT_SECRET_REQUIRED = 2;

    /**
     * <p>Request key required result code.
     *
     * @since 0.9.41
     */
    public static final int RESULT_KEY_REQUIRED = 3;

    /**
     * <p>Request secret and key required result code.
     *
     * @since 0.9.41
     */
    public static final int RESULT_SECRET_AND_KEY_REQUIRED = 4;

    /**
     * <p>Decryption failure result code.
     *
     * @since 0.9.41
     */
    public static final int RESULT_DECRYPTION_FAILURE = 5;
    /**
     * <p>LeaseSet lookup failure result code.
     *
     * @since 0.9.69 proposal 167
     */
    public static final int RESULT_LEASESET_LOOKUP_FAILURE = 6;
    /**
     * <p>Unsupported lookup type result code.
     *
     * @since 0.9.69 proposal 167
     */
    public static final int RESULT_LOOKUP_TYPE_UNSUPPORTED = 7;

    /** <p>Largest request id that fits on the wire. */
    private static final long MAX_INT = (1L << 32) - 1;

    /**
     * <p>Create an empty reply to be filled in by the reader.
     */
    public HostReplyMessage() {}

    /**
     * <p>A message with RESULT_SUCCESS and a non-null Destination.
     *
     * @param id the session id
     * @param d non-null
     * @param reqID 0 to 2**32 - 1
     * @param options for replies to lookup types 2-4, may be null, see proposal 167
     * @since 0.9.69
     */
    public HostReplyMessage(SessionId id, Destination d, long reqID, Properties options) {
        if (id == null || d == null) {
            throw new IllegalArgumentException();
        }
        if (reqID < 0 || reqID > MAX_INT) {
            throw new IllegalArgumentException();
        }
        _sessionId = id;
        _dest = d;
        _reqID = reqID;
        _options = options;
    }

    /**
     * <p>A message with a failure code and no Destination.
     *
     * @param id the session id
     * @param failureCode 1-255
     * @param reqID from the HostLookup 0 to 2**32 - 1
     */
    public HostReplyMessage(SessionId id, int failureCode, long reqID) {
        if (id == null) {
            throw new IllegalArgumentException();
        }
        if (failureCode <= 0 || failureCode > 255) {
            throw new IllegalArgumentException();
        }
        if (reqID < 0 || reqID > MAX_INT) {
            throw new IllegalArgumentException();
        }
        _sessionId = id;
        _code = failureCode;
        _reqID = reqID;
    }

    /**
     * <p>Session the reply belongs to.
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
     * <p>The ID of the request this message answers.
     *
     * @return 0 to 2**32 - 1
     */
    public long getReqID() {
        return _reqID;
    }

    /**
     * <p>Why the host accepted or rejected the request.
     *
     * @return 0 on success, 1-255 on failure
     */
    public int getResultCode() {
        return _code;
    }

    /**
     * <p>The destination the host accepted, which the client now owns.
     *
     * @return non-null only if result code is zero
     */
    public Destination getDestination() {
        return _dest;
    }

    /**
     * <p>Session config overrides carried by the reply.
     * @return non-null only if result code is zero and options are present
     * @since 0.9.69 see proposal 167
     */
    public Properties getOptions() {
        return _options;
    }

    /**
     * <p>Read the message body from the input stream.
     */
    @Override
    protected void doReadMessage(InputStream in, int size) throws I2CPMessageException, IOException {
        try {
            _sessionId = new SessionId();
            _sessionId.readBytes(in);
            _reqID = DataHelper.readLong(in, 4);
            _code = in.read();
            if (_code < 0) {
                throw new EOFException();
            }
            if (_code == RESULT_SUCCESS) {
                _dest = Destination.create(in);
                int read = 7 + _dest.size();
                if (size - read >= 2) {
                    // proposal 167
                    _options = new Properties();
                    DataHelper.readProperties(in, _options, false);  // don't enforce ordering
                }
            }
        } catch (DataFormatException dfe) {
            throw new I2CPMessageException("BAD data", dfe);
        }
    }

    /**
     * <p>Write the message body to the output stream.
     */
    @Override
    protected byte[] doWriteMessage() throws I2CPMessageException, IOException {
        int len = 7;
        if (_code == RESULT_SUCCESS) {
            if (_dest == null) {
                throw new I2CPMessageException("Unable to write out the message as there is not enough data");
            }
            len += _dest.size();
        }
        ByteArrayStream os = new ByteArrayStream(len);
        try {
            _sessionId.writeBytes(os);
            DataHelper.writeLong(os, 4, _reqID);
            os.write((byte) _code);
            if (_code == RESULT_SUCCESS) {
                _dest.writeBytes(os);
                if (_options != null)
                    DataHelper.writeProperties(os, _options, true, false);  // utf-8, don't sort
            }
        } catch (DataFormatException dfe) {
            throw new I2CPMessageException("BAD data", dfe);
        }
        return os.toByteArray();
    }

    /**
     * <p>Returns this message's I2CP type ID.
     * @return the I2CP message type ID, {@link #MESSAGE_TYPE}
     */
    @Override
    public int getType() {
        return MESSAGE_TYPE;
    }
    /**
     * <p>The words for a result code, so a reply can be read without the protocol
     * document open. The number stays beside them for grepping.
     *
     * @param code one of the RESULT_* constants
     * @return the description, never null
     * @since 0.9.72+
     */
    public static final String getResultString(int code) {
        switch (code) {
            case RESULT_SUCCESS: return "SUCCESS";
            case RESULT_FAILURE: return "FAILURE";
            case RESULT_SECRET_REQUIRED: return "SECRET REQUIRED";
            case RESULT_KEY_REQUIRED: return "KEY REQUIRED";
            case RESULT_SECRET_AND_KEY_REQUIRED: return "SECRET AND KEY REQUIRED";
            case RESULT_DECRYPTION_FAILURE: return "DECRYPTION FAILURE";
            case RESULT_LEASESET_LOOKUP_FAILURE: return "LEASESET LOOKUP FAILURE";
            case RESULT_LOOKUP_TYPE_UNSUPPORTED: return "LOOKUP TYPE UNSUPPORTED";
            default: return "RESULT CODE: " + code;
        }
    }

    /**
     * <p>A string representation of this message, as a log entry: the class on the
     * first line, then one {@code " * "} bullet with the result and the
     * identifiers. The bare session id the old form opened its bullet with read
     * as an unlabelled number, and the result was a bare code. No arrow - the
     * message that interpolates this one owns the `Event -&gt; Result` spine.
     */
    @Override
    public String toString() {
        StringBuilder buf = new StringBuilder();
        buf.append("HostReplyMessage");
        buf.append("\n* Result: ").append(getResultString(_code)).append(" (").append(_code).append(')');
        // The number, not the SessionId object: its own toString() is
        // "[SessionID 7]", which duplicated the label and squatted on the
        // bracket form the console linkifier reserves for hashes.
        buf.append(" * SessionID: ").append(_sessionId != null ? _sessionId.getSessionId() : -1);
        buf.append(" * RequestID: ").append(_reqID);
        if (_code == RESULT_SUCCESS) {
            buf.append("\n* Destination: ").append(_dest);
        }
        return buf.toString();
    }
}
