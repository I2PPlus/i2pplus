package net.i2p.router.web;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import java.util.concurrent.Semaphore;

import org.junit.Test;

/**
 * <p>The render slot a graph request waits for. Three entry points wait on one
 * semaphore, and the wait used to sit inside the try whose finally handed a slot
 * back: an interrupted wait took nothing, rendered outside the cap anyway, and
 * then returned a slot it had never taken, so every aborted graph request left
 * the console one slot wider for the rest of its life.
 *
 * @since 0.9.72+
 */
public class GraphRenderPermitTest {

    /** <p>Holds no state - each case builds its own semaphore.</p> */
    public GraphRenderPermitTest() {}

    /** <p>A free slot is taken, and the count drops by exactly one.</p> */
    @Test
    public void testTakesOneSlot() {
        Semaphore sem = new Semaphore(2);
        assertTrue(GraphGenerator.acquireRender(sem));
        assertEquals(1, sem.availablePermits());
        sem.release();
        assertEquals(2, sem.availablePermits());
    }

    /**
     * <p>An interrupted wait takes nothing, reports that it took nothing, and
     * leaves the interrupt flag set for whoever asked for the interruption.
     */
    @Test
    public void testInterruptTakesNothing() {
        Semaphore sem = new Semaphore(2);
        Thread.currentThread().interrupt();
        try {
            assertFalse(GraphGenerator.acquireRender(sem));
            assertEquals(2, sem.availablePermits());
            assertTrue("the interrupt flag is left for the caller", Thread.currentThread().isInterrupted());
        } finally {
            Thread.interrupted();
        }
    }

    /**
     * <p>The leak itself: a run of aborted requests against an empty semaphore.
     * Each one used to hand back a slot it had never taken, so the cap on
     * concurrent renders grew without bound while the log stayed quiet.
     */
    @Test
    public void testAbortsDoNotWidenTheCap() {
        Semaphore sem = new Semaphore(0);
        try {
            for (int i = 0; i < 100; i++) {
                Thread.currentThread().interrupt();
                assertFalse(GraphGenerator.acquireRender(sem));
            }
        } finally {
            Thread.interrupted();
        }
        assertEquals(0, sem.availablePermits());
    }

    /**
     * <p>A slot taken by one call is returned by that same call, so a long run of
     * interrupted waits and completed renders leaves the cap where it started.
     */
    @Test
    public void testTakeAndReleaseBalances() {
        Semaphore sem = new Semaphore(3);
        for (int i = 0; i < 50; i++) {
            if (GraphGenerator.acquireRender(sem)) {
                sem.release();
            } else {
                Thread.interrupted();
            }
        }
        assertEquals(3, sem.availablePermits());
    }
}
