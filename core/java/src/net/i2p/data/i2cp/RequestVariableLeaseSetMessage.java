package net.i2p.data.i2cp;

/*
 * free (adj.): unencumbered; not under the control of others
 * Written by jrandom in 2003 and released into the public domain
 * with no warranty of any kind, either expressed or implied.
 * It probably won't make your computer catch on fire, or eat
 * your children, but it might.  Use at your own risk.
 */

import net.i2p.data.DataFormatException;
import net.i2p.data.Lease;
import net.i2p.util.ByteArrayStream;
import net.i2p.util.VersionComparator;

import java.io.EOFException;
import java.io.IOException;
import java.io.InputStream;
import java.util.ArrayList;
import java.util.List;

/**
 * Defines the message a router sends to a client to request that
 * a leaseset be created and signed. The reply is a CreateLeaseSetMessage.
 * <p>
 * This message has an expiration time for each lease, unlike RequestLeaseSetMessage,
 * which has a single expiration time for all leases.
 *
 * @since 0.9.7
 */
public class RequestVariableLeaseSetMessage extends I2CPMessageImpl {
    /**
     * I2CP message type number of a variable LeaseSet request.
     */
    public static final int MESSAGE_TYPE = 37;
    /** The session asking for the lease set. */
    private SessionId _sessionId;
    /** The leases to include in the reply. */
    private final List<Lease> _endpoints;

    /** Oldest router that understands this message. */
    private static final String MIN_VERSION = "0.9.7";

    /**
     * Creates an empty LeaseSet request with no endpoints.
     */
    public RequestVariableLeaseSetMessage() {
        _endpoints = new ArrayList<>(6);
    }

    /**
     * Does the client support this message?
     *
     * @param clientVersion may be null
     * @return version != null and version &gt;= 0.9.7
     */
    public static boolean isSupported(String clientVersion) {
        return clientVersion != null && VersionComparator.comp(clientVersion, MIN_VERSION) >= 0;
    }

    /**
     * Session requesting the lease set.
     * @return the session id, null until set or read
     */
    public SessionId getSessionId() {
        return _sessionId;
    }

    /**
     * Return the SessionId for this message.
     *
     * @since 0.9.21
     */
    @Override
    public SessionId sessionId() {
        return _sessionId;
    }

    /**
     * Session ID for this message.
     * @param id the session the client and its destination share
     */
    public void setSessionId(SessionId id) {
        _sessionId = id;
    }

    /**
     * Counts the tunnels in this LeaseSet.
     * @return the number of tunnels in the LeaseSet
     */
    public int getEndpoints() {
        return _endpoints.size();
    }

    /**
     * Gets the tunnel at a position in this LeaseSet.
     * @param endpoint the zero-based position in the list, 0 to {@link #getEndpoints()} - 1
     * @return the tunnel at that position, or null if out of range
     */
    public Lease getEndpoint(int endpoint) {
        if ((endpoint < 0) || (_endpoints.size() <= endpoint)) {
            return null;
        }
        return _endpoints.get(endpoint);
    }

    /**
     * Add a lease endpoint.
     * @param lease the endpoint to append, which must not be null
     */
    public void addEndpoint(Lease lease) {
        if (lease == null) {
            throw new IllegalArgumentException();
        }
        _endpoints.add(lease);
    }

    /**
     * Read the message body from the input stream.
     */
    @Override
    protected void doReadMessage(InputStream in, int size) throws I2CPMessageException, IOException {
        try {
            if (_sessionId != null) {
                throw new IllegalStateException();
            }
            _sessionId = new SessionId();
            _sessionId.readBytes(in);
            int numTunnels = in.read();
            if (numTunnels < 0) {
                throw new EOFException();
            }
            for (int i = 0; i < numTunnels; i++) {
                Lease lease = new Lease();
                lease.readBytes(in);
                _endpoints.add(lease);
            }
        } catch (DataFormatException dfe) {
            throw new I2CPMessageException("Unable to load the message data", dfe);
        }
    }

    /**
     * Write the message body to the output stream.
     */
    @Override
    protected byte[] doWriteMessage() throws I2CPMessageException, IOException {
        if (_sessionId == null) {
            throw new I2CPMessageException("No data");
        }
        int len = 2 + 1 + (_endpoints.size() * 44);
        ByteArrayStream os = new ByteArrayStream(len);
        try {
            _sessionId.writeBytes(os);
            os.write((byte) _endpoints.size());
            for (int i = 0; i < _endpoints.size(); i++) {
                _endpoints.get(i).writeBytes(os);
            }
        } catch (DataFormatException dfe) {
            throw new I2CPMessageException("Error writing out the message data", dfe);
        }
        byte[] rv = os.toByteArray();
        if (rv.length != len) {
            throw new I2CPMessageException(
                    "Invalid serialized RVLSM length: " + rv.length +
                    ", expected " + len +
                    " for " + _endpoints.size() + " leases");
        }
        return rv;
    }

    /**
     * Reports this message as a variable LeaseSet request.
     * @return RequestVariableLeaseSetMessage's I2CP type number, for dispatch
     */
    @Override
    public int getType() {
        return MESSAGE_TYPE;
    }
/** Returns a string representation of this message. */
    @Override
    public String toString() {
        StringBuilder buf = new StringBuilder();
        buf.append(getSessionId()).append(" RequestVariableLeaseSetMessage ");
        for (int i = 0; i < getEndpoints(); i++) {
            buf.append(_endpoints.get(i));
        }
        return buf.toString();
    }
}
