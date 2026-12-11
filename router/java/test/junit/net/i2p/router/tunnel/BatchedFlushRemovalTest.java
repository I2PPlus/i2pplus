package net.i2p.router.tunnel;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertTrue;

import java.util.ArrayList;

import net.i2p.data.Hash;
import net.i2p.data.TunnelId;
import net.i2p.data.i2np.DataMessage;
import net.i2p.data.i2np.I2NPMessage;
import net.i2p.router.RouterContext;

import org.junit.Before;
import org.junit.BeforeClass;
import org.junit.Test;

/**
 * <p>How a batched flush takes the fragments it has just sent out of the gateway's
 * pending list. That list is the gateway's own ArrayList, and the preprocessor
 * used to call {@code remove(0)} once per fragment in the batch - each call
 * moves every entry behind it, so a flush of i fragments cost O(i&sup2;) array
 * moves. A gateway whose next hop is backlogged is handed an unbounded number of
 * messages at once, because {@code PumpedTunnelGateway.pump()} drains a tenth of
 * its backlog into the queue. It now takes the whole sent prefix in one shift.
 *
 * @since 0.9.72+
 */
public class BatchedFlushRemovalTest {

    /** <p>Messages queued before the preprocessor is asked to flush. */
    private static final int MESSAGES = 30;
    /** <p>Payload size of each queued message, small enough that a batch holds many. */
    private static final int SIZE = 100;
    /** <p>Ceiling on per-element removals one run may make, however many flushes it takes. */
    private static final int MAX_REMOVALS = 1;
    /** <p>Wall-clock bound on draining the queue, in ms. */
    private static final long DRAIN_MS = 5000;

    /** <p>Context the preprocessor, handler and message ids come from. */
    private static RouterContext _ctx;

    /** <p>Builds the bare context a preprocessor needs. */
    @BeforeClass
    public static void globalSetUp() {
        _ctx = new RouterContext(null);
    }

    /** <p>Flush without delay, so the queue drains in a bounded number of passes. */
    @Before
    public void noDelay() {
        BatchedPreprocessor.DEFAULT_DELAY = 0;
    }

    /** <p>Runs the cases; each builds its own preprocessor. */
    public BatchedFlushRemovalTest() {}

    /**
     * <p>An ArrayList that counts removals made one element at a time. A bulk
     * removal through {@code subList().clear()} goes straight to the backing
     * array, so it is not counted - which is exactly the difference here.
     */
    private static class CountingList extends ArrayList<PendingGatewayMessage> {

        private static final long serialVersionUID = 1L;
        /** <p>Per-element removals made through this list's own API. */
        private int _removals;

        @Override
        public PendingGatewayMessage remove(int index) {
            _removals++;
            return super.remove(index);
        }

        @Override
        public boolean remove(Object o) {
            _removals++;
            return super.remove(o);
        }

        /**
         * <p>How many times an element has been removed one at a time.
         *
         * @return the per-element removals so far
         */
        int removals() {
            return _removals;
        }
    }

    /** <p>Hands each preprocessed tunnel message straight to the defragmenter. */
    private static class LoopbackSender implements TunnelGateway.Sender {

        public long sendPreprocessed(byte[] preprocessed, TunnelGateway.Receiver receiver) {
            return receiver.receiveEncrypted(preprocessed);
        }
    }

    /** <p>Feeds the tunnel messages to a fragment handler without pausing. */
    private static class LoopbackReceiver implements TunnelGateway.Receiver {

        /** <p>The handler reassembling what it is given. */
        private final FragmentHandler _handler;

        /**
         * <p>Wraps the defragmenter's handler.
         *
         * @param handler the handler to hand each tunnel message to
         */
        LoopbackReceiver(FragmentHandler handler) {
            _handler = handler;
        }

        public long receiveEncrypted(byte[] encrypted) {
            _handler.receiveTunnelMessage(encrypted, 0, encrypted.length);
            return -1;
        }

