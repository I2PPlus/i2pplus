package net.i2p.router;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertTrue;

import org.junit.Test;

/**
 * <p>What bounds the UDP send window from above.
 * <p>
 * The parameter's band maximum is a memory bound - {@code PeerState} derives it as
 * roughly 1MB per 256MB of heap - and every growth branch in {@code
 * sendWindowTarget()} climbs toward it, so on a 4GB router the only thing holding
 * the window down was the heap. A live router reached 12,877,824 bytes, 98 times its
 * own shipped default, while the transport reported 114,661 bytes in flight across
 * all of its peers, at 610,448 bytes per second out and a 1,155ms round trip. The
 * window was holding twenty round trips of the rate it was actually achieving.
 * <p>These tests pin the network bound that replaces that: the cap comes from the
 * measured rate and round trip, it is absent when either is unmeasured, and it can
 * never fall below the shipped default, so a window that is small because throughput
 * was low cannot make that throughput lower by being smaller still.
 *
 * @since 0.9.72+
 */
public class TunerSendWindowBdpCapTest {

    /** <p>The band maximum a 4GB heap gives, the ceiling the old code climbed to. */
    private static final int HEAP_CEILING = 16 * 1024 * 1024;

    /** <p>The shipped default for {@code udp.peer.maxSendWindow}. */
    private static final int SHIPPED_DEFAULT = 131_072;

    /** <p>The measured live case: bytes out per second, and the round trip in ms. */
    private static final double LIVE_BPS = 610_448d;
    private static final double LIVE_RTT_MS = 1155d;

    /** <p>Runs the cap helper; it holds no state. */
    public TunerSendWindowBdpCapTest() {}

    /**
     * <p>The measured case: 610,448 bytes per second at a 1,155ms round trip is a
     * bandwidth-delay product of 705,067 bytes, and the margin doubles it. That is
     * under a ninth of the 12.9MB the window had reached, and still twelve times the
     * 114,661 bytes the transport reported actually in flight, so the clamp leaves
     * room for a burst on the path it measured.
     */
    @Test
    public void theCapIsTheMeasuredRoundTripNotTheHeap() {
        int cap = Tuner.sendWindowBdpCap(LIVE_BPS, LIVE_RTT_MS, SHIPPED_DEFAULT, HEAP_CEILING);
        assertEquals(1_410_134, cap);
        assertTrue("cap " + cap, cap < HEAP_CEILING / 8);
        assertTrue("cap " + cap, cap > 12 * 114_661);
    }

    /**
     * <p>No measurement, no clamp. A router that has not sent anything yet, or one
     * whose peers have no live round-trip estimate, keeps the band's own ceiling:
     * inventing a bound out of missing data is how a transport window ends up at its
     * floor on a fast link.
     */
    @Test
    public void anUnmeasuredSignalLeavesTheBandCeiling() {
        assertEquals(HEAP_CEILING, Tuner.sendWindowBdpCap(Double.NaN, LIVE_RTT_MS,
                                                         SHIPPED_DEFAULT, HEAP_CEILING));
        assertEquals(HEAP_CEILING, Tuner.sendWindowBdpCap(LIVE_BPS, Double.NaN,
                                                          SHIPPED_DEFAULT, HEAP_CEILING));
        assertEquals(HEAP_CEILING, Tuner.sendWindowBdpCap(0, LIVE_RTT_MS,
                                                          SHIPPED_DEFAULT, HEAP_CEILING));
        assertEquals(HEAP_CEILING, Tuner.sendWindowBdpCap(LIVE_BPS, 0,
                                                          SHIPPED_DEFAULT, HEAP_CEILING));
        assertEquals(HEAP_CEILING, Tuner.sendWindowBdpCap(-1, -1,
                                                          SHIPPED_DEFAULT, HEAP_CEILING));
    }

    /**
     * <p>The cap cannot go under the shipped default. Throughput is what the window
     * allows, so a cap read from throughput is a feedback loop: a quiet minute that
     * measures 100 bytes per second would otherwise ask for a ten-byte window, and
     * the next minute would measure less again.
     */
    @Test
    public void theCapNeverFallsBelowTheShippedDefault() {
        assertEquals(SHIPPED_DEFAULT, Tuner.sendWindowBdpCap(100, 50,
                                                             SHIPPED_DEFAULT, HEAP_CEILING));
        assertEquals(SHIPPED_DEFAULT, Tuner.sendWindowBdpCap(1, 1,
                                                             SHIPPED_DEFAULT, HEAP_CEILING));
    }

