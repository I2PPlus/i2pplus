package net.i2p.router.networkdb.kademlia;

import net.i2p.data.i2np.DatabaseSearchReplyMessage;
import net.i2p.data.i2np.DatabaseStoreMessage;
import net.i2p.data.i2np.I2NPMessage;
import net.i2p.router.MessageSelector;
import net.i2p.router.RouterContext;
import net.i2p.util.Log;

/**
 * <p>Message selector for flood-only database lookup operations.
 * <p>
 * Matches incoming DatabaseStoreMessage and DatabaseSearchReplyMessage responses
 * to specific flood-only search jobs. Handles response validation,
 * lookup decrement tracking, and coordinates followup searches through
 * SingleLookupJob when appropriate.
 * <p>
 * Largely superseded by {@link IterativeLookupSelector} but retained for
 * compatibility with existing flood-only search implementations.
 * Provides specialized logic for flood-based search response handling
 * with profile management and search lifecycle coordination.
 */
class FloodOnlyLookupSelector implements MessageSelector {
    /** <p>The router running the lookup. */
    private final RouterContext _context;
    /** <p>The search choosing these peers. */
    private final FloodOnlySearchJob _search;
    /** <p>True once a peer holding the key answered. */
    private boolean _matchFound;
    /** <p>Logger for this class. */
    private final Log _log;

    /**
     * <p>Binds the selector to the search whose replies it matches.
     *
     * @param ctx the router context whose netDb and job queue the search drives
     * @param search the flood-only search whose replies this selector matches
     */
    public FloodOnlyLookupSelector(RouterContext ctx, FloodOnlySearchJob search) {
        _context = ctx;
        _search = search;
        _log = ctx.logManager().getLog(getClass());
    }

    /**
     * <p>Continue matching while lookups remain and the match is not yet found.
     */
    public boolean continueMatching() {
        return _search.getLookupsRemaining() > 0 && !_matchFound && _context.clock().now() < getExpiration();
    }

    /**
     * <p>Absolute time when the search expires, or -1 once a match is found.
     *
     * @return the number of milliseconds since the context clock's epoch at
     *         which the search expires, or -1 once a match has been found
     */
    public long getExpiration() { return (_matchFound ? -1 : _search.getExpiration()); }

    /**
     * <p>Whether the message is a store for the searched key.
     *
     * @return true if the message carries the key being searched for; the match is
     *         recorded and the remaining lookup count is decremented
     */
    public boolean isMatch(I2NPMessage message) {
        if (message == null) return false;
        int type = message.getType();
        if (type == DatabaseStoreMessage.MESSAGE_TYPE) {
            DatabaseStoreMessage dsm = (DatabaseStoreMessage)message;
            // is it worth making sure the reply came in on the right tunnel?
            if (_search.getKey().equals(dsm.getKey())) {
                _search.decrementRemaining();
                _matchFound = true;
                return true;
            }
        } else if (type == DatabaseSearchReplyMessage.MESSAGE_TYPE) {
            DatabaseSearchReplyMessage dsrm = (DatabaseSearchReplyMessage)message;
            if (_search.getKey().equals(dsrm.getSearchKey())) {

                // TODO - dsrm.getFromHash() can't be trusted - check against the list of
                // those we sent the search to in _search ?

                // assume 0 new, all old, 0 invalid, 0 dup
                _context.profileManager().dbLookupReply(dsrm.getFromHash(),  0, dsrm.getNumReplies(), 0, 0,
                                                        System.currentTimeMillis()-_search.getCreated());

                // Moved from FloodOnlyLookupMatchJob so it is called for all replies
                // rather than just the last one
                // Got a netDb reply pointing us at other floodfills...
                // Only process if we don't know enough floodfills or are starting up
                if (_search.shouldProcessDSRM()) {
                    if (_log.shouldInfo())
                        _log.info("Processing search reply from [" + dsrm.getFromHash().toShortBase64() +
                                  "] via SingleLookupJob for [" + _search.getKey().toShortBase64() + "]");
                    // Chase the hashes from the reply
                    _context.jobQueue().addJob(new SingleLookupJob(_context, dsrm));
                } else if (_log.shouldInfo()) {
                    int remaining = _search.getLookupsRemaining();
                    _log.info("Search reply from [" + dsrm.getFromHash().toShortBase64() + "] for ["
                              + _search.getKey().toShortBase64() + "] -> Outstanding: " + remaining);
                }

                // if no more left, time to fail
                int remaining = _search.decrementRemaining(dsrm.getFromHash());
                return remaining <= 0;
            }
        }
        return false;
    }

    /**
     * <p>Returns a string representation of this selector.
     *
     * @since 0.9.12
     */
    @Override
    public String toString() {
        return "FloodOnlyLookup Selector for " + _search.getKey();
    }
}
