/* PeerConnectionOut - Keeps a queue of outgoing messages and delivers them.
   Copyright (C) 2003 Mark J. Wielaard
   This file is part of Snark.
   Licensed under the GPL version 2 or later.
*/

package org.klomp.snark;

import java.io.DataOutputStream;
import java.io.IOException;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.Iterator;
import java.util.List;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.SynchronousQueue;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import net.i2p.I2PAppContext;
import net.i2p.data.ByteArray;
import net.i2p.util.I2PAppThread;
import net.i2p.util.Log;
import net.i2p.util.ThreadNames;

/**
 * <p>Manages outgoing BitTorrent protocol messages to a peer.<br>
 * This class maintains a queue of outgoing messages and handles bandwidth limiting, message
 * prioritization, and reliable delivery to the peer.
 * @since 0.1
 */
class PeerConnectionOut implements Runnable {
    /** <p>Logger for the outbound peer connection. */
    private final Log _log =
            I2PAppContext.getGlobalContext().logManager().getLog(PeerConnectionOut.class);
    /** <p>The peer this connection serves. */
    private final Peer peer;
    /** <p>Stream the messages are written to. */
    private final DataOutputStream dout;
    /** <p>The thread draining the send queue. Volatile: close() reads it from another thread. */
    private volatile Thread thread;
    /** <p>True once the connection should close. Volatile: set by close(), polled by run(). */
    private volatile boolean quit;
    /**
     * <p>Capacity of the send queue, bounded so a slow network cannot grow the memory holding
     * unsent messages without limit. Package-private for the tests.
     */
    static final int MAX_QUEUE_SIZE = 1000;
    /** <p>Max consecutive PIECE messages the priority scan walks before giving up. */
    private static final int MAX_PRIORITY_SCAN = 16;
    /** <p>The messages waiting to be written. */
    private final BlockingQueue<Message> sendQueue = new LinkedBlockingQueue<>(MAX_QUEUE_SIZE);

    /**
     * <p>Global ceiling on the piece-prefetch thread pool, shared by every torrent and every
     * uploading peer. It is the number of piece loads that can run off the sender threads at
     * once; a load that cannot get a thread falls back to running inline on the sender
     * thread, which is what the pool exists to avoid, so this is the aggregate upload limit
     * when several peers are being served at once. Raised from 4 to 6 and then to 12 so a
     * router seeding to a dozen peers keeps all of them reading instead of queueing.
     */
    private static final int DEFAULT_MAX_PREFETCH_THREADS = 12;

    /**
     * <p>Max uncompleted prefetches for one uploading peer. Six matches the six concurrent
     * blocks i2pd keeps in its per-peer send buffer (its MAX_NUM_PIECES); eight covers the
     * request pipelines the larger clients keep open, so a fast peer's later blocks are
     * already read by the time the sender thread reaches them. It bounds pinned buffers to
     * the depth times the block size: 128 KiB per peer at the 16 KiB default, 1 MiB at the
     * 128 KiB maximum.
     */
    private static final int DEFAULT_MAX_PREFETCH_INFLIGHT = 8;

    /** <p>Ceiling on the per-connection depth, so a bad config cannot pin unbounded buffers. */
    private static final int MAX_PREFETCH_INFLIGHT_CAP = 32;

    /** <p>Ceiling on the global pool, so a bad config cannot spawn unbounded concurrent disk reads. */
    private static final int MAX_PREFETCH_THREADS_CAP = 16;

    /** <p>Idle prefetch threads exit after this long. */
    private static final long PREFETCH_THREAD_IDLE_MS = 60 * 1000;

    /**
     * <p>Max uncompleted prefetches per connection; bounds pinned buffers to the depth
     * times the request part size - {@link PeerState#PARTSIZE} at 16 KB by default,
     * up to {@link PeerState#MAX_PARTSIZE} of 128 KB when configured larger.
     */
    static volatile int MAX_PREFETCH_INFLIGHT = DEFAULT_MAX_PREFETCH_INFLIGHT;

