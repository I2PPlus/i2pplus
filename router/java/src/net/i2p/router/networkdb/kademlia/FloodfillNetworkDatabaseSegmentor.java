package net.i2p.router.networkdb.kademlia;

import net.i2p.data.Hash;
import net.i2p.router.NetworkDatabaseFacade;
import net.i2p.router.RouterContext;
import net.i2p.util.Log;

/**
 * <p>Default implementation of the SegmentedNetworkDatabaseFacade.
 * <p>
 * This is a datastructure which manages (3+Clients) "sub-netDbs" on behalf of an
 * I2P router, each representing it's own view of the network. Normally, these sub-netDb's
 * are identified by the hash of the primary session belonging to the client who "owns"
 * a particular sub-netDb.
 * <p>
 * There is one "Special" netDb which has a non-hash name. This is used for the operation of
 * router itself and not clients, in particular when acting as a floodfill:
 * <p>
 * - Main NetDB: This is the netDb we use if or when we become a floodfill, and for
 * direct interaction with other routers on the network, such as when we are communicating
 * with a floodfill.
 * <p>
 * It is possible that it may be advantageous some day to have other netDb's for specific use
 * cases, but that is not the purpose of this class at this time.
 * <p>
 * And there are an unlimited number of "Client" netDbs. These sub-netDbs are
 * intended to contain only the information required to operate them, and as such
 * most of them are very small, containing only a few LeaseSets belonging to clients.
 * Each one corresponds to a Destination which can receive information from the
 * netDb, and can be indexed either by it's hash or by it's base32 address. This index
 * is known as the 'dbid' or database id.
 * <p>
 * Users of this class should strive to always access their sub-netDbs via the
 * explicit DBID of the destination recipient, or using the DBID of the special
 * netDb when it's appropriate to route the netDb entry to one of the special tables.
 *
 * @since 0.9.61
 */
public class FloodfillNetworkDatabaseSegmentor extends SegmentedNetworkDatabaseFacade {
    /** <p>Logger for this class. */
    private final Log _log;
    /** <p>The router context the segments live in. */
    private final RouterContext _context;
    /**
     * <p>Database id of the special main netDb, deliberately null so it is never
     * confused with a client's hash-keyed id.
     */
    public static final Hash MAIN_DBID = null;
    /** <p>The facade holding the main database. */
    private final FloodfillNetworkDatabaseFacade _mainDbid;

    /**
     * <p>New segmentor with the given RouterContext, containing a default,
     * main netDb and prepared to add client netDbs.
     *
     * @param context the router context supplying the log manager and the client netDb facades this segmentor creates and queries
     * @since 0.9.61
     */
    public FloodfillNetworkDatabaseSegmentor(RouterContext context) {
        _log = context.logManager().getLog(getClass());
        _context = context;
        _mainDbid = new FloodfillNetworkDatabaseFacade(_context, MAIN_DBID);
    }

    /**
     * <p>Retrieves the FloodfillNetworkDatabaseFacade object for the specified ID.
     * If the ID is null, the main database is returned.
     *
     * @param  id  the ID of the FloodfillNetworkDatabaseFacade object to retrieve
     * @return     the FloodfillNetworkDatabaseFacade object corresponding to the ID or null if it does not exist.
     */
    private NetworkDatabaseFacade getSubNetDB(Hash id) {
        return _context.clientManager().getClientFloodfillNetworkDatabaseFacade(id);
    }


    /**
     * <p>If we are floodfill, turn it off and tell everybody for the _mainDbid.
     *
     * @since 0.9.61
     */
    @Override
    public synchronized void shutdown() {
        if (_log.shouldLog(Log.DEBUG))
            _log.debug("Shutdown called from FNDS, shutting down main and multihome db");
        _mainDbid.shutdown();
    }

    /**
     * <p>Start up the _mainDbid.
     *
     * @since 0.9.61
     */
    public synchronized void startup() {
            if (_log.shouldLog(Log.DEBUG)) {
                _log.debug("Startup called from FNDS, starting up main and multihome db");
            }
        _mainDbid.startup();
    }

    /**
     * <p>The main netDb, the one we will use if we are a floodfill.
     *
     * @return may be null
     * @since 0.9.61
     */
    @Override
    public NetworkDatabaseFacade mainNetDB() {
        return _mainDbid;
    }

    /**
     * <p>The client netDb for the given id. Will return the "main" netDb if
     * the dbid is null.
     *
     * @return non-null, the main netDb if the client netDb does not exist
     * @since 0.9.61
     */
    @Override
    public NetworkDatabaseFacade clientNetDB(Hash id) {
        if (_log.shouldDebug())
            _log.debug("Looked up ClientNetDB: " + (id != null ? "[" + id.toShortBase32() + "]" : "main"));
        if (id != null){
            NetworkDatabaseFacade fndf = getSubNetDB(id);
            if (fndf != null)
                return fndf;
        }
        return mainNetDB();
    }
}
