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
 * <p>The same class answers the two other questions a ceiling needs. Is the window the
 * per-peer ramp reached anywhere near the ceiling - measured live, a window of 153 against
 * a ceiling of 512, so the ceiling was a clamp nothing had reached. And is a bid-failure
 * count a share of the bidding rather than noise - 500 failures against 198,254 accepted
 * bids, a quarter of one per cent, which the rule read as a reason to grow every cycle.
 * Together those three decide whether the ceiling climbs, holds, or comes back down; the
 * live router had it climbing with nothing to clamp and no way back, because the only
 * reachable shrink asked for a round trip over 500ms and this router was confirming 77ms.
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

    /** <p>The ceiling the live router reached by the end of the measured session. */
    private static final int LIVE_CAP = 512;

    /** <p>Average window the per-peer ramp had granted, as the transport reported it. */
    private static final double LIVE_WINDOW_GRANTED = 153;

    /** <p>Messages in transit to a peer when another send was accepted. */
    private static final double LIVE_IN_FLIGHT_AT_ACCEPT = 3.5;

    /** <p>Bid failures recorded in the live session. */
    private static final double LIVE_BID_FAILS = 500;

    /** <p>Bids a transport accepted in the live session. */
    private static final double LIVE_BID_ACCEPTS = 198_254;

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

    /**
     * <p>A window the ramp never brought near the ceiling means the ceiling is clamping
     * nothing, and this is the live state: a 153-message window under a 512-message
     * ceiling, with the ceiling still climbing every cycle.
     */
    @Test
    public void aWindowFarBelowTheCeilingReachesNothing() {
        assertFalse(Tuner.windowReachesTheCap(LIVE_WINDOW_GRANTED, LIVE_CAP));
        assertFalse(Tuner.windowReachesTheCap(0, LIVE_CAP));
        assertFalse(Tuner.windowReachesTheCap(Double.NaN, LIVE_CAP));
    }

    /**
     * <p>A ramp that has reached half the ceiling is being held by it - the peer's own
     * ACK-driven widening has run into the clamp - and raising the clamp is then the
     * answer the parameter exists for.
     */
    @Test
    public void aWindowRampedUpToTheCeilingReachesIt() {
        assertTrue(Tuner.windowReachesTheCap(LIVE_CAP * Tuner.WINDOW_CAP_FRACTION, LIVE_CAP));
        assertTrue(Tuner.windowReachesTheCap(LIVE_CAP, LIVE_CAP));
        assertTrue(Tuner.windowReachesTheCap(600, LIVE_CAP));
    }

    /**
     * <p>A quarter of one per cent of bids failing is a router talking to peers it cannot
     * reach, not a shortage of transport capacity: this is the live 500 failures against
     * 198,254 accepted bids that grew the ceiling on every cycle of the session.
     */
    @Test
    public void aNegligibleShareOfBidFailuresIsNotASignal() {
        assertFalse(Tuner.bidFailuresAreASignal(LIVE_BID_FAILS, LIVE_BID_ACCEPTS));
        assertFalse(Tuner.bidFailuresAreASignal(100, 100_000));
    }

    /**
     * <p>Failures that are a real share of the bidding say no transport had room, and
     * more parallelism per peer is then worth trying.
     */
    @Test
    public void aRealShareOfBidFailuresIsASignal() {
        assertTrue(Tuner.bidFailuresAreASignal(500, 5_000));
        assertTrue(Tuner.bidFailuresAreASignal(20.41, 1_000));
        assertFalse(Tuner.bidFailuresAreASignal(20.4, 1_000));
    }

    /**
     * <p>A failure count with no denominator is not a rate, and the count on its own is
     * what read as a signal in every cycle. No failures is not a signal either.
     */
    @Test
    public void aBidFailureCountNeedsADenominator() {
        assertFalse(Tuner.bidFailuresAreASignal(LIVE_BID_FAILS, Double.NaN));
        assertFalse(Tuner.bidFailuresAreASignal(LIVE_BID_FAILS, 0));
        assertFalse(Tuner.bidFailuresAreASignal(0, LIVE_BID_ACCEPTS));
        assertFalse(Tuner.bidFailuresAreASignal(Double.NaN, LIVE_BID_ACCEPTS));
    }

    /**
     * <p>The live state that had no way back: 3.5 messages in flight against a 512-message
     * ceiling, a window nobody reached, and nothing refused. The ceiling has to come down,
     * and it has to come down at a 77ms round trip - the old branch required over 500ms,
     * so a healthy router could only ever climb.
     */
    @Test
    public void anIdleCeilingComesBackDownOnAFastPath() {
        assertTrue(Tuner.capIsFarAboveDemand(LIVE_IN_FLIGHT_AT_ACCEPT, LIVE_WINDOW_GRANTED,
                                             LIVE_CAP, false));
    }

    /**
     * <p>A ceiling peers are using is not idle: in flight near it, or a ramp that has
     * reached it, both hold it where it is.
     */
    @Test
    public void aCeilingPeersReachIsNotIdle() {
        assertFalse(Tuner.capIsFarAboveDemand(200, LIVE_WINDOW_GRANTED, LIVE_CAP, false));
        assertFalse(Tuner.capIsFarAboveDemand(LIVE_IN_FLIGHT_AT_ACCEPT, 400, LIVE_CAP, false));
    }

    /**
     * <p>Refusals at a depth this ceiling governs are the reason to keep it up, whatever
     * the average in-flight depth says.
     */
    @Test
    public void refusalsAtTheCeilingKeepItUp() {
        assertFalse(Tuner.capIsFarAboveDemand(LIVE_IN_FLIGHT_AT_ACCEPT, LIVE_WINDOW_GRANTED,
                                             LIVE_CAP, true));
    }

    /**
     * <p>No reading of what peers send is not a reading of an idle ceiling - the router may
     * simply have sent nothing yet, and a ceiling lowered on no evidence is a guess.
     */
    @Test
    public void anUnknownInFlightDepthShrinksNothing() {
        assertFalse(Tuner.capIsFarAboveDemand(Double.NaN, LIVE_WINDOW_GRANTED, LIVE_CAP, false));
    }

    /**
     * <p>The three shares have to leave a hold band between them: the window gate sits
     * above the idle gate, so a ceiling neither grows nor shrinks while peers sit between
     * the two, and a rule that grew at 30% and shrank at 40% would oscillate every cycle.
     */
    @Test
    public void theSharesLeaveAHoldBand() {
        assertTrue("idle share " + Tuner.IDLE_CAP_FRACTION + " must sit below window share "
                   + Tuner.WINDOW_CAP_FRACTION,
                   Tuner.IDLE_CAP_FRACTION < Tuner.WINDOW_CAP_FRACTION);
        assertTrue(Tuner.WINDOW_CAP_FRACTION > 0 && Tuner.WINDOW_CAP_FRACTION < 1);
        assertTrue(Tuner.IDLE_CAP_FRACTION > 0 && Tuner.IDLE_CAP_FRACTION < 1);
        assertTrue(Tuner.BID_FAIL_FRACTION > 0 && Tuner.BID_FAIL_FRACTION < 1);
    }
}
