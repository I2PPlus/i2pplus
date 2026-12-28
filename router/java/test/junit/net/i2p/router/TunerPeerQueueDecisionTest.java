package net.i2p.router;

import static org.junit.Assert.assertEquals;

import org.junit.Test;

/**
 * <p>How the per-peer outbound queue cap is sized.
 *
 * <p>This cap is what drops a message when a peer's queue is full, so the messages
 * dropped for that reason are the signal that says the cap was reached. The rule used
 * to grow on {@code udp.rejectConcurrentActive} instead - a peer being refused by its
 * own concurrency limit, an event this cap cannot change - and read that stat's value,
 * a queue depth, as if it were a count of refusals, so any refusal at all grew the
 * queue. Measured on a live router the cap sat at its 2,000-message band ceiling
 * against a shipped 50, while the drop path recorded nothing at all: the parameter had
 * no signal of its own to be wrong or right about.
 *
 * @since 0.9.72+
 */
public class TunerPeerQueueDecisionTest {

    /**
     * <p>Runs the sizing cases; the helper under test is static and pure, so the
     * instance holds no state.
     */
    public TunerPeerQueueDecisionTest() {
    }

    /** <p>The band the live parameter ran under, in messages per peer. */
    private static final int MIN = 50;

    /** <p>The band ceiling the live parameter was pinned at. */
    private static final int MAX = 2_000;

    /** <p>The change one tuning pass may make, in messages. */
    private static final int STEP = 50;

    /** <p>Heap share below which the queue may grow, as the rule uses it. */
    private static final double HEAP_FREE = 0.3;

    /**
     * <p>A message dropped because the queue was full is the cap being reached, and it
     * is the only reading that says so directly: the cap goes up one step.
     */
    @Test
    public void aDropOnAFullQueueRaisesTheCap() {
        assertEquals(1_000 + STEP,
                     Tuner.peerOutboundQueueTarget(1_000, MIN, MAX, STEP, 3, Double.NaN,
                                                   Double.NaN, false, false, HEAP_FREE));
    }

    /**
     * <p>The live state: the cap pinned at its ceiling with nothing dropped. A deep
     * router-wide queue and free heap still grow it, and a shallow one does not.
     */
    @Test
    public void aDeepQueueWithHeapHeadroomStillGrowsTheCap() {
        assertEquals(MAX, Tuner.peerOutboundQueueTarget(MAX, MIN, MAX, STEP, 0, 5_000,
                                                       Double.NaN, false, false, HEAP_FREE));
        assertEquals(MAX - STEP, Tuner.peerOutboundQueueTarget(MAX, MIN, MAX, STEP, 0, 318,
                                                               100, false, false, HEAP_FREE));
    }

    /**
     * <p>A deep queue is not a reason to grow when the heap is already three quarters
     * gone - the queue is heap.
     */
    @Test
    public void aDeepQueueDoesNotGrowAHeapUnderPressure() {
        assertEquals(MAX - STEP, Tuner.peerOutboundQueueTarget(MAX, MIN, MAX, STEP, 0, 5_000,
                                                               Double.NaN, false, false, 0.6));
    }

    /**
     * <p>Many active peers and free heap: grow half a step ahead of demand, so a
     * burst does not start by dropping messages.
     */
    @Test
    public void manyPeersGrowTheCapHalfAStep() {
        assertEquals(1_000 + STEP / 2,
                     Tuner.peerOutboundQueueTarget(1_000, MIN, MAX, STEP, 0, 318, 4_981,
                                                   false, false, HEAP_FREE));
    }

    /**
     * <p>Few peers and nothing dropped: hand the memory back a step at a time. This is
     * the path the old rule never reached, because its "no rejections" test was a
     * depth reading that any refusal made true.
     */
    @Test
    public void fewPeersBringTheCapBackDown() {
        assertEquals(2_000 - STEP, Tuner.peerOutboundQueueTarget(2_000, MIN, MAX, STEP, 0, 10,
                                                                 100, false, false, HEAP_FREE));
        assertEquals(MIN, Tuner.peerOutboundQueueTarget(MIN, MIN, MAX, STEP, 0, 0, 1,
                                                        false, false, HEAP_FREE));
    }

    /**
     * <p>A busy job queue or a loaded host is not the moment to take more memory for
     * queues, whatever the drop count says.
     */
    @Test
    public void aBusySystemHoldsTheCap() {
        assertEquals(1_000, Tuner.peerOutboundQueueTarget(1_000, MIN, MAX, STEP, 50, 9_000,
                                                          9_000, true, false, HEAP_FREE));
        assertEquals(1_000, Tuner.peerOutboundQueueTarget(1_000, MIN, MAX, STEP, 50, 9_000,
                                                          9_000, false, true, HEAP_FREE));
    }

    /**
     * <p>No readings at all - a router that has not run long enough to fill a window -
     * never grows the cap on a guess; with no peers to size it for, it comes down.
     */
    @Test
    public void noReadingsNeverGrowTheCap() {
        assertEquals(1_000 - STEP, Tuner.peerOutboundQueueTarget(1_000, MIN, MAX, STEP,
                                                                 Double.NaN, Double.NaN, Double.NaN,
                                                                 false, false, HEAP_FREE));
        // a step of one message still moves, rather than stalling on step / 2 == 0
        assertEquals(1_000 + 1, Tuner.peerOutboundQueueTarget(1_000, MIN, MAX, 1, 0, 318, 4_981,
                                                              false, false, HEAP_FREE));
    }

    /**
     * <p>The result stays inside the band however the readings point: growth cannot
     * cross the ceiling and shrink cannot cross the floor.
     */
    @Test
    public void theCapStaysInsideItsBand() {
        assertEquals(MAX, Tuner.peerOutboundQueueTarget(MAX, MIN, MAX, STEP, 900, 9_000, 9_000,
                                                        false, false, HEAP_FREE));
        assertEquals(MIN, Tuner.peerOutboundQueueTarget(MIN, MIN, MAX, STEP, 0, 0, 0,
                                                        false, false, HEAP_FREE));
    }
}
