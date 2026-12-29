package net.i2p.router;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertTrue;

import org.junit.Test;

import net.i2p.router.transport.udp.PeerState;

/**
 * <p>Tests the pure decision ladders for the UDP retransmit floor and ceiling,
 * {@link Tuner#udpMaxRtoTarget} and {@link Tuner#udpMinRtoTarget}, extracted from
 * {@code UdpMaxRtoParam#computeTarget} and {@code MinRTOParam#computeTarget}.
 *
 * <p>What they pin down is the shape of a decrease. Both ladders used to answer a
 * severe-streaming-loss signal by returning the band minimum outright, and on the
 * ceiling that was measured rewriting 60,000 ms to 3,000 ms in one cycle: 57 seconds
 * of every live peer's retransmit schedule at once, past the 1,000 ms step and the
 * 12% dead band the parameter carries to stop exactly that. A decrease is therefore
 * bounded at three steps a cycle here, and the floor has to stay reachable by
 * walking, not by jumping.
 *
 * @since 0.9.72+
 */
public class TunerUdpRtoLadderTest {

    /**
     * <p>Runs the ladder helpers; every test drives a static, so the instance carries
     * no state.
     */
    public TunerUdpRtoLadderTest() {
    }

    /** <p>The ceiling's band and step, as {@code UdpMaxRtoParam} is constructed.</p> */
    private static final int CEIL_MIN = PeerState.MAX_RTO_FLOOR;
    private static final int CEIL_MAX = PeerState.MAX_RTO_CEILING;
    private static final int CEIL_STEP = 1000;

    /** <p>The floor's band and step, as {@code MinRTOParam} is constructed.</p> */
    private static final int FLOOR_MIN = PeerState.MIN_RTO_FLOOR;
    private static final int FLOOR_MAX = PeerState.MIN_RTO_CEILING;
    private static final int FLOOR_STEP = 50;

    /** <p>A peer-set window sitting at the collapsed size, in bytes.</p> */
    private static final double COLLAPSED_WINDOW = Tuner.CONGESTED_CWIN_BYTES;

    /** <p>A peer-set window above the collapsed size, so no collapse is read.</p> */
    private static final double HEALTHY_WINDOW = 40_000d;

    /** <p>A congestion event at a collapsed window, so congestion is read.</p> */
    private static final double CONGESTED_AT_SMALL_WINDOW = 4_000d;

    /**
     * <p>Runs the ceiling ladder with every signal absent except the ones a case
     * names, so a failure points at the branch under test and not at a stray signal.
     *
     * @param current the ceiling being adjusted, in ms
     * @return the target for those inputs
     */
    private static int ceiling(int current) {
        return Tuner.udpMaxRtoTarget(current, CEIL_MIN, CEIL_MAX, CEIL_STEP,
                                     Double.NaN, Double.NaN, Double.NaN,
                                     Double.NaN, Double.NaN, Double.NaN);
    }

    // ----- the shape of a severe-loss decrease -----

    /**
     * <p>A death spiral tightens the ceiling by three steps, not to the band
     * minimum: the measured jump this replaces moved 60,000 to 3,000 ms in one pass.
     */
    @Test
    public void deathSpiralTightensByStepsNotToTheFloor() {
        assertEquals(60_000 - CEIL_STEP * 3,
                     Tuner.udpMaxRtoTarget(60_000, CEIL_MIN, CEIL_MAX, CEIL_STEP,
                                           Double.NaN, Double.NaN, HEALTHY_WINDOW,
                                           Double.NaN, Double.NaN,
                                           Tuner.STREAM_SEVERE_LOSS_RATE));
    }

    /**
     * <p>The floor is still reachable from the shipped default - the branch is
     * emergency-fast, it is just bounded. Three steps a cycle reaches it from
     * 60,000 ms in 19 cycles, about 95s on the fast cycle.
     */
    @Test
    public void deathSpiralReachesTheFloorByWalking() {
        int value = 60_000;
        int passes = 0;
        while (value > CEIL_MIN && passes < 64) {
            value = Tuner.udpMaxRtoTarget(value, CEIL_MIN, CEIL_MAX, CEIL_STEP,
                                          Double.NaN, Double.NaN, HEALTHY_WINDOW,
                                          Double.NaN, Double.NaN,
                                          Tuner.STREAM_SEVERE_LOSS_RATE);
            passes++;
        }
        assertEquals(CEIL_MIN, value);
        assertTrue("passes " + passes, passes >= 19);
    }

