/* ConnectionAcceptor - Accepts connections and routes them to sub-acceptors.
   Copyright (C) 2003 Mark J. Wielaard
   This file is part of Snark.
   Licensed under the GPL version 2 or later.
*/

package org.klomp.snark;

import java.io.BufferedInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.ConnectException;
import net.i2p.I2PAppContext;
import net.i2p.I2PException;
import net.i2p.client.streaming.I2PServerSocket;
import net.i2p.client.streaming.I2PSocket;
import net.i2p.client.streaming.RouterRestartException;
import net.i2p.data.DataHelper;
import net.i2p.data.Destination;
import net.i2p.data.Hash;
import net.i2p.util.I2PAppThread;
import net.i2p.util.Log;
import net.i2p.util.ObjectCounter;
import net.i2p.util.SimpleTimer2;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * <p>Accepts incoming I2P connections and routes them to the appropriate PeerAcceptor.
 *
 * <p>This class manages the main I2P server socket that listens for incoming peer connections and
 * routes them to the correct PeerAcceptor based on the torrent's info hash. It handles:
 *
 * <ul>
 *   <li>Listening on the I2P server socket for incoming connections
 *   <li>Basic connection validation and handshake parsing
 *   <li>Routing connections to the appropriate PeerAcceptor
 *   <li>Connection rate limiting and blacklisting of misbehaving peers
 *   <li>Thread management for accepting connections
 *   <li>Cleanup of stale connection data
 * </ul>
 *
 * <p>The acceptor supports multi-torrent operation by working with a PeerCoordinatorSet to
 * determine which torrent a connection belongs to based on the info hash in the BitTorrent
 * handshake.
 *
 * <p>When multi-dest is enabled, each torrent additionally runs a {@code TorrentAcceptLoop} on
 * its own server socket, so that incoming connections are received on the torrent's own
 * destination.
 *
 * <p>Connections that repeatedly fail protocol validation may be temporarily blacklisted to prevent
 * abuse.
 *
 * @since 0.1.0
 */
class ConnectionAcceptor implements Runnable {
    /** <p>Logger for the incoming peer connections. */
    private final Log _log =
            I2PAppContext.getGlobalContext().logManager().getLog(ConnectionAcceptor.class);
    /** <p>The acceptor for the peer handshakes. */
    private final PeerAcceptor peeracceptor;
    /** <p>The thread running the accept loop. */
    private Thread thread;
    /** <p>The plugin's shared utilities. */
    private final I2PSnarkUtil _util;
    /** <p>The torrent destination being advertised. */
    private final TorrentDest _td;
    /** <p>Bad handshakes counted per peer hash. */
    private final ObjectCounter<Hash> _badCounter = new ObjectCounter<>();
    /** <p>Bad handshake reasons, by peer hash. */
    private final Map<Hash, String> _badReasons = new ConcurrentHashMap<>();
    /** <p>Timer cleaning the bad peer records. */
    private final SimpleTimer2.TimedEvent _cleaner;
    /** <p>Accept loops per destination, shared by the torrents pooled on it. */
    private final Map<TorrentDest, TorrentAcceptLoop> _torrentAcceptors = new ConcurrentHashMap<>();
    /** <p>Stops the accept loop. */
    private volatile boolean stop;
    /** <p>Protocol errors within a window before the client is rejected. */
    private static final int MAX_BAD = 3;
    /** <p>Interval between bad peer record cleanups. */
    private static final long BAD_CLEAN_INTERVAL = 15 * (long) 60 * 1000;
    /** <p>Maximum concurrent incoming connections in handshake. */
    private static final int MAX_HANDLERS = 64;
    /** <p>Handshake handlers currently running. */
    private final AtomicInteger activeHandlers = new AtomicInteger();

    /**
     * <p>Multitorrent. Caller MUST call {@link #startAccepting()}.
     *
     * @param util the I2PSnark utility instance supplying the config and
     * storage this acceptor works through
     * @param set the peer coordinator set covering every torrent, handed to the
     * multitorrent PeerAcceptor this constructor creates
     */
    public ConnectionAcceptor(I2PSnarkUtil util, PeerCoordinatorSet set) {
        _util = util;
        _td = null;
        _cleaner = new Cleaner();
        peeracceptor = new PeerAcceptor(set);
    }

