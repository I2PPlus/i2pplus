package org.klomp.snark.dht;

import static org.junit.Assert.*;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.lang.reflect.Field;
import java.lang.reflect.Proxy;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.atomic.AtomicInteger;

import net.i2p.I2PAppContext;
import net.i2p.client.I2PClientFactory;
import net.i2p.client.I2PSession;
import net.i2p.data.Destination;

import org.junit.Test;
import org.klomp.snark.bencode.BDecoder;
import org.klomp.snark.bencode.BEncoder;
import org.klomp.snark.bencode.BEValue;

/**
 * <p>Pins where a received KRPC datagram is worked on. The session's listener thread used to
 * dissect, bdecode, update the routing table and send the reply itself, so a get_peers
 * flood kept that thread busy for the whole session - the torrent's streaming shares it.
 * Now the listener only queues, the work is done behind the queue in arrival order, and a
 * datagram that arrives while the workers behind it are all busy is dropped and counted
 * rather than queued past the bound - after the pool has been grown as far as it goes.
 *
 * @since 0.9.72+
 */
public class RxQueueTest {

    private static final I2PAppContext CTX = I2PAppContext.getGlobalContext();

    /** <p>The thread name the receive worker starts with. */
    private static final String RX_THREAD = "DHTReceive";

    /**
     * <p>One instance per test method, as JUnit builds a fresh test object for each one.
     *
     * @since 0.9.72+
     */
    public RxQueueTest() {}

    /**
     * <p>A fake session that hands out queued datagrams and records the replies it is asked
     * to send, along with the thread that asked. A gate lets a test hold the receive
     * worker inside one send while it fills the queue.
     *
     * @since 0.9.72+
     */
    private static final class FakeSession {

        /** <p>Our own destination, the one the KRPC identifies itself by. */
        final Destination dest;
        /** <p>Datagrams returned by receiveMessage(), in order. */
        final List<byte[]> inbox = new ArrayList<>();
        /** <p>One entry per send: the sending thread's name, a pipe, then the reply's message id. */
        final List<String> sends = Collections.synchronizedList(new ArrayList<String>());
        /** <p>Held open while the receive worker is inside a send, null to let sends through. */
        volatile CountDownLatch gate;
        /** <p>True once a send has been entered. */
        volatile boolean inSend;
        final I2PSession session;

        FakeSession() {
            dest = newDest();
            session =
                    (I2PSession)
                            Proxy.newProxyInstance(
                                    I2PSession.class.getClassLoader(),
                                    new Class<?>[] {I2PSession.class},
                                    (proxy, method, args) -> {
                                        String name = method.getName();
                                        if ("getMyDestination".equals(name)) {
                                            return dest;
                                        }
                                        if ("receiveMessage".equals(name)) {
                                            synchronized (inbox) {
                                                return inbox.isEmpty() ? null : inbox.remove(0);
                                            }
                                        }
                                        if ("sendMessage".equals(name)) {
                                            recordSend(args);
                                            return Boolean.FALSE;
                                        }
                                        if ("isClosed".equals(name) || "isOffline".equals(name)) {
                                            return Boolean.FALSE;
                                        }
                                        Class<?> rt = method.getReturnType();
                                        if (rt == boolean.class) return Boolean.FALSE;
                                        if (rt == int.class) return Integer.valueOf(0);
                                        if (rt == long.class) return Long.valueOf(0);
                                        return null;
                                    });
        }

        /** <p>Queues one datagram for the next messageAvailable() call to read. */
        void offer(byte[] datagram) {
            synchronized (inbox) {
                inbox.add(datagram);
            }
        }

        /** <p>Records the sending thread and the reply's message id, then waits for the gate. */
        private void recordSend(Object[] args) throws InterruptedException {
            sends.add(Thread.currentThread().getName() + "|" + msgId((byte[]) args[1]));
            inSend = true;
            CountDownLatch latch = gate;
            if (latch != null) {
                latch.await();
            }
        }

        /** <p>Waits until the receive worker is blocked inside a send. */
        boolean awaitInSend(long millis) throws InterruptedException {
            long end = System.currentTimeMillis() + millis;
            while (!inSend && System.currentTimeMillis() < end) {
                Thread.sleep(10);
            }
            return inSend;
        }