    /**
     * <p>No single pass may move the ceiling further than three steps, whatever the
     * signal mix: the step and the dead band are the only brakes the transport has
     * on how fast every peer's retransmit timer can be rewritten.
     */
    @Test
    public void onePassNeverMovesTheCeilingMoreThanThreeSteps() {
        double[] rtts = {Double.NaN, 200d, 4000d, 9000d};
        double[] windows = {Double.NaN, COLLAPSED_WINDOW, HEALTHY_WINDOW};
        double[] congCwin = {Double.NaN, CONGESTED_AT_SMALL_WINDOW, 60_000d};
        double[] losses = {Double.NaN, 0.05d, Tuner.STREAM_SEVERE_LOSS_RATE};
        for (double rtt : rtts) {
            for (double window : windows) {
                for (double cong : congCwin) {
                    for (double loss : losses) {
                        for (int current = CEIL_MIN; current <= CEIL_MAX; current += 30_000) {
                            int target = Tuner.udpMaxRtoTarget(current, CEIL_MIN, CEIL_MAX,
                                                               CEIL_STEP, rtt, 1d, window,
                                                               cong, current * 4d, loss);
                            int moved = Math.abs(target - current);
                            assertTrue("moved " + moved + " from " + current,
                                       moved <= CEIL_STEP * 3);
                        }
                    }
                }
            }
        }
    }

    /** <p>The floor ladder is stepped for the same reason as the ceiling's.</p> */
    @Test
    public void minRtoDeathSpiralIsStepped() {
        assertEquals(500 - FLOOR_STEP * 3,
                     Tuner.udpMinRtoTarget(500, FLOOR_MIN, FLOOR_MAX, FLOOR_STEP,
                                           Double.NaN, 9000d, HEALTHY_WINDOW,
                                           Double.NaN, Double.NaN,
                                           Tuner.STREAM_SEVERE_LOSS_RATE));
    }

    /**
     * <p>Severe streaming loss outranks the raise-to-avoid-storms branch, so a
     * router retransmitting heavily pulls its timers in rather than loosening them.
     */
    @Test
    public void minRtoDeathSpiralOutranksTheRaiseBranch() {
        int without = Tuner.udpMinRtoTarget(500, FLOOR_MIN, FLOOR_MAX, FLOOR_STEP,
                                            Double.NaN, 9000d, HEALTHY_WINDOW,
                                            Double.NaN, Double.NaN, Double.NaN);
        assertEquals(500 + FLOOR_STEP, without);
        assertTrue(Tuner.udpMinRtoTarget(500, FLOOR_MIN, FLOOR_MAX, FLOOR_STEP,
                                         Double.NaN, 9000d, HEALTHY_WINDOW,
                                         Double.NaN, Double.NaN,
                                         Tuner.STREAM_SEVERE_LOSS_RATE) < 500);
    }

    // ----- the other branches, unchanged in meaning -----

    /**
     * <p>The floor cannot ratchet past what the measured RTT justifies. Measured on a
     * live router: confirm RTT 131ms, a retransmit in every one of 3,571 samples, and
     * the floor at 1,000ms - 7.6x the RTT - with the raise branch firing every cycle
     * because a router with 2,500 active peers always has a retransmit to see.
     */
    @Test
    public void floorAboveTheRttBoundWalksDown() {
        assertEquals(524, Tuner.rttJustifiedFloorCeiling(131d, FLOOR_MIN, FLOOR_MAX));
        assertEquals(1_000 - FLOOR_STEP * 3,
                     Tuner.udpMinRtoTarget(1_000, FLOOR_MIN, FLOOR_MAX, FLOOR_STEP,
                                           131d, 3_571d, HEALTHY_WINDOW,
                                           Double.NaN, Double.NaN, Double.NaN));
    }

    /** <p>The raise branch stops at the RTT bound, not at the band ceiling.</p> */
    @Test
    public void raiseBranchStopsAtTheRttBound() {
        assertEquals(524, Tuner.udpMinRtoTarget(500, FLOOR_MIN, FLOOR_MAX, FLOOR_STEP,
                                                131d, 3_571d, HEALTHY_WINDOW,
                                                Double.NaN, Double.NaN, Double.NaN));
    }

    /** <p>A slow network is not a ratchet: at 900ms RTT the bound sits above the band.</p> */
    @Test
    public void aSlowRttLeavesTheFloorFreeToRaise() {
        assertEquals(FLOOR_MAX, Tuner.rttJustifiedFloorCeiling(900d, FLOOR_MIN, FLOOR_MAX));
        assertEquals(FLOOR_MAX,
                     Tuner.udpMinRtoTarget(1_975, FLOOR_MIN, FLOOR_MAX, FLOOR_STEP,
                                           900d, 3_571d, HEALTHY_WINDOW,
                                           Double.NaN, Double.NaN, Double.NaN));
    }

