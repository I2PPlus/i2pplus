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
import net.i2p.data.Hash;
import net.i2p.data.TunnelId;
import net.i2p.util.ByteArrayStream;

import java.io.IOException;
import java.io.InputStream;
import java.io.Serializable;
import java.util.ArrayList;
import java.util.Date;

/**
 * <p>Defines the message a router sends to a client to request that
 * a leaseset be created and signed. The reply is a CreateLeaseSetMessage.
 *
 */
public class RequestLeaseSetMessage extends I2CPMessageImpl {

    /** <p>The serialization version of the message. */
    private static final long serialVersionUID = 1L;
    /**
     * <p>I2CP message type of a lease set request.
     */
    public static final int MESSAGE_TYPE = 21;
    /** <p>The session asking for the lease set. */
    private SessionId _sessionId;
    /** <p>The requested tunnel endpoints, an array list because list is not serializable. */
    private final ArrayList<TunnelEndpoint> _endpoints;
    /** <p>When the lease set expires. */
    private Date _end;

    /**
     * <p>Creates a request with an empty endpoint list.
     */
    public RequestLeaseSetMessage() {
        _endpoints = new ArrayList<>(6);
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
     *
     * @param id the session identifier to attach to this message
     */
    public void setSessionId(SessionId id) {
        _sessionId = id;
    }

    /**
     * <p>Returns the number of tunnels in the request.
     * @return the count of router/tunnel pairs requested
     */
    public int getEndpoints() {
        return _endpoints.size();
    }

    /**
     * <p>Returns the router identity of one of the requested tunnels.
     * @param endpoint index into the endpoint list; out of range returns null
     * @return the identity hash of the tunnel's gateway, or null if the index
     *         is out of range
     */
    public Hash getRouter(int endpoint) {
        if ((endpoint < 0) || (_endpoints.size() <= endpoint)) {
            return null;
        }
        return _endpoints.get(endpoint).getRouter();
    }

    /**
     * <p>Tunnel of one of the requested endpoints.
     * @param endpoint index into the endpoint list; out of range returns null
     * @return the endpoint's tunnel id, or null if the index is out of range
     */
    public TunnelId getTunnelId(int endpoint) {
        if ((endpoint < 0) || (_endpoints.size() <= endpoint)) {
            return null;
        }
        return _endpoints.get(endpoint).getTunnelId();
    }

    /**
     * <p>Add a router and tunnel endpoint.
     *
     * @param router the router hash to add, must not be null
     * @param tunnel the tunnel used to reach that router, must not be null
     */
    public void addEndpoint(Hash router, TunnelId tunnel) {
        if (router == null) {
            throw new IllegalArgumentException("Null Router -> [TunnelId " + tunnel + "]");
        }
        if (tunnel == null) {
            throw new IllegalArgumentException("Null Tunnel -> Router [" + router.toShortBase64() + "]");
        }
        _endpoints.add(new TunnelEndpoint(router, tunnel));
    }

    /**
     * <p>When the lease set should expire.
     * @return the end date, null until set or read
     */
    public Date getEndDate() {
        return _end;
    }

    /**
     * <p>End date of the lease set.
     *
     * @param end the expiry date requested for the lease set
     */
    public void setEndDate(Date end) {
        _end = end;
    }

    /**
     * <p>Read the message body from the input stream.
     */
    @Override
    protected void doReadMessage(InputStream in, int size) throws I2CPMessageException, IOException {
        try {
            _sessionId = new SessionId();
            _sessionId.readBytes(in);
            int numTunnels = in.read();
            // EOF will be caught below
            _endpoints.clear();
            for (int i = 0; i < numTunnels; i++) {
                Hash router = Hash.create(in);
                TunnelId tunnel = new TunnelId();
                tunnel.readBytes(in);
                _endpoints.add(new TunnelEndpoint(router, tunnel));
            }
            _end = DataHelper.readDate(in);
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
            throw new I2CPMessageException("Unable to write out the message as there is not enough data");
        }
        int len = 2 + 1 + (_endpoints.size() * (32 + 4)) + 8;
        ByteArrayStream os = new ByteArrayStream(len);
        try {
            _sessionId.writeBytes(os);
            os.write((byte) _endpoints.size());
            for (int i = 0; i < _endpoints.size(); i++) {
                Hash router = getRouter(i);
                router.writeBytes(os);
                TunnelId tunnel = getTunnelId(i);
                tunnel.writeBytes(os);
            }
            DataHelper.writeDate(os, _end);
        } catch (DataFormatException dfe) {
            throw new I2CPMessageException("Error writing out the message data", dfe);
        }
        return os.toByteArray();
    }

    /**
     * <p>Returns the I2CP message type of this message.
     * @return {@link #MESSAGE_TYPE}, 21
     */
    @Override
    public int getType() {
        return MESSAGE_TYPE;
    }
/** <p>Returns a string representation of this message. */
    @Override
    public String toString() {
        StringBuilder buf = new StringBuilder();
        buf.append("RequestLeaseSetMessage: ").append("\n* SessionId: ").append(getSessionId()).append("\n* Tunnels:");
        for (int i = 0; i < getEndpoints(); i++) {
            buf.append("\n* RouterIdentity: ").append(getRouter(i)).append("\n* TunnelId: ").append(getTunnelId(i));
        }
        buf.append("\n* EndDate: ").append(getEndDate());
        return buf.toString();
    }

    /** <p>One tunnel endpoint of the lease set. */
    private static class TunnelEndpoint implements Serializable {
        /** <p>The serialization version of the endpoint. */
        private static final long serialVersionUID = 1L;
        /** <p>The gateway router's hash. */
        private final transient Hash _router;
        /** <p>The gateway's tunnel id. */
        private final transient TunnelId _tunnelId;

        /**
         * <p>One requested tunnel, pairing a router with one of its tunnel ids.
         *
         * @param router the gateway router's hash
         * @param id the gateway's tunnel id
         */
        public TunnelEndpoint(Hash router, TunnelId id) {
            _router = router;
            _tunnelId = id;
        }

        /**
         * <p>Returns the router identity of this tunnel.
         * @return the identity hash of this tunnel's gateway
         */
        public Hash getRouter() {
            return _router;
        }

        /**
         * <p>Tunnel this endpoint reaches the router over.
         * @return the tunnel id, never null
         */
        public TunnelId getTunnelId() {
            return _tunnelId;
        }
    }
}
