package net.i2p.router.message;

import static org.junit.Assert.*;

import net.i2p.I2PAppContext;
import net.i2p.stat.Rate;
import net.i2p.stat.RateConstants;
import net.i2p.stat.RateStat;
import net.i2p.stat.StatManager;

import org.junit.Test;

/**
 * <p>Tests that the client send-path stats carry the periods the router's
 * congestion tuner samples.
 *
 * <p>{@code Tuner.getAdditionalStatHourly()} reads
 * {@code client.leaseSetFailedRemoteTime} at
 * {@link RateConstants#ONE_HOUR} as a cross-reference for the SSU send
 * confirm timeout: a LeaseSet lookup that failed an hour ago has long left the
 * 60-second window, and the hourly average is what keeps the timeout raised
 * while lookups keep failing. A stat registered with only a 60-second period
 * has no rate object for the hour, the lookup returns null, and the tuner
 * reads NaN for that signal forever - the stat is populated, the stats page
 * shows it healthy at the minute period, and the cross-reference never fires.
 *
 * @since 0.9.72+
 */
public class ClientMessageStatWindowTest {

    private static final String FAILED_LOOKUP = "client.leaseSetFailedRemoteTime";
    private static final String FOUND_LOOKUP = "client.leaseSetFoundRemoteTime";

    /**
     * <p>JUnit creates one instance per test method; each case builds its own
     * stat manager, so the instance holds no state.
     */
    public ClientMessageStatWindowTest() {
    }

    private static Rate period(StatManager sm, String name, long period) {
        RateStat rs = sm.getRate(name);
        assertNotNull("stat must be registered: " + name, rs);
        return rs.getRate(period);
    }

    /**
     * <p>The lookup-time stats carry both periods the tuner reads - the 60-second
     * window for the direct cross-reference and the hour for the trend one.
     */
    @Test
    public void testLookupStatsCarryTheTunedPeriods() {
        StatManager sm = new StatManager(I2PAppContext.getGlobalContext());
        OutboundClientMessageOneShotJob.registerRateStats(sm);

        for (String name : new String[] { FAILED_LOOKUP, FOUND_LOOKUP }) {
            assertNotNull(name + " must have a 60-second rate for Tuner.getAdditionalStat()",
                          period(sm, name, RateConstants.ONE_MINUTE));
            assertNotNull(name + " must have a 1-hour rate for Tuner.getAdditionalStatHourly()",
                          period(sm, name, RateConstants.ONE_HOUR));
        }
    }

    /**
     * <p>A sample published by a failing LeaseSet lookup reaches the hourly
     * window the trend cross-reference reads.
     */
    @Test
    public void testPublishedSampleReachesTheHourlyWindow() {
        StatManager sm = new StatManager(I2PAppContext.getGlobalContext());
        OutboundClientMessageOneShotJob.registerRateStats(sm);
        sm.addRateData(FAILED_LOOKUP, 12345L, 12345L);

        Rate hourly = period(sm, FAILED_LOOKUP, RateConstants.ONE_HOUR);
        assertEquals("the lookup-time sample must reach the 1-hour window",
                     12345.0d, hourly.getCurrentTotalValue(), 0.0001d);
    }

    /**
     * <p>Pins the failure mode: the same stat registered with only the 60-second
     * period yields null where the hourly cross-reference looks, while the
     * minute period still reads as if the stat were healthy.
     */
    @Test
    public void testMinuteOnlyPeriodsMakeTheHourlyReadBlind() {
        StatManager sm = new StatManager(I2PAppContext.getGlobalContext());
        sm.createRequiredRateStat(FAILED_LOOKUP, "Time to look for a remote LeaseSet (when we failed)",
                                  "ClientMessages", new long[] { RateConstants.ONE_MINUTE });
        assertNotNull(period(sm, FAILED_LOOKUP, RateConstants.ONE_MINUTE));
        assertNull("without the period the tuner samples, the data never reaches it",
                   period(sm, FAILED_LOOKUP, RateConstants.ONE_HOUR));
    }

    /**
     * <p>A second registration against the same manager must not replace the stat
     * or truncate its periods.
     */
    @Test
    public void testRegistrationIsIdempotent() {
        StatManager sm = new StatManager(I2PAppContext.getGlobalContext());
        OutboundClientMessageOneShotJob.registerRateStats(sm);
        RateStat first = sm.getRate(FAILED_LOOKUP);
        OutboundClientMessageOneShotJob.registerRateStats(sm);
        assertSame(first, sm.getRate(FAILED_LOOKUP));
        assertNotNull(sm.getRate(FAILED_LOOKUP).getRate(RateConstants.ONE_HOUR));
    }
}
