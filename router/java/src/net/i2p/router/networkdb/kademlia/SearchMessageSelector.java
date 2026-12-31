package net.i2p.router.networkdb.kademlia;

import java.util.concurrent.atomic.AtomicInteger;
import net.i2p.data.Hash;
import net.i2p.data.i2np.DatabaseSearchReplyMessage;
import net.i2p.data.i2np.DatabaseStoreMessage;
import net.i2p.data.i2np.I2NPMessage;
import net.i2p.data.router.RouterInfo;
import net.i2p.router.MessageSelector;
import net.i2p.router.RouterContext;
import net.i2p.util.Log;

/**
 * <p>Message selector for matching search operation responses from specific peers.
 * <p>
 * Filters incoming DatabaseStoreMessage and DatabaseSearchReplyMessage
 * to identify responses corresponding to ongoing search operations.
 * Tracks match status, expiration times, and coordinates with
 * SearchState to manage pending peer queries.
 * <p>
 * Provides unique identification for each selector instance and
 * implements continuation logic based on search progress and
 * timeout conditions. Ensures proper response correlation
 * between sent queries and received replies.
 */
class SearchMessageSelector implements MessageSelector {
    /** <p>The log for the selector. */
    private final Log _log;
    /** <p>The router context. */
    private final RouterContext _context;
    /** <p>The next selector id. */
    private static final AtomicInteger __searchSelectorId = new AtomicInteger();
    /** <p>The peer being searched for. */
    private final Hash _peer;
    /** <p>True once a matching message was found. */
    private volatile boolean _found;
    /** <p>The id of this selector. */
    private final int _id;
    /** <p>When the selector expires. */
    private final long _exp;
    /** <p>The state of the search. */
    private final SearchState _state;

    /**
     * <p>Claims a selector id and records the peer, deadline and search state.
     *
     * @param context the router context supplying the log and the search state
     * @param peer the router the search replies are expected from
     * @param expiration the time in milliseconds after which the reply is no longer waited for
     * @param state the search being run, holding the target key and the remaining peers
     */
    public SearchMessageSelector(RouterContext context, RouterInfo peer, long expiration, SearchState state) {
        _context = context;
        _log = context.logManager().getLog(SearchMessageSelector.class);
        _peer = peer.getIdentity().getHash();
        _exp = expiration;
        _state = state;
        _id = __searchSelectorId.incrementAndGet();
        if (_log.shouldDebug())
            _log.debug(createdRow(_id, _peer.toShortBase64(), _state.getTarget().toShortBase32()));
    }

    /**
     * <p>What this selector is waiting for, on one line.
     * <p>The row used to open with {@code [ID 12]} and then a {@code Search selector} with a
     * trailing space, and the peer and the key rode a continuation line - the brackets around the
     * id read as a broken link on the log page, which reserves that form for a hash.
     */
    @Override
    public String toString() {
        return "Search selector " + _id + " waiting for a reply from [" + _peer.toShortBase64() +
               "] for key [" + _state.getTarget().toShortBase32() + "]";
    }

    /**
     * <p>Continue matching until the search expires or the value is found.
     */
    public boolean continueMatching() {
        boolean expired = _context.clock().now() > _exp;
        if (expired) return false;

        // So we don't drop outstanding replies after receiving the value
        // > 1 to account for the 'current' match
        if (_state.getPendingSize() > 1)
            return true;

        if (_found) {
            if (_log.shouldDebug())
                _log.debug(stoppedRow(_id, _peer.toShortBase64(),
                                      _state.getTarget().toShortBase32()));
            return false;
        } else {
            return true;
        }
    }

    /**
     * <p>Absolute time when this selector stops matching.
     *
     * @return the time in milliseconds after the epoch at which matching stops,
     *         taken from the expiration passed to the constructor
     */
    @Override
    public long getExpiration() { return _exp; }

    /**
     * <p>Whether the message is a store for the searched key.
     *
     * @return true for a DatabaseStoreMessage carrying the searched key, or a
     *         DatabaseSearchReplyMessage from the queried peer for that key; either
     *         match records the hit in {@code _found}
     */
    public boolean isMatch(I2NPMessage message) {
        int type = message.getType();
        if (type == DatabaseStoreMessage.MESSAGE_TYPE) {
            DatabaseStoreMessage msg = (DatabaseStoreMessage)message;
            if (msg.getKey().equals(_state.getTarget())) {
                if (_log.shouldDebug())
                    _log.debug(storeMatchRow(_id));
                _found = true;
                return true;
            }
        } else if (type == DatabaseSearchReplyMessage.MESSAGE_TYPE) {
            DatabaseSearchReplyMessage msg = (DatabaseSearchReplyMessage)message;
            if (_peer.equals(msg.getFromHash()) && msg.getSearchKey().equals(_state.getTarget())) {
                    if (_log.shouldDebug())
                        _log.debug(replyMatchRow(_id, _peer.toShortBase64()));
                    _found = true;
                    return true;
            }
        }
        return false;
    }

    /**
     * <p>The row for a selector as it starts, naming the peer the reply is expected from and the
     * key the search is for.
     *
     * @param id the selector's id, for grepping the rows of one search together
     * @param peer the peer queried, in its bracketed six-character form
     * @param key the key searched for, in its bracketed eight-character form
     * @return the row, on one line, never null
     * @since 0.9.72+
     */
    static String createdRow(int id, String peer, String key) {
        return "Search selector " + id + " created -> Waiting for a reply from [" + peer +
               "] * Key: [" + key + "]";
    }

    /**
     * <p>The row for a selector that stops matching because the reply arrived.
     *
     * @param id the selector's id
     * @param peer the peer queried, in its bracketed six-character form
     * @param key the key searched for, in its bracketed eight-character form
     * @return the row, on one line, never null
     * @since 0.9.72+
     */
    static String stoppedRow(int id, String peer, String key) {
        return "Search selector " + id + " stops matching -> The reply was received" +
               " * Peer: [" + peer + "] * Key: [" + key + "]";
    }

    /**
     * <p>The row for a search answered by a DatabaseStoreMessage.
     * <p>The caveat that used to sit on a continuation line is the finding: a store says nothing
     * about who sent it, so the reply may not have come from the peer queried.
     *
     * @param id the selector's id
     * @return the row, on one line, never null
     * @since 0.9.72+
     */
    static String storeMatchRow(int id) {
        return "Search selector " + id +
               " matched a DatabaseStore for the key -> Matching stops, sender unknown";
    }

    /**
     * <p>The row for a search answered by the peer it was queried from.
     *
     * @param id the selector's id
     * @param peer the peer that replied, in its bracketed six-character form
     * @return the row, on one line, never null
     * @since 0.9.72+
     */
    static String replyMatchRow(int id, String peer) {
        return "Search selector " + id + " matched a search reply from [" + peer +
               "] -> Matching stops";
    }

}
