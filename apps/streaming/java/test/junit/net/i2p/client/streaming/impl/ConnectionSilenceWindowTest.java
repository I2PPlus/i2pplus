package net.i2p.client.streaming.impl;

import static org.junit.Assert.*;

import org.junit.Test;

/**
 * <p>Pins the remote-silence window that ends a stream held open for a recovery, so
 * that bound cannot land inside the recovery it is waiting for.
 *
 * <p>A stream whose head-of-line packet has exhausted its resend budget is held
 * open while the remote is still audible, and the hold's terminal bound is the
 * remote going silent for one inactivity window. The recovery it waits for is
 * bounded by {@link Connection#HOL_DEADLINE_MS}, and the two numbers were the
 * same: the Tuner parks {@code i2p.streaming.inactivityTimeout} at its 120s floor
 * and the deadline is 120s, so the clock that ends the hold fires at the instant
 * the clock that says the recovery failed - leaving nothing for the round trip and
 * the retransmitted window the recovery itself needs. Measured on a live router on
 * 2026-12-06: RTT 591ms and 1.55s to emit one congestion window, so the recovery
 * envelope ran about 2.2s past the deadline the hold was sized on.
 *
 * @since 0.9.72+
 */
public class ConnectionSilenceWindowTest {

    /**
     * <p>One instance per test method, as JUnit builds a fresh test object for each
     * one; the class holds no state.
     *
     * @since 0.9.72+
     */
    public ConnectionSilenceWindowTest() {}

    /**
     * <p>The floor is the head-of-line deadline plus this path's own round trip and
     * window emission time - the measured case, a 591ms path emitting a window in
     * 1,555ms.
     */
    @Test
    public void testFloorCoversTheDeadlinePlusThePathItself() {
        assertEquals(122_146L,
                     Connection.silenceRecoveryFloorMs(Connection.HOL_DEADLINE_MS, 591, 1555));
    }

    /**
     * <p>No path evidence is no extra time: with neither a round trip nor a pacing
     * rate measured, the floor is the deadline alone, which is still above the
     * Tuner's parked floor of 120s by nothing - the raise comes from the path.
     */
    @Test
    public void testNoPathEvidenceLeavesTheDeadlineAlone() {
        assertEquals(Connection.HOL_DEADLINE_MS,
                     Connection.silenceRecoveryFloorMs(Connection.HOL_DEADLINE_MS, 0, 0));
        assertEquals(Connection.HOL_DEADLINE_MS,
                     Connection.silenceRecoveryFloorMs(Connection.HOL_DEADLINE_MS, -1, -5));
    }

    /**
     * <p>A pathological sample cannot hold a stream open forever: the floor is
     * bounded by the ceiling the Tuner itself puts on the parameter.
     */
    @Test
    public void testFloorIsBoundedByTheParameterCeiling() {
        long floor = Connection.silenceRecoveryFloorMs(Connection.HOL_DEADLINE_MS,
                                                       600_000, 600_000);
        assertEquals(Connection.MAX_SILENCE_WINDOW_MS, floor);
        assertEquals("no deadline, no floor", 0,
                     Connection.silenceRecoveryFloorMs(0, 591, 1555));
    }

    /**
     * <p>The raise is one way. A configured window above the floor is the answer, and
     * a window the Tuner has parked at its floor is lifted to the floor this path
     * needs - the measured case, where both were 120s.
     */
    @Test
    public void testConfiguredWindowIsRaisedNeverLowered() {
        long floor = Connection.silenceRecoveryFloorMs(Connection.HOL_DEADLINE_MS, 591, 1555);
        assertEquals(122_146, Connection.effectiveSilenceWindowMs(120_000, 120_000, floor));
        assertEquals("a generous configured window stands",
                     300_000, Connection.effectiveSilenceWindowMs(300_000, 120_000, floor));
        assertEquals("no floor, the configured window is the window",
                     120_000, Connection.effectiveSilenceWindowMs(120_000, 120_000, 0));
    }

    /**
     * <p>A non-positive configured window still falls back to the protocol default
     * before the floor is applied - the substitution that keeps a zombie stream
     * from hanging until the creation-anchored backstop.
     */
    @Test
    public void testDisabledWindowFallsBackThenIsRaised() {
        long floor = Connection.silenceRecoveryFloorMs(Connection.HOL_DEADLINE_MS, 591, 1555);
        assertEquals(122_146, Connection.effectiveSilenceWindowMs(0, 120_000, floor));
        assertEquals(122_146, Connection.effectiveSilenceWindowMs(-1, 120_000, floor));
        assertEquals("fallback alone, no floor", 120_000,
                     Connection.effectiveSilenceWindowMs(0, 120_000, 0));
    }

    /**
     * <p>The floor must outrank the deadline it is sized from, or the raise buys
     * nothing: the whole point is that the silence bound lands after the recovery
     * envelope has run out.
     */
    @Test
    public void testTheWindowAlwaysOutlastsTheHeadOfLineDeadline() {
        long floor = Connection.silenceRecoveryFloorMs(Connection.HOL_DEADLINE_MS, 591, 1555);
        int window = Connection.effectiveSilenceWindowMs(120_000, 120_000, floor);
        assertTrue("window " + window + "ms must outlast the " + Connection.HOL_DEADLINE_MS +
                   "ms deadline", window > Connection.HOL_DEADLINE_MS);
        assertTrue("and stay inside the parameter ceiling",
                   window <= Connection.MAX_SILENCE_WINDOW_MS);
    }
}