    /** <p>Current global prefetch pool ceiling, changed only through {@link #setPrefetchParams}. */
    static volatile int MAX_PREFETCH_THREADS = DEFAULT_MAX_PREFETCH_THREADS;
    /** <p>Loads slower than this are logged; sustained counts confirm cold-read stalls. */
    private static final long SLOW_LOAD_WARN_MS = 1000;
    /** <p>Sequence number of the prefetch threads. */
    private static final AtomicInteger _prefetchThreadId = new AtomicInteger();
    /** <p>Pool running the piece prefetches. */
    private static final ThreadPoolExecutor _prefetchExec =
            new ThreadPoolExecutor(
                    0,
                    MAX_PREFETCH_THREADS,
                    PREFETCH_THREAD_IDLE_MS,
                    TimeUnit.MILLISECONDS,
                    new SynchronousQueue<>(),
                    r -> {
                        Thread t =
                                new I2PAppThread(
                                        r, "SnarkPrf" + ThreadNames.seq(_prefetchThreadId.incrementAndGet()));
                        t.setDaemon(true);
                        return t;
                    },
                    new ThreadPoolExecutor.AbortPolicy());

    static {
        _prefetchExec.allowCoreThreadTimeOut(true);
    }

    /**
     * <p>Apply the configurable prefetch depth and pool ceiling, clamped to safe bounds.
     * Call once at startup, before any connection has queued a piece. The pool keeps
     * a core size of zero and idle threads time out, so lowering the ceiling only
     * stops new bursts from spawning threads; raising it takes effect immediately.
     *
     * <p>The two bounds are independent on purpose: the depth caps pinned buffers per
     * peer, the ceiling caps concurrent disk reads across the whole router. A depth
     * above the ceiling is not wasted - the excess loads fall back to the inline path
     * on the sender thread - but it does not help either, so keep them together.
     *
     * @param inflight max uncompleted prefetches per connection, clamped to [1, 32]
     * @param threads global prefetch pool ceiling, clamped to [1, 16]
     * @since 0.9.72+
     */
    static void setPrefetchParams(int inflight, int threads) {
        MAX_PREFETCH_INFLIGHT = Math.max(1, Math.min(inflight, MAX_PREFETCH_INFLIGHT_CAP));
        int pool = Math.max(1, Math.min(threads, MAX_PREFETCH_THREADS_CAP));
        MAX_PREFETCH_THREADS = pool;
        _prefetchExec.setMaximumPoolSize(pool);
    }

    /**
     * <p>Current ceiling of the shared prefetch pool, for tests and the status page.
     *
     * @return the pool's maximum thread count
     * @since 0.9.72+
     */
    static int prefetchPoolSize() {
        return _prefetchExec.getMaximumPoolSize();
    }

    /** <p>Prefetches measured, cheap instrumentation for the cold read stall share. */
    private static final AtomicLong _loadCount = new AtomicLong();
    /** <p>Total prefetch time measured, in ms. */
    private static final AtomicLong _loadTotalMs = new AtomicLong();
    /** <p>Slowest prefetch measured, in ms. */
    private static volatile long _maxLoadMs;

    /**
     * <p>
     * Record a deferred-load duration. Called from both the prefetch task and the inline fallback
     * in {@link Message#sendMessage(DataOutputStream)}.
     *
     * @param ms load duration in milliseconds
     * @since 0.9.71+
     */
    static void recordLoad(long ms) {
        if (ms <= 0) return;
        _loadCount.incrementAndGet();
        _loadTotalMs.addAndGet(ms);
        if (ms > _maxLoadMs) _maxLoadMs = ms;
        if (ms >= SLOW_LOAD_WARN_MS) {
            Log log = I2PAppContext.getGlobalContext().logManager().getLog(PeerConnectionOut.class);
            log.logAlways(
                    Log.WARN,
                    "Reading a piece for the send was slow -> Load time: "
                            + ms
                            + "ms"
                            + "\n* Loads: "
                            + _loadCount.get()
                            + " * Total load time: "
                            + _loadTotalMs.get()
                            + "ms"
                            + " * Slowest load: "
                            + _maxLoadMs
                            + "ms");
        }
    }

