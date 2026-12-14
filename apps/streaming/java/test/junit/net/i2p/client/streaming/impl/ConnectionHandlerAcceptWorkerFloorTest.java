package net.i2p.client.streaming.impl;

import org.junit.Test;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

/**
 * <p>Pins the accept-pool floor: the rule that raises a running worker pool to the
 * configured accept-worker count, and the row that reports it.
 * <p>The pressure rule opens workers on queue depth and on expiries, so before
 * this floor a raise to {@code i2p.streaming.acceptWorkerThreads} - by config or
 * on the tuning page - was served only when the next listener was opened. On a
 * hosted destination that never closes its listener, that is never.
 */
public class ConnectionHandlerAcceptWorkerFloorTest {

    /**
     * <p>One instance per test method, as JUnit builds a fresh test object for each
     * one; the class carries no per-test state.
     *
     * @since 0.9.72+
     */
    public ConnectionHandlerAcceptWorkerFloorTest() {}

    /**
     * <p>A pool below the configured count is short by definition, whatever the
     * queue says: the sweep owes it a worker rather than waiting for pressure to
     * prove the shortage.
     */
    @Test
    public void theFloorOpensWhileThePoolIsShort() {
        assertTrue(ConnectionHandler.acceptWorkerFloor(0, 4));
        assertTrue(ConnectionHandler.acceptWorkerFloor(3, 4));
    }

    /**
     * <p>At or above the configured count the floor is silent, so the pressure
     * rule stays the only thing that grows the pool past what was asked for.
     */
    @Test
    public void theFloorClosesAtTheConfiguredCount() {
        assertFalse(ConnectionHandler.acceptWorkerFloor(4, 4));
        assertFalse(ConnectionHandler.acceptWorkerFloor(9, 4));
    }

    /**
     * <p>A config value past the streaming ceiling is served up to the ceiling,
     * not by starting that many threads: 50 accept workers on a router with a
     * handful of hosted destinations is 50 threads waiting on one empty queue.
     */
    @Test
    public void theFloorHonoursTheWorkerCeiling() {
        assertTrue("one more up to the ceiling",
                   ConnectionHandler.acceptWorkerFloor(ConnectionHandler.MAX_ACCEPT_WORKERS - 1, 50));
        assertFalse("and no further",
                    ConnectionHandler.acceptWorkerFloor(ConnectionHandler.MAX_ACCEPT_WORKERS, 50));
    }

    /**
     * <p>An unset or nonsensical configured count asks for no floor at all, so the
     * pressure rule alone governs the pool.
     */
    @Test
    public void anUnsetCountAsksForNothing() {
        assertFalse(ConnectionHandler.acceptWorkerFloor(0, 0));
        assertFalse(ConnectionHandler.acceptWorkerFloor(0, -1));
    }

    /**
     * <p>The row names the setting change as the event and the worker as the
     * action, then the three counts on house segments with their units. It fits
     * one line at the widest plausible values, so it never spends a continuation
     * line on a pair of small numbers.
     */
    @Test
    public void theRowNamesTheChangeAndCarriesTheCounts() {
        String row = ConnectionHandler.acceptWorkerRaiseText(8, 4, 120);
        assertEquals("Accept worker count raised -> Starting one" +
                     " * Running: 4 of 8 * Queued: 120 SYNs", row);
        assertFalse(row, row.contains("\n"));
        assertTrue(row.length() + " chars", row.length() <= 100);
    }
}
