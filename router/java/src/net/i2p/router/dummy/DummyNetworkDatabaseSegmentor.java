package net.i2p.router.dummy;

import net.i2p.data.Hash;
import net.i2p.router.NetworkDatabaseFacade;
import net.i2p.router.RouterContext;
import net.i2p.router.networkdb.kademlia.SegmentedNetworkDatabaseFacade;

/**
 * <p>Dummy network database segmentor for testing.
 * @since 0.9.61
 */
public class DummyNetworkDatabaseSegmentor extends SegmentedNetworkDatabaseFacade {
    /** <p>The full network database this one stands in for. */
    private final NetworkDatabaseFacade _fndb;

    /**
     * <p>Create a segmentor backed by a dummy network database facade.
     *
     * @param ctx router context handed to the dummy facade it wraps
     */
    public DummyNetworkDatabaseSegmentor(RouterContext ctx) {
        _fndb = new DummyNetworkDatabaseFacade(ctx);
    }

    @Override
    public void shutdown() {
        _fndb.shutdown();
    }

    public void startup() {
        _fndb.startup();
    }

    public NetworkDatabaseFacade mainNetDB() {
        return _fndb;
    }

    public NetworkDatabaseFacade clientNetDB(Hash id) {
        return _fndb;
    }
}
