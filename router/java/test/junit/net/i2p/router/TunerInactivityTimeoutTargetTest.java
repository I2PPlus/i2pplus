package net.i2p.router;

import static org.junit.Assert.*;

import org.junit.Test;

/**
 * <p>Tests the pure streaming inactivity-timeout policy
 * {@link Tuner#nextInactivityTimeoutMs(int, double, boolean, int, int, int, int)},
 * extracted from {@code InactivityTimeoutParam#computeTarget}.
 *
 * <p>The regression this pins: the policy read the transport RTT
 * ({@code udp.sendConfirmTime}, 80-107ms live) as the signal for how long a
 * stream may stay silent, and tightened whenever that figure sat below 5,000ms.
 * It always did, so the timeout walked to its 120s floor and stayed there on a
 * router whose completed streams ran at 1,407ms. The policy now targets a number
 * of round trips of the completed-stream RTT, and holds when there is no
 * completed stream to measure instead of substituting the transport figure.
 *
 * <p>The second regression, same shape through the new signal: a live router on
 * 2026-12-15 reported a completed-stream RTT of 891ms, under the 1.2s the 120s
 * floor implies, so the product still sat below the floor and the value was
 * walked down again - 300,000 to 180,000ms in 36 minutes, heading for 120,000 -
 * while {@code Connection} closed 1,265 streams that had gone silent for the
 * window. A round trip says how fast a break could be noticed, not how long the
 * application stays quiet, so the shipped default is the shortest window the
 * product may ask for.
 *
 * @since 0.9.72+
 */
public class TunerInactivityTimeoutTargetTest {

    /** <p>The param's own bracket: 120s floor, 600s ceiling, 30s per cycle. */
    private static final int MIN = 120_000;
    private static final int MAX = 600_000;
    private static final int STEP = 30_000;

    /** <p>The value the parameter ships with, the floor the RTT product may ask for. */
    private static final int DEFAULT = 300_000;

    /**
     * <p>One instance per test method, as JUnit builds a fresh test object for each
     * one. The policy under test is static and holds no state.
     *
     * @since 0.9.72+
     */
    public TunerInactivityTimeoutTargetTest() {}

    /**
     * <p>The shipped bracket is the multiple: the floor, the default and the ceiling
     * are {@value Tuner#INACTIVITY_RTT_ROUNDS} round trips at 1.2s, 3s and 6s.
     */
    @Test
    public void multipleMatchesTheShippedBracket() {
        assertEquals(1_200, MIN / Tuner.INACTIVITY_RTT_ROUNDS);
        assertEquals(3_000, DEFAULT / Tuner.INACTIVITY_RTT_ROUNDS);
        assertEquals(6_000, MAX / Tuner.INACTIVITY_RTT_ROUNDS);
    }

    /**
     * <p>No completed stream is no signal. The old code fell back to the transport
     * send-confirm time here, and that fallback is what pinned the timeout.
     */
    @Test
    public void noCompletedStreamHoldsTheValue() {
        assertEquals(DEFAULT, Tuner.nextInactivityTimeoutMs(DEFAULT, Double.NaN, false,
                                                            MIN, MAX, STEP, DEFAULT));
        // and a zero or negative sample is the same absence, not "very fast"
        assertEquals(DEFAULT, Tuner.nextInactivityTimeoutMs(DEFAULT, 0, false, MIN, MAX, STEP,
                                                            DEFAULT));
        assertEquals(DEFAULT, Tuner.nextInactivityTimeoutMs(DEFAULT, -1, false, MIN, MAX, STEP,
                                                            DEFAULT));
    }

    /**
     * <p>The measured live case: an 891ms completed-stream RTT implies 89,100ms,
     * under the band's 120s floor, and the cycle holds at the shipped default
     * instead of pressing the window down. The old rule walked this value from
     * 300,000 to 180,000 in 36 minutes and was heading for the floor.
     */
    @Test
    public void aHealthyRoundTripHoldsTheShippedWindow() {
        assertEquals(DEFAULT, Tuner.nextInactivityTimeoutMs(DEFAULT, 891, false, MIN, MAX, STEP,
                                                            DEFAULT));
        int value = DEFAULT;
        for (int cycle = 0; cycle < 40; cycle++)
            value = Tuner.nextInactivityTimeoutMs(value, 891, false, MIN, MAX, STEP, DEFAULT);
        assertEquals(DEFAULT, value);
    }

    /**
     * <p>A window a previous cycle or a previous build left under the shipped
     * default climbs back one step per cycle: the live router's persisted value was
     * 120,000, and the rule that put it there is gone, so the recovery is bounded
     * by the same step that would have tightened it.
     */
    @Test
    public void aStaleWindowBelowTheDefaultClimbsBack() {
        assertEquals(MIN + STEP, Tuner.nextInactivityTimeoutMs(MIN, 891, false, MIN, MAX, STEP,
                                                               DEFAULT));
        int value = MIN;
        for (int cycle = 0; cycle < 20; cycle++)
            value = Tuner.nextInactivityTimeoutMs(value, 891, false, MIN, MAX, STEP, DEFAULT);
        assertEquals(DEFAULT, value);
    }

    /** <p>A slow stream relaxes the timeout one step per cycle. */
    @Test
    public void slowStreamsRelaxTheTimeoutOneStep() {
        // 3.5s streams imply 350,000ms, one step above the default
        assertEquals(DEFAULT + STEP, Tuner.nextInactivityTimeoutMs(DEFAULT, 3_500, false,
                                                                   MIN, MAX, STEP, DEFAULT));
    }

