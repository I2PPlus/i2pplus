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
 * <p>Defines the token passed between the router and client to associate messages
 * with a particular session.  These IDs are not globally unique.
 * <p>
 * As of 0.9.48, does NOT extend DataStructureImpl.
 *
 */
public class SessionId {
    /** <p>The session's 32-bit identifier. */
    private int _sessionId;

    /** <p>Creates a new SessionId with default value -1. */
    public SessionId() {
        _sessionId = -1;
    }

    /**
     * <p>0-65535.
     * @param id 0-65535
     * @since 0.9.11
     */
    public SessionId(int id) {
        if (id < 0 || id > 65535) {
            throw new IllegalArgumentException();
        }
        _sessionId = id;
    }

    /**
     * <p>Numeric identifier of the session.
     * @return the session id, 0-65535
     */
    public int getSessionId() {
        return _sessionId;
    }

    /**
     * <p>New session ID.
     *
     * @param id 0-65535
     * @throws IllegalArgumentException if the ID is out of range
     * @throws IllegalStateException if already set
     */
    public void setSessionId(int id) {
        if (id < 0 || id > 65535) {
            throw new IllegalArgumentException();
        }
        if (_sessionId >= 0) {
            throw new IllegalStateException();
        }
        _sessionId = id;
    }

    /**
     * <p>Read the session ID from a stream.
     *
     * @param in the stream positioned at the two byte big-endian session id
     * @throws IllegalStateException if already set
     * @throws DataFormatException if the two bytes read are not a usable value
     * @throws IOException if the stream ends before two bytes are available
     */
    public void readBytes(InputStream in) throws DataFormatException, IOException {
        if (_sessionId >= 0) {
            throw new IllegalStateException();
        }
        _sessionId = (int) DataHelper.readLong(in, 2);
    }

    /**
     * <p>Writes the session ID to a stream.
     *
     * @param out the stream to write the two byte big-endian session id to
     * @throws DataFormatException if the session id has not been set
     * @throws IOException if the stream cannot be written
     */
    public void writeBytes(OutputStream out) throws DataFormatException, IOException {
        if (_sessionId < 0) {
            throw new DataFormatException("Invalid Session ID: " + _sessionId);
        }
        DataHelper.writeLong(out, 2, _sessionId);
    }

    /** <p>Compares this session ID with another object for equality. */
    @Override
    public boolean equals(Object obj) {
        if ((obj == null) || !(obj instanceof SessionId)) {
            return false;
        }
        return _sessionId == ((SessionId) obj)._sessionId;
    }

    /** <p>Hash code derived from the session ID value. */
    @Override
    public int hashCode() {
        return 777 * _sessionId;
    }

    /** <p>Returns a string representation of this session ID. */
    @Override
    public String toString() {
        return "SessionID " + _sessionId;
    }
}
