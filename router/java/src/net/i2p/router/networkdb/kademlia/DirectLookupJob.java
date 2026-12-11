package net.i2p.router.networkdb.kademlia;

import net.i2p.data.Hash;
import net.i2p.data.i2np.DatabaseLookupMessage;
import net.i2p.data.router.RouterInfo;
import net.i2p.router.Job;
import net.i2p.router.OutNetMessage;
import net.i2p.router.RouterContext;

/**
 * <p>Ask a connected peer for his RI.
 * Modified from {@link SingleSearchJob}.
 * <p>
 * Mainly for older routers. As of 0.9.55, transports will
 * periodically send their RI.
 * Some old routers may not respond or may send DSRM,
 * e.g. if hidden (and i2pd?).
 *
 * @since 0.9.56
 */
class DirectLookupJob extends FloodOnlySearchJob {
    /** <p>The lookup message awaiting a reply. */
    private OutNetMessage _onm;
    /** <p>The entry as it was before the lookup. */
    private final RouterInfo _oldRI;

    /** <p>How long to wait for the reply - 8 seconds. */
    private static final int TIMEOUT = 8*1000;

    /**
     * <p>Request is sent to; if null the job fails without sending anything.
     *
     * @param ctx the router context
     * @param facade the floodfill network database facade to report completion to
     * @param peer for Router Info only
     * @param oldRI the RouterInfo whose freshness triggered this lookup, and the address the
     * @param onFind job to run on a successful find
     * @param onFail job to run if the peer does not answer before the timeout
     */
    public DirectLookupJob(RouterContext ctx, FloodfillNetworkDatabaseFacade facade, Hash peer, RouterInfo oldRI, Job onFind, Job onFail) {
        super(ctx, facade, peer, onFind, onFail, TIMEOUT);
        _oldRI = oldRI;
    }

    @Override
    public String getName() { return "NetDb Direct RouterInfo Lookup"; }

    @Override
    public boolean shouldProcessDSRM() { return false; } // don't loop

    @Override
    public void runJob() {
        RouterContext ctx = getContext();
        if (_oldRI == null) {
            failed();
            return;
        }
        _onm = ctx.messageRegistry().registerPending(_replySelector, _onReply, _onTimeout);
        DatabaseLookupMessage dlm = new DatabaseLookupMessage(ctx, true);
        dlm.setFrom(ctx.routerHash());
        long exp = ctx.clock().now() + 5*1000;
        dlm.setMessageExpiration(exp);
        dlm.setSearchKey(_key);
        dlm.setSearchType(DatabaseLookupMessage.Type.RI);
        OutNetMessage m = new OutNetMessage(ctx, dlm, exp,
                                            OutNetMessage.PRIORITY_MY_NETDB_LOOKUP, _oldRI);
        ctx.commSystem().processMessage(m);
        _lookupsRemaining.set(1);
    }

    @Override
    void failed() {
        RouterContext ctx = getContext();
        ctx.messageRegistry().unregisterPending(_onm);
        ctx.profileManager().dbLookupFailed(_key);
        _facade.complete(_key);
        for (Job j : _onFailed) {
            ctx.jobQueue().addJob(j);
        }
    }

    @Override
    void success() {
        // don't give him any credit
        _facade.complete(_key);
        RouterContext ctx = getContext();
        for (Job j : _onFind) {
            ctx.jobQueue().addJob(j);
        }
    }
}