    /** <p>Sequence number of the created connections. */
    private static final AtomicLong __id = new AtomicLong();
    /** <p>This connection's position in that sequence. */
    private final long _id;
    /** <p>Time of the last message sent. Volatile - read by the peer checker task. */
    volatile long lastSent;
    /** <p>Uncompleted prefetch tasks for this connection; bounds memory to depth x block size. */
    private final AtomicInteger _prefetchInFlight = new AtomicInteger();

    /**
     * <p>Creates a new outgoing connection handler.
     *
     * @param peer the remote peer this connection sends to, whose state and
     *             preferences drive the message queue
     * @param dout the output stream to send messages on
     */
    public PeerConnectionOut(Peer peer, DataOutputStream dout) {
        this.peer = peer;
        this.dout = dout;
        _id = __id.incrementAndGet();
        lastSent = System.currentTimeMillis();
    }

    /**
     * <p>Start the sender thread.
     */
    public void startup() {
        thread = new I2PAppThread(this, "SnarkSnd" + ThreadNames.seq(_id));
        thread.start();
    }

    /**
     * <p>Whether a PIECE message is still queued, i.e. we are actively uploading to the peer.
     *
     * @return true if any PIECE message is pending
     * @since 0.9.71+
     */
    boolean hasPendingPiece() {
        for (Message m : sendQueue) {
            if (m.type == Message.PIECE) {
                return true;
            }
        }
        return false;
    }

    /**
     * <p>The first queued PIECE message in send order.
     *
     * @return the oldest pending PIECE message, or null if none queued
     * @since 0.9.71+
     */
    Message headPiece() {
        synchronized (sendQueue) {
            for (Message m : sendQueue) {
                if (m.type == Message.PIECE) return m;
            }
        }
        return null;
    }

    /**
     * <p>Current number of uncompleted prefetch loads for this connection.
     *
     * @return in-flight prefetch count, capped by MAX_PREFETCH_INFLIGHT
     * @since 0.9.71+
     */
    int prefetchInFlight() {
        return _prefetchInFlight.get();
    }

