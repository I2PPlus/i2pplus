package net.i2p.util;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertTrue;

import org.junit.Test;

/**
 * <p>How long eepget waits before each retry.
 *
 * <p>Pins {@link EepGet#retryDelayMs}: the wait has to grow with the number of
 * attempts in a row that transferred nothing, so a fixed retry budget spans the
 * outage rather than a slice of it. Measured on a 185 MB fetch, 11 attempts at a
 * flat 5-15 s waited 1-3 min in all, every one of them inside the same window in
 * which the proxy answered 504, and the transfer was abandoned at 90 MB with 104
 * MB left.
 *
 * @since 0.9.72+
 */
public class EepGetRetryBackoffTest {

    /** <p>The shipped base and cap, so the pins move only if the policy does. */
    private static final long BASE = 5_000;
    private static final long CAP = 30_000;
    private static final long JITTER = 10_000;

    /**
     * <p>Jitter source - the doubling pins pass 0 for the jitter, so this only feeds
     * the band test.
     */
    private final RandomSource _rand = RandomSource.getInstance();

    /**
     * <p>Builds nothing - the decision under test is static.
     */
    public EepGetRetryBackoffTest() {
    }

    /** <p>The first retry waits the base, with no growth to apply. */
    @Test
    public void testFirstRetryWaitsTheBase() {
        assertEquals(BASE, EepGet.retryDelayMs(1, BASE, CAP, 0, _rand));
        // a round count below 1 is the same wait, not a negative one
        assertEquals(BASE, EepGet.retryDelayMs(0, BASE, CAP, 0, _rand));
        assertEquals(BASE, EepGet.retryDelayMs(-3, BASE, CAP, 0, _rand));
    }

    /**
     * <p>The base doubles per round and stops at the cap: 5 s, 10 s, 20 s, then the
     * cap. The point is the span covered - eleven flat 5-15 s waits cover 1-3 min
     * of a multi-minute outage, these cover about five.
     */
    @Test
    public void testTheBaseDoublesUpToTheCap() {
        assertEquals(5_000, EepGet.retryDelayMs(1, BASE, CAP, 0, _rand));
        assertEquals(10_000, EepGet.retryDelayMs(2, BASE, CAP, 0, _rand));
        assertEquals(20_000, EepGet.retryDelayMs(3, BASE, CAP, 0, _rand));
        assertEquals(30_000, EepGet.retryDelayMs(4, BASE, CAP, 0, _rand));
        assertEquals(30_000, EepGet.retryDelayMs(5, BASE, CAP, 0, _rand));
        assertEquals("the cap holds however high the round count goes",
                     30_000, EepGet.retryDelayMs(4_000, BASE, CAP, 0, _rand));
    }

    /** <p>Eleven rounds of the shipped policy wait about five minutes between them. */
    @Test
    public void testElevenRoundsWaitAboutFiveMinutes() {
        long total = 0;
        for (int round = 1; round <= 11; round++) {
            total += EepGet.retryDelayMs(round, BASE, CAP, 0, _rand);
        }
        // 5 + 10 + 20 + 30x8. The flat policy it replaces waited 55-165s for the
        // same eleven rounds.
        assertEquals(275_000, total);
        for (int round = 1; round <= 11; round++) {
            long delay = EepGet.retryDelayMs(round, BASE, CAP, JITTER, _rand);
            assertTrue("round " + round + " waited " + delay, delay <= CAP + JITTER);
        }
    }

    /**
     * <p>The base never shrinks as the round count grows. The jittered value does
     * move around inside its band, and that is the point of the jitter.
     */
    @Test
    public void testTheBaseNeverGoesBackwards() {
        long previous = -1;
        for (int round = 1; round <= 60; round++) {
            long base = EepGet.retryDelayMs(round, BASE, CAP, 0, _rand);
            assertTrue("round " + round + " waited " + base + " after " + previous, base >= previous);
            previous = base;
        }
    }

    /** <p>The jitter moves the wait around, but only inside its band. */
    @Test
    public void testAJitteredWaitStaysAboveItsBase() {
        for (int round = 1; round <= 60; round++) {
            long base = EepGet.retryDelayMs(round, BASE, CAP, 0, _rand);
            for (int i = 0; i < 20; i++) {
                long delay = EepGet.retryDelayMs(round, BASE, CAP, JITTER, _rand);
                assertTrue("round " + round + " waited " + delay + ", base " + base,
                           delay >= base && delay < base + JITTER);
            }
        }
    }

    /** <p>The jitter stays inside its band and keeps concurrent fetches out of step. */
    @Test
    public void testJitterStaysInsideItsBand() {
        int distinct = 0;
        long last = -1;
        for (int i = 0; i < 200; i++) {
            long delay = EepGet.retryDelayMs(1, BASE, CAP, JITTER, _rand);
            assertTrue("jitter ran outside the band: " + delay, delay >= BASE && delay < BASE + JITTER);
            if (delay != last) {distinct++;}
            last = delay;
        }
        assertTrue("200 draws must not all land on the same delay", distinct > 20);
    }

    /**
     * <p>A cap below the base cannot shorten the first wait, and a zero base cannot
     * grow: both are configuration the Tuner or a caller can hand in, and neither
     * may produce a negative or a shrinking delay.
     */
    @Test
    public void testAnInconsistentCapStillWaitsTheBase() {
        assertEquals(20_000, EepGet.retryDelayMs(9, 20_000, 1_000, 0, _rand));
        assertEquals(0, EepGet.retryDelayMs(9, 0, 0, 0, _rand));
        assertEquals("a negative base is no wait at all", 0, EepGet.retryDelayMs(3, -5_000, CAP, 0, _rand));
    }
}
