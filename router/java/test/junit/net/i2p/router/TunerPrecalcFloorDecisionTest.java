package net.i2p.router;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertTrue;

import org.junit.Test;

/**
 * <p>Where the Tuner puts the floor of a precalculated key pool
 * ({@code crypto.mlkem.precalcMin}, {@code crypto.edh.precalcMin}).
 * <p>
 * The floor is the level the pool's own thread refills back to, so it should hold what the
 * router consumes from the pool. Every pair above that is heap the precalculation thread
 * regenerates over and over for a consumer that never asks.
 * <p>
 * Measured live, {@code crypto.mlkem.precalcMin} sat at 4,096 pairs - the whole 16MB byte
 * budget of the factory, 3,584 above its shipped default - while the same router took
 * 6,272 keys out of that pool in 13 minutes, about 480 a minute. The only descent was one
 * pair per 15s cycle and only while the router was already under stress, which is fifteen
 * hours of cycles to give the heap back. These tests pin the demand-sized target, the
 * stride that returns it, and the hold that keeps a pool which is running dry from
 * shrinking under a burst.
 *
 * @since 0.9.72+
 */
public class TunerPrecalcFloorDecisionTest {

    /** <p>Runs the rule; it holds no state. */
    public TunerPrecalcFloorDecisionTest() {}

    /** <p>The ML-KEM band floor the tuner offers. */
    private static final int MIN = 512;

    /** <p>The ML-KEM band ceiling - the factory's byte budget in key pairs. */
    private static final int BYTE_CAP = 4_096;

    /** <p>The parameter's own step, in key pairs. */
    private static final int STEP = 64;

    /** <p>The floor the measured router was pinned at. */
    private static final int MEASURED_FLOOR = BYTE_CAP;

    /** <p>What that router consumed: one key in the window, smoothed to one a minute. */
    private static final double MEASURED_DEMAND = 1;

    /** <p>No empty-pool event in the window. */
    private static final double NOT_DRY = Double.NaN;

    /**
     * <p>The return path: a pool far above its demand comes back toward the band floor,
     * a quarter of the distance per cycle rather than one pair at a time.
     */
    @Test
    public void aPoolAboveItsDemandComesBack() {
        assertEquals(3_200, Tuner.precalcFloorTarget(MEASURED_FLOOR, NOT_DRY,
                                                     MEASURED_DEMAND, MIN, BYTE_CAP, STEP));
        int current = MEASURED_FLOOR;
        int cycles = 0;
        while (cycles < 40) {
            int next = Tuner.precalcFloorTarget(current, NOT_DRY, MEASURED_DEMAND, MIN,
                                                BYTE_CAP, STEP);
            cycles++;
            if (next == current) {
                break;
            }
            assertTrue("the floor must never rise while demand is one key a minute",
                       next < current);
            current = next;
        }
        assertEquals(MIN, current);
        assertTrue("the measured 3,584 pairs come back in minutes, not 90 hours",
                   cycles <= 20);
    }

    /**
     * <p>A pool that runs dry while it is already larger than its demand is held, not
     * shrunk: the burst is being served at that size, and the limit then is how fast keys
     * can be generated, not how many are queued.
     */
    @Test
    public void aPoolThatRunsDryIsNotShrunk() {
        assertEquals(MEASURED_FLOOR,
                     Tuner.precalcFloorTarget(MEASURED_FLOOR, 3, MEASURED_DEMAND, MIN,
                                              BYTE_CAP, STEP));
        // and it still grows toward a demand above it while dry
        assertEquals(1_064, Tuner.precalcFloorTarget(1_000, 5, 1_200, MIN, BYTE_CAP, STEP));
    }

    /**
     * <p>Growth follows demand: a router consuming thousands of keys a minute takes its
     * floor up with it, in the same proportional stride, so the pool is not the thing that
     * runs dry when handshakes arrive.
     */
    @Test
    public void aBusierRouterTakesItsFloorUp() {
        assertEquals(1_408, Tuner.precalcFloorTarget(MIN, NOT_DRY, 10_000, MIN, BYTE_CAP,
                                                     STEP));
        assertEquals(576, Tuner.precalcFloorTarget(MIN, NOT_DRY, 600, MIN, BYTE_CAP, STEP));
        // and never past the demand it is sized from, however large the stride
        assertEquals(1_000, Tuner.precalcFloorTarget(990, NOT_DRY, 1_000, MIN, BYTE_CAP,
                                                     STEP));
    }

    /**
     * <p>The byte budget and the band floor are both hard: demand above the cap cannot push
     * the pool past the factory's byte budget, and no demand reading pulls it under the
     * floor the tuner offers.
     */
    @Test
    public void theBandBoundsHoldWhateverDemandSays() {
        assertEquals(BYTE_CAP,
                     Tuner.precalcFloorTarget(BYTE_CAP - 1, NOT_DRY, 100_000, MIN, BYTE_CAP,
                                              STEP));
        assertEquals(MIN, Tuner.precalcFloorTarget(MIN + 1, NOT_DRY, 0, MIN, BYTE_CAP, STEP));
        assertEquals(MIN, Tuner.precalcFloorTarget(MIN + 1, NOT_DRY, Double.NaN, MIN,
                                                   BYTE_CAP, STEP));
    }

    /**
     * <p>A floor already at its demand does not move, and the EDH shape of the same rule -
     * a smaller step over a wider band - converges on the demand it is given.
     */
    @Test
    public void aFloorAtItsDemandHolds() {
        assertEquals(1_024, Tuner.precalcFloorTarget(1_024, NOT_DRY, 1_024, MIN, BYTE_CAP,
                                                    STEP));
        int current = 1_543;
        for (int i = 0; i < 40; i++) {
            current = Tuner.precalcFloorTarget(current, NOT_DRY, 1, 128, 16_384, 8);
        }
        assertEquals(128, current);
    }
}