    /**
     * <p>Pull messages from the send queue and deliver to the peer.
     */
    @Override
    public void run() {
        try {
            boolean shouldThrottleRequests = false;
            while (!quit && peer.isConnected()) {
                Message m = null;
                PeerState state = null;
                boolean shouldFlush;
                synchronized (sendQueue) {
                    shouldFlush = !quit && peer.isConnected() && sendQueue.isEmpty();
                }

                // Make sure everything will reach the other side.
                // flush while not holding lock, could take a long time
                if (shouldFlush) {
                    dout.flush();
                }

                // REJECTs generated while pruning the queue under the monitor;
                // written after the lock is released so a slow peer's write
                // window cannot stall addMessage callers
                List<Message> deferredRejects = null;
                synchronized (sendQueue) {
                    while (!quit
                            && peer.isConnected()
                            && (shouldThrottleRequests || sendQueue.isEmpty())) {
                        try {
                            sendQueue.wait(shouldThrottleRequests ? 5000 : 60 * 1000);
                        } // Wait till more data arrives.
                        catch (InterruptedException ie) { /* ignored */ } // ignored
                        shouldThrottleRequests = false;
                    }

                    state = peer.state;
                    if (!quit && state != null && peer.isConnected()) {
                        // Piece messages are big. So if there are other (control) messages make
                        // sure they are sent first.
                        // Also remove request messages from the queue if we are currently being
                        // choked to prevent them from
                        // being sent even if we get unchoked a little later (since we will resend
                        // them anyway in that case).
                        // And remove piece messages if we are choking.
                        // Bound the scan so a long run of piece messages
                        // doesn't cost O(n) per message sent
                        int skipped = 0;
                        Iterator<Message> it = sendQueue.iterator();
                        while (m == null && it.hasNext() && skipped < MAX_PRIORITY_SCAN) {
                            Message nm = it.next();
                            if (nm.type == Message.PIECE) {
                                // BEP 6: keep serving allowed fast pieces when we choke
                                if (state.choking && !state.isAllowedFast(nm.piece)) {
                                    it.remove();
                                    nm.discard();
                                    if (peer.supportsFast()) {
                                        Message r =
                                                new Message(
                                                        Message.REJECT,
                                                        nm.piece,
                                                        nm.begin,
                                                        nm.length);
                                        if (_log.shouldDebug()) {
                                            _log.debug("Sending " + r.typeName() + " to "
                                                       + SnarkLogFormatter.peer(peer)
                                                       + r.logArgs());
                                        }
                                        // defer the write: sendMessage blocks, and we
                                        // are holding the sendQueue monitor
                                        if (deferredRejects == null) {
                                            deferredRejects = new ArrayList<>(4);
                                        }
                                        deferredRejects.add(r);
                                    }
                                }
                                nm = null;
                                skipped++;
                            } else if (nm.type == Message.REQUEST) {
                                if (state.choked) {
                                    it.remove();
                                    nm = null;
                                } else if (shouldThrottleRequests) {
                                    // previous request in queue throttled, skip this one too
                                    if (_log.shouldDebug())
                                        _log.debug("Extra request throttled for "
                                                   + SnarkLogFormatter.peer(peer)
                                                   + nm.logArgs());
                                    nm = null;
                                } else if (!peer.shouldRequest(nm.length)) {
                                    // request throttle, skip this and all others in this loop
                                    if (_log.shouldDebug())
                                        _log.debug("Request throttled for "
                                                   + SnarkLogFormatter.peer(peer)
                                                   + nm.logArgs());
                                    shouldThrottleRequests = true;
                                    nm = null;
                                }
                            }
                            if (nm != null) {
                                m = nm;
                                it.remove();
                            }
                        }

                        if (m == null) {
                            m = sendQueue.peek();
                            if (m != null && m.type == Message.PIECE) {
                                // bandwidth limiting
                                // Pieces are the last thing in the queue to be sent so we can
                                // simply wait right here and then loop
                                if (!peer.shouldSend(Math.min(m.length, PeerState.PARTSIZE))) {
                                    if (_log.shouldDebug())
                                        _log.debug("Piece throttled for "
                                                   + SnarkLogFormatter.peer(peer)
                                                   + m.logArgs());
                                    try {
                                        sendQueue.wait(5000);
                                    } catch (InterruptedException ie) { /* ignored */ }
                                    continue;
                                }
                            } else if (m != null && m.type == Message.REQUEST && shouldThrottleRequests) {
                                continue;
                            }
                            m = sendQueue.poll();
                        }
                    }
                }

                // write the deferred REJECTs with the monitor released
                if (deferredRejects != null) {
                    for (Message r : deferredRejects) {
                        try {
                            r.sendMessage(dout);
                        } catch (IOException ioe) { /* peer going away */ }
                    }
                }

                if (m != null) {
                    if (_log.shouldDebug() && m.type != Message.HAVE) {
                        // HAVE is skipped - havePiece() logs it where it is made,
                        // and says what it cancels as well, so this line duplicated
                        // that one for every peer on every finished piece (26,644
                        // pairs in a two-hour window)
                        _log.debug("Sending " + m.typeName() + " to "
                                   + SnarkLogFormatter.peer(peer) + m.logArgs());
                    }

                    lastSent = System.currentTimeMillis();

                    if (m.type == Message.CHOKE) {
                        writeRejects(removeMessage(Message.PIECE));
                    }

                    int remainder = 0;
                    if (m.type == Message.PIECE && m.len > PeerState.PARTSIZE) {
                        remainder = m.len - PeerState.PARTSIZE;
                    }

                    if (m.sendMessage(dout) && remainder > 0) {
                        peer.uploaded(remainder);
                    }
                }
            }
        } catch (IOException ioe) {
            // Ignore, probably other side closed connection.
            if (_log.shouldInfo()) {
                String msg = ioe.getMessage();
                _log.info("Send failed for " + SnarkLogFormatter.peer(peer) + " -> "
                          + (msg != null ? msg : "No message from the socket"));
            }
        } catch (OutOfMemoryError oome) {
            _log.error("Send failed for " + SnarkLogFormatter.peer(peer), oome);
            throw oome;
        } catch (Throwable t) {
            _log.error("Send failed for " + SnarkLogFormatter.peer(peer), t);
        } finally {
            quit = true;
            peer.disconnect();
        }
    }

