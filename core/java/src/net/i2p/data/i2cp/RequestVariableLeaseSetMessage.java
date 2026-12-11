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
import net.i2p.data.MetaLease;
import net.i2p.util.ByteArrayStream;
import net.i2p.util.VersionComparator;

import java.io.EOFException;
import java.io.IOException;
import java.io.InputStream;
import java.util.ArrayList;
import java.util.List;

/**
 * <p>Defines the message a router sends to a client to request that
 * a leaseset be created and signed. The reply is a CreateLeaseSetMessage.
 * <p>
 * This message has an expiration time for each lease, unlike RequestLeaseSetMessage,
 * which has a single expiration time for all leases.
 *
 * @since 0.9.7
 */
public class RequestVariableLeaseSetMessage extends I2CPMessageImpl {
    /**
     * <p>I2CP message type number of a variable LeaseSet request.
     */
    public static final int MESSAGE_TYPE = 37;
    /** <p>The session asking for the lease set. */
    private SessionId _sessionId;
    /** <p>The leases to include in the reply. */
    private final List<Lease> _endpoints;

    /** <p>Oldest router that understands this message. */
    private static final String MIN_VERSION = "0.9.7";

    /**
     * <p>Creates an empty LeaseSet request with no endpoints.
     */
    public RequestVariableLeaseSetMessage() {
        _endpoints = new ArrayList<>(6);
    }

    /**
     * <p>Does the client support this message?
     *
     * @param clientVersion may be null
     * @return version != null and version &gt;= 0.9.7
     */
    public static boolean isSupported(String clientVersion) {
        return clientVersion != null && VersionComparator.comp(clientVersion, MIN_VERSION) >= 0;
    }

    /**
     * <p>Session requesting the lease set.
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
     * @param id the session the client and its destination share
     */
    public void setSessionId(SessionId id) {
        _sessionId = id;
    }

    /**
     * <p>Counts the tunnels in this LeaseSet.
     * @return the number of tunnels in the LeaseSet
     */
    public int getEndpoints() {
        return _endpoints.size();
    }

    /**
     * <p>Gets the tunnel at a position in this LeaseSet.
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
     * <p>Add a lease endpoint.
     * <p>A lease whose own encoding is not the one this message writes - a
     * {@link net.i2p.data.Lease2} or {@link net.i2p.data.MetaLease} from an LS2
     * lease set read out of the netdb - is converted here, so the list can never
     * hold an endpoint that writes a different number of bytes than the count
     * byte declares. See {@link #classicLease}.
     *
     * @param lease the endpoint to append, which must not be null
     */
    public void addEndpoint(Lease lease) {
        if (lease == null) {
            throw new IllegalArgumentException();
        }
        _endpoints.add(classicLease(lease));
    }

    /**
     * <p>The lease in the encoding this message writes on the wire.
     * <p>An RVLSM body is fixed-size: two bytes of session id, one count byte,
     * then 44 bytes per lease - 32-byte gateway, 4-byte tunnel id, 8-byte end
     * time in milliseconds. {@link Lease} writes exactly that.
     * {@link net.i2p.data.Lease2} and {@link net.i2p.data.MetaLease} are
     * subclasses of it that write the LS2 form instead, 40 bytes with the end
     * time in seconds, and a lease set stored for an LS2 destination hands back
     * precisely those. Passing one through unchanged wrote four bytes fewer per
     * lease than the count declared, and the client then read the next lease's
     * gateway as this one's end time - a lease set with garbage in it, for every
     * LS2 destination whose leases did not also need their expiry extended.
     * <p>Copied rather than cast, because the source is shared: it came out of a
     * cached LeaseSet and the caller may still extend its end date.
     * <p>A meta lease is left as it is because it cannot be converted - it has
     * no tunnel id at all, and {@link Lease#getTunnelId()} throws for it. It is
     * refused when the message is written, where the failure is a checked one.
     * <p>Pure decision - no state, safe for unit tests.
     *
     * @param lease the lease to convert, not null
     * @return the lease itself when it already writes the classic form, a classic
     *         copy of its three fields otherwise
     * @since 0.9.72+
     */
    static Lease classicLease(Lease lease) {
        if (lease.getClass() == Lease.class || lease instanceof MetaLease) {
            return lease;
        }
        Lease rv = new Lease();
        rv.setGateway(lease.getGateway());
        rv.setTunnelId(lease.getTunnelId());
        rv.setEndDate(lease.getEndTime());
        return rv;
    }

    /**
     * <p>Read the message body from the input stream.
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
     * <p>Write the message body to the output stream.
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
        // The body is fixed-size, so its length is known before the write and a
        // mismatch is not a rounding difference - it is an endpoint that wrote
        // the LS2 form rather than the classic one. Sending it anyway is what
        // made the bug silent: the frame is self-consistent, so the client
        // parses the short body and gets a lease set with another lease's
        // gateway in its end time. Refusing it names the offender instead.
        if (rv.length != len) {
            throw new I2CPMessageException("Invalid RVLSM body length -> " + rv.length +
                                           " bytes for " + _endpoints.size() + " leases, " +
                                           "expected " + len + ", non-classic endpoint: " +
                                           nonClassicEndpointName());
        }
        return rv;
    }

    /**
     * <p>The class of the first endpoint that does not write the classic 44-byte
     * form, for the refusal message in {@link #doWriteMessage()}.
     *
     * @return the simple class name, or {@code none} when every endpoint is a
     *         classic {@link Lease}
     */
    private String nonClassicEndpointName() {
        for (Lease lease : _endpoints) {
            if (lease.getClass() != Lease.class) {
                return lease.getClass().getSimpleName();
            }
        }
        return "none";
    }

    /**
     * <p>Reports this message as a variable LeaseSet request.
     * @return RequestVariableLeaseSetMessage's I2CP type number, for dispatch
     */
    @Override
    public int getType() {
        return MESSAGE_TYPE;
    }
/** <p>Returns a string representation of this message. */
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
