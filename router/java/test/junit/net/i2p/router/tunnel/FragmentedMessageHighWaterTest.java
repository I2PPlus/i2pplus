package net.i2p.router.tunnel;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertTrue;

import java.util.concurrent.CyclicBarrier;

import net.i2p.I2PAppContext;

import org.junit.Test;

/**
 * <p>Tests that a FragmentedMessage keeps every fragment it was handed when two
 * pump threads reassemble one message.
 *
 * <p>Fragments of a message are handled by whichever message-pump thread picks
 * their job up, and the reassembly tracked its high-water fragment number with a
 * plain volatile read-modify-write. Two threads reading the same old mark let the
 * later write drop the earlier raise, and {@link FragmentedMessage#isComplete()}
 * then scans only up to the lower mark: a message whose highest fragments had
 * arrived is called complete with those slots outside the scan, and
 * {@link FragmentedMessage#getCompleteSize()} hands back a truncated message with
 * no error at all. The mark is now raised through a CAS.
 *
 * @since 0.9.72+
 */
public class FragmentedMessageHighWaterTest {

    /** <p>Fragments in one message, each fed by its own thread. */
    private static final int FRAGMENTS = 8;

    /** <p>Bytes in each fragment. */
    private static final int FRAG_SIZE = 64;

    /** <p>Messages reassembled, to give the race its rounds. */
    private static final int ROUNDS = 5000;

    /** <p>Runs the reassembly cases; it holds no state. */
    public FragmentedMessageHighWaterTest() {}

    /** <p>A single-threaded message with its highest fragment last is complete.</p>
     */
    @Test
    public void testSingleThreadReassembly() {
        FragmentedMessage msg = newMessage();
        byte[] payload = new byte[FRAG_SIZE];
        assertTrue(msg.receive(payload, 0, FRAG_SIZE, false, null, null));
        for (int i = 1; i < FRAGMENTS; i++) {
            assertTrue(msg.receive(i, payload, 0, FRAG_SIZE, i == FRAGMENTS - 1));
        }
        assertTrue(msg.isComplete());
        assertEquals(FRAGMENTS * FRAG_SIZE, msg.getCompleteSize());
    }

    /**
     * <p>Eight threads reassembling one message at once, the highest fragment
     * marked last. A lost raise of the high-water mark shows up as a complete
     * size under the bytes actually handed over, which is the silent truncation
     * the read-modify-write allowed.
     *
     * @throws Exception if the threads cannot be lined up at the barrier
     */
    @Test
    public void testConcurrentRaisesAreNeverLost() throws Exception {
        for (int round = 0; round < ROUNDS; round++) {
            final FragmentedMessage msg = newMessage();
            final byte[] payload = new byte[FRAG_SIZE];
            final CyclicBarrier barrier = new CyclicBarrier(FRAGMENTS);
            Thread[] workers = new Thread[FRAGMENTS];
            for (int i = 0; i < FRAGMENTS; i++) {
                final int fragment = i;
                workers[i] = new Thread(new Runnable() {
                    @Override
                    public void run() {
                        try {
                            barrier.await();
                        } catch (Exception e) {
                            return;
                        }
                        if (fragment == 0) {
                            msg.receive(payload, 0, FRAG_SIZE, false, null, null);
                        } else {
                            msg.receive(fragment, payload, 0, FRAG_SIZE,
                                        fragment == FRAGMENTS - 1);
                        }
                    }
                });
                workers[i].start();
            }
            for (Thread worker : workers) {
                worker.join();
            }
            assertTrue("round " + round, msg.isComplete());
            assertEquals("round " + round + " lost a fragment",
                         FRAGMENTS * FRAG_SIZE, msg.getCompleteSize());
        }
    }

    /**
     * <p>A fresh reassembly buffer, with the timer that would drop it left
     * unstarted - nothing here waits on the clock.
     *
     * @return an empty message ready to receive fragments
     */
    private static FragmentedMessage newMessage() {
        return new FragmentedMessage(I2PAppContext.getGlobalContext(), 1L);
    }
}