    /**
     * <p>Disconnect and close the output stream.
     */
    public void disconnect() {
        synchronized (sendQueue) {
            quit = true;
            if (thread != null) {
                thread.interrupt();
            }
            // release any prefetched piece buffers before dropping the queue
            for (Iterator<Message> it = sendQueue.iterator(); it.hasNext(); ) {
                Message m = it.next();
                if (m.type == Message.PIECE) {
                    m.discard();
                }
            }
            sendQueue.clear();
            sendQueue.notifyAll();
        }

        if (dout != null) {
            try {
                dout.close();
            } catch (IOException ioe) { /* ignored */ }
        }
    }

    /**
     * <p>
     * Adds a message to the sendQueue and notifies the method waiting on the sendQueue to change.
     * Control messages are never silently dropped: if the queue is full, a queued piece message is
     * dropped to make room for it. Piece messages are dropped instead, the requester will retry.
     *
     * @param m the message to queue for sending to the peer
     */
    private void addMessage(Message m) {
        writeRejects(queueMessage(m));
    }

    /**
     * <p>Queues one message under the send-queue monitor and returns the REJECTs that making room
     * for it produced, without writing them. See {@link #addMessage(Message)} for the policy;
     * this is that policy with the socket writes taken out of it, for callers that already hold
     * the monitor and must not write under it.
     *
     * @param m the message to queue for sending to the peer
     * @return the REJECT messages for the caller to write once it leaves the monitor, or null
     *         if none were produced
     * @since 0.9.72+
     */
    private List<Message> queueMessage(Message m) {
        List<Message> rejects = null;
        synchronized (sendQueue) {
            if (!sendQueue.offer(m)) {
                if (m.type != Message.PIECE) {
                    rejects = removeMessage(Message.PIECE);
                    if (rejects != null) {
                        sendQueue.offer(m);
                    } else {
                        if (_log.shouldWarn()) {
                            _log.warn("Send queue full, dropped for "
                                      + SnarkLogFormatter.peer(peer) + m.logArgs());
                        }
                    }
                } else {
                    if (_log.shouldWarn()) {
                        _log.warn("Send queue full, dropped for "
                                  + SnarkLogFormatter.peer(peer) + m.logArgs());
                    }
                }
            }
            sendQueue.notifyAll();
        }
        // Returned, not written: making room for a control message rejects the pieces it
        // displaced, and that write can park for as long as the peer's receive window stays
        // shut. Every other thread touching this peer - the reader queueing a cancel, the
        // checker flipping our choke state, the sender thread itself - waits on that monitor,
        // so the caller writes these once it has left it.
        return rejects;
    }

    /** <p>Remove messages not sent in 3m. */
    private static final int SEND_TIMEOUT = 3 * 60 * 1000;

    /**
     * <p>Removes every queued message of one type and returns the REJECTs those pieces owe the
     * peer, without writing them.
     *
     * <p>The caller writes what comes back, and writes it after leaving the send-queue monitor.
     * A socket write here would hold that monitor for as long as the peer's window stays shut,
     * which is unbounded while no write timeout is set, and the threads that need the monitor
     * are the ones that would open it again.
     *
     * @param type the Message type to remove.
     * @return the REJECT messages for the caller to write, empty if none are owed; null when
     *         nothing of that type was in the queue
     */
    private List<Message> removeMessage(int type) {
        boolean removed = false;
        List<Message> rejects = null;
        synchronized (sendQueue) {
            Iterator<Message> it = sendQueue.iterator();
            while (it.hasNext()) {
                Message m = it.next();
                if (m.type == type) {
                    it.remove();
                    if (type == Message.PIECE) m.discard();
                    removed = true;
                    if (type == Message.PIECE && peer.supportsFast()) {
                        Message r = new Message(Message.REJECT, m.piece, m.begin, m.length);
                        if (_log.shouldDebug())
                            _log.debug("Sending " + r.typeName() + " to "
                                       + SnarkLogFormatter.peer(peer) + r.logArgs());
                        // the caller writes these, outside the monitor
                        if (rejects == null) {
                            rejects = new ArrayList<>(4);
                        }
                        rejects.add(r);
                    }
                }
            }
            sendQueue.notifyAll();
        }
        if (!removed) {
            return null;
        }
        return rejects != null ? rejects : Collections.emptyList();
    }

