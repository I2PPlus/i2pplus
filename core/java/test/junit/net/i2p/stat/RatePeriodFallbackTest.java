package net.i2p.stat;

import static org.junit.Assert.*;

import java.io.ByteArrayInputStream;
import java.util.Properties;

import org.junit.Test;

/**
 * <p>Pins which load of a rate with no stored period is a fact worth a log row.
 *
 * <p>{@link RateStat#load} loads every period of the stat it is handed, so a peer
 * profile that never did the activity a rate counts reaches the missing-period
 * fallback once per period: seven rows on one startup, for
 * {@code tunnelCreateResponseTime.24h/60m/10m} and
 * {@code tunnelHistory.failRate/rejectRate.60m/10m}, and not one of them a
 * migration. Only a prefix that holds data but no period is pre-0.9.71 data.
 *
 * @since 0.9.72+
 */
public class RatePeriodFallbackTest {

    /**
     * <p>Runs the cases; each builds its own rate or stat, so the class itself holds
     * nothing between them.
     */
    public RatePeriodFallbackTest() {
    }

    /** <p>One day, in ms - the longest span a peer profile stores a rate under. */
    private static final long DAY = 24L * 60 * 60 * 1000;

    /** <p>One hour, in ms - the span {@code tunnelHistory} rates are kept at. */
    private static final long HOUR = 60L * 60 * 1000;

    /** <p>Ten minutes, in ms - the shortest span a peer profile stores a rate under. */
    private static final long MINUTES_10 = 10L * 60 * 1000;

    /**
     * <p>A prefix with no keys at all is a peer that never did the thing being counted,
     * and that is not a migration.
     */
    @Test
    public void anAbsentPrefixIsNotAMigration() {
        assertFalse(Rate.periodMigrationNeeded(0, 0));
        assertFalse(Rate.periodMigrationNeeded(-1, 0));
    }

    /**
     * <p>Data was stored under the prefix, but before the period was stored with it.
     */
    @Test
    public void dataWithoutAPeriodIsAMigration() {
        assertTrue(Rate.periodMigrationNeeded(0, 1700000000000L));
        assertTrue(Rate.periodMigrationNeeded(-5, 1700000000000L));
    }

    /**
     * <p>A stored period needs no fallback and says nothing.
     */
    @Test
    public void aStoredPeriodNeedsNothing() {
        assertFalse(Rate.periodMigrationNeeded((int) HOUR, 0));
        assertFalse(Rate.periodMigrationNeeded((int) MINUTES_10, 1700000000000L));
    }

    /**
     * <p>The startup case: the profile has no data for this period, and the constructed
     * period must survive untouched rather than fall back to the hardcoded default.
     */
    @Test
    public void loadingAnAbsentPrefixKeepsTheConstructedPeriod() {
        Rate rate = new Rate(DAY);
        rate.load(new Properties(), "tunnelCreateResponseTime.24h", true);
        assertEquals(DAY, rate.getPeriod());
    }

    /**
     * <p>The migration case: pre-0.9.71 data, written without a period. The constructor's
     * period is the right one for this rate, and the loaded counts still arrive.
     *
     * @throws Exception if the stored properties cannot be read
     */
    @Test
    public void loadingPre0971DataKeepsTheConstructedPeriod() throws Exception {
        Properties props = new Properties();
        props.load(new ByteArrayInputStream(
                ("tunnelHistory.failRate.60m.creationDate=1700000000000\n" +
                 "tunnelHistory.failRate.60m.currentEventCount=7\n").getBytes("UTF-8")));
        Rate rate = new Rate(HOUR);
        rate.load(props, "tunnelHistory.failRate.60m", true);
        assertEquals(HOUR, rate.getPeriod());
        assertEquals(7, rate.getCurrentEventCount());
    }

    /**
     * <p>A multi-period stat loaded from a profile that carries only some of its periods:
     * every rate keeps its own period, which is what the hardcoded fallback used to
     * corrupt - one 60000 for a 24h rate.
     *
     * @throws Exception if the stored properties cannot be read
     */
    @Test
    public void partialDataKeepsEachPeriodsOwnSpan() throws Exception {
        long[] periods = { MINUTES_10, HOUR, DAY };
        RateStat stat = new RateStat("tunnelCreateResponseTime", "test", "test", periods);
        Properties props = new Properties();
        props.load(new ByteArrayInputStream(
                ("tunnelCreateResponseTime.60m.period=" + HOUR + '\n' +
                 "tunnelCreateResponseTime.60m.creationDate=1700000000000\n" +
                 "tunnelCreateResponseTime.60m.currentEventCount=3\n").getBytes("UTF-8")));
        stat.load(props, "tunnelCreateResponseTime", true);
        assertEquals(MINUTES_10, stat.getRate(MINUTES_10).getPeriod());
        assertEquals(HOUR, stat.getRate(HOUR).getPeriod());
        assertEquals(DAY, stat.getRate(DAY).getPeriod());
        assertEquals(3, stat.getRate(HOUR).getCurrentEventCount());
    }

    /**
     * <p>A round trip stores the period, so the current format never reaches the fallback.
     *
     * @throws Exception if the stored properties cannot be read
     */
    @Test
    public void aStoredRateCarriesItsPeriodBackOut() throws Exception {
        Rate rate = new Rate(MINUTES_10);
        rate.addData(500, 1);
        StringBuilder buf = new StringBuilder(512);
        rate.store("dbIntroduction.10m", buf, false);
        Properties props = new Properties();
        props.load(new ByteArrayInputStream(buf.toString().getBytes("UTF-8")));
        Rate back = new Rate(HOUR);
        back.load(props, "dbIntroduction.10m", true);
        assertEquals(MINUTES_10, back.getPeriod());
    }
}
