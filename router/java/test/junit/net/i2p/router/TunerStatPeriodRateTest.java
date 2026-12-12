package net.i2p.router;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

import org.junit.Test;

import net.i2p.stat.Rate;
import net.i2p.stat.RateConstants;
import net.i2p.stat.RateStat;

/**
 * <p>Tests {@link Tuner#statPeriodRate}, the rate a tuning rule reads a window's
 * close time from.
 *
 * <p>That close time is the identity of the stat window a decision was taken on, and
 * it is what stops one closed window driving several steps of the same parameter. A
 * {@link RateStat} answers null for a period it was never registered with, so a
 * helper that names a period the stat does not carry answers "no stamp" - and every
 * caller treats a missing stamp as a fresh reading and acts again.
 * <p>Measured live over 5h20m, {@code tuner.paramWindowReuse} averaged 0.0 on a
 * router that wrote its parameters 10,639 times, because the helper asked for a
 * five-minute rate while {@code udp.sendConfirmTime} is registered with one minute,
 * ten minutes and an hour. The counter that exists to say how often the Tuner moves
 * on a stale reading reported that it never does.
 *
 * @since 0.9.72+
 */
public class TunerStatPeriodRateTest {

    /**
     * <p>The cases call a static decision on a stat built by hand, so they need no
     * router, context or running stats.
     */
    public TunerStatPeriodRateTest() {
    }

    /**
     * <p>The defect. This is the period set the UDP transport registers its RTT stats
     * with, and it carries no five-minute rate - the one the helper used to name.
     */
    @Test
    public void statWithoutAFiveMinuteRateStillHasAStamp() {
        RateStat rs = new RateStat("udp.sendConfirmTime", "Time to confirm a send",
                                   "Transport [UDP]",
                                   new long[] {RateConstants.ONE_MINUTE, RateConstants.TEN_MINUTES,
                                               RateConstants.ONE_HOUR});
        assertNull(rs.getRate(RateConstants.FIVE_MINUTES));
        Rate rate = Tuner.statPeriodRate(rs);
        assertNotNull(rate);
        assertEquals(RateConstants.ONE_MINUTE, rate.getPeriod());
    }

    /**
     * <p>When the stat does carry the window the rules read, that is the window whose
     * close time matters - a longer one closes less often than the value changes, and
     * gating on it would freeze the parameter for minutes at a time.
     */
    @Test
    public void theWindowTheRulesReadWins() {
        RateStat rs = new RateStat("stream.con.sendMessageSize", "Size of a sent message",
                                   "Stream",
                                   new long[] {RateConstants.FIVE_MINUTES, RateConstants.ONE_MINUTE,
                                               RateConstants.ONE_HOUR});
        assertEquals(RateConstants.ONE_MINUTE, Tuner.statPeriodRate(rs).getPeriod());
    }

    /**
     * <p>With no one-minute rate available, the shortest window the stat does carry is
     * the one that closes most often - how often a new reading can appear, which is
     * the same question the stamp answers.
     */
    @Test
    public void fallsBackToTheShortestWindowItHas() {
        RateStat rs = new RateStat("test.stat.longWindowsOnly", "A stat with no short window",
                                   "Test",
                                   new long[] {RateConstants.ONE_HOUR, RateConstants.TEN_MINUTES});
        assertEquals(RateConstants.TEN_MINUTES, Tuner.statPeriodRate(rs).getPeriod());
    }

    /** <p>No stat, no rate: the caller falls back to acting as it did before. */
    @Test
    public void unregisteredStatHasNoRate() {
        assertNull(Tuner.statPeriodRate(null));
    }

    /**
     * <p>The stamp is a real close time, not a placeholder, and two reads of the same
     * window compare equal while a closed window compares different - which is the
     * whole use of the value.
     */
    @Test
    public void theStampIsAComparableCloseTime() {
        RateStat rs = new RateStat("udp.worstRTOEstimate", "Worst retransmit estimate",
                                   "Transport [UDP]",
                                   new long[] {RateConstants.ONE_MINUTE, RateConstants.ONE_HOUR});
        double stamp = Tuner.statPeriodRate(rs).getLastCoalesceNow();
        assertEquals(stamp, Tuner.statPeriodRate(rs).getLastCoalesceNow(), 0.0);
        assertTrue(Tuner.BaseParam.signalIsFresh(stamp + 1, stamp));
        assertFalse(Tuner.BaseParam.signalIsFresh(stamp, stamp));
    }
}
