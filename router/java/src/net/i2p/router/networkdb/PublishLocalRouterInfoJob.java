package net.i2p.router.networkdb;
/*
 * free (adj.): unencumbered; not under the control of others
 * Written by jrandom in 2003 and released into the public domain
 * with no warranty of any kind, either expressed or implied.
 * It probably won't make your computer catch on fire, or eat
 * your children, but it might.  Use at your own risk.
 */

import java.io.Serializable;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.List;
import java.util.Properties;
import java.util.concurrent.atomic.AtomicInteger;
import net.i2p.data.DataFormatException;
import net.i2p.data.DataHelper;
import net.i2p.data.SigningPrivateKey;
import net.i2p.data.router.RouterAddress;
import net.i2p.data.router.RouterInfo;
import net.i2p.router.JobImpl;
import net.i2p.router.RouterContext;
import net.i2p.util.Log;

/**
 * <p>Publish the local router's RouterInfo periodically.
 * NOTE - this also creates and signs the RI.
 * This is run immediately at startup... but doesn't really
 * send to the floodfills until the second time it runs.
 */
public class PublishLocalRouterInfoJob extends JobImpl {
    /** <p>Logger for this class. */
    private final Log _log;

    /**
     * <p>Don't store if somebody else stored it recently.
     * Publishes within this window of the last store are skipped;
     * the normal publish interval from {@link #getDelay()} is 7-11 minutes.
     */
    private static final long MIN_PUBLISH_DELAY = 9L*60*1000;

    /**
     * <p>Too short and the network puts a big connection load on the
     * floodfills since we store directly.
     * Too long and the floodfill will drop us - timeout is 60 minutes.
     */
    private static final long PUBLISH_DELAY = 43L*60*1000;

    /**
     * <p>Long enough to give us time to start up, but less than 20m,
     * when we start accepting tunnels and could be an IBGW. Actually, we need
     * this soon if we are a new router or other routers have forgotten about
     * us, else we can't build IB exploratory tunnels.
     * <p>
     * First publish after netdb ready is now done via state machine
     * in {@link net.i2p.router.Router#setNetDbReady}, so we probably don't need this anymore.
     */
    private final AtomicInteger _runCount = new AtomicInteger();

    /**
     * <p>Sets up the job and its logger from the given router context.
     *
     * @param ctx the router context whose log manager supplies the job logger
     */
    public PublishLocalRouterInfoJob(RouterContext ctx) {
        super(ctx);
        _log = ctx.logManager().getLog(PublishLocalRouterInfoJob.class);
    }

    /**
     * <p>Name of this job.
     *
     * @return the name this job is listed under in the job queue
     */
    public String getName() { return "Publish Local RouterInfo"; }

