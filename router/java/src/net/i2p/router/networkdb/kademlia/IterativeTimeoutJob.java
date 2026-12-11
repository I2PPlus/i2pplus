package net.i2p.router.networkdb.kademlia;

import net.i2p.data.Hash;
import net.i2p.router.JobImpl;
import net.i2p.router.RouterContext;

/**
 * <p>Handles timeout events for individual peer lookups in iterative searches.
 * <p>
 * Manages timeout scenarios for specific peer queries during
 * iterative search operations. Unlike overall search timeouts,
 * this handles individual peer response timeouts while allowing
 * the broader iterative search to continue with other peers.
 * <p>
 * Coordinates with {@link IterativeSearchJob} to mark peers as failed
 * when they don't respond within the expected time window.
 * The decision whether a timeout actually occurred is delegated
 * to the parent search job's failure detection logic.
 * <p>
 * Ensures robust iterative search behavior by handling unresponsive
 * peers without disrupting the overall search progress.
 *
 * @since 0.8.9
 */
class IterativeTimeoutJob extends JobImpl {
    /** <p>The search this timeout belongs to. */
    private final IterativeSearchJob _search;
    /** <p>The peer that did not answer. */
    private final Hash _peer;

    /**
     * <p>Create a timeout job for an iterative search.
     *
     * @param ctx the router context
     * @param peer the router hash whose search timed out
     * @param job the parent search job
     */
    public IterativeTimeoutJob(RouterContext ctx, Hash peer, IterativeSearchJob job) {
        super(ctx);
        _peer = peer;
        _search = job;
    }

    public void runJob() {
        _search.failed(_peer, true);
    }

    public String getName() { return "Timeout Iterative Search"; }

    /**
     * <p>Called when the job is dropped due to router overload.
     * Still mark the peer as failed to prevent the search from hanging.
     */
    @Override
    public void dropped() {
        _search.failed(_peer, true);
    }
}
