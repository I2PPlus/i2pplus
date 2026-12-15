package net.i2p.router.tunnel.pool;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import org.junit.Test;

import net.i2p.router.RouterContext;
import net.i2p.stat.StatManager;

/**
 * <p>What the builds one dispatch pass queued were for.
 * <p>
 * The pass counters say a pass wanted 27.8 cannot-wait builds against 8.4 slots, and
 * nothing said why, so the 3.4x oversubscription could only be argued about: a pool
 * that has lost every tunnel and a pool replacing tunnels that expire on schedule both
 * look like one entry in the wanted list, and a rationing cap that cannot tell them
 * apart cuts the wrong one. These tests pin that the reasons are separated, that one
 * pool is counted under exactly one of them, that the tally adds up to the queue the
 * pass built, and that each reason is registered - an unregistered name reports
 * nothing while looking like a working counter.
 *
 * @since 0.9.72+
 */
public class BuildExecutorDemandTallyTest {

    /** <p>Runs the tally helpers; they hold no state. */
    public BuildExecutorDemandTallyTest() {}

    /**
     * <p>A context whose stat manager records every write.
     *
     * @param stats the stat manager to hand out
     * @return a context mock wired to that stat manager
     */
    private static RouterContext ctxWithStats(StatManager stats) {
        RouterContext ctx = mock(RouterContext.class);
        when(ctx.statManager()).thenReturn(stats);
        return ctx;
    }

    /**
     * <p>A pass's demand tally, empty.
     *
     * @return a fresh tally sized for every reason
     */
    private static int[] tally() {
        return new int[BuildExecutor.DEMAND_REASONS];
    }

    /**
     * <p>A reason that is counted but never registered reports nothing, and the graph
     * frames that read it render as an empty page, so registration is part of the
     * contract for every entry of the tally.
     */
    @Test
    public void everyDemandReasonIsRegistered() {
        StatManager stats = mock(StatManager.class);
        BuildExecutor.registerStats(stats);
        for (String name : BuildExecutor.DEMAND_STATS) {
            verify(stats).createRequiredRateStat(eq(name), anyString(), anyString(),
                                                 any(long[].class));
        }
    }

    /**
     * <p>Every reason has a name and a description at the same index, and the tally
     * size matches them, so a reason added to one array cannot be registered under a
     * description belonging to another or dropped from the tally entirely.
     */
    @Test
    public void theNameAndDescriptionTablesAgree() {
        assertEquals(BuildExecutor.DEMAND_REASONS, BuildExecutor.DEMAND_STATS.length);
        assertEquals(BuildExecutor.DEMAND_REASONS, BuildExecutor.DEMAND_DESCRIPTIONS.length);
        for (String description : BuildExecutor.DEMAND_DESCRIPTIONS) {
            assertFalse("a reason needs a description", description.isEmpty());
        }
    }

    /**
     * <p>A pool with no active tunnel is the collapsed case: nothing is carrying
     * traffic, so its builds cannot wait for the next pass.
     */
    @Test
    public void aPoolWithNoActiveTunnelIsCollapsed() {
        int[] t = tally();
        BuildExecutor.noteBuildDemand(t, true, false, true, 4);
        assertEquals(4, t[BuildExecutor.DEMAND_COLLAPSED]);
        assertEquals(0, t[BuildExecutor.DEMAND_ZERO_HOP]);
        assertEquals(0, t[BuildExecutor.DEMAND_SHORTFALL]);
        assertEquals(0, t[BuildExecutor.DEMAND_EXPIRY]);
    }

    /**
     * <p>A pool left on a zero-hop fallback is an anonymity failure whatever its
     * tunnel count, so it is counted as the zero-hop case even when it also holds no
     * active multi-hop tunnel. The two conditions are reported apart because the
     * second is a slower emergency than the first, and a reader of the graph has to
     * be able to tell a router with no tunnels from a router with unanonymous ones.
     */
    @Test
    public void aZeroHopFallbackIsCountedAsTheAnonymityCase() {
        int[] t = tally();
        BuildExecutor.noteBuildDemand(t, true, true, true, 3);
        assertEquals(3, t[BuildExecutor.DEMAND_ZERO_HOP]);
        assertEquals(0, t[BuildExecutor.DEMAND_COLLAPSED]);
    }

    /**
     * <p>A pool below its target but holding active tunnels is a shortfall: the
     * tunnels it has work, the count is what is missing.
     */
    @Test
    public void aPoolBelowItsTargetIsAShortfall() {
        int[] t = tally();
        BuildExecutor.noteBuildDemand(t, false, false, true, 2);
        assertEquals(2, t[BuildExecutor.DEMAND_SHORTFALL]);
        assertEquals(0, t[BuildExecutor.DEMAND_COLLAPSED]);
    }

