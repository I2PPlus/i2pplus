package net.i2p.router.tunnel.pool;

import static org.junit.Assert.assertEquals;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;

import org.junit.Test;

import net.i2p.router.RouterContext;
import net.i2p.stat.StatManager;

/**
 * <p>What one dispatch pass could spend, and what asked for it.
 * <p>
 * The per-iteration cap is the throughput ceiling for the whole tunnel
 * subsystem, and until now nothing recorded the demand beside it: the only row
 * carrying both numbers is DEBUG-only, and a cap of 3 against 272 queued builds
 * is a different decision from a cap of 3 against 4. These tests pin that the
 * pair is written, that it is registered - an unregistered name is dropped in
 * silence - and that the arithmetic cannot go negative.
 * <p>The demand is counted in build requests, not pools - a pool short of six
 * tunnels in each direction queues twelve entries - so the pool count is a
 * separate number, pinned here too. The third counter is the urgency behind the
 * cap: the pass spends up to {@link BuildExecutor#MAX_URGENT_PASS_BUILDS} on pools
 * that cannot wait, and until it was recorded neither of the other two could show
 * whether that allowance was what bound the pass. The fourth is what the pass
 * actually dispatched, which is the only one of the four that says which ceiling
 * the pass reached.
 *
 * @since 0.9.72+
 */
public class BuildExecutorPassBudgetTest {

    /** <p>Runs the budget writer; it holds no state. */
    public BuildExecutorPassBudgetTest() {}

    /**
     * <p>A context whose stat manager records every write.
     *
     * @return a context mock wired to a stat manager mock
     */
    private static RouterContext ctxWithStats(StatManager stats) {
        RouterContext ctx = mock(RouterContext.class);
        when(ctx.statManager()).thenReturn(stats);
        return ctx;
    }

    /**
     * <p>A counter written without its registration reports nothing while looking
     * like a working one, so the registration is part of the contract.
     */
    @Test
    public void everyPassCounterIsRegistered() {
        StatManager stats = mock(StatManager.class);
        BuildExecutor.registerStats(stats);
        verify(stats).createRequiredRateStat(eq(BuildExecutor.STAT_PASS_SLOTS), anyString(),
                                             anyString(), any(long[].class));
        verify(stats).createRequiredRateStat(eq(BuildExecutor.STAT_PASS_STARVED), anyString(),
                                             anyString(), any(long[].class));
        verify(stats).createRequiredRateStat(eq(BuildExecutor.STAT_PASS_URGENT), anyString(),
                                             anyString(), any(long[].class));
        verify(stats).createRequiredRateStat(eq(BuildExecutor.STAT_PASS_STARTED), anyString(),
                                             anyString(), any(long[].class));
    }

    /**
     * <p>The pass's own dispatch count is the only number that says which ceiling it
     * reached. Measured live over 62 minutes: 30.4 slots a pass against 12.6 builds
     * actually dispatched, with the Tuner still raising its urgent allowance to the top of
     * its band because builds were going unserved.
     */
    @Test
    public void whatThePassDispatchedIsRecordedApartFromWhatItWasAllowed() {
        StatManager stats = mock(StatManager.class);
        BuildExecutor.notePassBudget(ctxWithStats(stats), 30, 34, 31);
        BuildExecutor.notePassDispatched(ctxWithStats(stats), 13);
        verify(stats).addRateData(BuildExecutor.STAT_PASS_SLOTS, 30);
        verify(stats).addRateData(BuildExecutor.STAT_PASS_STARTED, 13);
    }

    /**
     * <p>A pass that dispatched nothing records 0, and a negative count cannot go below it.
     */
    @Test
    public void nothingDispatchedIsZeroNotNegative() {
        StatManager stats = mock(StatManager.class);
        RouterContext ctx = ctxWithStats(stats);
        BuildExecutor.notePassDispatched(ctx, 0);
        BuildExecutor.notePassDispatched(ctx, -4);
        verify(stats, times(2)).addRateData(BuildExecutor.STAT_PASS_STARTED, 0);
        verify(stats, never()).addRateData(BuildExecutor.STAT_PASS_STARTED, -4);
    }

    /**
     * <p>The measured shape: 3 slots against 272 build requests queued by 20 pools,
     * so 269 requests asked for a build this pass and went without.
     */
    @Test
    public void demandBeyondTheSlotsIsRecordedAsStarved() {
        StatManager stats = mock(StatManager.class);
        BuildExecutor.notePassBudget(ctxWithStats(stats), 3, 272, 0);
        verify(stats).addRateData(BuildExecutor.STAT_PASS_SLOTS, 3);
        verify(stats).addRateData(BuildExecutor.STAT_PASS_STARVED, 269);
    }

    /**
     * <p>The urgency behind the cap is recorded beside it. The cap spends up to
     * {@link BuildExecutor#MAX_URGENT_PASS_BUILDS} on pools that cannot wait, and
     * slots and starvation alone cannot show whether that allowance was what bound
     * the pass: 8 slots against 260 queued builds reads identically whether 8 of
     * them were urgent or none were.
     */
    @Test
    public void theUrgentShareOfDemandIsRecorded() {
        StatManager stats = mock(StatManager.class);
        BuildExecutor.notePassBudget(ctxWithStats(stats), 8, 260, 8);
        verify(stats).addRateData(BuildExecutor.STAT_PASS_URGENT, 8);

        StatManager none = mock(StatManager.class);
        BuildExecutor.notePassBudget(ctxWithStats(none), 8, 260, 0);
        verify(none).addRateData(BuildExecutor.STAT_PASS_URGENT, 0);
    }

