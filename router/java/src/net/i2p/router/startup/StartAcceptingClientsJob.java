package net.i2p.router.startup;
/*
 * free (adj.): unencumbered; not under the control of others
 * Written by jrandom in 2003 and released into the public domain
 * with no warranty of any kind, either expressed or implied.
 * It probably won't make your computer catch on fire, or eat
 * your children, but it might.  Use at your own risk.
 */

import net.i2p.router.JobImpl;
import net.i2p.router.RouterContext;

/** <p>Start the I2CP interface. */
class StartAcceptingClientsJob extends JobImpl {

    /**
     * <p>Hands the router context to the superclass.
     *
     * @param context the router context this job runs in, passed to the superclass
     */
    public StartAcceptingClientsJob(RouterContext context) {
        super(context);
    }

    /**
     * <p>Name of this job.
     *
     * @return the fixed label "Start Accepting Clients", used to identify this job
     *         in logs and job statistics
     */
    public String getName() { return "Start Accepting Clients"; }

    /**
     * <p>Start the client manager to accept I2CP connections.
     */
    public void runJob() {

        getContext().clientManager().startup();

        // pointless
    }
}
