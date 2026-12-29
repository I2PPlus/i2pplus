package net.i2p.router;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertSame;
import static org.junit.Assert.assertTrue;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import java.io.File;
import java.lang.reflect.Field;

import org.junit.After;
import org.junit.Before;
import org.junit.Test;

import net.i2p.stat.RateConstants;
import net.i2p.stat.RateStat;
import net.i2p.stat.StatManager;
import net.i2p.util.LogManager;

/**
 * <p>Every stat the Tuner writes is created before it is written.
 * <p>{@link StatManager#addRateData(String, long)} looks the name up and throws the
 * write away when no such stat exists, logging only a DEBUG line, so a counter that
 * was written but never created recorded nothing while reading, at the write site and
 * on the stats page, like a working counter. Six of the Tuner's own counters were in
 * that state: the four brake holds, the applied count and the dead-lever count. They
 * are the whole of the "is the Tuner tuning or just shaking" measurement, and on a
 * router running at its normal log level they were the only trace of the brakes, so
 * the measurement was not being taken at all - the stats page listed
 * {@code tuner.paramBlind} and {@code tuner.paramPinned} and nothing about holds.
 * <p>These tests pin the registration itself: each written name resolves, a write to
 * it is counted, the gauges carry the hour and day buckets a range change gets judged
 * against, and registering the family twice does not reset what was counted.
 *
 * @since 0.9.72+
 */
public class TunerStatRegistrationTest {

    /** <p>The stat manager the cases run against. */
    private StatManager _stats;

    /** <p>The context the registration ran against, for the re-registration case. */
    private RouterContext _ctx;

    /** <p>Scratch config dir - only LogManager and the context mock need it. */
    private File _tmpDir;

    /**
     * <p>Runs the cases. Each builds its own context and manager, so no counter
     * created by one case is visible to the next.
     */
    public TunerStatRegistrationTest() {
    }

    /**
     * <p>Builds a context with a real {@code StatManager} and a real
     * {@code LogManager} - the registration and the read-back have to go the way
     * production runs them, through the same manager - and registers the Tuner's
     * stat family on it.
     */
    @Before
    public void setUp() {
        _tmpDir = new File(System.getProperty("java.io.tmpdir"),
                           "i2p-tuner-stats-" + System.nanoTime());
        assertTrue(_tmpDir.mkdirs());
        _ctx = mock(RouterContext.class);
        when(_ctx.getConfigDir()).thenReturn(_tmpDir);
        when(_ctx.getRouterDir()).thenReturn(_tmpDir);
        // LogManager reads the logger config path out of router.config; an
        // unstubbed mock returns null and new File(null) throws.
        when(_ctx.getProperty(anyString(), anyString()))
                .thenReturn(new File(_tmpDir, "logger.config").getAbsolutePath());
        // Build the LogManager before stubbing: its constructor calls back into
        // the RouterContext mock, and doing that inside a thenReturn() argument
        // leaves that stubbing unfinished.
        LogManager logs = new LogManager(_ctx);
        when(_ctx.logManager()).thenReturn(logs);
        _stats = new StatManager(_ctx);
        when(_ctx.statManager()).thenReturn(_stats);
        Tuner.registerStats(_ctx);
    }

    /** <p>Removes the scratch directory. */
    @After
    public void tearDown() {
        File[] children = _tmpDir.listFiles();
        if (children != null) {
            for (File c : children) {c.delete();}
        }
        _tmpDir.delete();
    }

    /**
     * <p>Every stat name a write site in {@code Tuner} hands to
     * {@code addRateData()}. A name missing here is a counter that records nothing,
     * and a name here that no write site uses is a series on the stats page that is
     * always zero.
     *
     * @return the names the Tuner writes
     */
    private static String[] writtenCounters() {
        return new String[] {
            Tuner.PARAM_HELD_PAIR_STAT, Tuner.PARAM_HELD_DEADBAND_STAT,
            Tuner.PARAM_HELD_STALE_STAT, Tuner.PARAM_HELD_REVERSAL_STAT,
            Tuner.PARAM_APPLIED_STAT, Tuner.PARAM_UNANSWERED_STAT,
            Tuner.PARAM_PINNED_STAT, Tuner.PARAM_BLIND_STAT,
            Tuner.PARAM_WINDOW_REUSE_STAT, Tuner.PARAM_UPDATE_FAILED_STAT,
            Tuner.HANDLER_QUEUE_TOTAL_STAT, Tuner.HANDLER_ACTIVE_TOTAL_STAT,
            "router.defaultProcessingTimeThrottleTarget",
        };
    }

    /**
     * <p>Every written name resolves to a stat. This is the invariant the silent
     * drop breaks, and it is why the write sites and the registration share one
     * constant.
     */
    @Test
    public void everyWrittenNameIsRegistered() {
        for (String name : writtenCounters()) {
            assertNotNull(name + " is written but never created, so addRateData() " +
                          "drops it with only a DEBUG line",
                          _stats.getRate(name));
        }
    }