        /** <p>Waits for n replies to have gone out. */
        boolean awaitSends(int n, long millis) throws InterruptedException {
            long end = System.currentTimeMillis() + millis;
            while (sends.size() < n && System.currentTimeMillis() < end) {
                Thread.sleep(10);
            }
            return sends.size() >= n;
        }
    }

    /**
     * <p>Generates a destination, so a reply can be sent to a node that is not ourselves.
     *
     * @return a fresh destination
     */
    private static Destination newDest() {
        try {
            ByteArrayOutputStream out = new ByteArrayOutputStream();
            I2PClientFactory.createClient().createDestination(out);
            return Destination.create(new ByteArrayInputStream(out.toByteArray()));
        } catch (Exception e) {
            throw new RuntimeException("dest gen failed", e);
        }
    }

    /**
     * <p>One announce_peer query, sent on the unsigned port so it needs no I2P datagram
     * wrapper. It answers to the token we handed out by the earlier get_peers, which is
     * what makes the worker send a pong back and give the test something to observe.
     *
     * @param msgId the KRPC message id to echo back in the reply
     * @param token the token stored by storeOutgoingToken()
     * @return the bencoded query to hand to messageAvailable()
     */
    private static byte[] announce(String msgId, byte[] token) {
        Map<String, Object> map = new HashMap<>();
        map.put("t", msgId);
        map.put("y", "q");
        map.put("q", "announce_peer");
        Map<String, Object> args = new HashMap<>();
        args.put("id", new byte[NID.HASH_LENGTH]);
        args.put("info_hash", new byte[InfoHash.HASH_LENGTH]);
        args.put("port", 1234);
        args.put("token", token);
        map.put("a", args);
        return BEncoder.bencode(map);
    }

    /**
     * <p>The message id of an outgoing reply, so the order replies went out in can be checked.
     *
     * @param payload the bencoded reply
     * @return the id, or "?" if it could not be read
     */
    private static String msgId(byte[] payload) {
        try {
            Map<String, BEValue> map =
                    new BDecoder(new ByteArrayInputStream(payload)).bdecodeMap().getMap();
            return new String(map.get("t").getBytes(), "UTF-8");
        } catch (Throwable e) {
            return "?";
        }
    }

    /**
     * <p>The thread a reply went out on, the part of a send record before the pipe.
     *
     * @param record one entry from the fake session's send log
     * @return the sending thread's name
     */
    private static String sendThread(String record) {
        int pipe = record.indexOf('|');
        return pipe < 0 ? record : record.substring(0, pipe);
    }

    /**
     * <p>The reply's message id, the part of a send record after the pipe.
     *
     * @param record one entry from the fake session's send log
     * @return the message id
     */
    private static String sendId(String record) {
        int pipe = record.indexOf('|');
        return pipe < 0 ? "" : record.substring(pipe + 1);
    }

    /**
     * <p>Read a private field of a KRPC, the way the other DHT tests do.
     *
     * @param obj the object to read
     * @param name the field name
     * @return the field value
     * @throws Exception if the field is not present or not accessible
     */
    private static Object getField(Object obj, String name) throws Exception {
        Class<?> cls = obj.getClass();
        while (cls != null) {
            try {
                Field f = cls.getDeclaredField(name);
                f.setAccessible(true);
                return f.get(obj);
            } catch (NoSuchFieldException nsfe) {
                cls = cls.getSuperclass();
            }
        }
        throw new NoSuchFieldException(name);
    }

    /**
     * <p>Hands one announce query to the listener entry point.
     *
     * @param krpc the instance receiving it
     * @param sess the fake session holding the datagram
     * @param msgId the KRPC message id
     * @param token the token the query answers to
     */
    private static void deliver(KRPC krpc, FakeSession sess, String msgId, byte[] token) {
        sess.offer(announce(msgId, token));
        krpc.messageAvailable(
                sess.session, 0, 0, I2PSession.PROTO_DATAGRAM_RAW, 1234, krpc._rPort);
    }