    /** <p>May be called even when already running. May be called to start up again after {@link #halt()}. */
    public synchronized void startAccepting() {
        stop = false;
        if (thread == null) {
            thread = new I2PAppThread(this, "SnarkAccp");
            thread.setDaemon(true);
            thread.start();
            _cleaner.reschedule(BAD_CLEAN_INTERVAL, false);
            // logged only when a thread is actually started - the method is called
            // on every torrent add, and the no-op case is the common one
            if (_log.shouldDebug())
                _log.debug("Starting the thread that accepts new torrent connections");
        }
    }

    /**
     * <p>Unused (single torrent). Do NOT call startAccepting().
     *
     * @param util the I2PSnark utility instance supplying the config and
     *             storage this acceptor works through
     * @param peeracceptor the single-torrent acceptor that does the peer
     *                     handshaking, already created by the caller
     */
    public ConnectionAcceptor(I2PSnarkUtil util, PeerAcceptor peeracceptor) {
        this.peeracceptor = peeracceptor;
        _util = util;
        _td = null;
        // Built before the accept thread starts: _cleaner is final, and a
        // this-escape from start() publishes it to the accept loop and to
        // halt() before the assignment below, where halt()'s cancel() reads
        // null.
        _cleaner = new Cleaner();
        thread = new I2PAppThread(this, "SnarkAccp");
        thread.setDaemon(true);
        thread.start();
    }

    /**
     * <p>Single torrent on its own destination. Do NOT call startAccepting().
     *
     * @param util the I2PSnark utility instance supplying the config and
     *             storage this acceptor works through
     * @param peeracceptor the single-torrent acceptor that does the peer
     *                     handshaking, already created by the caller
     * @param td the destination this one torrent is published under, used to
     *           tell whether an incoming connection is meant for it
     * @since 0.9.71+
     */
    public ConnectionAcceptor(I2PSnarkUtil util, PeerAcceptor peeracceptor, TorrentDest td) {
        this.peeracceptor = peeracceptor;
        _util = util;
        _td = td;
        // Built before the accept thread starts, as above - the thread and
        // halt() must not see a final field that is still null.
        _cleaner = new Cleaner();
        thread = new I2PAppThread(this, "SnarkAccp");
        thread.setDaemon(true);
        thread.start();
    }

    /** <p>May be restarted later with startAccepting(). */
    public synchronized void halt() {
        if (stop) return;
        stop = true;
        locked_halt();
        Thread t = thread;
        if (t != null) {
            t.interrupt();
            thread = null;
        }
        for (TorrentAcceptLoop loop : _torrentAcceptors.values()) {
            loop.halt();
        }
        _torrentAcceptors.clear();
    }

    /**
     * <p>Start an accept loop on a torrent's destination, adding the torrent to the
     * destination's loop when one already runs for a pooled destination. Multitorrent only.
     *
     * @param td the torrent's destination
     * @param coordinator the torrent's peer coordinator
     * @since 0.9.71+
     */
    public void addTorrentAcceptor(TorrentDest td, PeerCoordinator coordinator) {
        TorrentAcceptLoop loop = _torrentAcceptors.get(td);
        if (loop == null) {
            PeerCoordinatorSet set = new PeerCoordinatorSet();
            set.add(coordinator);
            TorrentAcceptLoop created = new TorrentAcceptLoop(td, set);
            loop = _torrentAcceptors.putIfAbsent(td, created);
            if (loop == null) {
                loop = created;
                loop.start();
            } else {
                loop.add(coordinator);
            }
        } else {
            loop.add(coordinator);
        }
    }

    /**
     * <p>Remove a torrent from its destination's accept loop, halting the loop when it no
     * longer serves any torrent. Multitorrent only.
     *
     * @param td the torrent's destination, or null if it never got one
     * @param coordinator the torrent's peer coordinator
     * @since 0.9.71+
     */
    public void removeTorrentAcceptor(TorrentDest td, PeerCoordinator coordinator) {
        if (td == null || coordinator == null) {
            return;
        }
        TorrentAcceptLoop loop = _torrentAcceptors.get(td);
        if (loop != null) {
            loop.remove(coordinator);
            if (loop.isEmpty()) {
                _torrentAcceptors.remove(td, loop);
                loop.halt();
            }
        }
    }

    /**
     * <p>Caller must synch.
     *
     * @since 0.9.9
     */
    private void locked_halt() {
        I2PServerSocket ss = getServerSocket();
        if (ss != null) {
            try {
                ss.close();
            } catch (I2PException ioe) { /* ignored */ }
        }
        _badCounter.clear();
        _badReasons.clear();
        _cleaner.cancel();
    }

