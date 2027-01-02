package net.i2p.router.tunnel.pool;

import java.util.List;
import net.i2p.data.Hash;
import net.i2p.data.Lease;
import net.i2p.data.LeaseSet;
import net.i2p.data.TunnelId;
import net.i2p.router.NetworkDatabaseFacade;
import net.i2p.router.RouterContext;
import net.i2p.router.TunnelInfo;
import net.i2p.router.TunnelPoolSettings;
import net.i2p.router.networkdb.kademlia.FloodfillNetworkDatabaseFacade;

/**
 * <p>A tunnel pool with its own settings and Destination,
 * but uses another pool for its tunnels.
 *
 * @since 0.9.21
 */
public class AliasedTunnelPool extends TunnelPool {

    /** <p>The pool this one is a handle on. */
    private final TunnelPool _aliasOf;

    /**
     * <p>Create an aliased tunnel pool.
     *
     * @param ctx the router context
     * @param mgr the tunnel pool manager
     * @param settings the pool settings
     * @param aliasOf the pool to use for tunnel selection
     */
    AliasedTunnelPool(RouterContext ctx, TunnelPoolManager mgr, TunnelPoolSettings settings, TunnelPool aliasOf) {
        super(ctx, mgr, settings, null);
        if (settings.isExploratory())
            throw new IllegalArgumentException();
        if (settings.getAliasOf() == null)
            throw new IllegalArgumentException();
        _aliasOf = aliasOf;
    }

    @Override
    synchronized void startup() {
        if (_log.shouldInfo())
            _log.info(toString() + ": Startup() called while already alive: " + _alive);
        _alive = true;
        super.refreshLeaseSet();
    }

    @Override
    synchronized void shutdown() {
        if (_log.shouldInfo())
            _log.info(toString() + ": Shutdown called");
        _alive = false;
    }

    @Override
    TunnelInfo selectTunnel() {
        return _aliasOf.selectTunnel();
    }

    @Override
    TunnelInfo selectTunnel(Hash closestTo) {
        return _aliasOf.selectTunnel(closestTo);
    }

    @Override
    public TunnelInfo getTunnel(TunnelId gatewayId) {
        return _aliasOf.getTunnel(gatewayId);
    }

    @Override
    public List<TunnelInfo> listTunnels() {
        return _aliasOf.listTunnels();
    }

    @Override
    boolean needFallback() {
        return false;
    }

    @Override
    public List<PooledTunnelCreatorConfig> listPending() {
        return _aliasOf.listPending();
    }

    @Override
    public boolean isAlive() {
        return _alive && _aliasOf.isAlive();
    }

    @Override
    public int size() {
        return _aliasOf.size();
    }

    @Override
    protected void addTunnel(TunnelInfo info) {
        _aliasOf.addTunnel(info);
    }

    @Override
    void removeTunnel(TunnelInfo info) {
        _aliasOf.removeTunnel(info);
    }

    @Override
    void tunnelFailed(TunnelInfo cfg) {
        _aliasOf.tunnelFailed(cfg);
    }

    @Override
    void tunnelFailed(TunnelInfo cfg, Hash blamePeer) {
        _aliasOf.tunnelFailed(cfg, blamePeer);
    }

    @Override
    void refreshLeaseSet() {
        // No-op - aliased pool refreshes via primary pool
    }

    @Override
    public void refreshLeaseSet(boolean force) {
        // No-op - aliased pool refreshes via primary pool
    }

    @Override
    boolean buildFallback() {
        return _aliasOf.buildFallback();
    }

    @Override
    protected LeaseSet locked_buildNewLeaseSet() {
        Hash primary = _aliasOf.getSettings().getDestination();
        NetworkDatabaseFacade ndb = _context.clientNetDb(primary);
        if (!(ndb instanceof FloodfillNetworkDatabaseFacade)) {
            if (_log.shouldWarn())
                _log.warn("No FloodfillNetworkDatabaseFacade " + ndb + " for destination [" +
                          primary.toShortBase32() + "] to copy LeaseSet from");
            return null;
        }
        FloodfillNetworkDatabaseFacade db = (FloodfillNetworkDatabaseFacade) ndb;
        LeaseSet ls =  db.lookupLeaseSetLocally(primary);
        if (ls == null) {
            if (_log.shouldWarn())
                _log.warn("No primary LeaseSet for destination [" + primary.toShortBase32() +
                      "] to copy for [" + getSettings().getDestination().toShortBase32() +
                      "] in Db " + db);
            return null;
        }
        // copy and cap lease end dates
        long maxLease = getLeaseMaxDuration(_context);
        long maxEnd = _context.clock().now() + maxLease;
        LeaseSet rv = new LeaseSet();
        for (int i = 0; i < ls.getLeaseCount(); i++) {
            Lease old = ls.getLease(i);
            Lease lease = new Lease();
            long end = old.getEndTime();
            if (end > maxEnd) {end = maxEnd;}
            long minEnd = _context.clock().now() + 60L * 1000;
            if (end < minEnd) {end = minEnd;}
            lease.setEndDate(end);
            lease.setTunnelId(old.getTunnelId());
            lease.setGateway(old.getGateway());
            rv.addLease(lease);
        }
        return rv;
    }

    @Override
    public long getLifetimeProcessed() {
        return _aliasOf.getLifetimeProcessed();
    }

    @Override
    PooledTunnelCreatorConfig configureNewTunnel() {
        return null;
    }

    /**
     * <p>Aliased pools have no tunnels of their own; the primary pool builds and
     * maintains tunnels for all aliases.  Running the full build-decision logic
     * on the empty local pool would log false "EMERGENCY: Zero usable tunnels"
     * warnings and waste cycles on every maintenance pass.
     */
    @Override
    void ensureSufficientTunnels() {
        // No-op - the primary pool handles build/maintenance for all aliases
    }

    @Override
    void buildComplete(PooledTunnelCreatorConfig cfg, BuildExecutor.Result result) {
        // No-op - aliased pool does not build tunnels
    }

    @Override
    public String toString() {
        return "Aliased " + super.toString();
    }
}
