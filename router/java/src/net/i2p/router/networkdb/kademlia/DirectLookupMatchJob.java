package net.i2p.router.networkdb.kademlia;

import net.i2p.data.i2np.DatabaseStoreMessage;
import net.i2p.data.i2np.I2NPMessage;
import net.i2p.router.RouterContext;

/**
 * <p>Override to not call failed() in {@link #setMessage},
 * as it will be called from runJob().
 *
 * @since 0.9.56
 */
class DirectLookupMatchJob extends FloodOnlyLookupMatchJob {

    /**
     * <p>Passes the context and search job up to the flood-only match job.
     * @param ctx the router context the job runs in
     * @param job the flood search job this match reports the store message to
     */
    public DirectLookupMatchJob(RouterContext ctx, FloodSearchJob job) {
        super(ctx, job);
    }

    /**
     * <p>Name of this job.
     *
     * @return the fixed label "Direct Lookup Match", used to identify this job in
     *         logs and job statistics
     */
    @Override
    public String getName() { return "Direct Lookup Match"; }

    /**
     * <p>Override to not call failed() in setMessage(),
     * as it will be called from runJob().
     */
    @Override
    public void setMessage(I2NPMessage message) {
        if (message.getType() != DatabaseStoreMessage.MESSAGE_TYPE)
            return;
        DatabaseStoreMessage dsm = (DatabaseStoreMessage)message;
        if (dsm.getKey().equals(_search.getKey()))
            _success = true;
    }
}
