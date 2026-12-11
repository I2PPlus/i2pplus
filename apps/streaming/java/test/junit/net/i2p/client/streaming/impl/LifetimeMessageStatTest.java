package net.i2p.client.streaming.impl;

import static org.junit.Assert.*;

import net.i2p.I2PAppContext;
import net.i2p.stat.Rate;
import net.i2p.stat.RateConstants;
import net.i2p.stat.RateStat;
import net.i2p.stat.StatManager;

import org.junit.Test;

/**
 * <p>Tests that the two lifetime message counters the router's congestion tuner
 * divides against each other are registered on the same clock.
 *
 * <p>{@code Tuner.getStreamingLossRate()} reads
 * {@code stream.con.lifetimeDupMessagesSent} and
 * {@code stream.con.lifetimeMessagesSent} through
 * {@code Tuner.getAdditionalStat5Min()}, which asks each stat for its
 * {@link RateConstants#FIVE_MINUTES} rate. A stat registered without that
 * period has no rate object for it, the lookup returns null, and the tuner
 * reads NaN for that side of the ratio forever - the counter is published at
 * the minute and hour periods, the stream closes publish it, and it still
 * never influences a window decision. The messages-sent side is the
 * denominator, so losing it drops the volume-weighted path entirely and leaves
 * the per-connection average of per-mille ratios, which a three-message stream
 * can saturate at 100% loss.
 *
 * @since 0.9.72+
 */
public class LifetimeMessageStatTest {

    private static final String SENT = "stream.con.lifetimeMessagesSent";
    private static final String DUP_SENT = "stream.con.lifetimeDupMessagesSent";

    /**
     * <p>JUnit creates one instance per test method; each case builds its own
     * stat manager, so the instance holds no state.
     */
    public LifetimeMessageStatTest() {
    }

    private static Rate period(StatManager sm, String name, long period) {
        RateStat rs = sm.getRate(name);
        assertNotNull("stat must be registered: " + name, rs);
        return rs.getRate(period);
    }

    /**
     * <p>Both sides of the tuner's loss ratio carry the five-minute period it
     * samples, so neither half of the division is missing.
     */
    @Test
    public void testBothSidesOfTheLossRatioCarryTheTunedPeriod() {
        StatManager sm = new StatManager(I2PAppContext.getGlobalContext());
        ConnectionManager.registerLifetimeStats(sm);

        for (String name : new String[] { SENT, DUP_SENT }) {
            assertNotNull(name + " must have a 5-minute rate for Tuner.getAdditionalStat5Min()",
                          period(sm, name, RateConstants.FIVE_MINUTES));
            assertNotNull(name + " 1-minute", period(sm, name, RateConstants.ONE_MINUTE));
            assertNotNull(name + " 10-minute", period(sm, name, RateConstants.TEN_MINUTES));
            assertNotNull(name + " 1-hour", period(sm, name, RateConstants.ONE_HOUR));
        }
    }

    /**
     * <p>A sample published at stream close reaches the window the tuner reads,
     * not just the window the counter was previously registered with.
     */
    @Test
    public void testPublishedSampleReachesTheTunedWindow() {
        StatManager sm = new StatManager(I2PAppContext.getGlobalContext());
        ConnectionManager.registerLifetimeStats(sm);
        sm.addRateData(SENT, 17, 1234L);
        sm.addRateData(DUP_SENT, 3, 1234L);

        Rate sent = period(sm, SENT, RateConstants.FIVE_MINUTES);
        Rate dup = period(sm, DUP_SENT, RateConstants.FIVE_MINUTES);
        assertEquals("the messages-sent sample must reach the 5-minute window",
                     17.0d, sent.getCurrentTotalValue(), 0.0001d);
        assertEquals("the duplicate-messages sample must reach the same window",
                     3.0d, dup.getCurrentTotalValue(), 0.0001d);
    }

    /**
     * <p>Pins the failure mode: the same counter registered without the
     * five-minute period yields null where the tuner looks, while the minute
     * and hour periods still read as if the stat were healthy.
     */
    @Test
    public void testShortTermPeriodsMakeTheTunerBlind() {
        StatManager sm = new StatManager(I2PAppContext.getGlobalContext());
        sm.createRequiredRateStat(SENT, "Number of messages we send on a stream",
                                  "Stream", RateConstants.SHORT_TERM_RATES);
        assertNotNull(period(sm, SENT, RateConstants.ONE_MINUTE));
        assertNotNull(period(sm, SENT, RateConstants.ONE_HOUR));
        assertNull("without the period the tuner samples, the data never reaches it",
                   period(sm, SENT, RateConstants.FIVE_MINUTES));
    }

    /**
     * <p>A second registration against the same manager must not replace the stat
     * or truncate its periods.
     */
    @Test
    public void testRegistrationIsIdempotent() {
        StatManager sm = new StatManager(I2PAppContext.getGlobalContext());
        ConnectionManager.registerLifetimeStats(sm);
        RateStat first = sm.getRate(SENT);
        ConnectionManager.registerLifetimeStats(sm);
        assertSame(first, sm.getRate(SENT));
        assertNotNull(sm.getRate(SENT).getRate(RateConstants.FIVE_MINUTES));
    }
}
