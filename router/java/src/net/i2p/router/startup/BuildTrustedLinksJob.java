package net.i2p.router.startup;
/*
 * free (adj.): unencumbered; not under the control of others
 * Written by jrandom in 2003 and released into the public domain
 * with no warranty of any kind, either expressed or implied.
 * It probably won't make your computer catch on fire, or eat
 * your children, but it might.  Use at your own risk.
 */

import net.i2p.router.Job;
import net.i2p.router.JobImpl;
import net.i2p.router.RouterContext;

/**
 * <p>For future restricted routes. Does nothing now.
 */
class BuildTrustedLinksJob extends JobImpl {
    /** <p>The job to run once the trusted links are built. */
    private final Job _next;

    /**
     * <p>Create a new trusted links job.
     *
     * @param context the router context
     * @param next the next job to run after this one
     */
    public BuildTrustedLinksJob(RouterContext context, Job next) {
        super(context);
        _next = next;
    }

    public String getName() { return "Build Trusted Links with Peers"; }

    public void runJob() {
        // create trusted links with peers


        getContext().jobQueue().addJob(_next);
    }
}