    /**
     * <p>The server socket for this acceptor's destination.
     *
     * @return the socket, null if there is none
     */
    private I2PServerSocket getServerSocket() {
        if (_td != null) {
            return _td.getServerSocket();
        }
        return _util.getServerSocket();
    }

    /**
     * <p>The destination of this acceptor.
     *
     * @return the destination, null if there is none
     */
    private Destination getMyDestination() {
        if (_td != null) {
            return _td.getMyDestination();
        }
        return _util.getMyDestination();
    }

    /**
     * <p>
     * Effectively unused, would only be called if we changed I2CP host/port, which is hidden in the
     * gui if in router context.
     */
    public synchronized void restart() {
        Thread t = thread;
        if (t != null) {
            t.interrupt();
        } else {
            startAccepting();
        }
    }

    /**
     * <p>Returns the port this acceptor is listening on.
     *
     * @return the port number
     */
    public int getPort() {
        return TrackerClient.PORT;
    }

    @Override
    public void run() {
        try {
            run2();
        } finally {
            synchronized (this) {
                thread = null;
            }
        }
    }

    /** <p>Runs the accept loop until stopped. */
    private void run2() {
        while (!stop) {
            I2PServerSocket serverSocket = getServerSocket();
            while ((serverSocket == null) && (!stop)) {
                if (_td == null && !(_util.isConnecting() || _util.connected())) {
                    stop = true;
                    break;
                }
                try {
                    Thread.sleep((long) 10 * 1000);
                } catch (InterruptedException ie) { /* ignored */ }
                serverSocket = getServerSocket();
            }
            if (stop) {
                break;
            }
            try {
                I2PSocket socket = serverSocket.accept();
                if (socket == null) {
                    continue;
                }
                handleSocket(socket, getMyDestination(), peeracceptor);
            } catch (RouterRestartException rre) {
                I2PAppContext ctx = I2PAppContext.getGlobalContext();
                String msg = "[Snark] Accept loop stopped -> Waiting for the I2P router to restart";
                if (_log.shouldWarn()) {
                    // No trace: the frames are the accept loop's own wait, and the
                    // restart exception says everything else.
                    _log.warn(msg + SnarkLogFormatter.error(rre));
                }
                if (!ctx.isRouterContext()) {
                    System.out.println(" • " + msg);
                }
                try {
                    Thread.sleep(2 * (long) 60 * 1000);
                } catch (InterruptedException ie) { /* ignored */ }
                while (true) {
                    if (_util.connected() || _util.connect()) {
                        break;
                    }
                    try {
                        Thread.sleep((long) 60 * 1000);
                    } catch (InterruptedException ie) {
                        break;
                    }
                }
                msg = "Router restarted";
                if (_log.shouldWarn()) {
                    _log.warn("[Snark] " + msg);
                }
                if (!ctx.isRouterContext()) {
                    System.out.println(" • " + msg);
                }
            } catch (I2PException ioe) {
                int level = stop ? Log.WARN : Log.ERROR;
                if (_log.shouldLog(level)) {
                    _log.log(level, "Accept loop failed -> Halting the acceptor", ioe);
                }
                synchronized (this) {
                    if (!stop) {
                        locked_halt();
                        thread = null;
                        stop = true;
                    }
                }
            } catch (ConnectException ioe) {
                /*
                 * This is presumed to be due to socket closing by I2PSnarkUtil.disconnect(),
                 * which does not currently call our halt(), although it should
                 */
                if (_log.shouldWarn()) {
                    // expected when the session is torn down, so the reason is enough
                    _log.warn("Accept loop failed -> Halting the acceptor"
                              + SnarkLogFormatter.onOwnLine(SnarkLogFormatter.error(ioe)));
                }
                synchronized (this) {
                    if (!stop) {
                        locked_halt();
                        thread = null;
                        stop = true;
                    }
                }
            } catch (IOException ioe) {
                int level = stop ? Log.WARN : Log.ERROR;
                if (_log.shouldLog(level)) {
                    _log.log(level, "Accept loop failed -> Halting the acceptor", ioe);
                }
                synchronized (this) {
                    if (!stop) {
                        locked_halt();
                        thread = null;
                        stop = true;
                    }
                }
            }
            // catch oom?
        }
        if (_log.shouldInfo())
            _log.info("[Snark] ConnectionAcceptor closed");
    }

