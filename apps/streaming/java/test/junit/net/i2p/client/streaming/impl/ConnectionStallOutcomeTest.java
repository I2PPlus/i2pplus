package net.i2p.client.streaming.impl;

import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import org.junit.Test;

/**
 * <p>Recording that a stall episode spent its whole tunnel-rotation allowance without
 * forward ACK progress.
 *
 * <p>{@code stream.con.stallRotation} is one event per rotation, so it can only be
 * read as a rate - a measured router reported 6,389 rotations a minute against 626
 * stall episodes, and that says nothing about whether any rotation worked or how many
 * episodes ran out of options. The allowance is {@link Connection#STALL_ROTATION_MAX}
 * per episode, and {@link Connection#stallRotationDue(int, int, int, int, int, long, long, long)}
 * answers that threshold with a silent false, so the interesting event - six tunnels
 * tried, still stuck - was never recorded at all.
 *
 * <p>The predicate is pure, so no connection is required.
 *
 * @since 0.9.72+
 */
public class ConnectionStallOutcomeTest {

    /** <p>Runs the exhaustion cases; it holds no state. */
    public ConnectionStallOutcomeTest() {}

    /** <p>The live allowance, rotations per episode. */
    private static final int MAX = Connection.STALL_ROTATION_MAX;

    /** <p>Firings past the last rotation, enough to satisfy the spacing gate. */
    private static final int PAST_SPACING = Connection.STALL_ROTATION_PASSES;

    /**
     * <p>An episode that has not used its allowance has not exhausted it, and one
     * that has reports exactly once - the firing loop keeps running after the last
     * rotation, so without the guard every later firing would add an event and the
     * counter would measure firings, not episodes.
     */
    @Test
    public void theAllowanceIsReportedOnceWhenItRunsOut() {
        assertFalse(Connection.stallExhaustedNow(0, MAX, false));
        assertFalse(Connection.stallExhaustedNow(MAX - 1, MAX, false));
        assertTrue(Connection.stallExhaustedNow(MAX, MAX, false));
        // and every firing after that stays quiet
        assertFalse(Connection.stallExhaustedNow(MAX, MAX, true));
        assertFalse(Connection.stallExhaustedNow(MAX + 40, MAX, true));
    }

    /**
     * <p>The report fires on the same firing where the rotation gate first refuses, so
     * no episode can exhaust its allowance without being counted. This is the whole
     * point of the predicate: the refusal exists and the record of it did not.
     */
    @Test
    public void theReportFiresWhereTheRotationGateRefuses() {
        long now = 100_000L;
        for (int rotations = 0; rotations <= MAX; rotations++) {
            boolean due = Connection.stallRotationDue(PAST_SPACING * 4, 0, rotations,
                                                      Connection.STALL_ROTATION_PASSES, MAX,
                                                      now, 0L,
                                                      Connection.STALL_ROTATION_MIN_SPACING_MS);
            if (rotations < MAX) {
                assertTrue("rotations=" + rotations, due);
                assertFalse(Connection.stallExhaustedNow(rotations, MAX, false));
            } else {
                assertFalse("the cap must refuse at " + MAX, due);
                assertTrue(Connection.stallExhaustedNow(rotations, MAX, false));
            }
        }
    }

    /**
     * <p>An allowance of zero is exhausted immediately - the router has disabled
     * rotation, and every episode should say so rather than report nothing. A
     * negative allowance cannot happen but must not stall the report either.
     */
    @Test
    public void aDisabledAllowanceIsExhaustedAtOnce() {
        assertTrue(Connection.stallExhaustedNow(0, 0, false));
        assertTrue(Connection.stallExhaustedNow(0, -1, false));
    }

    /**
     * <p>The allowance is a real constant, and the per-episode counters are only
     * meaningful while it is above one: at one rotation the outcome distribution and
     * the exhaustion counter describe the same single event.
     */
    @Test
    public void theAllowanceLeavesRoomForMoreThanOneTry() {
        assertTrue("STALL_ROTATION_MAX must exceed 1, was " + MAX, MAX > 1);
    }
}
