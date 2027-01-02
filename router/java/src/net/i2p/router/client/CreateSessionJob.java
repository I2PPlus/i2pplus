package net.i2p.router.client;
/*
 * free (adj.): unencumbered; not under the control of others
 * Written by jrandom in 2003 and released into the public domain
 * with no warranty of any kind, either expressed or implied.
 * It probably won't make your computer catch on fire, or eat
 * your children, but it might.  Use at your own risk.
 *
 */

import java.util.Properties;
import net.i2p.data.Hash;
import net.i2p.data.i2cp.SessionConfig;
import net.i2p.router.ClientTunnelSettings;
import net.i2p.router.JobImpl;
import net.i2p.router.RouterContext;
import net.i2p.util.Log;

/**
 * <p>Given an established connection, walk through the process of establishing the
 * leaseset.  This requests the TunnelManagerFacade to build tunnels for the
 * client and then once thats done (asynchronously) it requests a lease set from
 * the client.
 *
 */
class CreateSessionJob extends JobImpl {
    /** <p>Logger for this class. */
    private final Log _log;
    /** <p>Options for the session being created. */
    private final SessionConfig _config;
    /**
     * <p>Create a job to request tunnels and then a LeaseSet for one client session.
     *
     * @param context the router context, used for the log and the tunnel facade
     * @param config the session config naming the destination to build tunnels for
     */
    public CreateSessionJob(RouterContext context, SessionConfig config) {
        super(context);
        _log = context.logManager().getLog(CreateSessionJob.class);
        _config = config;
        if (_log.shouldDebug()) {_log.debug("CreateSessionJob for config: " + config);}
    }
    /** <p>Return the name. */

    public String getName() {return "Request Tunnels for New Client";}
    /** <p>Execute the job. */

    public void runJob() {
        Hash dest = _config.getDestination().calculateHash();
        if (_log.shouldInfo()) {
            _log.info("Requesting LeaseSet for destination [" + dest.toShortBase32() + ']');
        }
        ClientTunnelSettings settings = new ClientTunnelSettings(dest);
        Properties props = new Properties();

        /**
         * <p>
         * We're NOT going to force all clients to use the router's defaults, since that may be excessive.
         * This means that unless the user says otherwise, we'll be satisfied with whatever is available.
         * Otherwise, when the router starts up, if there aren't sufficient tunnels with the adequate number
         * of hops, the user will have to wait.  Once peer profiles are persistent, we can reenable this,
         * since on startup we'll have a sufficient number of high enough ranked peers to tunnel through (perhaps).
         */

        // XXX take the router's defaults

        // override them by the client's settings
        props.putAll(_config.getOptions());

        // and load 'em up (using anything not yet set as the software defaults)
        settings.readFromProperties(props);
        getContext().tunnelManager().buildTunnels(_config.getDestination(), settings);
    }
}