    /** <p>No RTT reading is no bound - the ladder keeps the shape it had.</p> */
    @Test
    public void noRttReadingLeavesTheFloorUnbounded() {
        assertEquals(FLOOR_MAX,
                     Tuner.rttJustifiedFloorCeiling(Double.NaN, FLOOR_MIN, FLOOR_MAX));
        assertEquals(FLOOR_MAX, Tuner.rttJustifiedFloorCeiling(0d, FLOOR_MIN, FLOOR_MAX));
    }

    /** <p>A collapsed peer-set window tightens the ceiling at the hard rate.</p> */
    @Test
    public void collapsedPeerWindowTightensTheCeiling() {
        assertEquals(30_000 - CEIL_STEP * 3,
                     Tuner.udpMaxRtoTarget(30_000, CEIL_MIN, CEIL_MAX, CEIL_STEP,
                                           Double.NaN, Double.NaN, COLLAPSED_WINDOW,
                                           Double.NaN, Double.NaN, Double.NaN));
    }

    /** <p>Congestion at a collapsed window plus an already inflated RTO tightens.</p> */
    @Test
    public void inflatedRtoUnderActiveCongestionTightensTheCeiling() {
        assertEquals(30_000 - CEIL_STEP * 3,
                     Tuner.udpMaxRtoTarget(30_000, CEIL_MIN, CEIL_MAX, CEIL_STEP,
                                           Double.NaN, Double.NaN, HEALTHY_WINDOW,
                                           CONGESTED_AT_SMALL_WINDOW, 30_000d * 1.6d,
                                           Double.NaN));
    }

    /** <p>An RTO at four times the ceiling breaks the spiral even without congestion.</p> */
    @Test
    public void severelyInflatedRtoCutsTheCeiling() {
        assertEquals(30_000 - CEIL_STEP * 3,
                     Tuner.udpMaxRtoTarget(30_000, CEIL_MIN, CEIL_MAX, CEIL_STEP,
                                           4000d, Double.NaN, HEALTHY_WINDOW,
                                           60_000d, 30_000d * 4d, Double.NaN));
    }

    /** <p>Expired sends on a fast path fail peers sooner: one step down.</p> */
    @Test
    public void failuresOnAFastPathLowerOneStep() {
        assertEquals(30_000 - CEIL_STEP,
                     Tuner.udpMaxRtoTarget(30_000, CEIL_MIN, CEIL_MAX, CEIL_STEP,
                                           500d, 3d, HEALTHY_WINDOW,
                                           Double.NaN, Double.NaN, Double.NaN));
    }

    /** <p>Expired sends on a slow path are a slow network, not a dead peer: up.</p> */
    @Test
    public void failuresOnASlowPathRaiseTheCeiling() {
        assertEquals(30_000 + CEIL_STEP,
                     Tuner.udpMaxRtoTarget(30_000, CEIL_MIN, CEIL_MAX, CEIL_STEP,
                                           9000d, 3d, HEALTHY_WINDOW,
                                           Double.NaN, Double.NaN, Double.NaN));
    }

    /** <p>A quiet fast path trims the ceiling by one step to fail peers sooner.</p> */
    @Test
    public void quietFastPathLowersOneStep() {
        assertEquals(30_000 - CEIL_STEP,
                     Tuner.udpMaxRtoTarget(30_000, CEIL_MIN, CEIL_MAX, CEIL_STEP,
                                           500d, Double.NaN, HEALTHY_WINDOW,
                                           Double.NaN, Double.NaN, Double.NaN));
    }

    /** <p>No signal at all is not a reason to move a transport timer.</p> */
    @Test
    public void noSignalsHoldBothLadders() {
        assertEquals(30_000, ceiling(30_000));
        assertEquals(500, Tuner.udpMinRtoTarget(500, FLOOR_MIN, FLOOR_MAX, FLOOR_STEP,
                                                Double.NaN, Double.NaN, Double.NaN,
                                                Double.NaN, Double.NaN, Double.NaN));
    }

    /** <p>The ceiling never leaves its band, whichever branch fires.</p> */
    @Test
    public void theCeilingStaysInsideItsBand() {
        assertEquals(CEIL_MIN, Tuner.udpMaxRtoTarget(CEIL_MIN + CEIL_STEP, CEIL_MIN, CEIL_MAX,
                                                     CEIL_STEP, Double.NaN, Double.NaN,
                                                     COLLAPSED_WINDOW, Double.NaN,
                                                     Double.NaN, Tuner.STREAM_SEVERE_LOSS_RATE));
        assertEquals(CEIL_MAX, Tuner.udpMaxRtoTarget(CEIL_MAX, CEIL_MIN, CEIL_MAX, CEIL_STEP,
                                                     9000d, 3d, HEALTHY_WINDOW,
                                                     Double.NaN, Double.NaN, Double.NaN));
    }
}
