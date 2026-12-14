package net.i2p.client.streaming.impl;

import org.junit.Test;

import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

/**
 * <p>Pins the read-only SYN burst peek the accept path consults before it spends
 * an accept-queue slot.
 * <p>A hosted destination has one accept queue, shared by every peer connecting to
 * it, so one flooding peer's SYNs reset the other peers' handshakes - 203,050 of
 * those resets in 12.7 hours, none of them shed by the burst gate. The peek has to
 * answer the same
 * question the burst gate asks, and answer it without recording anything: a SYN
 * counted at the door and again inside {@code receiveConnection()} would push a
 * destination toward a ban twice as fast as the configured threshold means.
 */
public class ConnectionManagerSynBurstPeekTest {

    /** <p>The configured burst window, as {@code i2p.streaming.tempBanSynRate}. */
    private static final long WINDOW_MS = 1000L;

    /** <p>The configured threshold, as {@code i2p.streaming.tempBanSynBurst}. */
    private static final int BURST = 100;

    /**
     * <p>One instance per test method, as JUnit builds a fresh test object for each
     * one; the class carries no per-test state.
     *
     * @since 0.9.72+
     */
    public ConnectionManagerSynBurstPeekTest() {}

    /**
     * <p>A gate that is switched off cannot be mid-burst: a zero window or a zero
     * threshold means nothing is being counted, so the door guard stays out of the
     * way rather than shedding on a stale count.
     */
    @Test
    public void aDisabledGateIsNeverActive() {
        assertFalse(ConnectionManager.synBurstActive(500, 0L, 0L, BURST));
        assertFalse(ConnectionManager.synBurstActive(500, 0L, WINDOW_MS, 0));
    }

    /**
     * <p>An aged-out window is a fresh window: the gate re-arms at the next SYN,
     * so a destination that flooded ten minutes ago is not held out of the queue
     * now.
     */
    @Test
    public void anAgedWindowIsNotActive() {
        assertFalse(ConnectionManager.synBurstActive(500, WINDOW_MS, WINDOW_MS, BURST));
        assertFalse(ConnectionManager.synBurstActive(500, WINDOW_MS + 60_000L, WINDOW_MS, BURST));
    }

    /**
     * <p>Below the threshold the destination is simply busy, and the grace the gate
     * was built with says a busy legitimate peer is not punished.
     */
    @Test
    public void belowTheThresholdIsNotActive() {
        assertFalse(ConnectionManager.synBurstActive(BURST - 1, 500L, WINDOW_MS, BURST));
    }

    /**
     * <p>At the threshold the next SYN trips the gate - {@code synBurstTripped}
     * trips on {@code count > burst}, and this SYN has not been recorded into the
     * window yet, so {@code recorded == burst} is the trip seen one SYN early. The
     * door stops taking this peer's next SYN before it displaces another
     * destination's handshake.
     */
    @Test
    public void atTheThresholdIsActive() {
        assertTrue(ConnectionManager.synBurstActive(BURST, 500L, WINDOW_MS, BURST));
        assertTrue(ConnectionManager.synBurstActive(BURST + 400, 999L, WINDOW_MS, BURST));
    }
}
