package net.i2p.router.networkdb.kademlia;

import net.i2p.data.Hash;
import net.i2p.data.i2np.DatabaseSearchReplyMessage;
import net.i2p.data.router.RouterInfo;
import net.i2p.router.JobImpl;
import net.i2p.router.RouterContext;
import net.i2p.util.Log;

/**
 * <p>Processes DatabaseSearchReplyMessage responses during iterative searches.
 * <p>
 * Handles the followup lookups for RouterInfo entries returned in DSRM messages
 * during iterative Kademlia searches. For each peer hash in the reply, determines
 * whether to fetch new RouterInfo data or refresh existing entries based on
 * age and floodfill status.
 * <p>
 * Optimizes network integration by preferentially querying routers directly
 * for their own RouterInfo when existing data is stale or the router is not
 * confirmed as floodfill. This helps establish reliable floodfill peers
 * and accelerates network discovery.
 * <p>
 * Extracted from {@link IterativeLookupSelector} to prevent deadlocks with the
 * OutboundMessageRegistry during concurrent search operations.
 *
 * @since 0.8.9
 */

class IterativeLookupJob extends JobImpl {
    /** <p>One hour's duration, in ms. */
    private static final long ONE_HOUR_MS = 60 * 60 * 1000L;
    /** <p>Logger for this class. */
    private final Log _log;
    /** <p>The reply being explored. */
    private final DatabaseSearchReplyMessage _dsrm;
    /** <p>The search this reply belongs to. */
    private final IterativeSearchJob _search;

    /**
     * <p>Chase the hashes from the received DatabaseSearchReplyMessage,
     * starting a followup search for each.
     * @param ctx the router context, used for logging and for scheduling the followup jobs
     * @param dsrm the search reply being chased, supplying the hashes to look up
     * @param search the running search, whose wasQueried() check suppresses chasing a hash it just asked about
     */
    public IterativeLookupJob(RouterContext ctx, DatabaseSearchReplyMessage dsrm, IterativeSearchJob search) {
        super(ctx);
        _log = ctx.logManager().getLog(IterativeLookupJob.class);
        _dsrm = dsrm;
        _search = search;
    }

    @Override
    public void runJob() {
        RouterContext ctx = getContext();
        Hash from = _dsrm.getFromHash();
        long now = ctx.clock().now();
        Log log = _log;
        if (!_search.wasQueried(from) && !IterativeSearchJob.wasRecentlyQueried(from)) {
            if (log.shouldDebug()) {
                boolean isBanlisted = ctx.banlist().isBanlisted(from);
                String msg = "Unsolicited DbSearchReply from [" +
                             from.toShortBase64() + "]";
                if (isBanlisted) {msg += " (Router is banlisted)";}
                log.debug(msg);
            }
            return;
        }

        // Valid late reply - was recently queried (within grace period)

        // Valid response - remove from grace period cache if present
        IterativeSearchJob.clearRecentlyQueried(from);

        // Chase the hashes from the reply - 255 max, see comments in SingleLookupJob
        int limit = Math.min(_dsrm.getNumReplies(), SingleLookupJob.MAX_TO_FOLLOW);
        Hash ourHash = ctx.routerHash();
        int newPeers = 0;
        int oldPeers = 0;
        int invalidPeers = 0;

        for (int i = 0; i < limit; i++) {
            Hash peer = _dsrm.getReply(i);
            if (peer.equals(ourHash)) {
                oldPeers++;
                continue;
            }
            if (peer.equals(from)) {
                invalidPeers++;
                continue;
            }
            if (ctx.banlist().isBanlistedForever(peer) || ctx.banlist().isBanlisted(peer)) {
                oldPeers++;
                continue;
            }
            RouterInfo ri = ctx.netDb().lookupRouterInfoLocally(peer);
            if (ri == null) {
                // Take it on faith that it's ff to speed things up, we don't need the RI to query it.
                // Zero-hop outbound tunnel will be failed in ISJ.sendQuery()
                _search.newPeerToTry(peer);
                if (_search.getFromHash() == null) {
                    // Get the RI from the peer that told us about it,
                    // only if original search used expl. tunnels
                    ctx.jobQueue().addJob(new SingleSearchJob(ctx, peer, from));
                }
                newPeers++;
            } else {
                long published = ri.getPublished();
                if (published < now - ONE_HOUR_MS || !FloodfillNetworkDatabaseFacade.isFloodfill(ri)) {
                    if (_search.getFromHash() == null) {
                        ctx.jobQueue().addJob(new IterativeFollowupJob(ctx, peer, peer, _search));
                    }
                    oldPeers++;
                } else {
                    // Add it to the sorted queue - this will check if we have already tried it
                    _search.newPeerToTry(peer);
                    oldPeers++;
                }
            }
        }

        if (log.shouldInfo()) {
            log.info(replyLine(_search.getKey(), from, newPeers, oldPeers, invalidPeers));
        }

        long timeSent = _search.timeSent(from);
        if (timeSent > 0) {
            ctx.profileManager().dbLookupReply(from, newPeers, oldPeers, invalidPeers, 0, now - timeSent);
        }
        _search.markSawReply();
        _search.failed(from, false);
    }

    /**
     * <p>The line for a search reply that has been taken apart: who sent it, what
     * we were looking for, and what came of the hashes it named.
     * <p>
     * The line used to name the I2NP message type instead of saying what the
     * router did, and ran its three counts together as one sentence - "3 new,
     * 5 old, and 1 invalid hashes" - with no unit or object on any of them, and
     * no identifier telling a reader which of the searches running at that
     * moment the reply belonged to.
     *
     * @param key the netdb key we are looking up
     * @param from the peer that sent the reply
     * @param newPeers hashes we have not queried yet
     * @param oldPeers hashes we have already queried, or that are not usable
     * @param invalidPeers hashes that cannot be queried - us, or the sender
     * @return the line to log
     * @since 0.9.72+
     */
    static String replyLine(Hash key, Hash from, int newPeers, int oldPeers, int invalidPeers) {
        return "Search reply processed -> Chasing the peers it names" +
               "\n* From: [" + from.toShortBase64() + "] * Looking up: [" + key.toShortBase64() + "]" +
               "\n* New Peers: " + newPeers + " * Queried Peers: " + oldPeers +
               " * Invalid Peers: " + invalidPeers;
    }

    @Override
    public String getName() {return "Process DbStoreReplyMsg";}
}