    /**
     * <p>The row for a client connection the acceptor refuses - the client, the refusal,
     * and the failures or the ban behind it.
     * <p>The client is named on the first line. The row used to read "Rejecting a client
     * connection -&gt; Too many failures from this client" with the hash on a second line
     * under a {@code Client:} label, so the head named nobody and the reader had to reach
     * line two to find out whose connection had just been dropped - 40 rows in one
     * 78-minute window were that shape.
     * <p>The failure count rides only the refusals it explains. The gate is the cap
     * <em>or</em> a ban, and a banlisted client with nothing counted against it was told it
     * had "Too many failures" and then shown "Failures: 0/3", the row contradicting itself
     * two segments later.
     *
     * @param client the client's destination, named in the bracketed eight-character base32
     *               form the console linkifier parses
     * @param bad how many failures are counted against that client
     * @param reason what the client did to earn the failures, null when nothing was recorded
     * @return the row, laid out by the shared packer so no emitted line runs past the log page
     * @since 0.9.72+
     */
    static String rejectClientRow(Hash client, int bad, String reason) {
        // The caller has already tripped the acceptor's gate, so below the cap the only
        // cause the acceptor knows of is the banlist.
        boolean atCap = bad >= MAX_BAD;
        String head = "[Snark] Rejecting a client connection from [" +
                      client.toShortBase32() + "] -> " +
                      (atCap ? "Too many failures" : "Banlisted");
        // The count is the evidence for a cap refusal and the size of a banlisted client's
        // record; with nothing counted it says nothing at all.
        String failures = bad > 0 ? "Failures: " + bad + '/' + MAX_BAD : null;
        // The reason says what the client did, not why we refused it. With nothing
        // recorded there is nothing left to say beside a head that already names the ban.
        return Log.packRow(head, failures, reason != null ? "Reason: " + reason : null);
    }

    /**
     * <p>Validate an accepted socket and dispatch it to a handler thread.
     *
     * @param socket the accepted socket
     * @param myDest the destination of this acceptor, to drop connections from ourselves
     * @param pa the peer acceptor to route the connection to
     */
    private void handleSocket(I2PSocket socket, Destination myDest, PeerAcceptor pa) {
        if (socket.getPeerDestination().equals(myDest)) {
            _log.error("[Snark] Dropping incoming connection from our own router");
            try {
                socket.reset();
            } catch (IOException ioe) { /* ignored */ }
            return;
        }
        Hash h = socket.getPeerDestination().calculateHash();
        if (socket.getLocalPort() == 80) {
            _badCounter.increment(h);
            _badReasons.put(h, "Incoming HTTP connection");
            if (_log.shouldWarn()) {
                _log.warn("[Snark] Dropping incoming HTTP connection from client ["
                          + h.toShortBase32() + "]");
            }
            try {
                socket.reset();
            } catch (IOException ioe) { /* ignored */ }
            return;
        }
        int bad = _badCounter.count(h);
        if (bad >= MAX_BAD || _util.isBanned(h)) {
            // Throttled: a client that keeps retrying a failed download lands
            // here on every attempt. The client hash is in the message, the key
            // is fixed, and the suppressor has to see every occurrence.
            // Throttled: a client that keeps retrying a failed download lands
            // here on every attempt. The client hash is in the message, the key
            // is fixed, and the suppressor has to see every occurrence.
            _log.warnThrottled("snark-reject-client",
                               rejectClientRow(h, bad, _badReasons.get(h)));
            try {
                socket.reset();
            } catch (IOException ioe) { /* ignored */ }
            return;
        }
        // CAS reserve: a plain check-then-increment let the cap overshoot,
        // and if t.start() throws the increment must not leak a slot
        while (true) {
            int cur = activeHandlers.get();
            if (cur >= MAX_HANDLERS) {
                if (_log.shouldWarn()) {
                    _log.warn("[Snark] Too many incoming connections in handshake (" + cur
                              + "), dropping connection from [" + h.toShortBase32() + "]");
                }
                try {
                    socket.close();
                } catch (IOException ioe) { /* ignored */ }
                return;
            }
            if (activeHandlers.compareAndSet(cur, cur + 1)) {
                break;
            }
        }
        try {
            Thread t = new I2PAppThread(new Handler(socket, pa), "SnarkInc");
            t.start();
        } catch (RuntimeException re) {
            // thread creation failed (e.g. OOM) - give the slot back and drop
            // this connection; rethrowing would end the whole accept loop.
            // No trace: the frames are this method's own thread start.
            activeHandlers.decrementAndGet();
            if (_log.shouldWarn()) {
                _log.warn("[Snark] Starting a handler thread failed -> Dropping the connection" +
                          SnarkLogFormatter.error(re));
            }
            try {
                socket.close();
            } catch (IOException ioe) { /* ignored */ }
        }
    }

