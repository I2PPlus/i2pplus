package net.i2p.router;

import static org.junit.Assert.assertEquals;

import org.junit.Test;

/**
 * <p>Tests how many exploratory searches the router runs at once.
 * <p>A wider search costs outbound messages and buys peers, so it is worth
 * spending while the network database is still being built or the fast-tier
 * population is under the floor the peer selector wants, and worth holding down
 * while the job queue is behind. With none of those signals the answer is the
 * shipped value: a rule that walks to the range floor whenever the network
 * database is merely large leaves every healthy router searching one peer a
 * cycle, with nothing able to reverse it. Measured live, breadth sat at 1 of a
 * 1-6 band with 6,097 routers known.
 *
 * @since 0.9.72+
 */
public class TunerExploreBreadthTest {

    /**
     * <p>JUnit creates one instance per test method; every value under test is
     * passed in, so the instance holds no state.
     */
    public TunerExploreBreadthTest() {
    }

    /** <p>Band the parameter ships with, and the breadth it ships at. */
    private static final int MIN = 1;
    private static final int MAX = 6;
    private static final int DEFAULT = 2;

    /** <p>A router still learning the network searches wider. */
    @Test
    public void bootstrappingGrowsBreadth() {
        assertEquals(3, Tuner.exploreBreadthTarget(2, DEFAULT, MIN, MAX, 800, false, false));
        assertEquals(6, Tuner.exploreBreadthTarget(5, DEFAULT, MIN, MAX, 1, false, false));
    }

    /** <p>A busy job queue takes the searches back, even while bootstrapping. */
    @Test
    public void cpuPressureShedsSearchesFirst() {
        assertEquals(2, Tuner.exploreBreadthTarget(3, DEFAULT, MIN, MAX, 800, true, true));
        assertEquals(MIN, Tuner.exploreBreadthTarget(MIN, DEFAULT, MIN, MAX, 800, true, true));
    }

    /**
     * <p>A fast tier under its floor is demand for peers, and a wider search is how
     * the exploratory cycle answers it.
     */
    @Test
    public void aShortPeerTierGrowsBreadth() {
        assertEquals(3, Tuner.exploreBreadthTarget(2, DEFAULT, MIN, MAX, 6097, false, true));
        assertEquals(MAX, Tuner.exploreBreadthTarget(MAX, DEFAULT, MIN, MAX, 6097, false, true));
    }

    /**
     * <p>The measured live state: a large network database, the queue current, and a
     * tier that is not short. The answer is the shipped breadth, not the floor.
     */
    @Test
    public void aHealthyRouterSettlesAtTheShippedBreadth() {
        assertEquals(2, Tuner.exploreBreadthTarget(1, DEFAULT, MIN, MAX, 6097, false, false));
        assertEquals(3, Tuner.exploreBreadthTarget(4, DEFAULT, MIN, MAX, 6097, false, false));
        assertEquals(2, Tuner.exploreBreadthTarget(2, DEFAULT, MIN, MAX, 6097, false, false));
    }

    /** <p>One step per cycle, so a breadth that has overshot walks back. */
    @Test
    public void settlingMovesOneStepAtATime() {
        assertEquals(4, Tuner.exploreBreadthTarget(5, DEFAULT, MIN, MAX, 6097, false, false));
        assertEquals(2, Tuner.exploreBreadthTarget(3, DEFAULT, MIN, MAX, 6097, false, false));
    }

    /**
     * <p>An unknown network-database size is not a small one. Zero and NaN mean no
     * evidence of a bootstrap, so the shipped breadth governs.
     */
    @Test
    public void unknownNetworkSizeIsNotABootstrap() {
        assertEquals(2, Tuner.exploreBreadthTarget(1, DEFAULT, MIN, MAX, 0, false, false));
        assertEquals(2, Tuner.exploreBreadthTarget(3, DEFAULT, MIN, MAX,
                                                   Double.NaN, false, false));
    }

    /** <p>The answer never leaves the band, whatever the shipped default claims. */
    @Test
    public void theAnswerStaysInsideTheBand() {
        assertEquals(MAX, Tuner.exploreBreadthTarget(MAX, 99, MIN, MAX, 6097, false, false));
        assertEquals(MIN, Tuner.exploreBreadthTarget(MIN, 0, MIN, MAX, 6097, true, false));
    }

    /** <p>The bootstrap line is where a router is still learning the network. */
    @Test
    public void bootstrapLineIsBelowASettledNetwork() {
        assertEquals(3, Tuner.exploreBreadthTarget(2, DEFAULT, MIN, MAX,
                                                   Tuner.BOOTSTRAP_KNOWN_ROUTERS - 1,
                                                   false, false));
        assertEquals(2, Tuner.exploreBreadthTarget(2, DEFAULT, MIN, MAX,
                                                   Tuner.BOOTSTRAP_KNOWN_ROUTERS,
                                                   false, false));
    }
}
