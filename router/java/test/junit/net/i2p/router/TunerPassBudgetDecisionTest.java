package net.i2p.router;

import static org.junit.Assert.assertEquals;

import org.junit.Test;

/**
 * <p>Which way a dispatch pass's build budget should move, given what the pass wanted, what
 * it was allowed to spend, and what it left unserved. The three have to be read together:
 * starvation on its own does not say which budget caused it, and a budget that a pass never
 * spent is headroom, not a limit.
 *
 * <p>Measured live over 74 min on 2026-12-20 on a floodfill: each pass wanted 41.1 urgent
 * builds, was allowed 10.3 slots and left 31.3 builds starved, while the concurrency ceiling
 * stood elevated to 63-96 with only 35.2 builds in flight. The per-pass budget was the limit.
 * The opposite case is a pass that starves builds without spending what it was given - then
 * the concurrency ceiling or the 2s per-hop dispatch spacing binds, and moving this budget
 * changes nothing but the number on the tuning page.
 *
 * @since 0.9.72+
 */
public class TunerPassBudgetDecisionTest {

    /**
     * <p>Builds nothing - the rule under test is a static of {@link Tuner}.
     */
    public TunerPassBudgetDecisionTest() {
    }

    /** <p>Live window: builds a pass queued and left with no slot. */
    private static final double LIVE_STARVED = 31.3d;

    /** <p>Live window: urgent build requests one pass queued. */
    private static final double LIVE_URGENT_WANTED = 41.1d;

    /** <p>Live window: slots one pass was allowed to spend. */
    private static final double LIVE_SLOTS = 10.3d;

    /** <p>The per-pass ceiling that window was running under. */
    private static final int CEILING = 16;

    /** <p>The urgent allowance that window was running under. */
    private static final int ALLOWANCE = 8;

    /**
     * <p>The live window, against both budgets: demand outruns the 8-build allowance and the
     * 16-build ceiling alike, with builds going unserved, so both should climb.
     */
    @Test
    public void theLiveWindowSaysBothBudgetsBind() {
        assertEquals(Tuner.PassBudgetMove.RAISE,
                     Tuner.passBudgetMove(LIVE_STARVED, LIVE_URGENT_WANTED, LIVE_SLOTS, ALLOWANCE));
        assertEquals(Tuner.PassBudgetMove.RAISE,
                     Tuner.passBudgetMove(LIVE_STARVED, LIVE_URGENT_WANTED, LIVE_SLOTS, CEILING));
    }

    /**
     * <p>Starved builds while the pass spent far less than it was allowed, and asked for less
     * than it was allowed: this budget is not what starved them, and raising it buys a wider
     * number on the tuning page and nothing else.
     */
    @Test
    public void aBudgetThePassDidNotSpendIsNotTheLimit() {
        assertEquals(Tuner.PassBudgetMove.HOLD,
                     Tuner.passBudgetMove(LIVE_STARVED, 5, 4, CEILING));
    }

    /**
     * <p>Nothing starved and the demand fits well inside the budget: it may come down. The
     * pass spending its whole budget anyway is the reason the lower half needs both tests -
     * that spending is the only headroom a pool has when its leases lapse together.
     */
    @Test
    public void anIdleBudgetComesDown() {
        assertEquals(Tuner.PassBudgetMove.LOWER, Tuner.passBudgetMove(0, 3, 2, CEILING));
        assertEquals(Tuner.PassBudgetMove.HOLD, Tuner.passBudgetMove(0, 16, 16, CEILING));
    }

    /**
     * <p>A pass that spent its whole budget and still left builds unserved is budget-bound
     * even with no demand counter to compare against.
     */
    @Test
    public void spendingTheWholeBudgetWithBuildsUnservedRaisesIt() {
        assertEquals(Tuner.PassBudgetMove.RAISE,
                     Tuner.passBudgetMove(1, Double.NaN, CEILING, CEILING));
    }

    /**
     * <p>Unserved builds, no demand counter, and a pass that did not spend its budget: the
     * constraint is elsewhere and nothing here can attribute the starvation to this budget.
     */
    @Test
    public void partialSpendingWithoutDemandDataHolds() {
        assertEquals(Tuner.PassBudgetMove.HOLD, Tuner.passBudgetMove(1, Double.NaN, 5, CEILING));
    }

    /**
     * <p>No pass counters at all is no measurement. A budget that froze on an empty stat
     * could never be moved by its own signal again.
     */
    @Test
    public void noDataHoldsTheBudget() {
        assertEquals(Tuner.PassBudgetMove.HOLD,
                     Tuner.passBudgetMove(Double.NaN, Double.NaN, Double.NaN, CEILING));
        assertEquals(Tuner.PassBudgetMove.HOLD, Tuner.passBudgetMove(Double.NaN, 41, 10, CEILING));
    }
}