    /**
     * <p>Writes the REJECTs a purge produced to the socket, on the calling thread, once that
     * caller is outside the send-queue monitor. A failure here is not reported: the sender
     * thread sees the same broken stream and logs the connection closing.
     *
     * @param rejects the messages to write, or null when there are none
     * @since 0.9.72+
     */
    private void writeRejects(List<Message> rejects) {
        if (rejects == null) return;
        for (Message r : rejects) {
            try {
                r.sendMessage(dout);
            } catch (IOException ioe) { /* ignored */ }
        }
    }

    /**
     * <p>Queue a keepalive message if the queue is empty.
     */
    void sendAlive() {
        synchronized (sendQueue) {
            if (sendQueue.isEmpty()) {
                Message m = new Message(Message.KEEP_ALIVE);
                sendQueue.offer(m);
            }
            sendQueue.notifyAll();
        }
    }

    /**
     * <p>Queue a choke or unchoke message, cancelling any pending inverse.
     *
     * @param choke true to choke, false to unchoke
     */
    void sendChoke(boolean choke) {
        // We cancel the (un)choke but keep PIECE messages.
        // PIECE messages are purged if a choke is actually send.
        int inverseType = choke ? Message.UNCHOKE : Message.CHOKE;
        List<Message> displaced;
        synchronized (sendQueue) {
            if (removeMessage(inverseType) == null) {
                displaced = queueMessage(new Message(choke ? Message.CHOKE : Message.UNCHOKE));
            } else {
                displaced = null;
            }
        }
        // Cancelling a queued (un)choke never owes a reject, only a piece purge does, but a
        // full queue while queueing this one purges pieces and those do.
        writeRejects(displaced);
    }

    /**
     * <p>Queue an interested or not-interested message, cancelling any pending inverse.
     *
     * @param interest true for interested, false for not-interested
     */
    void sendInterest(boolean interest) {
        int inverseType = interest ? Message.UNINTERESTED : Message.INTERESTED;
        List<Message> displaced;
        synchronized (sendQueue) {
            if (removeMessage(inverseType) == null) {
                displaced =
                        queueMessage(new Message(interest ? Message.INTERESTED
                                                          : Message.UNINTERESTED));
            } else {
                displaced = null;
            }
        }
        writeRejects(displaced);
    }

    /**
     * <p>Queue a have message for the given piece.
     *
     * @param piece the piece number
     */
    void sendHave(int piece) {
        Message m = new Message(Message.HAVE, piece);
        addMessage(m);
    }

    /**
     * <p>Queue a bitfield, have_all, or have_none message as appropriate.
     *
     * @param bitfield the bitfield to send
     */
    void sendBitfield(BitField bitfield) {
        boolean fast = peer.supportsFast();
        boolean all = false;
        boolean none = false;
        byte[] data = null;
        synchronized (bitfield) {
            if (fast && bitfield.complete()) {
                all = true;
            } else if (fast && bitfield.count() <= 0) {
                none = true;
            } else {
                byte[] d = bitfield.getFieldBytes();
                data = Arrays.copyOf(d, d.length);
            }
        }
        if (all) {
            sendHaveAll();
        } else if (none) {
            sendHaveNone();
        } else {
            Message m = new Message(data);
            addMessage(m);
        }
    }

    /** <p>Retransmit requests not received in 7m. */
    private static final int REQ_TIMEOUT = (2 * SEND_TIMEOUT) + (60 * 1000);

    /**
     * <p>Retransmit requests that haven't been received within REQ_TIMEOUT.
     *
     * Only call if !supportsFast()
     *
     * @param requests the list of outstanding requests
     */
    void retransmitRequests(List<Request> requests) {
        long now = System.currentTimeMillis();
        Iterator<Request> it = requests.iterator();
        while (it.hasNext()) {
            Request req = it.next();
            if (now > req.sendTime + REQ_TIMEOUT) {
                if (_log.shouldDebug()) {
                    _log.debug("Retransmitting a request to "
                               + SnarkLogFormatter.peer(peer) + req.logForm());
                }
                sendRequest(req);
            }
        }
    }

