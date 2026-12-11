package net.i2p.router.networkdb.kademlia;

import net.i2p.router.JobImpl;
import net.i2p.router.RouterContext;
import net.i2p.util.Log;

/**
 * <p>Timeout handler for flood-only search operations.
 * <p>
 * Triggers search failure when the overall search timeout expires.
 * Used by {@link FloodOnlySearchJob} to enforce total time limits
 * and ensure searches don't run indefinitely without resolution.
 * <p>
 * This complements the per-peer timeout mechanisms by providing
 * a search-wide timeout boundary.
 *
 * @since 0.8.9
 */
class FloodOnlyLookupTimeoutJob extends JobImpl {

    /** <p>The search this timeout belongs to. */
    private final FloodSearchJob _search;

    /**
     * <p>Remembers the flood search to fail on timeout.
     *
     * @param ctx router context, passed to the JobImpl superclass
     * @param job flood search to fail when the overall lookup timeout expires
     */
    public FloodOnlyLookupTimeoutJob(RouterContext ctx, FloodSearchJob job) {
        super(ctx);
        _search = job;
    }

    /**
     * <p>Fail the search job when the lookup times out.
     */
    public void runJob() {
        Log log = getContext().logManager().getLog(getClass());
        if (log.shouldInfo())
            log.info("NetDb lookup timed out -> Failing the search for " + _search.keyTag());
        _search.failed();
    }

    /**
     * <p>Name of this job.
     *
     * @return the fixed descriptive name {@code "Timeout NetDb FloodSearch"} of this job
     */
    public String getName() { return "Timeout NetDb FloodSearch"; }
}
