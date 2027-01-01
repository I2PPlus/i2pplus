package net.i2p.router.peermanager;

import java.io.IOException;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.util.Properties;
import java.util.concurrent.atomic.AtomicLong;
import net.i2p.data.DataHelper;
import net.i2p.router.RouterContext;
import net.i2p.stat.RateConstants;
import net.i2p.stat.RateStat;
import net.i2p.util.Log;

/**
 * <p>History of NetDb related activities (lookups, replies, stores, etc).
 * <p>
 * Tracks per-peer database interaction counters and timestamps:
 * - Successful/failed lookups
 * - Unprompted store messages (new vs known peers)
 * - Lookup reply quality (new/invalid/duplicate peers)
 * - Store verification success/failure
 * <p>
 * All counters use {@link AtomicLong} and timestamps use volatile for
 * thread-safe access from NetDB message handlers and transport threads.
 * <p><b>Combined responsiveness rate.</b> {@link #getFailedLookupRate} is a
 * single rate covering <em>both</em> lookups and stores: every resolved lookup
 * and every verified store adds 0, every failed lookup and every failed store
 * verification adds 1. The persisted key stays "dbHistory.failedLookupRate" for
 * profile compatibility, so the name understates what the rate covers. Read the
 * rate as "fraction of NetDb requests this peer failed to answer".
 */
public class DBHistory {
    /** <p>Logger for the network database statistics. */
    private final Log _log;
    /** <p>The router context. */
    private final RouterContext _context;
    /** <p>Lookups that found a result. */
    private final AtomicLong _successfulLookups = new AtomicLong();
    /** <p>Lookups that found nothing. */
    private final AtomicLong _failedLookups = new AtomicLong();
    /** <p>Rate of the failed lookups. */
    private final RateStat _failedLookupRate;
    /** <p>Rate of the invalid replies. */
    private final RateStat _invalidReplyRate;
    /** <p>When the last successful lookup happened. */
    private volatile long _lastLookupSuccessful;
    /** <p>When the last failed lookup happened. */
    private volatile long _lastLookupFailed;
    /** <p>When the last successful store happened. */
    private volatile long _lastStoreSuccessful;
    /** <p>When the last failed store happened. */
    private volatile long _lastStoreFailed;
    /** <p>Unprompted stores of new profiles. */
    private final AtomicLong _unpromptedDbStoreNew = new AtomicLong();
    /** <p>Unprompted stores of old profiles. */
    private final AtomicLong _unpromptedDbStoreOld = new AtomicLong();
    /** <p>When the profiles were last coalesced. */
    private volatile long _lastCoalesce = System.currentTimeMillis();

    /**
     * <p>Creates the lookup and invalid-reply rate statistics for one peer.
     *
     * @param context the router context the rates and clock are taken from
     * @param statGroup the grouping applied to the two RateStats created here
     */
    public DBHistory(RouterContext context, String statGroup) {
        _context = context;
        _log = context.logManager().getLog(DBHistory.class);
        _failedLookupRate = new RateStat("dbHistory.failedLookupRate", "How often peer fails to answer a NetDb lookup or store",
                                         statGroup, new long[] {RateConstants.TEN_MINUTES, RateConstants.ONE_HOUR });
        _invalidReplyRate = new RateStat("dbHistory.invalidReplyRate", "How often peer sends us a bad RouterInfo?",
                                         statGroup, new long[] { RateConstants.ONE_HOUR });
    }

    /**
     * <p>How many times we have sent them a db lookup and received the value back from them.
     *
     * @return the number of NetDb lookups this peer has answered
     */
    public long getSuccessfulLookups() {return _successfulLookups.get();}
    /**
     * <p>How many times we have sent them a db lookup and not received the value or a lookup reply.
     *
     * @return the number of NetDb lookups this peer has not answered
     */
    public long getFailedLookups() {return _failedLookups.get();}