    /**
     * <p>Accept loop for a destination, serving every torrent pooled on it, routed by the info
     * hash in the handshake. Multitorrent only.
     *
     * @since 0.9.71+
     */
    private class TorrentAcceptLoop implements Runnable {
        /** <p>The torrent destination being served. */
        private final TorrentDest _td;
        /** <p>The acceptor for the peer handshakes. */
        private final PeerAcceptor _pa;
        /** <p>The coordinators to hand accepted peers to. */
        private final PeerCoordinatorSet _set;
        /** <p>True once the loop should stop. */
        private volatile boolean _stop;
        /** <p>The thread running this loop. */
        private Thread _thread;

        /**
         * <p>Prepares to accept connections for one torrent.
         *
         * @param td the torrent destination to advertise
         * @param set the coordinators to hand accepted peers to
         */
        public TorrentAcceptLoop(TorrentDest td, PeerCoordinatorSet set) {
            _td = td;
            _set = set;
            _pa = new PeerAcceptor(set);
        }

        /**
         * <p>Queue a peer's accept request.
         *
         * @param coordinator the torrent to add to this loop's routing set
         */
        public void add(PeerCoordinator coordinator) {
            _set.add(coordinator);
        }

        /**
         * <p>Remove a torrent's coordinator from this loop's routing set.
         *
         * @param coordinator the torrent coordinator to drop from the routing set
         */
        public void remove(PeerCoordinator coordinator) {
            _set.remove(coordinator);
        }

        /**
         * <p>Whether no torrents are routed through this loop.
         *
         * @return true when no torrents are routed through this loop
         */
        public boolean isEmpty() {
            return !_set.iterator().hasNext();
        }

        /** <p>Starts the accept loop if it is not running. */
        public synchronized void start() {
            if (_thread != null) {
                return;
            }
            _stop = false;
            _thread = new I2PAppThread(this, "SnarkA" + _td.getKey().substring(0, 4));
            _thread.setDaemon(true);
            _thread.start();
        }

        /** <p>Stops the accept loop and releases the destination. */
        public synchronized void halt() {
            if (_stop) {
                return;
            }
            _stop = true;
            I2PServerSocket ss = _td.getServerSocket();
            if (ss != null) {
                try {
                    ss.close();
                } catch (I2PException ioe) { /* ignored */ }
            }
            Thread t = _thread;
            if (t != null) {
                t.interrupt();
            }
        }

        @Override
        public void run() {
            try {
                runLoop();
            } finally {
                synchronized (this) {
                    _thread = null;
                }
            }
        }

        /** <p>Runs the accept loop until stopped. */
        private void runLoop() {
            while (!_stop) {
                I2PServerSocket ss = _td.getServerSocket();
                if (ss == null) {
                    sleep(10 * (long) 1000);
                    continue;
                }
                Destination myDest = _td.getMyDestination();
                if (myDest == null) {
                    sleep(10 * (long) 1000);
                    continue;
                }
                try {
                    I2PSocket socket = ss.accept();
                    if (socket != null) {
                        handleSocket(socket, myDest, _pa);
                    }
                } catch (RouterRestartException rre) {
                    // the session may reconnect; wait and retry
                    sleep(2 * (long) 60 * 1000);
                } catch (ConnectException ce) {
                    // presumed due to the socket closing on halt() or session teardown
                    sleep(10 * (long) 1000);
                } catch (I2PException ioe) {
                    if (_log.shouldWarn()) {
                        _log.warn("Accept failed -> Retrying the accept loop"
                                  + SnarkLogFormatter.onOwnLine(SnarkLogFormatter.error(ioe)));
                    }
                    sleep(10 * (long) 1000);
                } catch (IOException ioe) {
                    if (_log.shouldWarn()) {
                        _log.warn("Accept failed -> Retrying the accept loop"
                                  + SnarkLogFormatter.onOwnLine(SnarkLogFormatter.error(ioe)));
                    }
                    sleep(10 * (long) 1000);
                }
            }
        }

