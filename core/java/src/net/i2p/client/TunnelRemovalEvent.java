package net.i2p.client;

import net.i2p.data.TunnelId;

/**
 * <p>Event fired when a tunnel is removed from a client tunnel pool.
 * Allows streaming library to gracefully handle connection migration.
 *
 * @since 0.9.69
 */
public class TunnelRemovalEvent {
    /** <p>The pool the tunnel was in. */
    private final String _poolName;
    /** <p>The tunnel being removed. */
    private final TunnelId _tunnelId;
    /** <p>True for an inbound tunnel. */
    private final boolean _isInbound;
    /** <p>Why the tunnel is going away. */
    private final RemovalReason _reason;
    /** <p>When the removal happened, in ms. */
    private final long _timestamp;

    /** <p>Why a tunnel was removed from a client's pool. */
    public enum RemovalReason {
        /** <p>Tunnel was explicitly removed or failed. */
        EXPLICIT_REMOVAL,
        /** <p>Tunnel was pruned to maintain pool size. */
        POOL_PRUNING,
        /** <p>Tunnel lease expired. */
        LEASE_EXPIRED,
        /** <p>Pool is being shut down. */
        POOL_SHUTDOWN,
        /** <p>Tunnel failed and was removed. */
        FAILURE
    }

    /**
     * <p>Create a new tunnel removal event.
     *
     * @param poolName the tunnel pool name
     * @param tunnelId the tunnel ID
     * @param isInbound true if inbound
     * @param reason the removal reason
     */
    public TunnelRemovalEvent(String poolName, TunnelId tunnelId, boolean isInbound, RemovalReason reason) {
        _poolName = poolName;
        _tunnelId = tunnelId;
        _isInbound = isInbound;
        _reason = reason;
        _timestamp = System.currentTimeMillis();
    }

    /**
     * <p>Return the tunnel pool name.
     *
     * @return the tunnel pool name
     */
    public String getPoolName() {
        return _poolName;
    }

    /**
     * <p>Return the tunnel ID.
     *
     * @return the tunnel ID
     */
    public TunnelId getTunnelId() {
        return _tunnelId;
    }

    /**
     * <p>Return true if the tunnel is inbound.
     *
     * @return true if inbound
     */
    public boolean isInbound() {
        return _isInbound;
    }

    /**
     * <p>Return the removal reason.
     *
     * @return the removal reason
     */
    public RemovalReason getReason() {
        return _reason;
    }

    /**
     * <p>Return the event timestamp.
     *
     * @return the time in milliseconds since the epoch when the event was created
     */
    public long getTimestamp() {
        return _timestamp;
    }

    /**
     * <p>Return a string representation.
     *
     * @return a string representation
     */
    @Override
    public String toString() {
        return "TunnelRemovalEvent [" + _poolName + " id=" + _tunnelId +
               " direction=" + (_isInbound ? "inbound" : "outbound") +
               " reason=" + _reason + "]";
    }
}