    /**
     * <p>Time of the last successful lookup, not persisted until 0.9.24.
     *
     * @return the last lookup successful
     * @since 0.7.8
     */
    public long getLastLookupSuccessful() {return _lastLookupSuccessful;}

    /**
     * <p>Time of the last failed lookup, not persisted until 0.9.24.
     *
     * @return the last lookup failed
     * @since 0.7.8
     */
    public long getLastLookupFailed() {return _lastLookupFailed;}

    /**
     * <p>Time of the last successful store, not persisted until 0.9.24.
     *
     * @return the last store successful
     * @since 0.7.8
     */
    public long getLastStoreSuccessful() {return _lastStoreSuccessful;}

    /**
     * <p>Time of the last failed store, not persisted until 0.9.24.
     *
     * @return the last store failed
     * @since 0.7.8
     */
    public long getLastStoreFailed() {return _lastStoreFailed;}

    /**
     * <p>How many times have they sent us data we didn't ask for and that we've never seen?
     *
     * @return the count of unprompted stores carrying data we had never seen before
     */
    public long getUnpromptedDbStoreNew() {return _unpromptedDbStoreNew.get();}
    /**
     * <p>How many times have they sent us data we didn't ask for but that we have seen?
     *
     * @return the count of unprompted stores carrying data we had seen before
     */
    public long getUnpromptedDbStoreOld() {return _unpromptedDbStoreOld.get();}
    /**
     * <p>How often this peer failed to answer a NetDb request, in 10 minute and
     * 1 hour periods.
     * <p>Despite the name, the rate covers stores as well as lookups: a resolved
     * lookup and a verified store both add 0, a failed lookup and a failed store
     * verification both add 1. Read it as "fraction of NetDb requests this peer
     * failed to answer". Lookup and store outcomes are also tracked separately
     * by {@link #getLastLookupSuccessful}, {@link #getLastLookupFailed},
     * {@link #getLastStoreSuccessful} and {@link #getLastStoreFailed}.
     *
     * @return the combined lookup and store failure rate
     */
    public RateStat getFailedLookupRate() {return _failedLookupRate;}
    /**
     * <p>Rate at which the peer sends us invalid reply data, to be investigated.
     *
     * @return the rate at which this peer sends invalid reply data
     */
    public RateStat getInvalidReplyRate() {return _invalidReplyRate;}

    /**
     * <p>
     * Note that the peer was not only able to respond to the lookup, but sent us the data we wanted!
     * <p>Also feeds the combined failure rate with a success (0).
     */
    public void lookupSuccessful() {
        _successfulLookups.incrementAndGet();
        _failedLookupRate.addData(0);
        _context.statManager().addRateData("peer.failedLookupRate", 0);
        _lastLookupSuccessful = _context.clock().now();
    }

    /**
     * <p>Note that the peer answered a NetDb lookup usefully without holding the
     * data itself - a search reply pointing us at routers that might. That is a
     * request answered, so it feeds the combined failure rate with a success (0)
     * and stamps the last-answered time exactly as {@link #lookupSuccessful()}
     * does; it does not raise {@link #getSuccessfulLookups()}, which counts only
     * the routers that actually returned the value.
     * <p>Without it a floodfill that answers every lookup with a redirect - the
     * ordinary case, since only a handful of them hold any one key - never
     * becomes eligible for the {@code GOOD} tier in FloodfillPeerSelector, which
     * requires a non-null failure rate as well as a response time.
     *
     * @since 0.9.72+
     */
    public void lookupAnswered() {
        _failedLookupRate.addData(0);
        _context.statManager().addRateData("peer.failedLookupRate", 0);
        _lastLookupSuccessful = _context.clock().now();
    }

    /**
     * <p>Note that the peer failed to respond to the db lookup in any way
     * <p>Also feeds the combined failure rate with a failure (1).
     */
    public void lookupFailed() {
        _failedLookups.incrementAndGet();
        _failedLookupRate.addData(1);
        _context.statManager().addRateData("peer.failedLookupRate", 1);
        _lastLookupFailed = _context.clock().now();
    }

