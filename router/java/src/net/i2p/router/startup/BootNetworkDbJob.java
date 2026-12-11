package net.i2p.router.startup;
/*
 * free (adj.): unencumbered; not under the control of others
 * Written by jrandom in 2003 and released into the public domain
 * with no warranty of any kind, either expressed or implied.
 * It probably won't make your computer catch on fire, or eat
 * your children, but it might.  Use at your own risk.
 *
 */

import net.i2p.router.JobImpl;
import net.i2p.router.RouterContext;

/** <p>Start up the network database. */
class BootNetworkDbJob extends JobImpl {

    /**
     * <p>Create a new BootNetworkDbJob.
     *
     * @param ctx the router context
     */
    public BootNetworkDbJob(RouterContext ctx) {
        super(ctx);
    }

    public String getName() { return "Boot NetDb"; }

    public void runJob() {
        getContext().netDbSegmentor().startup();
    }
}
