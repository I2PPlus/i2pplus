package net.i2p.router;

import static org.junit.Assert.*;

import org.junit.Test;

/**
 * <p>Tests the pure SYN send-allowance policy
 * {@link Tuner#computeSynResendsTarget(int, int, int, double, double, double)},
 * extracted from {@code MaxSynResendsParam#computeTarget}.
 *
 * <p>The regression this pins: the param read the UDP transport's send-confirm
 * time and the message layer's send-failure lifetime as its picture of the
 * handshake. Neither describes a SYN - they measure the transport under it - and
 * live on 2026-12-11 they sat at 114ms and 587ms against gates of 7,000ms and
 * 8,000ms while 78 connects in ten minutes ended unanswered. The param now reads
 * the handshake's own counters: the probes a give-up actually spent and the time
 * a failed connect took, so it raises only for a peer that was silent through
 * every probe already allowed, and stops when the wait itself is the cost.
 *
 * @since 0.9.72+
 */
public class TunerSynPatienceTargetTest {

    /** <p>The param's own bracket: 3 sends floor, 16 sends ceiling, 1 send per cycle. */
    private static final int MAX = 16;
    private static final int STEP = 1;

    /** <p>The streaming default the allowance converges back to. */
    private static final int DEFAULT = Tuner.DEFAULT_MAX_SYN_SENDS;

    /**
     * <p>One instance per test method, as JUnit builds a fresh test object for each
     * one. The policy under test is static and holds no state.
     *
     * @since 0.9.72+
     */
    public TunerSynPatienceTargetTest() {}

    /**
     * <p>The live case of 2026-12-11: connects failing, but every give-up spent 8.0
     * probes against an allowance of 12, so the allowance was not the bound and
     * raising it would have changed nothing.
     */
    @Test
    public void unspentAllowanceIsNotRaised() {
        assertEquals(12, Tuner.computeSynResendsTarget(12, MAX, STEP, 11, 8.0, 13_388));
        // and it is not cut either - 8 probes is above half of 12
        assertEquals(12, Tuner.computeSynResendsTarget(12, MAX, STEP, 1, 6.1, 16_000));
    }

    /**
     * <p>A peer silent through every probe the allowance allows is the case the
     * allowance exists for: one send more per cycle, while the wait for the
     * verdict is still short.
     */
    @Test
    public void exhaustedAllowanceRaisesWhileTheWaitIsShort() {
        assertEquals(13, Tuner.computeSynResendsTarget(12, MAX, STEP, 11, 12.0, 16_000));
        // exactly the allowance counts as spent, one probe short does not
        assertEquals(12, Tuner.computeSynResendsTarget(12, MAX, STEP, 11, 11.9, 16_000));
    }

    /**
     * <p>Past the patience ceiling the handshake is already waiting long enough that
     * more probes buy time, not results, however many of them went unanswered.
     */
    @Test
    public void patientHandshakeStopsTheRaise() {
        assertEquals(12, Tuner.computeSynResendsTarget(12, MAX, STEP, 11, 12.0,
                                                       Tuner.SYN_PATIENCE_CEILING_MS));
        assertEquals(12, Tuner.computeSynResendsTarget(12, MAX, STEP, 11, 12.0, 60_000));
    }

    /** <p>The ceiling the streaming setter accepts is never crossed by a raise. */
    @Test
    public void raiseStopsAtTheCeiling() {
        assertEquals(MAX, Tuner.computeSynResendsTarget(MAX, MAX, STEP, 40, 16.0, 20_000));
    }

    /**
     * <p>A path that spends half the allowance or less hands the unused half back,
     * and never below the streaming default.
     */
    @Test
    public void unusedAllowanceIsHandedBack() {
        assertEquals(15, Tuner.computeSynResendsTarget(16, MAX, STEP, 11, 8.0, 16_000));
        // half of 12 is the boundary, and the floor of the shrink is the default
        assertEquals(12, Tuner.computeSynResendsTarget(12, MAX, STEP, 11, 6.0, 16_000));
        assertEquals(DEFAULT, Tuner.computeSynResendsTarget(DEFAULT, MAX, STEP, 11, 1.0, 4_000));
    }

    /**
     * <p>No failed connect converges back to the streaming default from either
     * side, with or without probe evidence.
     */
    @Test
    public void healthyPathConvergesToTheDefault() {
        assertEquals(15, Tuner.computeSynResendsTarget(16, MAX, STEP, 0, Double.NaN, Double.NaN));
        assertEquals(DEFAULT, Tuner.computeSynResendsTarget(DEFAULT, MAX, STEP,
                                                            0, Double.NaN, Double.NaN));
        // and from below the default it walks back up, one send per cycle
        assertEquals(11, Tuner.computeSynResendsTarget(10, MAX, STEP, 0, Double.NaN, Double.NaN));
    }

    /**
     * <p>No handshake gave up in the window, so there is no probe figure: failing
     * connects alone do not move the allowance. This is the case that would
     * ratchet the value up on a stat that cannot say whether the probes were spent.
     */
    @Test
    public void noProbeEvidenceHoldsTheValue() {
        assertEquals(12, Tuner.computeSynResendsTarget(12, MAX, STEP, 11, Double.NaN, 13_388));
        assertEquals(12, Tuner.computeSynResendsTarget(12, MAX, STEP, 11, 0, 13_388));
    }

    /**
     * <p>A missing time-to-failure sample is not "instantaneous failure": the
     * patience ceiling does not fire, and the decision rests on the probes.
     */
    @Test
    public void missingFailureTimeDoesNotFakePatience() {
        assertEquals(13, Tuner.computeSynResendsTarget(12, MAX, STEP, 11, 12.0, Double.NaN));
    }
}