    /**
     * <p>
     * Note that we successfully stored to a floodfill peer and verified the result by asking another floodfill peer
     * <p>Also feeds the combined failure rate with a success (0), and the
     * network-wide "{@code peer.failedLookupRate}" statistic with a success (0).
     *
     * @since 0.7.8
     */
    public void storeSuccessful() {
        _failedLookupRate.addData(0);
        _context.statManager().addRateData("peer.failedLookupRate", 0);
        _lastStoreSuccessful = _context.clock().now();
    }

    /**
     * <p>Note that floodfill verify failed
     * <p>Also feeds the combined failure rate with a failure (1). The
     * network-wide "{@code peer.failedLookupRate}" statistic is deliberately not fed
     * here, so a store failure is counted against this peer but only dilutes
     * rather than inflates the network-wide average.
     *
     * @since 0.7.8
     */
    public void storeFailed() {
        _failedLookupRate.addData(1);
        _lastStoreFailed = _context.clock().now();
    }

    /**
     * <p>Receive a lookup reply from the peer, where they gave us the specified info.
     *
     * @param newPeers number of peers we have never seen before
     * @param oldPeers number of peers we have seen before
     * @param invalid number of peers that are invalid / out of date / otherwise b0rked
     * @param duplicate number of peers we asked them not to give us (though they're allowed to send us
     * themselves if they don't know anyone else)
     */
    public void lookupReply(int newPeers, int oldPeers, int invalid, int duplicate) {
        if (invalid > 0) {_invalidReplyRate.addData(invalid);}
    }

    /**
     * <p>Note that the peer served us NetDb data we could not use - a LeaseSet or
     * RouterInfo that failed validation - without dressing it up as a lookup
     * reply. Counts toward the same one-hour rate {@link #lookupReply} feeds, so
     * the bad-reply threshold in ProfileOrganizer sees it.
     *
     * @since 0.9.72+
     */
    public void invalidReply() {
        _invalidReplyRate.addData(1);
    }

    /**
     * <p>Note that the peer sent us a data point without us asking for it.
     *
     * @param wasNew whether we already knew about this data point or not
     */
    public void unpromptedStoreReceived(boolean wasNew) {
        if (wasNew) {_unpromptedDbStoreNew.incrementAndGet();}
        else {_unpromptedDbStoreOld.incrementAndGet();}
    }

    /**
     * <p>The count of successful lookups.
     *
     * @param num the count to store
     */
    public void setSuccessfulLookups(long num) {_successfulLookups.set(num);}
    /**
     * <p>The count of failed lookups.
     *
     * @param num the count to store
     */
    public void setFailedLookups(long num) {_failedLookups.set(num);}
    /**
     * <p>The count of unrequested db stores of data we have never seen.
     *
     * @param num the count to store
     */
    public void setUnpromptedDbStoreNew(long num) {_unpromptedDbStoreNew.set(num);}
    /**
     * <p>The count of unrequested db stores of data we have seen before.
     *
     * @param num the count to store
     */
    public void setUnpromptedDbStoreOld(long num) {_unpromptedDbStoreOld.set(num);}

    /**
     * <p>How often the lookup and store counters decay, as a whole interval.
     * <p>Eight hours, matching {@link
     * net.i2p.router.peermanager.TunnelHistory#DECAY_INTERVAL_MS}. At fifteen minutes
     * a peer forgot its own record faster than it could accumulate one, so a good
     * history decayed as fast as a bad one.
     *
     * @since 0.9.71+
     */
    private static final long DECAY_INTERVAL_MS = 8 * 60 * 60 * 1000L;
    /** <p>Numerator of the decay factor applied per hour. */
    private static final long DECAY_NUMERATOR = 3;
    /** <p>Denominator of the decay factor applied per hour. */
    private static final long DECAY_DENOMINATOR = 4;

