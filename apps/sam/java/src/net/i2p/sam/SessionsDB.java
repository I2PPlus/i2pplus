package net.i2p.sam;
/*
 * free (adj.): unencumbered; not under the control of others
 * Written by human in 2004 and released into the public domain
 * with no warranty of any kind, either expressed or implied.
 * It probably won't  make your computer catch on fire, or eat
 * your children, but it might.  Use at your own risk.
 */

import java.util.HashMap;
import java.util.Iterator;
import java.util.Map;

/**
 * <p>A database of SAM sessions, mapping nicknames to {@link SessionRecord}s.
 * Provides synchronized access for concurrent SAM handlers.
 *
 * @since 0.9.25 moved from {@link SAMv3Handler}
 */
class SessionsDB {

    /**
     * <p>Exception thrown when attempting to create a session with an existing ID.
     * @since 0.9.25
     */
    static class ExistingIdException extends Exception {
        /** <p>Pinned for serialized-form compatibility. */
        private static final long serialVersionUID = 0x1;

        /**
         * <p>Carries no message; put() knows from its own argument which nickname collided.
         */
        ExistingIdException() {}
    }

    /**
     * <p>Exception thrown when attempting to create a session with an existing destination.
     * @since 0.9.25
     */
    static class ExistingDestException extends Exception {
        /** <p>Pinned for serialized-form compatibility. */
        private static final long serialVersionUID = 0x1;

        /**
         * <p>Carries no message; put() knows from its own comparison which destination collided.
         */
        ExistingDestException() {}
    }

    /** <p>Session records by session name. */
    private final HashMap<String, SessionRecord> map;

    /**
     * <p>Create a new empty sessions database.
     */
    public SessionsDB() {
        map = new HashMap<>();
    }

    /**
     * <p>Store a session record. Both the nick and destination must be unique.
     *
     * @param nick the session nickname
     * @param session the SessionRecord to store under nick, whose destination must also be unique
     * @throws ExistingIdException if a session with this nick already exists
     * @throws ExistingDestException if a session with this destination already exists
     */
    public synchronized void put(String nick, SessionRecord session)
        throws ExistingIdException, ExistingDestException
    {
        if ( map.containsKey(nick) ) {
            throw new ExistingIdException();
        }
        for ( SessionRecord r : map.values() ) {
            if (r.getDest().equals(session.getDest())) {
                throw new ExistingDestException();
            }
        }
        map.put(nick, session);
    }

    /**
     * <p>Store a session record, allowing duplicate destinations.
     * Only the nick must be unique.
     *
     * @param nick the session nickname
     * @param session the SessionRecord to store under nick; its destination may repeat
     * @throws ExistingIdException if a session with this nick already exists
     * @since 0.9.25
     */
    public synchronized void putDupDestOK(String nick, SessionRecord session)
        throws ExistingIdException
    {
        if (map.containsKey(nick)) {
            throw new ExistingIdException();
        }
        map.put(nick, session);
    }

    /**
     * <p>Remove a session record by nickname.
     *
     * @param nick the session nickname
     * @return true if removed, false if not found
     */
    synchronized public boolean del( String nick ) {
        return map.remove(nick) != null;
    }

    /**
     * <p>Get a session record by nickname.
     * Updates the last-accessed timestamp.
     *
     * @param nick the session nickname
     * @return the session record, or null if not found
     */
    synchronized public SessionRecord get(String nick) {
        SessionRecord rec = map.get(nick);
        if (rec != null)
            rec.touch();
        return rec;
    }

    /**
     * <p>Check if a session with the given nickname exists.
     *
     * @param nick the session nickname
     * @return true if a session with this nick exists
     */
    synchronized public boolean containsKey( String nick ) {
        return map.containsKey(nick);
    }

    /**
     * <p>Get the number of registered sessions.
     * @return the count of entries currently held in the session map
     * @since 0.9.70+
     */
    public synchronized int size() {
        return map.size();
    }

    /**
     * <p>Return a snapshot of all entries (nick -&gt; SessionRecord).
     * @return a new map holding a copy of every session, keyed by nick
     * @since 0.9.70+
     */
    synchronized public Map<String, SessionRecord> getAllEntries() {
        return new HashMap<>(map);
    }

    /**
     * <p>Remove sessions that have not been accessed for longer than maxAgeMs.
     * This handles zombie sessions left by clients that disconnect without
     * sending SESSION DESTROY.
     *
     * @param maxAgeMs maximum age in milliseconds since last access
     * @return number of sessions removed
     */
    synchronized public int removeStale(long maxAgeMs) {
        long cutoff = System.currentTimeMillis() - maxAgeMs;
        int removed = 0;
        Iterator<SessionRecord> iter = map.values().iterator();
        while (iter.hasNext()) {
            SessionRecord rec = iter.next();
            if (rec.getLastAccessed() < cutoff) {
                SAMv3Handler h = rec.getHandler();
                if (h != null && h.hasActiveStream())
                    continue;
                iter.remove();
                removed++;
            }
        }
        return removed;
    }
}
