package net.i2p.router;

import static org.junit.Assert.assertEquals;

import org.junit.Test;

/**
 * <p>How far a handler-thread cap moves when a load branch fires on a cap that sits
 * below the value the tree ships.
 * <p>
 * Every growth branch in the handler policy steps by a fraction of the running
 * value. That is right for a pool the policy has sized from load and wrong for a
 * number a previous session left behind: the live router restored a summed handler
 * cap of 2 against a shipped default of 96, the then-current "Handlers blocked 1s+"
 * branch fired
 * and added max(2/8, 1) - one thread per 15s - so the cap reached 11 in eight
 * minutes while the console queued behind it. The same shape applied to the
 * per-tunnel share, restored at 9 against a default of 384.
 * <p>These tests pin the correction: a growth request made below the shipped default
 * reaches that default in one pass, a pass with no load signal is left alone, a
 * legitimately reclaimed pool may still sit under the default, and the heap ceiling
 * still wins when it is lower.
 *
 * @since 0.9.72+
 */
public class TunerHandlerDefaultReachTest {

    /** <p>The parameter's own floor, both handler-thread params ship with it. */
    private static final int MIN = 2;

    /** <p>A heap-derived ceiling for the summed budget, as {@code _effMax} gives. */
    private static final int MAX = 512;

    /** <p>The shipped default for {@code i2ptunnel.serverHandler.threads}. */
    private static final int SUMMED_DEFAULT = 96;

    /** <p>The shipped default for the per-tunnel handler share. */
    private static final int PER_TUNNEL_DEFAULT = 384;

    /** <p>Runs the policy helpers; they hold no state. */
    public TunerHandlerDefaultReachTest() {}

    /**
     * <p>The measured case. A cap of 2, ten connections waiting behind it, two of
     * them busy and no CPU pressure: the ladder asks for 10 and the correction makes
     * it 96, so the console stops waiting eight minutes for a number the tree already
     * chose. The branch name is unchanged - the change row still says what was read,
     * not that a default was applied.
     */
    @Test
    public void aRestoredCapReachesTheDefaultInOnePass() {
        Tuner.HandlerCap asked = Tuner.handlerCapDecision(2, MIN, MAX,
                                                          10, 2, 1500, 20, Double.NaN);
        assertEquals(10, asked.target);
        assertEquals("Handlers saturated", asked.branch);
        Tuner.HandlerCap held = Tuner.reachShippedDefault(asked, 2, SUMMED_DEFAULT, MAX);
        assertEquals(SUMMED_DEFAULT, held.target);
        assertEquals("Handlers saturated", held.branch);
    }

    /**
     * <p>The same shape on the per-tunnel share: restored at 9, saturated pool with a
     * backlog, the ladder asks for 17 threads and the correction answers 384. One
     * pass instead of the 47 passes the fraction-of-current step needed to get back
     * to what a single server tunnel ships with.
     */
    @Test
    public void aRestoredShareReachesItsDefaultToo() {
        Tuner.HandlerCap asked = Tuner.handlerCapDecision(9, MIN, PER_TUNNEL_DEFAULT,
                                                          40, 9, 100, 20, Double.NaN);
        assertEquals(17, asked.target);
        Tuner.HandlerCap held = Tuner.reachShippedDefault(asked, 9, PER_TUNNEL_DEFAULT,
                                                          PER_TUNNEL_DEFAULT);
        assertEquals(PER_TUNNEL_DEFAULT, held.target);
    }

    /**
     * <p>A cap already at or above the shipped default is sized by load, not
     * restored, and the correction must not touch it: 200 threads with 120 waiting
     * behind them and connects completing promptly grows by the backlog branch's own
     * quarter step to 250, not to 96 and not to the ceiling.
     */
    @Test
    public void aCapSizedByLoadKeepsItsOwnStep() {
        Tuner.HandlerCap asked = Tuner.handlerCapDecision(200, MIN, MAX,
                                                          120, 50, 0, 20, Double.NaN);
        assertEquals(250, asked.target);
        Tuner.HandlerCap held = Tuner.reachShippedDefault(asked, 200, SUMMED_DEFAULT, MAX);
        assertEquals(asked.target, held.target);
    }

