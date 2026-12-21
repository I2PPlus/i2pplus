package net.i2p.client.streaming.impl;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import org.junit.Test;

/**
 * <p>Tests the gate that decides which streams feed the retransmission ratio the
 * Tuner steers its streaming parameters from.
 *
 * <p>{@code stream.con.sendDuplicateSize / sendMessageSize} is that input, and it
 * gates 16 decisions. Measured on a live router 2026-12-21 it read 134 / 604 =
 * 0.222 against a {@code Tuner.STREAM_LOSSY_RATE} of 0.20, so lossy mode was on
 * continuously - but the streams producing it were not transfers. The router
 * closed 1,484 connections a minute having sent 2.412 messages each, 1.377 of them
 * third-or-later transmissions: handshakes and 2 KB fetches, retransmitting at
 * 57 %. The long-lived streams that were carrying data retransmitted 312 of 6,561
 * sends, 4.8 %.
 *
 * <p>The helper is static and stateless: testable without a running router.
 *
 * @since 0.9.72+
 */
public class PacketQueueDataPhaseTest {

    /** <p>Runs the phase-gate cases; it holds no state. */
    public PacketQueueDataPhaseTest() {}

    /**
     * <p>The floor is the floor: one message short of it is a handshake, on it is a
     * transfer. A boundary that drifts by one changes which streams the Tuner
     * listens to, so it is pinned rather than implied.
     */
    @Test
    public void floorIsTheBoundary() {
        assertFalse(PacketQueue.isDataPhase(PacketQueue.DATA_PHASE_MIN_MESSAGES - 1));
        assertTrue(PacketQueue.isDataPhase(PacketQueue.DATA_PHASE_MIN_MESSAGES));
    }

    /**
     * <p>A stream that has sent nothing has no retransmission rate, and the measured
     * population of closes - 2.412 messages each - sits far below the floor, which
     * is the whole point of the gate.
     */
    @Test
    public void measuredHandshakePopulationIsExcluded() {
        assertFalse(PacketQueue.isDataPhase(0));
        assertFalse(PacketQueue.isDataPhase(1));
        assertFalse(PacketQueue.isDataPhase(2));
        assertFalse("the measured mean close is 2.412 messages",
                    PacketQueue.isDataPhase(3));
        // The floor is more than ten times that mean, so an ordinary open-and-close
        // cannot reach it by being slightly larger than average.
        assertTrue(PacketQueue.DATA_PHASE_MIN_MESSAGES > 10 * 3);
    }

    /**
     * <p>A stream that has completed a round trip and filled a window is in the
     * population whose loss the parameters are meant to describe. The long-lived
     * streams measured on the live router sent thousands of messages each.
     */
    @Test
    public void transferPopulationIsIncluded() {
        assertTrue(PacketQueue.isDataPhase(PacketQueue.DATA_PHASE_MIN_MESSAGES + 1));
        assertTrue(PacketQueue.isDataPhase(100));
        assertTrue(PacketQueue.isDataPhase(6_561));
        assertTrue(PacketQueue.isDataPhase(Long.MAX_VALUE));
    }

    /**
     * <p>The floor has to cover a full initial window: a stream that has sent one
     * window has had a round trip acknowledged, which is the earliest point at
     * which a retransmission ratio says anything about the path. The shipped initial
     * window is 16 messages, and the floor is two of them.
     */
    @Test
    public void floorIsAtLeastOneInitialWindow() {
        assertTrue("the floor must cover a full initial window",
                   PacketQueue.DATA_PHASE_MIN_MESSAGES >=
                   ConnectionOptions.getInitialWindowSize());
        assertEquals("the floor is two shipped initial windows",
                     2 * ConnectionOptions.getInitialWindowSize(),
                     PacketQueue.DATA_PHASE_MIN_MESSAGES);
    }
}
