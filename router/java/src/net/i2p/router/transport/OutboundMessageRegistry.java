package net.i2p.router.transport;
/*
 * free (adj.): unencumbered; not under the control of others
 * Written by jrandom in 2003 and released into the public domain
 * with no warranty of any kind, either expressed or implied.
 * It probably won't make your computer catch on fire, or eat
 * your children, but it might.  Use at your own risk.
 */

/**
 * <p>Tracks the status of outbound messages.
 */

import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import net.i2p.data.i2np.I2NPMessage;
import net.i2p.router.Job;
import net.i2p.router.MessageSelector;
import net.i2p.router.OutNetMessage;
import net.i2p.router.ReplyJob;
import net.i2p.router.RouterContext;
import net.i2p.util.ConcurrentHashSet;
import net.i2p.util.Log;
import net.i2p.util.SimpleTimer2;

/**
 * <p>Tracks outbound messages.
 */
public class OutboundMessageRegistry {
    /** <p>Logger for this class. */
    private final Log _log;
    /** <p>List of currently active MessageSelector instances. */
    private final List<MessageSelector> _selectors;
    /** <p>Map of active MessageSelector to either an OutNetMessage or a List of OutNetMessages causing it (for quick removal). */
    private final Map<MessageSelector, Object> _selectorToMessage;
    /**
     * <p>Set of active OutNetMessage (for quick removal and selector fetching).
     * Apparently only used for dup detection in {@link #registerPending(OutNetMessage, boolean)}.
     * Changed to concurrent, but it could perhaps be removed completely,
     * It would seem difficult to add a dup since every OutNetMessage is different,
     * and it's generally instantiated just before ctx.outNetMessagePool().add().
     * But in {@link net.i2p.router.transport.TransportImpl#afterSend} it does requeue a previous ONM if
     * allowRequeue=true.
     */
    private final Set<OutNetMessage> _activeMessages;
    /** <p>Timer removing stale entries. */
    private final CleanupTask _cleanupTask;
    /** <p>The router sending the messages. */
    private final RouterContext _context;

    /**
     * <p>Builds the empty selector tables and creates the expiry cleanup task.
     *
     * @param context router context, retained for later message creation
     */
    public OutboundMessageRegistry(RouterContext context) {
        _context = context;
        _log = _context.logManager().getLog(OutboundMessageRegistry.class);
        _selectors = new ArrayList<>(64);
        _selectorToMessage = new HashMap<>(64);
        _activeMessages = new ConcurrentHashSet<>(64);
        _cleanupTask = new CleanupTask();
    }

    /**
     * <p>Does something @since 0.8.8.
     */
    public void shutdown() {
        synchronized (_selectors) {
            _selectors.clear();
        }
        synchronized (_selectorToMessage) {
            _selectorToMessage.clear();
        }
        // Calling the fail job for every active message would
        // be way too much at shutdown/restart, right?
        _activeMessages.clear();
    }

    /**
     * <p>Clears the registry, for a transport that is restarting: nothing that was
     * awaiting a reply can still be answered, so the pending messages are dropped.
     *
     * @since 0.8.8
     */
    public void restart() {
        shutdown();
    }