    /**
     * <p>Send all requests in the list.
     *
     * @param requests the list of requests to send
     */
    void sendRequests(List<Request> requests) {
        Iterator<Request> it = requests.iterator();
        while (it.hasNext()) {
            Request req = it.next();
            sendRequest(req);
        }
    }

    /**
     * <p>Queue a request message, checking for duplicates.
     *
     * @param req the request to send
     */
    void sendRequest(Request req) {
        // Check for duplicate requests to deal with fibrillating i2p-bt
        // (multiple choke/unchokes received cause duplicate requests in the queue)
        synchronized (sendQueue) {
            Iterator<Message> it = sendQueue.iterator();
            while (it.hasNext()) {
                Message m = it.next();
                if (m.type == Message.REQUEST
                        && m.piece == req.getPiece()
                        && m.begin == req.off
                        && m.length == req.len) {
                    if (_log.shouldDebug()) {
                        _log.debug("Duplicate request discarded for "
                                   + SnarkLogFormatter.peer(peer) + req.logForm());
                    }
                    return;
                }
            }
        }
        Message m = new Message(Message.REQUEST, req.getPiece(), req.off, req.len);
        addMessage(m);
        req.sendTime = System.currentTimeMillis();
    }

    /**
     * <p>How many messages of one type are waiting to go out. Package-private for the tests, which
     * do not start the sender thread and so can only read the queue.
     *
     * @param type the Message type to count
     * @return how many messages of that type are queued
     * @since 0.9.72+
     */
    int queuedCount(int type) {
        int count = 0;
        synchronized (sendQueue) {
            for (Message m : sendQueue) {
                if (m.type == type) {
                    count++;
                }
            }
        }
        return count;
    }

    /**
     * <p>Returns the total bytes of piece messages currently queued.
     * Used by {@link PeerState} to limit pipelined requests.
     *
     * @return total queued piece bytes
     */
    int queuedBytes() {
        int total = 0;
        synchronized (sendQueue) {
            Iterator<Message> it = sendQueue.iterator();
            while (it.hasNext()) {
                Message m = it.next();
                if (m.type == Message.PIECE) {
                    total += m.length;
                }
            }
        }
        return total;
    }

    /**
     * <p>Queue a piece message with a callback to load the data from disk when required.
     *
     * @param piece the zero-based index of the piece requested
     * @param begin the offset within that piece where the wanted bytes start
     * @param length the number of bytes wanted from that offset
     * @param loader the callback that reads the wanted bytes from storage when
     *               the message is actually sent
     * @since 0.8.2
     */
    void sendPiece(int piece, int begin, int length, DataLoader loader) {
        // queue a fake message... set everything up,
        // except save the PeerState instead of the bytes.
        Message m = new Message(piece, begin, length, loader);
        addMessage(m);
        kickPrefetch(m);
    }

    /**
     * <p>
     * Submit an off-thread load for a freshly queued PIECE so its data is ready before the sender
     * thread reaches it, decoupling disk latency from the write path. Best-effort: when the depth
     * cap or thread pool is saturated the message stays lazy and loads inline as before. The
     * cap check is racy in principle, but enqueues are single-threaded per connection
     * (PeerState's reader), so the bound holds exactly.
     *
     * @param m the queued PIECE message
     * @since 0.9.71+
     */
    private void kickPrefetch(Message m) {
        if (_prefetchInFlight.get() >= MAX_PREFETCH_INFLIGHT) return;
        _prefetchInFlight.incrementAndGet();
        try {
            _prefetchExec.execute(() -> runPrefetch(m));
        } catch (RejectedExecutionException ree) {
            // pool saturated; message stays lazy, inline load covers it
            _prefetchInFlight.decrementAndGet();
        }
    }

    /**
     * <p>Prefetch task: claim exclusive load rights, skip if purged meanwhile, read outside all
     * locks, then publish. Storage errors already surface as a null result (with REJECT) via
     * PeerCoordinator; an unexpected Throwable here drops only this block instead of killing
     * the connection as the old inline path would have.
     *
     * @param m the PIECE message to load
     * @since 0.9.71+
     */
    private void runPrefetch(Message m) {
        try {
            if (!m.claimLoad()) return;
            if (m.abortIfDiscarded()) return;
            long start = System.currentTimeMillis();
            ByteArray ba;
            try {
                ba = m.runLoader();
            } finally {
                recordLoad(System.currentTimeMillis() - start);
            }
            m.completeLoad(ba);
        } catch (Throwable t) {
            _log.error("Piece prefetch failed for " + SnarkLogFormatter.peer(peer)
                       + m.logArgs(), t);
            m.completeLoad(null);
        } finally {
            _prefetchInFlight.decrementAndGet();
        }
    }

