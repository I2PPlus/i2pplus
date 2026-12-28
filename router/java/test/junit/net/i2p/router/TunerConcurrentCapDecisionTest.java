package net.i2p.router;

import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import org.junit.Test;

/**
 * <p>Whether a UDP concurrency refusal says the global per-peer ceiling is the limit.
 *
 * <p>{@code udp.rejectConcurrentActive} records one peer's outbound queue depth at the
 * moment that peer was refused, and the refusal is issued against the peer's own
 * per-peer limit - it starts at 64 and is ramped by ACKs - which reaches the global
 * ceiling this Tuner parameter sets only under sustained load. Measured on a live
 * router the ceiling was pinned at its band maximum of 1,024 for every one of 64
 * cycles, while accepted sends averaged 2.3 messages in flight and a refusal happened
 * at a depth of 70: the growth rule read the depth stat as if it were a count of
 * refusals, so any refusal at all pushed the ceiling up a step, and the ceiling sat
 * fifteen times above the depth that caused the refusal.
 *
 * <p>The gate below asks the question the ceiling can actually answer: did the
 * refusals happen near the ceiling?
 *
 * @since 0.9.72+
 */
public class TunerConcurrentCapDecisionTest {

    /**
     * <p>Runs the decision cases; the helper under test is static and pure, so the
     * instance holds no state.
     */
    public TunerConcurrentCapDecisionTest() {
    }

    /** <p>The ceiling the live router was pinned at, in messages per peer. */
    private static final int PINNED_CAP = 1_024;

    /** <p>The queue depth at which the live router's refusals happened. */
    private static final double MEASURED_REFUSAL_DEPTH = 70;

    /**
     * <p>A refusal at a depth far below the ceiling is the peer's own limit and the
     * ceiling cannot relieve it: this is the live state that held the ceiling at its
     * band maximum for 64 cycles straight.
     */
    @Test
    public void aRefusalFarBelowTheCeilingDoesNotBindIt() {
        assertFalse(Tuner.rejectionsBindTheCap(MEASURED_REFUSAL_DEPTH, PINNED_CAP));
        assertFalse(Tuner.rejectionsBindTheCap(1, PINNED_CAP));
    }

    /**
     * <p>A refusal at a depth near the ceiling is the ceiling turning the peer away,
     * and raising it is the answer the rule was written for.
     */
    @Test
    public void aRefusalNearTheCeilingBindsIt() {
        assertTrue(Tuner.rejectionsBindTheCap(900, PINNED_CAP));
        assertTrue(Tuner.rejectionsBindTheCap(PINNED_CAP, PINNED_CAP));
    }

    /**
     * <p>No refusals at all is not a finding: the stat has no reading when nothing was
     * refused, and a NaN must not be read as a zero-depth refusal or as a refusal.
     */
    @Test
    public void noRefusalsBindNothing() {
        assertFalse(Tuner.rejectionsBindTheCap(Double.NaN, PINNED_CAP));
        assertFalse(Tuner.rejectionsBindTheCap(0, PINNED_CAP));
    }

    /**
     * <p>The fraction is a share of the ceiling, so it follows the ceiling: a peer
     * refused at 30 messages against a 64-message ceiling is close to it, and the same
     * depth against the live 1,024 is not.
     */
    @Test
    public void theGateFollowsTheCeiling() {
        assertTrue(Tuner.rejectionsBindTheCap(30, 64));
        assertFalse(Tuner.rejectionsBindTheCap(30, PINNED_CAP));
    }

    /**
     * <p>The gate sits at a share of the ceiling, strictly above it, and inside the
     * band - a fraction of 1 would only fire once the ceiling is already reached, and
     * 0 would put every refusal on the ceiling.
     */
    @Test
    public void theGateIsAShareOfTheCeiling() {
        double fraction = Tuner.REJECTION_CAP_FRACTION;
        assertTrue("the gate must be a share, got " + fraction,
                   fraction > 0 && fraction < 1);
        assertFalse(Tuner.rejectionsBindTheCap(PINNED_CAP * fraction, PINNED_CAP));
        assertTrue(Tuner.rejectionsBindTheCap(PINNED_CAP * fraction + 1, PINNED_CAP));
    }
}