    /**
     * <p>Retrieve all messages that are waiting for the specified message.  In
     * addition, those matches may include instructions to either continue or not
     * continue waiting for further replies - if it should continue, the matched
     * message remains in the registry, but if it shouldn't continue, the matched
     * message is removed from the registry.
     * <p>
     * This is called only by InNetMessagePool.
     *
     * @param message Payload received that may be a reply to something we sent
     * @return non-null List of OutNetMessage describing messages that were waiting for
     *         the payload
     */
    @SuppressWarnings("unchecked")
    public List<OutNetMessage> getOriginalMessages(I2NPMessage message) {
        List<MessageSelector> matchedSelectors = null;
        List<MessageSelector> removedSelectors = null;

        synchronized (_selectors) {
            for (int i = 0; i < _selectors.size(); i++) {
                MessageSelector sel = _selectors.get(i);
                boolean isMatch = sel.isMatch(message);
                if (isMatch) {
                    if (matchedSelectors == null) matchedSelectors = new ArrayList<>(1);
                    matchedSelectors.add(sel);
                    if (!sel.continueMatching()) {
                        if (removedSelectors == null) removedSelectors = new ArrayList<>(1);
                        removedSelectors.add(sel);
                        _selectors.remove(i);
                        i--;
                    }
                }
            }
        }

        List<OutNetMessage> rv;
        if (matchedSelectors != null) {
            rv = new ArrayList<>(matchedSelectors.size());
            for (MessageSelector sel : matchedSelectors) {
                boolean removed = false;
                OutNetMessage msg = null;
                List<OutNetMessage> msgs = null;
                synchronized (_selectorToMessage) {
                    Object o;
                    if ( (removedSelectors != null) && (removedSelectors.contains(sel)) ) {
                        o = _selectorToMessage.remove(sel);
                        removed = true;
                    } else {
                        o = _selectorToMessage.get(sel);
                    }

                    if (o instanceof OutNetMessage) {
                        msg = (OutNetMessage)o;
                        rv.add(msg);
                    } else if (o instanceof List) {
                        msgs = (List<OutNetMessage>)o;
                        rv.addAll(msgs);
                    }
                }
                if (removed) {
                    if (msg != null) {
                        _activeMessages.remove(msg);
                    } else if (msgs != null) {
                        _activeMessages.removeAll(msgs);
                    }
                }
            }
        } else {
            rv = Collections.emptyList();
        }

        return rv;
    }

    /**
     * <p>Registers a new, empty OutNetMessage, with the reply and timeout jobs specified.
     * The onTimeout job is called at replySelector.getExpiration() (if no reply is received by then).
     *
     * @param replySelector non-null; The same selector may be used for more than one message.
     * @param onReply non-null
     * @param onTimeout may be null
     * @return a dummy OutNetMessage where getMessage() is null. Use it to call {@link #unregisterPending} later if desired.
     */
    public OutNetMessage registerPending(MessageSelector replySelector, ReplyJob onReply, Job onTimeout) {
        OutNetMessage msg = new OutNetMessage(_context);
        msg.setOnFailedReplyJob(onTimeout);
        msg.setOnReplyJob(onReply);
        msg.setReplySelector(replySelector);
        registerPending(msg, true);
        if (_log.shouldDebug())
            _log.debug("Registered: " + replySelector + "\n* Reply: " + onReply +
                       ", timeout " + onTimeout);
        return msg;
    }

    /**
     * <p>Register the message. Each message must have a non-null
     * selector at msg.getReplySelector().
     * The same selector may be used for more than one message.
     *
     * @param msg msg.getMessage() and msg.getReplySelector() must be non-null
     */
    public void registerPending(OutNetMessage msg) { registerPending(msg, false); }

    /**
     * <p>Add a message to the pending registry, optionally allowing a null payload.
     *
     * @param msg the message to register; its reply selector must be non-null
     * @param allowEmpty is msg.getMessage() allowed to be null?
     */
    @SuppressWarnings("unchecked")
    private void registerPending(OutNetMessage msg, boolean allowEmpty) {
        if ( (!allowEmpty) && (msg.getMessage() == null) )
                throw new IllegalArgumentException("OutNetMessage doesn't contain an I2NPMessage? Impossible?");
        MessageSelector sel = msg.getReplySelector();
        if (sel == null) throw new IllegalArgumentException("No reply selector? Impossible?");

        if (!_activeMessages.add(msg))
            return; // don't add dups

        synchronized (_selectorToMessage) {
            Object oldMsg = _selectorToMessage.put(sel, msg);
            if (oldMsg != null) {
                List<OutNetMessage> multi = null;
                if (oldMsg instanceof OutNetMessage) {
                    multi = new ArrayList<>(4);
                    multi.add((OutNetMessage)oldMsg);
                    multi.add(msg);
                    _selectorToMessage.put(sel, multi);
                } else if (oldMsg instanceof List) {
                    multi = (List<OutNetMessage>)oldMsg;
                    multi.add(msg);
                    _selectorToMessage.put(sel, multi);
                }
                if (_log.shouldWarn())
                    _log.warn("A single message selector carries multiple messages -> " +
                              "Keeping them all * Messages: " +
                              (multi != null ? multi.size() : 0));
            }
        }
        synchronized (_selectors) { _selectors.add(sel); }

        _cleanupTask.scheduleExpiration(sel);
    }