    /**
     * <p>Apply the lookup and store counter decay if its interval has elapsed.
     * <p>Does not coalesce the {@link RateStat}s, which stay on the caller's own
     * cadence. See the method of the same name on {@link
     * net.i2p.router.peermanager.TunnelHistory} for why that separation matters.
     *
     * @param now current time in ms
     * @since 0.9.71+
     */
    public void decayLifetimeCounters(long now) {
        if (now - _lastCoalesce < DECAY_INTERVAL_MS) {return;}
        _lastCoalesce = now;
        decayCounter(_failedLookups, "failedLookups");
        decayCounter(_successfulLookups, "successfulLookups");
        decayCounter(_unpromptedDbStoreNew, "unpromptedDbStoreNew");
        decayCounter(_unpromptedDbStoreOld, "unpromptedDbStoreOld");
    }

    /**
     * <p>Coalesce the rate statistics and decay the lookup and store counters.
     * <p>Mirrors {@link TunnelHistory#coalesceStats}: the RateStats are folded
     * unconditionally, and the lifetime counters only once
     * {@link #decayLifetimeCounters(long)} finds its interval has elapsed.
     */
    public void coalesceStats() {
        if (_log.shouldDebug()) {_log.debug("Coalescing Profile Manager stats");}
        _failedLookupRate.coalesceStats();
        _invalidReplyRate.coalesceStats();

        decayLifetimeCounters(System.currentTimeMillis());
    }

    /**
     * <p>Apply decay to a counter. 3/4 per 8 h = ~1% after 128 hours.
     *
     * @param counter the lifetime counter to decay in place
     * @param name the counter's name, used only in the debug log
     */
    private void decayCounter(AtomicLong counter, String name) {
        long val = counter.get();
        if (val > 0) {
            long newVal = Math.max(0, val * DECAY_NUMERATOR / DECAY_DENOMINATOR);
            if (newVal != val) {
                counter.set(newVal);
                if (_log.shouldDebug()) {
                    _log.debug("Decayed the counter " + name + " -> Was: " + val + " * Now: " + newVal);
                }
            }
        }
    }

    /** <p>The platform line separator. */
    private static final String NL = System.getProperty("line.separator");
    /**
     * <p>Prefix of every property this class persists, and the prefix
     * {@link #load(java.util.Properties)} reads back. The counter names are
     * written and read through this one constant so the two lists cannot drift
     * apart again - they did, and the counters were written as comment lines
     * only, so no profile ever carried them.
     */
    static final String PROP_PREFIX = "dbHistory.";
    /** <p>The comment header line of the stats file. */
    private static final String HR = "# ----------------------------------------------------------------------------------------";
    /**
     * <p>Write out the data from the profile to the stream including comments.
     *
     * @param out the stream the profile is written to
     * @throws IOException if out cannot be written
     */
    public void store(OutputStream out) throws IOException {store(out, true);}

    /**
     * <p>Write out the data from the profile to the stream.
     *
     * @param out the stream the profile is written to
     * @param addComments add comment lines to the output
     * @throws IOException if out cannot be written
     * @since 0.9.41
     */
    public void store(OutputStream out, boolean addComments) throws IOException {
        StringBuilder buf = new StringBuilder(512);
        if (addComments) {
            buf.append(NL);
            buf.append(HR).append(NL);
            buf.append("# NetDb History").append(NL);
            buf.append(HR).append(NL);
        }
        add(buf, addComments, "lastLookupFailed", _lastLookupFailed, "Time of last failed lookup from peer (ms since the epoch)");
        add(buf, addComments, "lastLookupSuccessful", _lastLookupSuccessful, "Time of last successful lookup from peer (ms since the epoch)");
        add(buf, addComments, "lastStoreFailed", _lastStoreFailed, "Time of last failed store to peer (ms since the epoch)");
        add(buf, addComments, "lastStoreSuccessful", _lastStoreSuccessful, "Time of last successful store to peer (ms since the epoch)");
        add(buf, addComments, "unpromptedDbStoreNew", _unpromptedDbStoreNew.get(), "Number of times peer sent us something unrequested and not seen before");
        add(buf, addComments, "unpromptedDbStoreOld", _unpromptedDbStoreOld.get(), "Number of times peer sent us something unrequested but seen before");
        add(buf, addComments, "failedLookups", _failedLookups.get(), "Number of times peer never responded to a lookup request");
        add(buf, addComments, "successfulLookups", _successfulLookups.get(), "Number of times peer sent a valid response to a lookup request");

        out.write(buf.toString().getBytes(StandardCharsets.UTF_8));
        _failedLookupRate.store(out, PROP_PREFIX + "failedLookupRate", addComments);
        _invalidReplyRate.store(out, PROP_PREFIX + "invalidReplyRate", addComments);
    }