    /**
     * <p>A pool at its target that is replacing GOOD tunnels before they expire is the
     * routine case, and the one a rationing cap should cut first: the tunnels it is
     * replacing are still carrying traffic.
     */
    @Test
    public void aPoolReplacingExpiringTunnelsIsRoutine() {
        int[] t = tally();
        BuildExecutor.noteBuildDemand(t, false, false, false, 6);
        assertEquals(6, t[BuildExecutor.DEMAND_EXPIRY]);
        assertEquals(0, t[BuildExecutor.DEMAND_SHORTFALL]);
    }

    /**
     * <p>One pool, one reason: a collapsed pool is also below target, and counting it
     * under both would make the tally add up to more than the pass queued, which is
     * the arithmetic a reader uses to check the tally against the pass counters.
     */
    @Test
    public void onePoolIsCountedUnderExactlyOneReason() {
        int[] t = tally();
        BuildExecutor.noteBuildDemand(t, true, true, true, 5);
        int total = 0;
        for (int n : t) {total += n;}
        assertEquals(5, total);
    }

    /**
     * <p>The measured shape: 20 pools, some collapsed, some replacing on schedule.
     * The tally has to add up to the wanted list the pass built, or the reason split
     * is a story told beside the numbers rather than a breakdown of them.
     */
    @Test
    public void theTallyAddsUpToTheQueuedBuilds() {
        int[] t = tally();
        BuildExecutor.noteBuildDemand(t, true, false, true, 2);    // collapsed client pool
        BuildExecutor.noteBuildDemand(t, true, true, true, 1);     // zero-hop fallback
        BuildExecutor.noteBuildDemand(t, false, false, true, 3);   // below target
        BuildExecutor.noteBuildDemand(t, false, false, false, 6);  // expiry replacements
        BuildExecutor.noteBuildDemand(t, false, false, false, 4);  // more expiry replacements
        int total = 0;
        for (int n : t) {total += n;}
        assertEquals(16, total);
        assertEquals(2, t[BuildExecutor.DEMAND_COLLAPSED]);
        assertEquals(1, t[BuildExecutor.DEMAND_ZERO_HOP]);
        assertEquals(3, t[BuildExecutor.DEMAND_SHORTFALL]);
        assertEquals(10, t[BuildExecutor.DEMAND_EXPIRY]);
    }

    /**
     * <p>A pass that queued nothing records zeros for every reason. The absence of a
     * reason is the fact a reader needs beside a later pass that queued thirty, and a
     * sample that is simply missing reads as a gap in the graph instead.
     */
    @Test
    public void aQuietPassRecordsZeros() {
        StatManager stats = mock(StatManager.class);
        BuildExecutor.noteBuildDemandStats(ctxWithStats(stats), tally());
        for (String name : BuildExecutor.DEMAND_STATS) {
            verify(stats).addRateData(name, 0);
        }
    }

    /**
     * <p>Each reason is written under its own name, in tally order, so the graph
     * frames and the console descriptions line up with the counters actually being
     * fed.
     */
    @Test
    public void eachReasonIsWrittenUnderItsOwnName() {
        StatManager stats = mock(StatManager.class);
        int[] t = tally();
        BuildExecutor.noteBuildDemand(t, true, false, true, 2);
        BuildExecutor.noteBuildDemand(t, false, false, false, 7);
        BuildExecutor.noteBuildDemandStats(ctxWithStats(stats), t);
        verify(stats).addRateData("tunnel.buildDemandCollapsed", 2);
        verify(stats).addRateData("tunnel.buildDemandExpiry", 7);
        verify(stats).addRateData("tunnel.buildDemandZeroHop", 0);
        verify(stats).addRateData("tunnel.buildDemandShortfall", 0);
    }

    /**
     * <p>A tally that is the wrong shape is a construction slip, not a licence to
     * write a sample under a name nobody registered, and a null context or tally must
     * not end a build pass: this is telemetry on the path that keeps the tunnels up.
     */
    @Test
    public void aMalformedTallyIsIgnored() {
        int[] shortTally = new int[BuildExecutor.DEMAND_REASONS - 1];
        BuildExecutor.noteBuildDemand(shortTally, true, false, true, 4);
        BuildExecutor.noteBuildDemand(null, true, false, true, 4);
        StatManager stats = mock(StatManager.class);
        RouterContext ctx = ctxWithStats(stats);
        BuildExecutor.noteBuildDemandStats(ctx, shortTally);
        BuildExecutor.noteBuildDemandStats(null, tally());
        verify(stats, never()).addRateData(anyString(), anyLong());
    }

    /**
     * <p>A pool that queued no build contributes nothing, so a pass cannot invent
     * demand out of a zero or negative count - the negative case is what a cap that
     * clamped a pool below zero would produce.
     */
    @Test
    public void noBuildsAddsNothing() {
        int[] t = tally();
        BuildExecutor.noteBuildDemand(t, true, false, true, 0);
        BuildExecutor.noteBuildDemand(t, false, false, false, -3);
        for (int n : t) {assertEquals(0, n);}
    }
}