    /**
     * <p>Removes a message that is no longer waiting for a reply, so a later reply
     * that still arrives is not handed to a cancelled request. A message whose
     * selector still carries other waiters stays registered.
     *
     * @param msg may be be null, if non-null should have a non-null selector
     */
    @SuppressWarnings("unchecked")
    public void unregisterPending(OutNetMessage msg) {
        if (msg == null) return;
        MessageSelector sel = msg.getReplySelector();
        boolean stillActive = false;
        synchronized (_selectorToMessage) {
            Object old = _selectorToMessage.remove(sel);
            if (old instanceof List) {
                    List<OutNetMessage> l = (List<OutNetMessage>)old;
                    l.remove(msg);
                    if (!l.isEmpty()) {
                        _selectorToMessage.put(sel, l);
                        stillActive = true;
                    }
            }
        }
        if (!stillActive)
            synchronized (_selectors) { _selectors.remove(sel); }
        _activeMessages.remove(msg);
    }

    /** <p>Periodically removes entries that were never answered. */
    private class CleanupTask extends SimpleTimer2.TimedEvent {
        /** <p>LOCKING: _selectors. */
        private long _nextExpire;

        /**
         * <p>Registers with the router's SimpleTimer2 and primes the next-expiry cursor.
         */
        public CleanupTask() {
            super(_context.simpleTimer2());
            _nextExpire = -1;
        }

        /**
         * <p>Run the scheduled cleanup of expired selectors.
         */
        @SuppressWarnings("unchecked")
        public void timeReached() {
            long now = _context.clock().now();
            List<MessageSelector> removing = new ArrayList<>(8);
            synchronized (_selectors) {
                for (int i = 0; i < _selectors.size(); i++) {
                    MessageSelector sel = _selectors.get(i);
                    long expiration = sel.getExpiration();
                    if (expiration <= now) {
                        removing.add(sel);
                        _selectors.remove(i);
                        i--;
                    } else if (expiration < _nextExpire || _nextExpire < now) {
                        _nextExpire = expiration;
                    }
                }
            }
            boolean log = _log.shouldDebug();
            if (!removing.isEmpty()) {
                for (MessageSelector sel : removing) {
                    OutNetMessage msg = null;
                    List<OutNetMessage> msgs = null;
                    Object o;
                    synchronized (_selectorToMessage) {
                        o = _selectorToMessage.remove(sel);
                    }
                    if (o instanceof OutNetMessage) {
                        msg = (OutNetMessage)o;
                    } else if (o instanceof List) {
                        msgs = (List<OutNetMessage>)o;
                    }
                    if (msg != null) {
                        _activeMessages.remove(msg);
                        Job fail = msg.getOnFailedReplyJob();
                        if (fail != null)
                            _context.jobQueue().addJob(fail);
                        if (log)
                            _log.debug("Expired: " + sel + " with timeout job " + fail);
                    } else if (msgs != null) {
                        _activeMessages.removeAll(msgs);
                        for (OutNetMessage m : msgs) {
                            Job fail = m.getOnFailedReplyJob();
                            if (fail != null)
                                _context.jobQueue().addJob(fail);
                            if (log)
                                _log.debug("Expired: " + sel + " with timeout job(s) " + fail);
                        }
                    } else {
                        if (log)
                            _log.debug("Expired: " + sel + " with no known messages");
                    }
                }
            }

            if (log) {
                int e = removing.size();
                int r;
                synchronized(_selectors) {
                    r = _selectors.size();
                }
                int a = _activeMessages.size();
                if (r > 0 || e > 0 || a > 0)
                    _log.debug("Expired: " + e + " remaining: " + r + " active: " + a);
            }
            synchronized(_selectors) {
                if (_nextExpire <= now)
                    _nextExpire = now + 10*1000;
                schedule(_nextExpire - now);
            }
        }

        /**
         * <p>Reschedule the cleanup for the given selector's expiration.
         *
         * @param sel the selector whose expiration to schedule
         */
        public void scheduleExpiration(MessageSelector sel) {
            long now = _context.clock().now();
            synchronized(_selectors) {
                if ( (_nextExpire <= now) || (sel.getExpiration() < _nextExpire) ) {
                    _nextExpire = sel.getExpiration();
                    reschedule(_nextExpire - now);
                }
            }
        }
    }
}