    /**
     * <p>A node whose token we stored, so the announce is accepted and answered.
     *
     * @param krpc the instance to store it on
     * @return the token the node will quote back
     */
    private static byte[] handOutToken(KRPC krpc) {
        NodeInfo node = new NodeInfo(newDest(), 1234);
        Token token = new Token(CTX);
        assertTrue(krpc.storeOutgoingToken(token, node));
        return token.getData();
    }

    /**
     * <p>The reply to a received query goes out on the receive worker, not on the thread that
     * handed the datagram over. That is the whole point of the queue: the caller is the
     * session's listener thread, shared with the torrent's streaming.
     *
     * @throws Exception if the worker cannot be waited for
     */
    @Test
    public void testDatagramIsHandledOffTheListenerThread() throws Exception {
        FakeSession sess = new FakeSession();
        KRPC krpc = new KRPC(CTX, "i2psnark", sess.session);
        try {
            byte[] token = handOutToken(krpc);
            deliver(krpc, sess, "aa", token);
            // the caller returned without having sent anything itself
            assertTrue(sess.awaitSends(1, 3000));
            String sent = sess.sends.get(0);
            assertTrue("sent on " + sent, sendThread(sent).startsWith(RX_THREAD));
            assertEquals("aa", sendId(sent));
        } finally {
            krpc.stop();
        }
    }

    /**
     * <p>Datagrams come off the queue in the order they arrived, so a node's queries are
     * answered in sequence and the routing table sees them that way. That holds while one
     * worker covers the load, which is what an ordinary trickle gets.
     *
     * @throws Exception if the worker cannot be waited for
     */
    @Test
    public void testQueuedDatagramsKeepTheirOrder() throws Exception {
        FakeSession sess = new FakeSession();
        KRPC krpc = new KRPC(CTX, "i2psnark", sess.session);
        try {
            byte[] token = handOutToken(krpc);
            sess.gate = new CountDownLatch(1);
            String[] ids = {"a1", "a2", "a3"};
            for (String id : ids) {
                deliver(krpc, sess, id, token);
            }
            // the worker is now held inside the first reply, with two more queued
            assertTrue(sess.awaitInSend(3000));
            sess.gate.countDown();
            assertTrue(sess.awaitSends(ids.length, 5000));
            List<String> got = sess.sends.subList(0, ids.length);
            for (int i = 0; i < ids.length; i++) {
                String record = got.get(i);
                assertTrue("sent on " + record, sendThread(record).startsWith(RX_THREAD));
                assertEquals(ids[i], sendId(record));
            }
        } finally {
            krpc.stop();
        }
    }

    /**
     * <p>Once the queue is full the listener drops and counts rather than queueing, so the
     * backlog of remote-triggered allocations stays bounded and the listener thread is
     * never made to wait. The pool is maxed by then - every worker is held inside a send
     * here - so nothing is left to take the datagram.
     * <p>The fill pass asserts what is invariant rather than what is scheduled. A worker
     * started for a full queue races the listener's second offer - {@code enqueue()}
     * starts one and lets it try to take the datagram itself - so which datagram is the
     * one lost depends on the load on the machine, and pinning the exact split between
     * queued and dropped failed once in four full-suite runs. What does not vary is that
     * nothing vanishes, the bound holds, and once the pool is maxed and the queue is
     * full every datagram past it is dropped to the byte.
     *
     * @throws Exception if the queue cannot be read or the worker cannot be waited for
     */
    @Test
    public void testAFullQueueDropsAndCounts() throws Exception {
        FakeSession sess = new FakeSession();
        KRPC krpc = new KRPC(CTX, "i2psnark", sess.session);
        try {
            byte[] token = handOutToken(krpc);
            BlockingQueue<?> queue = (BlockingQueue<?>) getField(krpc, "_rxQueue");
            AtomicInteger workers = (AtomicInteger) getField(krpc, "_rxWorkers");
            sess.gate = new CountDownLatch(1);
            deliver(krpc, sess, "hold", token);
            // one datagram is in a worker's hands, so the queue itself is empty
            assertTrue(sess.awaitInSend(3000));
            // enough to fill the queue and leave extra over, once every worker the pool
            // can start is holding one as well
            int extra = 5;
            int delivered = KRPC.RX_QUEUE + (KRPC.RX_THREADS_MAX - 1) + extra;
            for (int i = 0; i < delivered; i++) {
                deliver(krpc, sess, "q" + i, token);
            }
            // The barrier: every worker the pool can start has taken a datagram and is
            // held inside its reply, so nothing drains the queue and the pool cannot grow.
            assertTrue(sess.awaitSends(KRPC.RX_THREADS_MAX, 5000));
            assertEquals(KRPC.RX_THREADS_MAX, awaitWorkers(workers, KRPC.RX_THREADS_MAX, 5000));
            int queued = queue.size();
            long dropped = krpc.getRxDropped();
            assertTrue("queue size " + queued, queued <= KRPC.RX_QUEUE);
            // nothing vanished - every datagram is queued, in a worker's hands, or counted
            assertEquals(1 + delivered, queued + dropped + sess.sends.size());
            // Past the barrier the overflow is exact: the queue is full, no worker can
            // take the datagram, and the pool has no room left to start one.
            int over = 3;
            int filler = KRPC.RX_QUEUE - queued;
            for (int i = 0; i < filler + over; i++) {
                deliver(krpc, sess, "o" + i, token);
            }
            assertEquals(dropped + over, krpc.getRxDropped());
            assertEquals(KRPC.RX_QUEUE, queue.size());
            sess.gate.countDown();
            assertTrue(sess.awaitSends(KRPC.RX_QUEUE + KRPC.RX_THREADS_MAX, 20000));
            assertEquals(dropped + over, krpc.getRxDropped());
        } finally {
            krpc.stop();
        }
    }