    /**
     * <p>Publish the local RouterInfo, or requeue if it is not yet time.
     */
    public void runJob() {
        if (!getContext().commSystem().isRunning()) {
            // Avoid deadlock in the transports through here via FNDF.publish() at startup
            if (_log.shouldWarn())
                _log.warn("Attempted to publish local RouterInfo before comm system started, retrying");
            requeue(100);
            return;
        }
        long last = getContext().netDb().getLastRouterInfoPublishTime();
        long now = getContext().clock().now();
        if (last + MIN_PUBLISH_DELAY > now) {
            long delay = getDelay();
            requeue(last + delay - now);
            return;
        }
        RouterInfo oldRI = getContext().router().getRouterInfo();
        if (_log.shouldDebug())
            _log.debug("Old RouterInfo contains " + oldRI.getAddresses().size()
                       + " addresses and " + oldRI.getOptionsMap().size() + " options");
        try {
            List<RouterAddress> oldAddrs = new ArrayList<>(oldRI.getAddresses());
            List<RouterAddress> newAddrs = getContext().commSystem().createAddresses();
            int count = _runCount.incrementAndGet();
            RouterInfo ri = new RouterInfo(oldRI);
            if ((count % 4) != 0 && oldAddrs.size() == newAddrs.size() &&
                getContext().random().nextInt(32) != 0) {
                // 3 times out of 4, we don't republish if everything is the same...
                // If something changed, including the cost, then publish, otherwise don't.
                String newcaps = getContext().router().getCapabilities();
                boolean different = !oldRI.getCapabilities().equals(newcaps);
                if (!different) {
                    Comparator<RouterAddress> comp = new AddrComparator();
                    Collections.sort(oldAddrs, comp);
                    Collections.sort(newAddrs, comp);
                    for (int i = 0; i < oldAddrs.size(); i++) {
                        // deepEquals() includes cost
                        if (!oldAddrs.get(i).deepEquals(newAddrs.get(i))) {
                            different = true;
                            break;
                        }
                    }
                    if (!different) {
                        if (_log.shouldInfo())
                            _log.info("Not republishing early because costs, caps and addresses are the same");
                        requeue(getDelay());
                        return;
                    }
                }
                if (_log.shouldInfo())
                    _log.info("Republishing early -> Addresses, costs or caps have changed"
                              + "\n* Old caps: " + oldRI.getCapabilities()
                              + " * New caps: " + newcaps
                              + "\n* Old addresses: " + oldAddrs
                              + "\n* New addresses: " + newAddrs);
            }
            ri.setPublished(getContext().clock().now());
            Properties stats = getContext().statPublisher().publishStatistics();
            ri.setOptions(stats);
            ri.setAddresses(newAddrs);

            SigningPrivateKey key = getContext().keyManager().getSigningPrivateKey();
            if (key == null) {
                _log.log(Log.CRIT, "Internal error - signing private key not known; rescheduling publish for 30s");
                requeue(30L*1000);
                return;
            }
            ri.sign(key);
            getContext().router().setRouterInfo(ri);
            if (_log.shouldInfo())
                _log.info("Newly updated RouterInfo is published with " + stats.size() +
                          "/" + ri.getOptionsMap().size() + " options" +
                          "\n* Published: " + DataHelper.formatTime(ri.getPublished()));
            try {
                // This won't really publish until the netdb is initialized.
                getContext().netDb().publish(ri);
            } catch (IllegalArgumentException iae) {
                _log.log(Log.CRIT, "Publishing our RouterInfo failed -> Rebuilding a new identity", iae);
                getContext().router().rebuildNewIdentity();
            }
        } catch (DataFormatException dfe) {
            _log.error("Signing the updated local RouterInfo failed", dfe);
        }
        _runCount.set(0);
        requeue(getDelay());
    }

    /**
     * <p>Delay until the next RouterInfo publish.
     *
     * @return how long to wait before publishing again, in milliseconds, randomised within a
     *         third of {@code PUBLISH_DELAY} and then divided by four
     */
    public long getDelay() {
        long rv = (PUBLISH_DELAY * 2 / 3) + getContext().random().nextLong(PUBLISH_DELAY / 3);
        // run 4x as often as usual publish time (see above)
        rv /= 4;
        return rv;
    }

    /**
     * <p>
     * Arbitrary sort so we can attempt to compare costs between two RIs to see if they have changed.
     *
     * @since 0.9.18
     */
    private static class AddrComparator implements Comparator<RouterAddress>, Serializable {
        /** <p>Orders router addresses by transport. */
        private AddrComparator() {}

        /**
         * <p>Compare two RouterAddresses by transport style, then host.
         */
        public int compare(RouterAddress l, RouterAddress r) {
            int c = l.getTransportStyle().compareTo(r.getTransportStyle());
            if (c != 0)
                return c;
            String lh = l.getHost();
            String rh = r.getHost();
            if (lh == null)
                return rh == null ? 0 : -1;
            if (rh == null)
                return 1;
            return lh.compareTo(rh);
        }
    }
}