        /**
         * <p>Intentional no-op: this receiver only ever consumes, it never sends,
         * so there is no next hop to report.
         *
         * @return null, always
         */
        @Override
        public Hash getSendTo() {
            return null;
        }
    }

    /** <p>Counts every message that comes back out of the defragmenter. */
    private static class CountingReceiver implements FragmentHandler.DefragmentedReceiver {

        /** <p>Messages reassembled and handed on so far. */
        private int _received;

        public void receiveComplete(I2NPMessage msg, Hash toRouter, TunnelId toTunnel) {
            _received++;
        }

        /**
         * <p>How many messages have been reassembled.
         *
         * @return the count of messages handed to the receiver
         */
        int received() {
            return _received;
        }
    }

    /**
     * <p>A queued message of the given payload size, addressed locally.
     *
     * @param size payload bytes the queued message carries
     * @return a pending message ready to be batched
     */
    private static PendingGatewayMessage pending(int size) {
        DataMessage m = new DataMessage(_ctx);
        byte[] data = new byte[size];
        _ctx.random().nextBytes(data);
        m.setData(data);
        m.setUniqueId(_ctx.random().nextLong(I2NPMessage.MAX_ID_VALUE));
        m.setMessageExpiration(_ctx.clock().now() + 60 * 1000);
        return new PendingGatewayMessage(m, null, null);
    }

    /**
     * <p>A flush that sends many fragments removes them in one step, and every
     * queued message still arrives. The old code removed them one at a time
     * from the head, so sending MESSAGES small messages across a handful of
     * tunnel messages made one removal per fragment.
     */
    @Test
    public void testFlushRemovesTheSentPrefixInOneStep() {
        CountingList messages = new CountingList();
        for (int i = 0; i < MESSAGES; i++)
            messages.add(pending(SIZE));

        TunnelGateway.QueuePreprocessor pre = new BatchedPreprocessor(_ctx, "testBatchedFlushRemoval");
        CountingReceiver counted = new CountingReceiver();
        FragmentHandler handler = new FragmentHandler(_ctx, counted);
        TunnelGateway.Receiver receiver = new LoopbackReceiver(handler);
        TunnelGateway.Sender sender = new LoopbackSender();

        boolean keepGoing = pre.preprocessQueue(messages, sender, receiver);
        int firstPass = MESSAGES - messages.size();
        assertTrue("the first flush sent " + firstPass + " of " + MESSAGES
                   + " messages; the case needs a batch of several", firstPass > 1);

        long deadline = System.currentTimeMillis() + DRAIN_MS;
        while (keepGoing && System.currentTimeMillis() < deadline) {
            keepGoing = pre.preprocessQueue(messages, sender, receiver);
            if (keepGoing) {
                try {
                    Thread.sleep(10);
                } catch (InterruptedException ie) {
                    // keep draining
                }
            }
        }

        assertTrue("the queue never drained, " + messages.size() + " left", messages.isEmpty());
        assertEquals("every queued message must come back out again", MESSAGES, counted.received());
        int removals = messages.removals();
        assertTrue("removing the sent fragments took " + removals + " per-element removals",
                   removals <= MAX_REMOVALS);
    }

    /**
     * <p>Nothing queued: the preprocessor neither removes nor sends anything.
     */
    @Test
    public void testEmptyQueueRemovesNothing() {
        CountingList messages = new CountingList();
        TunnelGateway.QueuePreprocessor pre = new BatchedPreprocessor(_ctx, "testBatchedFlushRemoval");
        CountingReceiver counted = new CountingReceiver();
        FragmentHandler handler = new FragmentHandler(_ctx, counted);
        TunnelGateway.Receiver receiver = new LoopbackReceiver(handler);

        pre.preprocessQueue(messages, new LoopbackSender(), receiver);
        assertEquals(0, messages.removals());
        assertEquals(0, counted.received());
    }
}
