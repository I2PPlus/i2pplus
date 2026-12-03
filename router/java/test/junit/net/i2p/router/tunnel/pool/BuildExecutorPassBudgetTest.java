package net.i2p.router.tunnel.pool;

import static org.junit.Assert.assertEquals;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import org.junit.Test;

import net.i2p.router.RouterContext;
import net.i2p.stat.StatManager;

/**
 * What one dispatch pass could spend, and what asked for it.
 * <p>
 * The per-iteration cap is the throughput ceiling for the whole tunnel
 * subsystem, and until now nothing recorded the demand beside it: the only row
 * carrying both numbers is DEBUG-only, and a cap of 3 against 215 queued pools
 * is a different decision from a cap of 3 against 4. These tests pin that the
 * pair is written, that it is registered (an unregistered name is dropped in
 * silence), and that the arithmetic cannot go negative.
 *
 * @since 0.9.72+
 */
public class BuildExecutorPassBudgetTest {

    /** Runs the budget writer; it holds no state. */
    public BuildExecutorPassBudgetTest() {}

    /**
     * A context whose stat manager records every write.
     *
     * @return a context mock wired to a stat manager mock
     */
    private static RouterContext ctxWithStats(StatManager stats) {
        RouterContext ctx = mock(RouterContext.class);
        when(ctx.statManager()).thenReturn(stats);
        return ctx;
    }

    /**
     * A counter written without its registration reports nothing while looking
     * like a working one, so the registration is part of the contract.
     */
    @Test
    public void bothCountersAreRegistered() {
        StatManager stats = mock(StatManager.class);
        BuildExecutor.registerStats(stats);
        verify(stats).createRequiredRateStat(eq(BuildExecutor.STAT_PASS_SLOTS), anyString(),
                                             anyString(), any(long[].class));
        verify(stats).createRequiredRateStat(eq(BuildExecutor.STAT_PASS_STARVED), anyString(),
                                             anyString(), any(long[].class));
    }

    /**
     * The measured shape: 3 slots against a queue of 215 pools, so 212 pools
     * asked for a build this pass and went without.
     */
    @Test
    public void demandBeyondTheSlotsIsRecordedAsStarved() {
        StatManager stats = mock(StatManager.class);
        BuildExecutor.notePassBudget(ctxWithStats(stats), 3, 215);
        verify(stats).addRateData(BuildExecutor.STAT_PASS_SLOTS, 3);
        verify(stats).addRateData(BuildExecutor.STAT_PASS_STARVED, 212);
    }

    /** A pass with more slots than demand spent nothing on rationing. */
    @Test
    public void surplusSlotsStarveNobody() {
        StatManager stats = mock(StatManager.class);
        BuildExecutor.notePassBudget(ctxWithStats(stats), 8, 4);
        verify(stats).addRateData(BuildExecutor.STAT_PASS_SLOTS, 8);
        verify(stats).addRateData(BuildExecutor.STAT_PASS_STARVED, 0);
    }

    /**
     * Zero slots is the worst case for the pools, not a missing sample: every
     * queued pool is starved, and the ceiling being at zero is itself the finding.
     */
    @Test
    public void zeroSlotsStarvesEveryQueuedPool() {
        StatManager stats = mock(StatManager.class);
        BuildExecutor.notePassBudget(ctxWithStats(stats), 0, 5);
        verify(stats).addRateData(BuildExecutor.STAT_PASS_SLOTS, 0);
        verify(stats).addRateData(BuildExecutor.STAT_PASS_STARVED, 5);
    }

    /** A pass that queued nothing and a negative input both report zero. */
    @Test
    public void nothingAskedAndNegativeInputsReportZero() {
        StatManager stats = mock(StatManager.class);
        BuildExecutor.notePassBudget(ctxWithStats(stats), 3, 0);
        verify(stats).addRateData(BuildExecutor.STAT_PASS_STARVED, 0);

        StatManager other = mock(StatManager.class);
        BuildExecutor.notePassBudget(ctxWithStats(other), -1, -3);
        verify(other).addRateData(BuildExecutor.STAT_PASS_SLOTS, 0);
        verify(other).addRateData(BuildExecutor.STAT_PASS_STARVED, 0);
    }

    /**
     * The stat names are the ones the tuning pages and the log rows quote, so a
     * rename has to be deliberate rather than a typo in one of the two places.
     */
    @Test
    public void statNamesAreTheDocumentedOnes() {
        assertEquals("tunnel.buildPassSlots", BuildExecutor.STAT_PASS_SLOTS);
        assertEquals("tunnel.buildPassStarvedPools", BuildExecutor.STAT_PASS_STARVED);
    }
}