    /**
     * <p>Send a cancel message and remove any matching request from the queue.
     *
     * @param req the request to cancel
     */
    void sendCancel(Request req) {
        // See if it is still in our send queue
        synchronized (sendQueue) {
            Iterator<Message> it = sendQueue.iterator();
            while (it.hasNext()) {
                Message m = it.next();
                if (m.type == Message.REQUEST
                        && m.piece == req.getPiece()
                        && m.begin == req.off
                        && m.length == req.len) {
                    it.remove();
                }
            }
        }

        // Always send, just to be sure it it is really canceled.
        Message m = new Message(Message.CANCEL, req.getPiece(), req.off, req.len);
        addMessage(m);
    }

    /**
     * <p>Remove all Request messages from the queue. Does not send a cancel message.
     *
     * @since 0.8.2
     */
    void cancelRequestMessages() {
        synchronized (sendQueue) {
            for (Iterator<Message> it = sendQueue.iterator(); it.hasNext(); ) {
                if (it.next().type == Message.REQUEST) {
                    it.remove();
                }
            }
        }
    }

    /**
     * <p>Remove Request messages for a piece from the queue. Does not send a cancel message.
     *
     * @param piece the piece index
     * @since 0.9.71+
     */
    void cancelRequestMessages(int piece) {
        synchronized (sendQueue) {
            for (Iterator<Message> it = sendQueue.iterator(); it.hasNext(); ) {
                Message m = it.next();
                if (m.type == Message.REQUEST && m.piece == piece) {
                    it.remove();
                }
            }
        }
    }

    /**
     * <p>
     * Called by the PeerState when the other side doesn't want this request to be handled anymore.
     * Removes any pending Piece Message from our send queue. Does not send a cancel message.
     *
     * @param piece the piece number
     * @param begin the offset within the piece
     * @param length the length of the request
     */
    void cancelRequest(int piece, int begin, int length) {
        synchronized (sendQueue) {
            Iterator<Message> it = sendQueue.iterator();
            while (it.hasNext()) {
                Message m = it.next();
                if (m.type == Message.PIECE
                        && m.piece == piece
                        && m.begin == begin
                        && m.length == length) {
                    it.remove();
                    m.discard();
                }
            }
        }
    }

    /**
     * <p>Queue an extension message.
     *
     * @param id the extension message id from the BEP 10 handshake
     * @param bytes the extension payload, queued by reference and not copied
     */
    void sendExtension(int id, byte[] bytes) {
        Message m = new Message(id, bytes);
        addMessage(m);
    }

    /**
     * <p>Queue a port message.
     *
     * @param port the port the peer is listening on for incoming connections
     */
    void sendPort(int port) {
        Message m = new Message(Message.PORT, port);
        addMessage(m);
    }

    /** <p>Queue a have-all message. */
    private void sendHaveAll() {
        Message m = new Message(Message.HAVE_ALL);
        addMessage(m);
    }

    /** <p>Queue a have-none message. */
    private void sendHaveNone() {
        Message m = new Message(Message.HAVE_NONE);
        addMessage(m);
    }

    /**
     * <p>Queue a reject message.
     *
     * @param piece the zero-based index of the rejected piece
     * @param begin the offset within that piece that was rejected
     * @param length the number of bytes rejected from that offset
     */
    void sendReject(int piece, int begin, int length) {
        Message m = new Message(Message.REJECT, piece, begin, length);
        addMessage(m);
    }

    /**
     * <p>Queue an allowed fast message (BEP 6).
     *
     * @param piece the zero-based index of the piece the peer may request
     *              without asking
     */
    void sendAllowedFast(int piece) {
        Message m = new Message(Message.ALLOWED_FAST, piece);
        addMessage(m);
    }
}