    /**
     * <p>A fast link with a long path is the case the clamp must not damage: the
     * product exceeds the band maximum, and the answer is the band maximum, not a
     * wrapped int. A 200MB/s rate at a 120s round trip is 24GB of product, well past
     * {@code Integer.MAX_VALUE}.
     */
    @Test
    public void aProductPastTheCeilingStaysAtTheCeiling() {
        assertEquals(HEAP_CEILING, Tuner.sendWindowBdpCap(200_000_000d, 120_000d,
                                                          SHIPPED_DEFAULT, HEAP_CEILING));
        assertEquals(HEAP_CEILING, Tuner.sendWindowBdpCap(10_000_000d, 5_000d,
                                                          SHIPPED_DEFAULT, HEAP_CEILING));
    }

    /**
     * <p>The margin is a stated multiple, not a fudge factor: doubling the product
     * is what the constant says, and a test that pins the arithmetic is what keeps a
     * later retune from quietly changing the window by 4x.
     */
    @Test
    public void theMarginIsTheStatedMultiple() {
        assertEquals(200, Tuner.BDP_MARGIN_PCT);
        int bare = (int) (LIVE_BPS * (LIVE_RTT_MS / 1000.0d));
        int cap = Tuner.sendWindowBdpCap(LIVE_BPS, LIVE_RTT_MS, SHIPPED_DEFAULT, HEAP_CEILING);
        assertEquals(bare * 2, cap);
    }

    /**
     * <p>The growth branches stop at the cap rather than at the heap ceiling: a
     * window already above it is pulled to it, which is the whole point - the old
     * code answered 12,877,824 + step forever. The usage here is high relative to
     * the window, so it is the grow branch being bounded, not the idle shrink.
     */
    @Test
    public void growthStopsAtTheCap() {
        int cap = Tuner.sendWindowBdpCap(LIVE_BPS, LIVE_RTT_MS, SHIPPED_DEFAULT, HEAP_CEILING);
        int target = Tuner.sendWindowTarget(12_877_824, 32 * 1024, cap, 512 * 1024,
                                            SHIPPED_DEFAULT,
                                            12_000_000, 0, 0.2,
                                            0, Double.NaN, 12_000_000,
                                            Double.NaN, Double.NaN, Double.NaN);
        assertEquals(cap, target);
    }

    /**
     * <p>A window below the cap still grows at the normal rate, so the clamp bounds
     * the level without touching the ramp: this pass adds the full 4x step growth
     * the high-usage branch has always offered, and the cap is not yet in the way.
     */
    @Test
    public void aWindowBelowTheCapStillGrows() {
        int cap = Tuner.sendWindowBdpCap(LIVE_BPS, LIVE_RTT_MS, SHIPPED_DEFAULT, HEAP_CEILING);
        int step = 100 * 1024;
        int target = Tuner.sendWindowTarget(1_000_000, 32 * 1024, cap, step, SHIPPED_DEFAULT,
                                            900_000, 0, 0.2,
                                            0, Double.NaN, 900_000,
                                            Double.NaN, Double.NaN, Double.NaN);
        assertEquals(1_000_000 + step * 4, target);
        assertTrue("target " + target + " cap " + cap, target < cap);
    }

    /**
     * <p>The clamp is a ceiling on growth only. Memory pressure still shrinks toward
     * the band minimum, below the cap, because the two bounds answer different
     * questions - one is what the link can carry, the other is what the heap can.
     */
    @Test
    public void memoryPressureStillShrinksBelowTheCap() {
        int cap = Tuner.sendWindowBdpCap(LIVE_BPS, LIVE_RTT_MS, SHIPPED_DEFAULT, HEAP_CEILING);
        int step = 100 * 1024;
        int target = Tuner.sendWindowTarget(1_000_000, 32 * 1024, cap, step, SHIPPED_DEFAULT,
                                            900_000, 0, 0.9,
                                            0, Double.NaN, 900_000,
                                            Double.NaN, Double.NaN, Double.NaN);
        assertEquals(1_000_000 - step * 4, target);
        assertTrue("target " + target + " cap " + cap, target < cap);
    }

    /**
     * <p>An idle router with no traffic at all is the case the shipped default
     * protects: the cap sits at the default, so the pre-ramp cannot walk the window
     * up to the heap ceiling while nothing is being sent, and cannot walk it under
     * what I2P ships untuned either.
     */
    @Test
    public void anIdleRouterHoldsTheShippedDefault() {
        int cap = Tuner.sendWindowBdpCap(200, 1000, SHIPPED_DEFAULT, HEAP_CEILING);
        assertEquals(SHIPPED_DEFAULT, cap);
        int target = Tuner.sendWindowTarget(SHIPPED_DEFAULT, 32 * 1024, cap, 512 * 1024,
                                            SHIPPED_DEFAULT,
                                            100, 0, 0.2,
                                            0, Double.NaN, 100,
                                            Double.NaN, Double.NaN, Double.NaN);
        assertEquals(SHIPPED_DEFAULT, target);
    }
}