    /**
     * <p>Repeated cycles land on the implied target rather than walking past it or
     * stopping short of it: 4,200ms streams imply 420,000ms, exactly ten steps above
     * the band floor.
     */
    @Test
    public void repeatedCyclesLandOnTheTarget() {
        int value = MIN;
        for (int cycle = 0; cycle < 20; cycle++)
            value = Tuner.nextInactivityTimeoutMs(value, 4_200, false, MIN, MAX, STEP, DEFAULT);
        assertEquals(420_000, value);
    }

    /**
     * <p>A fast stream relaxes nothing and tightens only to the shipped default, not
     * to the band floor: the window is how long the application on the other end
     * may stay quiet, and an IRC keepalive at about two minutes never arrives when
     * the transport has already closed the stream.
     */
    @Test
    public void fastStreamsTightenToTheDefaultAndStop() {
        int value = MAX;
        for (int cycle = 0; cycle < 30; cycle++)
            value = Tuner.nextInactivityTimeoutMs(value, 500, false, MIN, MAX, STEP, DEFAULT);
        assertEquals(DEFAULT, value);
        assertEquals(DEFAULT, Tuner.nextInactivityTimeoutMs(DEFAULT, 500, false, MIN, MAX, STEP,
                                                            DEFAULT));
    }

    /**
     * <p>The dead zone is strictly under one step, so a target exactly one step away
     * is landed on: without that, the shipped default would be unreachable from
     * above once a slow path had raised the window.
     */
    @Test
    public void oneStepAwayMovesAndLands() {
        assertEquals(DEFAULT, Tuner.nextInactivityTimeoutMs(DEFAULT + STEP, 500, false,
                                                            MIN, MAX, STEP, DEFAULT));
        // and strictly inside the dead zone it holds
        assertEquals(DEFAULT + 10_000, Tuner.nextInactivityTimeoutMs(DEFAULT + 10_000, 500,
                                                                     false, MIN, MAX, STEP,
                                                                     DEFAULT));
    }

    /** <p>A stream RTT past the bracket's ceiling still cannot exceed the ceiling. */
    @Test
    public void targetIsClampedToTheCeiling() {
        assertEquals(MAX, Tuner.nextInactivityTimeoutMs(MAX, 60_000, false, MIN, MAX, STEP,
                                                        DEFAULT));
        assertEquals(MAX, Tuner.nextInactivityTimeoutMs(MAX - STEP, 60_000, false, MIN, MAX, STEP,
                                                        DEFAULT));
        assertEquals(MAX, Tuner.nextInactivityTimeoutMs(MAX, 120_000, false, MIN, MAX, STEP,
                                                        DEFAULT));
    }

    /**
     * <p>Retransmitting streams hold the cycle: the RTT sample is inflated by the
     * retransmit waits themselves, so it cannot say which way to move.
     */
    @Test
    public void lossyCycleHolds() {
        assertEquals(MIN, Tuner.nextInactivityTimeoutMs(MIN, 3_000, true, MIN, MAX, STEP, DEFAULT));
        assertEquals(DEFAULT, Tuner.nextInactivityTimeoutMs(DEFAULT, 500, true, MIN, MAX, STEP,
                                                            DEFAULT));
    }

    /** <p>One cycle never moves more than one step, whatever the RTT. */
    @Test
    public void movementIsBoundedByOneStep() {
        for (int rtt = 100; rtt <= 30_000; rtt += 100) {
            int next = Tuner.nextInactivityTimeoutMs(DEFAULT, rtt, false, MIN, MAX, STEP, DEFAULT);
            assertTrue("rtt " + rtt + " moved to " + next, Math.abs(next - DEFAULT) <= STEP);
            assertTrue("rtt " + rtt + " out of bracket: " + next, next >= MIN && next <= MAX);
        }
    }

    /**
     * <p>The band's own floor is still the operator's, not the rule's: a default
     * pinned below the band floor is raised to it, and then the product may drive
     * the window all the way down there. Someone who sets a short window on purpose
     * gets it; the rule simply never picks one.
     */
    @Test
    public void aPinnedDefaultBelowTheBandFloorStillReachesIt() {
        assertEquals(MIN, Tuner.nextInactivityTimeoutMs(MIN + STEP, 500, false, MIN, MAX, STEP,
                                                        60_000));
        int value = MIN + STEP;
        for (int cycle = 0; cycle < 20; cycle++)
            value = Tuner.nextInactivityTimeoutMs(value, 500, false, MIN, MAX, STEP, 60_000);
        assertEquals(MIN, value);
    }

    /**
     * <p>The old policy's shape, for contrast: on the transport RTT it had one
     * direction, so any value above the floor walked down. The new policy holds at
     * the shipped default on the same router and moves up when a path is slow.
     */
    @Test
    public void transportRttNoLongerDrivesTheDecision() {
        // 107ms of transport RTT used to mean "tighten"; as a stream RTT it means
        // "hold the shipped window", so nothing walks below it
        assertEquals(DEFAULT, Tuner.nextInactivityTimeoutMs(DEFAULT, 107, false, MIN, MAX, STEP,
                                                            DEFAULT));
        // and a genuinely slow stream has a way to be heard
        assertTrue(Tuner.nextInactivityTimeoutMs(DEFAULT, 5_000, false, MIN, MAX, STEP, DEFAULT)
                   > DEFAULT);
    }
}