    /**
     * <p>A pass with no load signal is left exactly where the ladder put it. The
     * correction only applies to a request to grow, so an idle router still reclaims
     * its quiet pools and the reclaim floor in {@code handlerCapFloor()} stays the
     * only thing bounding how far down they go.
     */
    @Test
    public void aQuietPassIsNotPushedUp() {
        Tuner.HandlerCap idle = Tuner.handlerCapDecision(200, MIN, MAX,
                                                         0, 0, 0, 20, Double.NaN);
        assertEquals("Reclaiming an idle pool", idle.branch);
        Tuner.HandlerCap heldIdle = Tuner.reachShippedDefault(idle, 200, SUMMED_DEFAULT, MAX);
        assertEquals(idle.target, heldIdle.target);
        Tuner.HandlerCap floor = Tuner.handlerCapDecision(2, MIN, MAX,
                                                          0, 0, 0, 20, Double.NaN);
        assertEquals(2, floor.target);
        assertEquals(2, Tuner.reachShippedDefault(floor, 2, SUMMED_DEFAULT, MAX).target);
    }

    /**
     * <p>A pool the policy reclaimed below the default on its own merits stays there.
     * 120 threads, queue empty, nothing blocked: the reclaim branch walks it to 105
     * and the correction leaves that alone, because the request is a shrink. And a
     * ladder answer already past the default is not pulled back to it from a lower
     * running value - the default is a floor on a growth request, never a ceiling on
     * one.
     */
    @Test
    public void aLegitimatelyReclaimedPoolStaysUnderTheDefault() {
        Tuner.HandlerCap asked = Tuner.handlerCapDecision(120, MIN, MAX,
                                                          0, 0, 0, 20, Double.NaN);
        assertEquals(105, asked.target);
        Tuner.HandlerCap held = Tuner.reachShippedDefault(asked, 120, SUMMED_DEFAULT, MAX);
        assertEquals(105, held.target);
        // a ladder answer above the default is left alone from below it as well
        assertEquals(105, Tuner.reachShippedDefault(asked, 90, SUMMED_DEFAULT, MAX).target);
    }

    /**
     * <p>The heap ceiling still wins. Both call sites pass their heap-derived
     * ceiling, so on a box that cannot host 96 handler threads the correction stops
     * at what memory allows rather than at the number the tree ships.
     */
    @Test
    public void theHeapCeilingStillBoundsTheDefault() {
        Tuner.HandlerCap asked = Tuner.handlerCapDecision(2, MIN, 8,
                                                          10, 2, 1500, 20, Double.NaN);
        assertEquals(8, asked.target);
        assertEquals(8, Tuner.reachShippedDefault(asked, 2, SUMMED_DEFAULT, 8).target);
    }

    /**
     * <p>A default below the running value is not a growth target. A router whose
     * user set the default to 8 and whose pool sits at 200 grows on load, and the
     * correction leaves the ladder's own answer alone - it raises a cap toward the
     * default, it never drags one down to it.
     */
    @Test
    public void aDefaultBelowTheCapIsNotATarget() {
        Tuner.HandlerCap asked = Tuner.handlerCapDecision(200, MIN, MAX,
                                                          120, 50, 0, 20, Double.NaN);
        assertEquals(250, Tuner.reachShippedDefault(asked, 200, 8, MAX).target);
    }

    /**
     * <p>The correction never lowers a request. A growth branch that already asked
     * past the default - a saturated pool at 90 with a default of 96 asking for 135
     * - keeps its larger answer, so the shipped default is a floor on how far a
     * growth request reaches, not a cap on growth itself.
     */
    @Test
    public void aRequestPastTheDefaultIsNotLowered() {
        Tuner.HandlerCap asked = Tuner.handlerCapDecision(90, MIN, MAX,
                                                          200, 90, 100, 20, Double.NaN);
        assertEquals(135, asked.target);
        assertEquals(135, Tuner.reachShippedDefault(asked, 90, SUMMED_DEFAULT, MAX).target);
    }
}
