package net.i2p.router.tunnel.pool;

import static org.junit.Assert.assertEquals;

import org.junit.Test;

/**
 * <p>The arithmetic behind a pool's sampled byte counters.
 * <p>
 * The console's per-destination speed is this sampler's {@code bytesPerSecond()}
 * output, so the window it picks is the window the operator reads. Every case
 * here is a ring of samples and the figure that ring can honestly support: a pool
 * that has been sampled twice cannot report ten minutes, and a ring that has
 * wrapped cannot report a window its oldest sample no longer covers.
 *
 * @since 0.9.72+
 */
public class ByteRateSamplerTest {

    /** <p>The router's coalesce interval, the interval the ring is filled on. */
    private static final long COALESCE = 50_000L;

    /** <p>The window the bandwidth page reports. */
    private static final long PERIOD = 10 * 60 * 1000L;

    /**
     * <p>Runs the cases; the sampler holds nothing between them.
     */
    public ByteRateSamplerTest() {
    }

    /**
     * <p>One sample is a point, not a window: with nothing to subtract from it there
     * is no rate, and reporting zero traffic would be a measurement the sampler has
     * not made.
     */
    @Test
    public void oneSampleIsNotARate() {
        ByteRateSampler sampler = new ByteRateSampler();
        assertEquals(0, sampler.bytesPerSecond(true, PERIOD));
        sampler.sample(1000L, 5000L, 7000L);
        assertEquals(0, sampler.bytesPerSecond(true, PERIOD));
        assertEquals(0, sampler.bytesPerSecond(false, PERIOD));
    }

    /**
     * <p>A steady pool measures exactly: the bytes between the ring's ends over the
     * time between them, with no period assumed anywhere in the arithmetic.
     */
    @Test
    public void aSteadyPoolMeasuresExactly() {
        ByteRateSampler sampler = new ByteRateSampler();
        long bytes = 0;
        for (int i = 0; i <= 12; i++) {
            bytes += 51_200L;
            sampler.sample(i * COALESCE, bytes, bytes / 2);
        }
        // twelve 50s intervals, 51200 bytes each: 1024 B/s in, 512 B/s out
        assertEquals(1024, sampler.bytesPerSecond(true, PERIOD));
        assertEquals(512, sampler.bytesPerSecond(false, PERIOD));
    }

    /**
     * <p>The window is the requested period, not the whole ring: samples older than
     * the period are left out of both the byte difference and the span, so a pool
     * that was idle an hour ago and is busy now reports the busy rate.
     */
    @Test
    public void theWindowIsThePeriodNotTheRing() {
        ByteRateSampler sampler = new ByteRateSampler();
        sampler.sample(0L, 0L, 0L);
        sampler.sample(COALESCE, 0L, 0L);
        // the last two intervals carry 1000 bytes each; the first two carry nothing
        sampler.sample(2 * COALESCE, 1000L, 0L);
        sampler.sample(3 * COALESCE, 2000L, 0L);
        long period = COALESCE * 2;
        assertEquals("2000 bytes over the two intervals that carried them", 20,
                     sampler.bytesPerSecond(true, period));
        assertEquals("a wider window takes in the idle intervals and reads lower", 13,
                     sampler.bytesPerSecond(true, COALESCE * 3));
    }

    /**
     * <p>A pool younger than the window averages the time it has been up: two
     * samples one second apart support a one-second rate, and dividing them by ten
     * minutes would report a twentieth of the traffic that moved.
     */
    @Test
    public void aYoungPoolAveragesItsOwnLife() {
        ByteRateSampler sampler = new ByteRateSampler();
        sampler.sample(0L, 0L, 0L);
        sampler.sample(1000L, 4000L, 1000L);
        assertEquals(4000, sampler.bytesPerSecond(true, PERIOD));
        assertEquals(1000, sampler.bytesPerSecond(false, PERIOD));
    }

    /**
     * <p>A ring that has wrapped still measures the newest stretch it covers: the
     * oldest sample in the window is found by walking back through the wrap point,
     * and the sample the ring overwrote is older than the window anyway.
     */
    @Test
    public void aWrappedRingStillMeasuresTheWindow() {
        ByteRateSampler sampler = new ByteRateSampler();
        long bytes = 0;
        // enough samples to wrap the ring twice, at 1000 bytes a sample
        for (int i = 0; i < ByteRateSampler.SAMPLES * 2 + 3; i++) {
            bytes += 1000L;
            sampler.sample(i * COALESCE, bytes, 0L);
        }
        // the ten-minute window holds twelve of the 50s intervals, 1000 bytes each
        assertEquals(20, sampler.bytesPerSecond(true, PERIOD));
        // a window wider than the ring measures what the ring still covers: fourteen
        // intervals of 1000 bytes over the fourteen intervals of time they took
        assertEquals(20, sampler.bytesPerSecond(true, 4 * PERIOD));
    }

    /**
     * <p>A pool that moved nothing inside the window reads as zero, which is a
     * measurement, and a counter that went backwards reads as nothing at all, which
     * is not a measurement and must not be shown as a rate.
     */
    @Test
    public void nothingMovedAndACounterResetBothReadAsZero() {
        ByteRateSampler idle = new ByteRateSampler();
        idle.sample(0L, 12_345L, 678L);
        idle.sample(COALESCE, 12_345L, 678L);
        assertEquals(0, idle.bytesPerSecond(true, PERIOD));

        ByteRateSampler reset = new ByteRateSampler();
        reset.sample(0L, 12_345L, 678L);
        reset.sample(COALESCE, 100L, 100L);
        assertEquals(0, reset.bytesPerSecond(true, PERIOD));
        assertEquals(0, reset.bytesPerSecond(false, PERIOD));
    }

    /**
     * <p>A pool's totals are the replaced-tunnel roll-up plus the live tunnels, and
     * a tunnel leaves the live list a moment before it is credited to the roll-up,
     * so a sample can land in that moment and read lower than the one before it.
     * That dip is not traffic: the sample is carried forward at its previous value,
     * so a window opening on it measures the bytes that really moved after it rather
     * than the hole.
     */
    @Test
    public void aDipBetweenTwoSamplesIsNotTraffic() {
        ByteRateSampler sampler = new ByteRateSampler();
        sampler.sample(0L, 5_000L, 5_000L);
        // the sample lands while one tunnel is off both lists
        sampler.sample(COALESCE, 4_800L, 4_800L);
        sampler.sample(2 * COALESCE, 5_800L, 5_800L);
        // the window opens at the dipped sample, held at 5000: 800 bytes over 50s,
        // not the 1000 the raw dip would invent
        assertEquals(16, sampler.bytesPerSecond(true, COALESCE));
    }

    /**
     * <p>Two samples stamped at the same instant would open a window of zero length,
     * so the second is dropped: the rate stays the one the surviving pair supports.
     */
    @Test
    public void aSampleAtTheLastInstantIsDropped() {
        ByteRateSampler sampler = new ByteRateSampler();
        sampler.sample(0L, 0L, 0L);
        sampler.sample(0L, 100L, 100L);
        sampler.sample(1000L, 200L, 200L);
        assertEquals(200, sampler.bytesPerSecond(true, PERIOD));
    }
}