    /**
     * <p>The pool is the reason a datagram is dropped at all: while it still has room, a
     * queue that backs up gets another worker instead of losing the datagram, and a
     * reply to one of our own queries is exactly the datagram worth keeping.
     *
     * @throws Exception if the pool cannot be read
     */
    @Test
    public void testABackingUpQueueGrowsThePoolInsteadOfDropping() throws Exception {
        FakeSession sess = new FakeSession();
        KRPC krpc = new KRPC(CTX, "i2psnark", sess.session);
        try {
            byte[] token = handOutToken(krpc);
            AtomicInteger workers = (AtomicInteger) getField(krpc, "_rxWorkers");
            sess.gate = new CountDownLatch(1);
            deliver(krpc, sess, "hold", token);
            assertTrue(sess.awaitInSend(3000));
            for (int i = 0; i < KRPC.RX_GROW_AT + 3; i++) {
                deliver(krpc, sess, "g" + i, token);
            }
            assertTrue("workers: " + workers.get(), workers.get() > 1);
            assertTrue("workers: " + workers.get(), workers.get() <= KRPC.RX_THREADS_MAX);
            assertEquals(0, krpc.getRxDropped());
            sess.gate.countDown();
            assertTrue(sess.awaitSends(KRPC.RX_GROW_AT + 4, 20000));
        } finally {
            krpc.stop();
        }
    }

    /**
     * <p>The pool is bounded, and the bound is above one: one worker covers an ordinary
     * trickle and no more, since parsing a datagram and sending its reply is
     * synchronous work, while unbounded threads per torrent would cost more than the
     * datagrams are worth.
     */
    @Test
    public void testThePoolIsBoundedAboveOne() {
        assertTrue(KRPC.RX_THREADS_MIN <= KRPC.RX_THREADS_MAX);
        assertTrue(KRPC.RX_THREADS_MAX > 1);
        assertTrue(KRPC.RX_THREADS_MAX <= 8);
        assertTrue(KRPC.RX_GROW_AT > 0);
        assertTrue(KRPC.RX_GROW_AT < KRPC.RX_QUEUE);
        assertTrue(KRPC.RX_WORKER_IDLE_POLLS > 1);
    }

