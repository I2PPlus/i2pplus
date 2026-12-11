package net.i2p.data;

/*
 * free (adj.): unencumbered; not under the control of others
 * Written by jrandom in 2003 and released into the public domain
 * with no warranty of any kind, either expressed or implied.
 * It probably won't make your computer catch on fire, or eat
 * your children, but it might.  Use at your own risk.
 */

import net.i2p.util.Clock;

import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.time.Instant;
import java.util.Date;

/**
 * <p>Authorization grant proving a router/tunnel may receive messages for a destination.
 * <p>Lease represents the fundamental routing authorization in I2P:</p>
 * <ul>
 * <li><strong>Authorization:</strong> Proves specific router can receive messages</li>
 * <li><strong>Time-Bound:</strong> Valid only for specified time period</li>
 * <li><strong>Destination-Specific:</strong> Authorizes service for particular destination</li>
 * <li><strong>Tunnel Endpoint:</strong> Identifies specific tunnel on gateway router</li>
 * </ul>
 * <p><strong>Key Components:</strong></p>
 * <ul>
 * <li><strong>Gateway:</strong> {@link Hash} identifying the router hosting the tunnel</li>
 * <li><strong>Tunnel ID:</strong> {@link TunnelId} identifying specific tunnel on gateway</li>
 * <li><strong>End Time:</strong> {@code long} timestamp when lease expires</li>
 * </ul>
 * <p><strong>Authorization Model:</strong></p>
 * <ul>
 * <li><strong>Proof of Authority:</strong> Destination authorizes specific router</li>
 * <li><strong>Time Limitation:</strong> Authorization expires after set duration</li>
 * <li><strong>Tunnel Specificity:</strong> Authorizes particular tunnel, not all tunnels</li>
 * <li><strong>Renewable:</strong> Leases can be refreshed before expiration</li>
 * </ul>
 * <p><strong>Usage in {@link LeaseSet}:</strong></p>
 * <ul>
 * <li><strong>Multiple Leases:</strong> Destinations typically have several concurrent leases</li>
 * <li><strong>Load Balancing:</strong> Multiple leases distribute message load</li>
 * <li><strong>Redundancy:</strong> Backup tunnels if primary becomes unavailable</li>
 * <li><strong>Mobility:</strong> Leases updated as destination moves between routers</li>
 * </ul>
 * <p><strong>Network Operations:</strong></p>
 * <ul>
 * <li><strong>Message Routing:</strong> Routers use leases to forward messages</li>
 * <li><strong>Tunnel Selection:</strong> Senders choose from available leases</li>
 * <li><strong>Expiration Handling:</strong> Leases removed when they expire</li>
 * <li><strong>LeaseSet Publication:</strong> Leases published to network database</li>
 * </ul>
 * <p><strong>Security Considerations:</strong></p>
 * <ul>
 * <li><strong>Verification:</strong> Verify lease authenticity via LeaseSet signature</li>
 * <li><strong>Expiration:</strong> Ensure leases are still valid before use</li>
 * <li><strong>Gateway Trust:</strong> Verify gateway router is trusted</li>
 * <li><strong>Tunnel Security:</strong> Ensure tunnel endpoint is secure</li>
 * </ul>
 * <p><strong>Performance Aspects:</strong></p>
 * <ul>
 * <li><strong>Efficient Lookup:</strong> Hash-based gateway identification</li>
 * <li><strong>Quick Expiration:</strong> Timestamp comparison for validity checks</li>
 * <li><strong>Compact Storage:</strong> Minimal data structure for network transmission</li>
 * <li><strong>Fast Comparison:</strong> Optimized {@link #equals} and hashCode() methods</li>
 * </ul>
 * <p><strong>Related Structures:</strong></p>
 * <ul>
 * <li>{@link LeaseSet} - Container for multiple leases</li>
 * <li>{@link Lease2} - Enhanced version with 4-byte timestamps</li>
 * <li>{@link MetaLease} - References other LeaseSets instead of tunnels</li>
 * <li>{@link TunnelId} - Tunnel identifier on gateway router</li>
 * </ul>
 *
 */
public class Lease extends DataStructureImpl {
    /** <p>Gateway router hash. */
    protected Hash _gateway;
    /** <p>Tunnel identifier on the gateway. */
    protected TunnelId _tunnelId;
    /** <p>Lease expiration time in milliseconds since epoch. */
    protected long _end;