    /**
     * <p>A write to a registered counter is counted. Registering a name no write
     * site uses, or spelling it differently at the two ends, would pass the lookup
     * case and still report nothing.
     */
    @Test
    public void writesAreCounted() {
        for (String name : writtenCounters()) {
            _stats.addRateData(name, 7);
            RateStat rs = _stats.getRate(name);
            assertEquals(name + " did not record the value written to it", 1,
                         rs.getLifetimeEventCount());
            assertEquals(name + " did not keep the written value", 7.0,
                         rs.getLifetimeAverageValue(), 0.001);
        }
    }

    /**
     * <p>The per-stage CPU stats are created too - one per tracked transport worker
     * stage - since a stage that is not registered scales its pool on a NaN.
     */
    @Test
    public void cpuStageStatsAreRegistered() {
        for (String stage : stageTable()) {
            assertNotNull(Tuner.STAGE_STAT_PREFIX + stage + " is not registered",
                          _stats.getRate(Tuner.STAGE_STAT_PREFIX + stage));
        }
    }

    /**
     * <p>The Tuner's stage table, read out of the class the way
     * {@code TunerCpuStageNamesTest} reads it - the table is private and the
     * registration loop walks it in declaration order.
     *
     * @return the tracked stage stems, in declaration order
     */
    private static String[] stageTable() {
        try {
            Field f = Tuner.class.getDeclaredField("CPU_STAGES");
            f.setAccessible(true);
            return (String[]) f.get(null);
        } catch (ReflectiveOperationException re) {
            throw new AssertionError("Tuner.CPU_STAGES is not reachable", re);
        }
    }

    /**
     * <p>The Tuner's own counters are grouped under "Tuner" so the stats page lists
     * them beside each other, and the two handler sums stay under "I2PTunnel" beside
     * the per-tunnel samples they are summed from.
     */
    @Test
    public void countersAreGroupedForTheStatsPage() {
        for (String name : writtenCounters()) {
            String want = name.startsWith("i2ptunnel.") ? "I2PTunnel" : "Tuner";
            assertEquals(name + " is in the wrong stats group", want,
                         _stats.getRate(name).getGroupName());
        }
    }

    /**
     * <p>The gauge counters carry the hour and day buckets as well as the minute.
     * The Tuner writes one point per slow cycle, four to the minute, so the minute
     * bucket moves with the load and a range or pacing change has to be judged
     * against the longer windows.
     */
    @Test
    public void gaugesCarryHourAndDayBuckets() {
        String[] gauges = new String[] {
            Tuner.PARAM_HELD_PAIR_STAT, Tuner.PARAM_HELD_DEADBAND_STAT,
            Tuner.PARAM_HELD_STALE_STAT, Tuner.PARAM_HELD_REVERSAL_STAT,
            Tuner.PARAM_APPLIED_STAT, Tuner.PARAM_UNANSWERED_STAT,
            Tuner.PARAM_PINNED_STAT, Tuner.PARAM_BLIND_STAT,
            Tuner.PARAM_WINDOW_REUSE_STAT,
        };
        for (String name : gauges) {
            long[] periods = _stats.getRate(name).getPeriods();
            assertTrue(name + " has no hour bucket to judge a change against",
                       hasPeriod(periods, RateConstants.ONE_HOUR));
            assertTrue(name + " has no day bucket to judge a change against",
                       hasPeriod(periods, RateConstants.ONE_DAY));
        }
    }

    /**
     * <p>Whether a stat was created with this bucket length.
     *
     * @param periods the buckets the stat carries, as {@code RateStat.getPeriods()}
     *                returns them
     * @param period the bucket length to look for, in ms
     * @return true when the stat has that bucket
     */
    private static boolean hasPeriod(long[] periods, long period) {
        if (periods == null) {return false;}
        for (long p : periods) {
            if (p == period) {return true;}
        }
        return false;
    }

    /**
     * <p>Registering the family again keeps what was counted. The Tuner constructor
     * runs once per router start, and a registration that replaced the stat instead
     * of leaving it would zero the Tuner's history on a tunable-machinery restart.
     */
    @Test
    public void registeringTwiceKeepsTheHistory() {
        _stats.addRateData(Tuner.PARAM_APPLIED_STAT, 1);
        RateStat before = _stats.getRate(Tuner.PARAM_APPLIED_STAT);
        Tuner.registerStats(_ctx);
        assertSame("re-registration replaced the counter and zeroed it", before,
                   _stats.getRate(Tuner.PARAM_APPLIED_STAT));
        assertEquals(1, before.getLifetimeEventCount());
    }
}