    /**
     * <p>Appends one named statistic to the buffer, as a comment line for a
     * human-readable dump or as a {@code dbHistory.<name>=<value>} property line
     * for the file the router reads back on startup. A zero is not written at
     * all - the loader reads a missing key as zero, and the profile files are
     * read for every peer on startup.
     *
     * @param buf the buffer to append to
     * @param addComments true to write the description and value as a comment,
     *                    false to write the property {@link #load(java.util.Properties)} reads
     * @param name the statistic's name, appended to {@link #PROP_PREFIX}
     * @param val the value to write, skipped when 0
     * @param description the description of the statistic, used in the comment form
     */
    private static void add(StringBuilder buf, boolean addComments, String name, long val, String description) {
        if (val == 0) {return;}
        if (addComments) {buf.append("# ").append(description).append(": ").append(val).append(NL);}
        else {buf.append(PROP_PREFIX).append(name).append('=').append(val).append(NL);}
    }

    /**
     * <p>Load the DB history from the given properties.
     *
     * @param props the persisted properties naming the dbHistory.* counters
     */
    public void load(Properties props) {
        _failedLookups.set(getLong(props, PROP_PREFIX + "failedLookups"));
        _unpromptedDbStoreNew.set(getLong(props, PROP_PREFIX + "unpromptedDbStoreNew"));
        _unpromptedDbStoreOld.set(getLong(props, PROP_PREFIX + "unpromptedDbStoreOld"));
        // following 4 weren't persisted until 0.9.24
        _lastLookupSuccessful = getLong(props, PROP_PREFIX + "lastLookupSuccessful");
        _lastLookupFailed = getLong(props, PROP_PREFIX + "lastLookupFailed");
        _lastStoreSuccessful = getLong(props, PROP_PREFIX + "lastStoreSuccessful");
        _lastStoreFailed = getLong(props, PROP_PREFIX + "lastStoreFailed");
        _successfulLookups.set(getLong(props, PROP_PREFIX + "successfulLookups"));
        try {
            _failedLookupRate.load(props, PROP_PREFIX + "failedLookupRate", true);
        } catch (IllegalArgumentException iae) {
            if (_log.shouldWarn())
                _log.warn("The saved failed-lookup rate is corrupt -> Resetting it * Error: " + DataHelper.messageOf(iae));
        }

        try {_invalidReplyRate.load(props, PROP_PREFIX + "invalidReplyRate", true);}
        catch (IllegalArgumentException iae) {
            if (_log.shouldWarn())
                _log.warn("The saved invalid-reply rate is corrupt -> Resetting it" +
                         " * Error: " + DataHelper.messageOf(iae));
        }
    }

    /**
     * <p>Reads one long property from the saved stats.
     *
     * @param props the properties read from the file
     * @param key the property name to read
     * @return the value, 0 if missing or invalid
     */
    private static final long getLong(Properties props, String key) {
        return ProfilePersistenceHelper.getLong(props, key);
    }
}