    /**
     * <p>Urgent demand beyond the cap is still demand: a pass with 40 queued builds it
     * called urgent reports 40, not the 8 it was allowed to spend, or the counter
     * would read as a ceiling rather than as a shortfall.
     */
    @Test
    public void urgentDemandIsNotClampedToTheSlots() {
        StatManager stats = mock(StatManager.class);
        BuildExecutor.notePassBudget(ctxWithStats(stats), 8, 260, 40);
        verify(stats).addRateData(BuildExecutor.STAT_PASS_URGENT, 40);
    }

    /** <p>A pass with more slots than demand spent nothing on rationing. */
    @Test
    public void surplusSlotsStarveNobody() {
        StatManager stats = mock(StatManager.class);
        BuildExecutor.notePassBudget(ctxWithStats(stats), 8, 4, 4);
        verify(stats).addRateData(BuildExecutor.STAT_PASS_SLOTS, 8);
        verify(stats).addRateData(BuildExecutor.STAT_PASS_STARVED, 0);
    }

    /**
     * <p>Zero slots is the worst case for the pools, not a missing sample: every
     * queued build is starved, and the ceiling being at zero is itself the finding.
     */
    @Test
    public void zeroSlotsStarvesEveryQueuedBuild() {
        StatManager stats = mock(StatManager.class);
        BuildExecutor.notePassBudget(ctxWithStats(stats), 0, 5, 5);
        verify(stats).addRateData(BuildExecutor.STAT_PASS_SLOTS, 0);
        verify(stats).addRateData(BuildExecutor.STAT_PASS_STARVED, 5);
        verify(stats).addRateData(BuildExecutor.STAT_PASS_URGENT, 5);
    }

    /** <p>A pass that queued nothing and a negative input both report zero. */
    @Test
    public void nothingAskedAndNegativeInputsReportZero() {
        StatManager stats = mock(StatManager.class);
        BuildExecutor.notePassBudget(ctxWithStats(stats), 3, 0, 0);
        verify(stats).addRateData(BuildExecutor.STAT_PASS_STARVED, 0);

        StatManager other = mock(StatManager.class);
        BuildExecutor.notePassBudget(ctxWithStats(other), -1, -3, -7);
        verify(other).addRateData(BuildExecutor.STAT_PASS_SLOTS, 0);
        verify(other).addRateData(BuildExecutor.STAT_PASS_STARVED, 0);
        verify(other).addRateData(BuildExecutor.STAT_PASS_URGENT, 0);
    }

    /**
     * <p>The stat names are the ones the tuning pages and the log rows quote, so a
     * rename has to be deliberate rather than a typo in one of the two places.
     * <p>The starvation counter is named for builds, not pools: the wanted list
     * carries one entry per build a pool wants, and reading its size as a pool
     * count sent a reader after a pool-count bug that did not exist.
     */
    @Test
    public void statNamesAreTheDocumentedOnes() {
        assertEquals("tunnel.buildPassSlots", BuildExecutor.STAT_PASS_SLOTS);
        assertEquals("tunnel.buildPassStarvedBuilds", BuildExecutor.STAT_PASS_STARVED);
        assertEquals("tunnel.buildPassUrgentWanted", BuildExecutor.STAT_PASS_URGENT);
    }

    /**
     * <p>A pool that wants six tunnels in each direction is twelve entries and one
     * pool: the measured 272 entries came from 20 pools, and the two numbers have
     * to be reported apart or a thin pool reads as a missing pool.
     */
    @Test
    public void repeatedPoolEntriesCountOnce() {
        List<String> wanted = new ArrayList<>();
        for (int i = 0; i < 12; i++) {
            wanted.add(i < 6 ? "pool-a" : "pool-b");
        }
        assertEquals("twelve requests from two pools", 2,
                     BuildExecutor.distinctPools(wanted));
    }

    /** <p>An empty wanted list is no pools, not an unknown count. */
    @Test
    public void noRequestsMeansNoPools() {
        assertEquals(0, BuildExecutor.distinctPools(new ArrayList<>()));
    }

    /**
     * <p>Folding is by {@code hashCode()} and {@code equals()} together, and
     * {@link TunnelPool} overrides neither, so pool entries fold only when they
     * are the same object. Pinned both ways against stand-ins so the rule is
     * written down: a pool that ever grew value equality would start folding two
     * pools into one count, and one that grew a value hashCode without equals
     * would stop folding the same pool's twelve requests at all.
     */
    @Test
    public void distinctPoolsFoldsOnHashAndEqualsTogether() {
        Object first = new Object() {
            /** <p>Compares equal to anything, to show folding follows equals. */
            @Override public boolean equals(Object o) {return true;}
            /** <p>Matches anything, to show folding follows the hash as well. */
            @Override public int hashCode() {return 0;}
        };
        Object same = new Object() {
            /** <p>Compares equal to anything, to show folding follows equals. */
            @Override public boolean equals(Object o) {return true;}
            /** <p>Matches anything, to show folding follows the hash as well. */
            @Override public int hashCode() {return 0;}
        };
        assertEquals("entries agreeing on hash and equals fold", 1,
                     BuildExecutor.distinctPools(Arrays.asList(first, same)));

        Object otherHash = new Object() {
            /** <p>Compares equal to anything, to show a differing hash still splits. */
            @Override public boolean equals(Object o) {return true;}
            /** <p>Deliberately unlike the first, to show the hash is consulted first. */
            @Override public int hashCode() {return 7;}
        };
        assertEquals("a differing hash keeps them apart", 2,
                     BuildExecutor.distinctPools(Arrays.asList(first, otherHash)));
    }
}
