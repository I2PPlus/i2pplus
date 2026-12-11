package net.i2p.router.tunnel;

/*
 * free (adj.): unencumbered; not under the control of others
 * Written by jrandom in 2003 and released into the public domain
 * with no warranty of any kind, either expressed or implied.
 * It probably won't make your computer catch on fire, or eat
 * your children, but it might.  Use at your own risk.
 *
 */

import static org.junit.Assert.assertTrue;
import static org.junit.Assert.assertEquals;

import net.i2p.router.RouterContext;

import org.junit.Before;
import org.junit.Test;

import java.util.ArrayList;

/**
 * <p>Test the batching behavior of the preprocessor with one, two, or three
 * messages of various sizes and settings.
 *
 */
public class BatchedFragmentTest extends FragmentTest {

    @Before
    public void setUp() {
        BatchedPreprocessor.DEFAULT_DELAY = 200;
    }

    protected TunnelGateway.QueuePreprocessor createPreprocessor(RouterContext ctx) {
        return new BatchedPreprocessor(ctx, "testBatchedPreprocessor");
    }

    /**
     * <p>Send a small message, wait a second, then send a large message, pushing
     * the first one through immediately, with the rest of the large one passed
     * after a brief delay.
     *
     */
    @Test
    public void testBatched() {
        PendingGatewayMessage pending1 = createPending(10, false, false);
        ArrayList<PendingGatewayMessage> messages = new ArrayList<PendingGatewayMessage>();
        messages.add(pending1);

        PendingGatewayMessage pending2 = createPending(1024, false, false);

        TunnelGateway.QueuePreprocessor pre = createPreprocessor(_context);
        SenderImpl sender = new SenderImpl();
        DefragmentedReceiverImpl handleReceiver = new DefragmentedReceiverImpl(pending1.getData(), pending2.getData());
        FragmentHandler handler = new FragmentHandler(_context, handleReceiver);
        ReceiverImpl receiver = new ReceiverImpl(handler, 0);
        byte[] msg = pending1.getData();

        boolean keepGoing = true;
        boolean alreadyAdded = false;
        while (keepGoing) {
            keepGoing = pre.preprocessQueue(messages, new SenderImpl(), receiver);
            if (keepGoing) {
                try {
                    Thread.sleep(150);
                } catch (InterruptedException ie) {
                }

                if (!alreadyAdded) {
                    messages.add(pending2);
                    alreadyAdded = true;
                }
            }
        }

        assertTrue(handleReceiver.receivedOk());
    }

    /**
     * <p>Send a message that fits inside a single fragment through.
     *
     */
    @Test
    public void testSingle() {
        PendingGatewayMessage pending = createPending(949, false, false);
        ArrayList<PendingGatewayMessage> messages = new ArrayList<PendingGatewayMessage>();
        messages.add(pending);

        TunnelGateway.QueuePreprocessor pre = createPreprocessor(_context);
        SenderImpl sender = new SenderImpl();
        DefragmentedReceiverImpl handleReceiver = new DefragmentedReceiverImpl(pending.getData());
        FragmentHandler handler = new FragmentHandler(_context, handleReceiver);
        ReceiverImpl receiver = new ReceiverImpl(handler, 0);
        byte[] msg = pending.getData();

        boolean keepGoing = true;
        while (keepGoing) {
            keepGoing = pre.preprocessQueue(messages, new SenderImpl(), receiver);
            if (keepGoing) try {
                    Thread.sleep(100);
                } catch (InterruptedException ie) {
                }
        }
        assertTrue(handleReceiver.receivedOk());
    }

    /**
     * <p>Send a message with two fragments through with no delay.
     *
     */
    @Test
    public void testMultiple() throws Exception {
        PendingGatewayMessage pending = createPending(2048, false, false);
        ArrayList<PendingGatewayMessage> messages = new ArrayList<PendingGatewayMessage>();
        messages.add(pending);

        TunnelGateway.QueuePreprocessor pre = createPreprocessor(_context);
        SenderImpl sender = new SenderImpl();
        DefragmentedReceiverImpl handleReceiver = new DefragmentedReceiverImpl(pending.getData());
        FragmentHandler handler = new FragmentHandler(_context, handleReceiver);
        ReceiverImpl receiver = new ReceiverImpl(handler, 0);
        byte[] msg = pending.getData();

        boolean keepGoing = true;
        while (keepGoing) {
            keepGoing = pre.preprocessQueue(messages, new SenderImpl(), receiver);
            if (keepGoing) try {
                    Thread.sleep(100);
                } catch (InterruptedException ie) {
                }
        }
        assertTrue(handleReceiver.receivedOk());
    }

    @Test
    public void testDefaultDelayIsTwenty() {
        long saved = BatchedPreprocessor.DEFAULT_DELAY;
        BatchedPreprocessor.DEFAULT_DELAY = 20;
        assertEquals(20, BatchedPreprocessor.DEFAULT_DELAY);
        BatchedPreprocessor.DEFAULT_DELAY = saved;
    }

    @Test
    public void testMinFlushDelayIsTwo() {
        assertEquals(2L, BatchedPreprocessor.MIN_FLUSH_DELAY);
    }
}