    /** <p>Required for deserialization. */
    public Lease() { /* required for deserialization */ }

    /**
     * <p>Retrieve the router at which the destination can be contacted.
     *
     * @return identity of the router acting as a gateway
     */
    public Hash getGateway() {
        return _gateway;
    }

    /**
     * <p>Configure the router at which the destination can be contacted.
     *
     * @param ident router acting as the gateway
     */
    public void setGateway(Hash ident) {
        _gateway = ident;
    }

    /**
     * <p>Tunnel on the gateway to communicate with.
     *
     * @return the tunnel on the gateway, or null if none is set
     */
    public TunnelId getTunnelId() {
        return _tunnelId;
    }

    /**
     * <p>Configure the tunnel on the gateway to communicate with.
     *
     * @param id the tunnel on the gateway to communicate with; null clears it
     */
    public void setTunnelId(TunnelId id) {
        _tunnelId = id;
    }

    /**
     * <p>Convenience wrapper, prefer {@link #getEndTime()} for new code.
     *
     * @return when the lease expires, as a Date
     */
    public Date getEndDate() {
        return Date.from(Instant.ofEpochMilli(_end));
    }

    /**
     * <p>Convenience wrapper, prefer the long overload for new code.
     *
     * @param date when the lease expires; converted to the millisecond value
     *             stored in the lease
     */
    public void setEndDate(Date date) {
        _end = date.getTime();
    }

    /**
     * <p>Gets the lease end time.
     *
     * @return the end time
     * @since 0.9.48
     */
    public long getEndTime() {
        return _end;
    }

    /**
     * <p>Sets the lease end date.
     *
     * @param date end time in milliseconds since the epoch, replacing any prior value
     * @since 0.9.48
     */
    public void setEndDate(long date) {
        _end = date;
    }

    /**
     * <p>True if the lease has expired.
     * @return true if the lease has expired
     */
    public boolean isExpired() {
        return isExpired(0);
    }

    /**
     * <p>Fudge factor in milliseconds for clock skew.
     * @param fudgeFactor fudge factor in milliseconds for clock skew
     * @return true if the lease has expired
     */
    public boolean isExpired(long fudgeFactor) {
        return _end < Clock.getInstance().now() - fudgeFactor;
    }

    /** <p>Reads the lease from an input stream. */
    @Override
    public void readBytes(InputStream in) throws DataFormatException, IOException {
        _gateway = Hash.create(in);
        _tunnelId = new TunnelId();
        _tunnelId.readBytes(in);
        _end = DataHelper.readLong(in, 8);
    }

    /** <p>Writes the lease to an output stream. */
    @Override
    public void writeBytes(OutputStream out) throws DataFormatException, IOException {
        if ((_gateway == null) || (_tunnelId == null)) {
            throw new DataFormatException("Not enough data to write out a Lease");
        }
        _gateway.writeBytes(out);
        _tunnelId.writeBytes(out);
        DataHelper.writeLong(out, 8, _end);
    }

    /** <p>Compares this Lease with another object for equality. */
    @Override
    public boolean equals(Object object) {
        if (object == this) {
            return true;
        }
        if ((object == null) || !(object instanceof Lease)) {
            return false;
        }
        Lease lse = (Lease) object;
        return _end == lse.getEndTime() && DataHelper.eq(_tunnelId, lse.getTunnelId()) && DataHelper.eq(_gateway, lse.getGateway());
    }

    /** <p>Hash code based on end time, gateway, and tunnel ID. */
    @Override
    public int hashCode() {
        return (int) _end ^ DataHelper.hashCode(_gateway) ^ DataHelper.hashCode(_tunnelId);
    }

    /**
     * <p>A string representation of this Lease, as log-entry bullets: the gateway
     * in the six-character Base64 a router is printed as, the end time, and the
     * tunnel ID. The brackets are only around the hash - the console log viewer
     * linkifies a bracketed token, so a bracketed ID reads as a broken link.
     */
    @Override
    public String toString() {
        StringBuilder buf = new StringBuilder(128); // NOPMD - AvoidUnnecessaryStringBuilderCreation
        buf.append("\n* Gateway: [").append(_gateway.toShortBase64()).append("]");
        buf.append(" * Expires: ").append(DataHelper.formatTime(_end));
        buf.append(" * TunnelID: ").append(_tunnelId);
        return buf.toString();
    }
}
