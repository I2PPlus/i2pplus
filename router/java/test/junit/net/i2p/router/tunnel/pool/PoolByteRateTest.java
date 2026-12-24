package net.i2p.router.tunnel.pool;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertTrue;

import org.junit.Test;

import net.i2p.router.Router;
import net.i2p.stat.RateConstants;

/**
 * <p>Tests the bandwidth figure a tunnel pool reports for its destination: the rate
 * itself ({@link TunnelPool#byteRatePerSecond(long, long, long)}), the buckets it is
 * stored in ({@link TunnelPool#BW_STAT_RATES}), and how often it may be recorded
 * ({@link TunnelPool#RATE_SAMPLE_MIN_MS}).
 *
 * <p>What this pins down is a measurement that was not happening. Each pool registers
 * a {@code [destination] InBps} or {@code OutBps} stat, and measured over one boot
 * every one of them reported no events at all - including the pool of a hosted tracker
 * that carried 1.1&nbsp;GB in and 1&nbsp;GB out - because the only writer ran when a
 * tunnel left the pool and only then if two minutes had passed. The value it wrote was
 * processed messages times 1024, an approximation from when a message was assumed to be
 * a kilobyte, under a label that says "(B/s)". And the one caller that reads the stat,
 * {@link TunnelPool#getAvgBWPerTunnel()}, asked for a five-minute rate the stat was
 * never registered with, so it answered 0 to every build.
 *
 * <p>Pure and static, so no router is needed.
 *
 * @since 0.9.72+
 */
public class PoolByteRateTest {

    /** <p>The router's stats coalesce interval, the cadence a pool is sampled on. */
    private static final long COALESCE_MS = Router.COALESCE_TIME;

    /**
     * <p>A pool that moved bytes reports the rate over the window since its last
     * event, in the bytes per second its stat is labelled with.
     */
    @Test
    public void aBusyPoolReportsWhatItMoved() {
        assertEquals(10_000, TunnelPool.byteRatePerSecond(1_000_000, 500_000, 50_000));
        assertEquals(1_500_000, TunnelPool.byteRatePerSecond(1_500_000, 0, 1000));
    }

    /**
     * <p>An idle pool reports zero rather than nothing: a destination that carried no
     * traffic has a bandwidth of zero, and a graph with no events in it cannot tell
     * that apart from a measurement that never ran.
     */
    @Test
    public void anIdlePoolReportsZero() {
        assertEquals(0, TunnelPool.byteRatePerSecond(500_000, 500_000, COALESCE_MS));
    }

    /**
     * <p>A window that did not pass is not a rate. The gate keeps this from happening
     * on the normal path; the arithmetic still has to survive a caller that hands over
     * a zero or a negative interval, because dividing by it is what the old code did
     * unguarded.
     */
    @Test
    public void aWindowThatDidNotPassIsNotARate() {
        assertEquals(0, TunnelPool.byteRatePerSecond(1000, 0, 0));
        assertEquals(0, TunnelPool.byteRatePerSecond(1000, 0, -1));
    }

    /**
     * <p>Counters that went backwards mean the pool was rebuilt under them, and a
     * negative rate is not a measurement - it is a torn pair of samples.
     */
    @Test
    public void countersGoingBackwardsReportZero() {
        assertEquals(0, TunnelPool.byteRatePerSecond(10, 20, COALESCE_MS));
    }

    /**
     * <p>The stat carries the bucket its only caller reads. {@code getAvgBWPerTunnel()}
     * asks for the five-minute rate; registered with only the one-minute one, that
     * lookup returned null and the method answered 0 for every build, which is the
     * state that kept a pool's bandwidth hint from ever being widened.
     */
    @Test
    public void theStatCarriesTheBucketTheCallerReads() {
        boolean five = false;
        boolean one = false;
        for (long rate : TunnelPool.BW_STAT_RATES) {
            if (rate == RateConstants.FIVE_MINUTES) {
                five = true;
            }
            if (rate == RateConstants.ONE_MINUTE) {
                one = true;
            }
        }
        assertTrue("the stats page graphs the one-minute rate", one);
        assertTrue("getAvgBWPerTunnel() reads the five-minute rate", five);
    }

    /**
     * <p>The gate between events sits under the coalesce interval, so the scheduled
     * pass always records - the old two-minute gate threw away every other one of
     * those samples and left the one-minute bucket empty half the time.
     */
    @Test
    public void theSampleGateLeavesTheCoalescePassFreeToRecord() {
        assertTrue("gate " + TunnelPool.RATE_SAMPLE_MIN_MS + " must stay under the " +
                   COALESCE_MS + "ms coalesce interval",
                   TunnelPool.RATE_SAMPLE_MIN_MS < COALESCE_MS);
        // ...and stay well above zero, or a burst of tunnel removals fills the
        // one-minute bucket with rates measured over a couple of seconds.
        assertTrue("gate " + TunnelPool.RATE_SAMPLE_MIN_MS + " must be a real interval",
                   TunnelPool.RATE_SAMPLE_MIN_MS >= 10_000);
    }

    /**
     * <p>A whole coalesce window of a busy destination is the case that was missing
     * from the graph: a tracker pool carrying a gigabyte over an hour moves enough in
     * one 50s window to be a number, not a rounding artifact.
     */
    @Test
    public void oneCoalesceWindowOfABusyDestinationIsANumber() {
        long bytesInWindow = 20_000_000;
        long rate = TunnelPool.byteRatePerSecond(bytesInWindow, 0, COALESCE_MS);
        assertEquals(400_000, rate);
        assertTrue("a pool carrying 20MB in 50s must not round to zero", rate > 0);
    }
}