        /**
         * <p>Sleeps, returning early if interrupted.
         *
         * @param ms how long to sleep
         */
        private void sleep(long ms) {
            try {
                Thread.sleep(ms);
            } catch (InterruptedException ie) {
                _stop = true;
                Thread.currentThread().interrupt();
            }
        }
    }

    /** <p>Handles one incoming peer handshake. */
    private class Handler implements Runnable {
        /** <p>The socket the peer connected on. */
        private final I2PSocket _socket;
        /** <p>The acceptor for the peer handshake. */
        private final PeerAcceptor _pa;

        /**
         * <p>Builds the handler for one incoming peer.
         *
         * @param socket the socket the peer connected on
         * @param pa the acceptor for the peer handshake
         */
        public Handler(I2PSocket socket, PeerAcceptor pa) {
            _socket = socket;
            _pa = pa;
        }

        @Override
        public void run() {
            try {
                // The streams are owned by the Peer/socket once connection() hands them
                // over, so they must NOT be closed here; try-with-resources would kill
                // every inbound peer connection right after the handshake.
                InputStream in = _socket.getInputStream();
                OutputStream out = _socket.getOutputStream();
                // this is for the readahead in PeerAcceptor.connection()
                in = new BufferedInputStream(in);
                Hash h = _socket.getPeerDestination().calculateHash();
                if (_log.shouldDebug()) {
                    _log.debug("Handling an incoming connection -> Peer: "
                               + SnarkLogFormatter.dest(h));
                }
                _pa.connection(_socket, in, out);
                // A successful inbound handshake carries the peer's own destination, and it
                // arrives whether or not we dialled it. Feeding it into the destination cache
                // makes the peer dialable without a lookup the next time we want it - the
                // outbound half of a connection we did not open. Nothing else in snark learns
                // a destination from an inbound connect.
                _util.noteDest(h, _socket.getPeerDestination());
                // A successful handshake shows the client is healthy; drop
                // any protocol-error count so only serial failures blacklist
                _badCounter.clear(h);
                _badReasons.remove(h);
            } catch (PeerAcceptor.ProtocolException ihe) {
                Hash h = _socket.getPeerDestination().calculateHash();
                _badCounter.increment(h);
                _badReasons.put(h, "Protocol error (" + ihe.getMessage() + ")");
                if (_log.shouldInfo()) {
                    // the message names the fault; the trace is the same three
                    // frames for every bad handshake
                    _log.info("Protocol error from a peer -> Closing the connection"
                              + "\n* Peer: " + SnarkLogFormatter.dest(h)
                              + " * Reason: " + Log.capitalized(DataHelper.messageOf(ihe)));
                }
                try {
                    _socket.reset();
                } catch (IOException ignored) { /* ignored */ }
            } catch (IOException ioe) {
                Hash h = _socket.getPeerDestination().calculateHash();
                if (_log.shouldDebug()) {
                    _log.debug("Closing an incoming connection -> Peer: "
                               + SnarkLogFormatter.dest(h)
                               + SnarkLogFormatter.onOwnLine(SnarkLogFormatter.error(ioe)));
                }
                try {
                    _socket.reset();
                } catch (IOException ignored) { /* ignored */ }
            } finally {
                activeHandlers.decrementAndGet();
            }
        }
    }

    /**
     * <p>Is the given hash banned?
     *
     * @param h destination hash being tested
     * @return true if banned
     * @since 0.9.71
     */
    public boolean isBanned(Hash h) {
        return _badCounter.count(h) >= MAX_BAD || _util.isBanned(h);
    }

    /**
     * <p>Ban the given hash.
     *
     * @param h destination hash to count as bad
     * @since 0.9.71
     */
    public void ban(Hash h) {
        _badCounter.increment(h);
    }

    /**
     * <p>Periodically cleans up stale acceptors.
     *
     * @since 0.9.1
     */
    private class Cleaner extends SimpleTimer2.TimedEvent {

        /** <p>Builds the bad peer record cleaner. */
        public Cleaner() {
            super(_util.getContext().simpleTimer2());
        }

        public void timeReached() {
            if (stop) {
                return;
            }
            _badCounter.clear();
            // the reasons map is keyed by the same peer hashes; clearing
            // only the counter left _badReasons growing for the uptime
            _badReasons.clear();
            schedule(BAD_CLEAN_INTERVAL);
        }
    }
}