    /**
     * <p>A worker retires once it has found the queue empty often enough, the pool is
     * above its floor, and nothing is waiting for it - a torrent whose DHT has gone
     * quiet holds no thread, and a datagram that arrived while the worker was deciding
     * is still left somebody to read.
     */
    @Test
    public void testAWorkerRetiresOnlyOnAnIdleQueueAboveTheFloor() {
        int polls = KRPC.RX_WORKER_IDLE_POLLS;
        assertTrue(KRPC.retireWorker(KRPC.RX_THREADS_MIN + 1, polls, false));
        // one poll short of the idle threshold, and it stays
        assertFalse(KRPC.retireWorker(KRPC.RX_THREADS_MAX, polls - 1, false));
        // at the floor there is nobody left to take the work
        assertFalse(KRPC.retireWorker(KRPC.RX_THREADS_MIN, polls * 4, false));
        // work waiting, whoever asked for it
        assertFalse(KRPC.retireWorker(KRPC.RX_THREADS_MAX, polls, true));
    }

    /**
     * <p>The bound is small enough that a flooded torrent cannot grow the backlog without
     * bound, and large enough to ride out a normal burst of replies to our own queries.
     */
    @Test
    public void testTheQueueBoundIsSmall() {
        assertTrue(KRPC.RX_QUEUE > 8);
        assertTrue(KRPC.RX_QUEUE <= 256);
    }

    /**
     * <p>A worker is running while the DHT is, and none is left once it is stopped -
     * the pool is not a leak across a torrent's restart.
     *
     * @throws Exception if the pool cannot be read
     */
    @Test
    public void testWorkersRunWhileTheDHTDoes() throws Exception {
        FakeSession sess = new FakeSession();
        KRPC krpc = new KRPC(CTX, "i2psnark", sess.session);
        try {
            AtomicInteger workers = (AtomicInteger) getField(krpc, "_rxWorkers");
            List<?> receivers = (List<?>) getField(krpc, "_receivers");
            assertEquals(1, workers.get());
            assertEquals(1, receivers.size());
            Thread worker = (Thread) receivers.get(0);
            assertTrue(worker.isAlive());
            assertTrue(worker.getName().startsWith(RX_THREAD));
            assertTrue(worker.isDaemon());
            krpc.stop();
            assertEquals(0, workers.get());
            assertTrue(receivers.isEmpty());
            worker.join(2000);
            assertFalse(worker.isAlive());
        } finally {
            krpc.stop();
        }
    }

    /**
     * <p>The defect: a per-torrent DHT instance shares the main instance's routing table
     * but has its own session, its own ports and its own queue, so the main instance's
     * workers never see its datagrams. It overrode start() to register the listeners
     * and never started a worker, so its queue filled once and then lost every
     * datagram after that - the torrent's DHT was deaf for the rest of its uptime, and
     * the live router showed it as drop counters climbing steadily at a trickle's rate
     * with the queue pinned at the bound.
     *
     * @throws Exception if the pool cannot be read
     */
    @Test
    public void testATorrentInstanceAnswersOnItsOwnWorker() throws Exception {
        FakeSession sess = new FakeSession();
        KRPC main = new KRPC(CTX, "i2psnark", sess.session);
        InfoHash ih = new InfoHash(new byte[InfoHash.HASH_LENGTH]);
        TorrentKRPC krpc =
                new TorrentKRPC(CTX, main, sess.session, Collections.singletonList(ih));
        try {
            AtomicInteger workers = (AtomicInteger) getField(krpc, "_rxWorkers");
            assertTrue("workers: " + workers.get(), workers.get() >= 1);
            byte[] token = handOutToken(krpc);
            deliver(krpc, sess, "t1", token);
            assertTrue(sess.awaitSends(1, 3000));
            String sent = sess.sends.get(0);
            assertTrue("sent on " + sent, sendThread(sent).startsWith(RX_THREAD));
            assertEquals(0, krpc.getRxDropped());
            krpc.stop();
            assertEquals(0, workers.get());
        } finally {
            krpc.stop();
            main.stop();
        }
    }

    /**
     * <p>Waits for the pool to reach a size, so a test does not race the workers it
     * made the pool start.
     *
     * @param workers the pool counter
     * @param want the size to wait for
     * @param millis how long to wait
     * @return the pool size when the wait ended
     * @throws InterruptedException if the wait is interrupted
     */
    private static int awaitWorkers(AtomicInteger workers, int want, long millis)
            throws InterruptedException {
        long end = System.currentTimeMillis() + millis;
        while (workers.get() < want && System.currentTimeMillis() < end) {
            Thread.sleep(10);
        }
        return workers.get();
    }
}
