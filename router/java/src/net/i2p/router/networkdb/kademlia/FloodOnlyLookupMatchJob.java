package net.i2p.router.networkdb.kademlia;

import net.i2p.data.DatabaseEntry;
import net.i2p.data.LeaseSet;
import net.i2p.data.i2np.DatabaseSearchReplyMessage;
import net.i2p.data.i2np.DatabaseStoreMessage;
import net.i2p.data.i2np.I2NPMessage;
import net.i2p.router.JobImpl;
import net.i2p.router.ReplyJob;
import net.i2p.router.RouterContext;
import net.i2p.util.Log;

/**
 * <p>Handles match processing for flood-only search operations.
 * <p>
 * This job processes responses to flood-only searches, determining success or failure
 * based on received database store messages. It coordinates with the parent search job
 * to signal completion and handles LeaseSet reply marking appropriately.
 * <p>
 * Extends the base match job functionality to work specifically with flood-based
 * search strategies where responses are processed asynchronously.
 */
class FloodOnlyLookupMatchJob extends JobImpl implements ReplyJob {
    /** <p>The log. */
    protected final Log _log;
    /** <p>The parent search job. */
    protected final FloodSearchJob _search;
    /** <p>Whether the match was successful. */
    protected volatile boolean _success;

    /**
     * <p>Match job for a flood-only search.
     *
     * @param ctx the router context
     * @param job the parent flood search job
     */
    public FloodOnlyLookupMatchJob(RouterContext ctx, FloodSearchJob job) {
        super(ctx);
        _log = ctx.logManager().getLog(getClass());
        _search = job;
    }

    public void runJob() {
        if (_log.shouldInfo()) {
            _log.info(lookupResultLine(_search.keyTag(), _success));
        }
        if (_success) {
            _search.success();
        } else {
            // In practice, we always have zero remaining when this is called,
            // because the selector only returns true when there is zero remaining
            _search.failed();
        }
    }

    /**
     * <p>What one NetDb search ended up doing, in the words the reader needs to act
     * on: the entry arrived from a peer, or it did not and the failure job runs.
     * <p>
     * The pair written before this one said "Search for key [x] found locally",
     * which described the opposite of what happens - the entry arrives from a
     * floodfill or a single peer, never locally - and gave the failure half no
     * outcome at all.
     *
     * @param keyTag the search's key tag, from {@link FloodSearchJob#keyTag()}
     * @param found whether a peer sent the entry we searched for
     * @return the line to log, never null
     * @since 0.9.72+
     */
    static String lookupResultLine(String keyTag, boolean found) {
        if (found) {
            return "NetDb lookup for " + keyTag + " succeeded -> A peer sent the entry";
        }
        return "NetDb lookup for " + keyTag + " failed -> No entry arrived, running the failure job";
    }

    @Override
    public String getName() { return "Match NetDb FloodSearch"; }

    public void setMessage(I2NPMessage message) {
        int mtype = message.getType();
        if (mtype == DatabaseSearchReplyMessage.MESSAGE_TYPE) {
            // DSRM processing now in FloodOnlyLookupSelector instead of here,
            // a dsrm is only passed in when there are no more lookups remaining
            // so that all DSRM's are processed, not just the last one.
            _search.failed();
            return;
        }
        if (mtype != DatabaseStoreMessage.MESSAGE_TYPE)
            return;

        DatabaseStoreMessage dsm = (DatabaseStoreMessage)message;
        if (_log.shouldDebug()) {
            _log.debug("Received a DbStoreMsg for key [" + dsm.getKey().toShortBase32() + "]");
        }
        // This store will handled by HFDSMJ.
        // Just note success here.
        if (dsm.getKey().equals(_search.getKey())) {_success = true;}
        DatabaseEntry entry = dsm.getEntry();
        int type = entry.getType();
        if (DatabaseEntry.isLeaseSet(type)) {
            // Since HFDSMJ wants to setReceivedAsPublished(), we have to
            // set a flag saying this was really the result of a query,
            // so don't do that.
            LeaseSet ls = (LeaseSet) dsm.getEntry();
            ls.setReceivedAsReply();
        }
    }
}
