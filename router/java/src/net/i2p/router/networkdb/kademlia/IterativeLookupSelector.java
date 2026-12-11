package net.i2p.router.networkdb.kademlia;

import net.i2p.data.Hash;
import net.i2p.data.i2np.DatabaseSearchReplyMessage;
import net.i2p.data.i2np.DatabaseStoreMessage;
import net.i2p.data.i2np.I2NPMessage;
import net.i2p.router.MessageSelector;
import net.i2p.router.RouterContext;
import net.i2p.util.Log;

/**
 * <p>Slightly modified version of FloodOnlyLookupSelector.
 * Always follows the DSRM entries.
 *
 * @since 0.8.9
 */
class IterativeLookupSelector implements MessageSelector {
    /** <p>The router running the lookup. */
    private final RouterContext _context;
    /** <p>The search choosing these peers. */
    private final IterativeSearchJob _search;
    /** <p>True once a peer holding the key answered. */
    private boolean _matchFound;
    /** <p>Logger for this class. */
    private final Log _log;

    /**
     * <p>Binds the selector to the iterative search whose replies it matches.
     *
     * @param ctx router context used for the job queue and logging
     * @param search the job whose key and expiration this selector matches on
     */
    public IterativeLookupSelector(RouterContext ctx, IterativeSearchJob search) {
        _context = ctx;
        _search = search;
        _log = ctx.logManager().getLog(getClass());
    }

    /**
     * <p>Continue matching until a match is found or the search expires.
     */
    @Override
    public boolean continueMatching() {
        // don't use remaining searches count
        return (!_matchFound) && _context.clock().now() < getExpiration();
    }

    /**
     * <p>Absolute time when the search expires, or -1 once a match is found.
     *
     * @return milliseconds since the epoch, or -1 after a match
     */
    public long getExpiration() { return (_matchFound ? -1 : _search.getExpiration()); }

    /**
     * <p>This only returns true for DSMs, not for DSRMs.
     * @return true if the message carries the key being searched for; a DSRM
     *         naming the key only returns false
     */
    public boolean isMatch(I2NPMessage message) {
        if (message == null) return false;
        int type = message.getType();
        if (type == DatabaseStoreMessage.MESSAGE_TYPE) {
            DatabaseStoreMessage dsm = (DatabaseStoreMessage)message;
            // is it worth making sure the reply came in on the right tunnel?
            if (_search.getKey().equals(dsm.getKey())) {
                _matchFound = true;
                if (_log.shouldDebug())
                    _log.debug("DbStoreMsg match for [" + _search.getKey().toShortBase64() + "] -> " + this);
                return true;
            }
        } else if (type == DatabaseSearchReplyMessage.MESSAGE_TYPE) {
            DatabaseSearchReplyMessage dsrm = (DatabaseSearchReplyMessage)message;
            if (_search.getKey().equals(dsrm.getSearchKey())) {
                // Got a netDb reply pointing us at other floodfills...
                if (_log.shouldDebug()) {
                    Hash from = dsrm.getFromHash();
                    _log.debug(replyQueuedLine(_search.getKey(), from));
                    _log.debug("Search reply: " + this);
                }

                // was inline, now in IterativeLookupJob due to deadlocks
                _context.jobQueue().addJob(new IterativeLookupJob(_context, dsrm, _search));

                // fall through, always return false, we do not wish the match job to be called
            }
        }
        return false;
    }

    /**
     * <p>The line for a search reply that has been handed off for processing: who
     * sent it and what we were looking for.
     * <p>
     * This is the same event as the one {@link IterativeLookupJob} reports at
     * info, and that line carries the counts this one has nothing to add, so
     * the pair used to write two records per reply - 7,841 of them in an
     * 18-minute ring - for one search reply.
     *
     * @param key the netdb key we are looking up
     * @param from the peer that sent the reply
     * @return the line to log
     * @since 0.9.72+
     */
    static String replyQueuedLine(Hash key, Hash from) {
        return "Search reply received -> Queued a job to process it" +
               " * From: [" + from.toShortBase64() + "] * Looking up: [" + key.toShortBase64() + "]";
    }

    /**
     * <p>Returns a string representation of this selector.
     *
     * @since 0.9.12
     */
    @Override
    public String toString() {
        return "IterativeLookupSelector for " + _search.getKey();
    }
}
