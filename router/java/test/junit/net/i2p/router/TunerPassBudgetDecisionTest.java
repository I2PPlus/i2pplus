package net.i2p.router;

import static org.junit.Assert.assertEquals;

import org.junit.Test;

/**
 * <p>Which way a dispatch pass's build budget should move, given what the pass wanted, what
 * it actually dispatched, and what it left unserved. The three have to be read together:
 * starvation on its own does not say which budget caused it, and a budget the pass never
 * reached is headroom, not a limit.
 *
 * <p>Two live windows pin the difference. Measured over 74 min on 2026-12-20 on a floodfill,
 * each pass wanted 41.1 urgent builds, was allowed 10.3 slots and left 31.3 builds starved,
 * while the concurrency ceiling stood elevated to 63-96 with only 35.2 builds in flight - the
 * per-pass budget was the limit. Sixty-two minutes after both budgets were widened, a pass
 * wanted 30.7 urgent builds, was allowed 30.4 slots and dispatched 12.6, leaving 3.2 starved:
 * the unserved builds were held by the configure throttle and the concurrency ceiling, and
 * the allowance that had been raised to its band ceiling was never reached. A pass that
 * starves builds without dispatching its allowance is not starved by its allowance.
 *
 * @since 0.9.72+
 */
public class TunerPassBudgetDecisionTest {

    /**
     * <p>Builds nothing - the rule under test is a static of {@link Tuner}.
     */
    public TunerPassBudgetDecisionTest() {
    }

    /** <p>Window A: builds a pass queued and left with no slot. */
    private static final double A_STARVED = 31.3d;

    /** <p>Window A: urgent build requests one pass queued. */
    private static final double A_URGENT_WANTED = 41.1d;

    /** <p>Window A: build requests one pass actually dispatched. */
    private static final double A_STARTED = 10.3d;

    /** <p>Window B: the same three counters after both budgets were widened. */
    private static final double B_STARVED = 3.2d;

    /** <p>Window B: urgent build requests one pass queued. */
    private static final double B_URGENT_WANTED = 30.7d;

    /** <p>Window B: build requests one pass actually dispatched. */
    private static final double B_STARTED = 12.6d;

    /** <p>The urgent allowance window A was running under. */
    private static final int ALLOWANCE = 8;

    /** <p>The per-pass ceiling window A was running under. */
    private static final int CEILING = 16;

    /** <p>The urgent allowance window B was running under, at its band ceiling. */
    private static final int RAISED_ALLOWANCE = 32;

    /**
     * <p>Window A, against the allowance it was running under: demand outran it, the pass
     * dispatched past it, and builds went unserved, so it should climb.
     */
    @Test
    public void theFirstLiveWindowSaysTheAllowanceWasTheLimit() {
        assertEquals(Tuner.PassBudgetMove.RAISE,
                     Tuner.passBudgetMove(A_STARVED, A_URGENT_WANTED, A_STARTED, ALLOWANCE));
    }

    /**
     * <p>Window A against the 16-build ceiling: the pass dispatched 10.3, under the ceiling,
     * so the ceiling was not what starved those builds - the concurrency reductions above it
     * were, and raising the ceiling would have bought a wider number and nothing else.
     */
    @Test
    public void aCeilingThePassDidNotReachDoesNotMove() {
        assertEquals(Tuner.PassBudgetMove.HOLD,
                     Tuner.passBudgetMove(A_STARVED, A_URGENT_WANTED, A_STARTED, CEILING));
    }

    /**
     * <p>Window B: 3.2 builds a pass still go unserved, but the pass dispatched 12.6 against
     * an allowance of 32 and wanted 30.7 - it never reached the allowance, so the allowance
     * is not what starved them and it should come back down. This is the case the dispatch
     * counter exists for: on the slots counter the same pass reads 30.4 allowed against 30.7
     * wanted, which looks exactly like a binding budget.
     */
    @Test
    public void theSecondLiveWindowSendsTheRaisedAllowanceBackDown() {
        assertEquals(Tuner.PassBudgetMove.LOWER,
                     Tuner.passBudgetMove(B_STARVED, B_URGENT_WANTED, B_STARTED, RAISED_ALLOWANCE));
    }

    /**
     * <p>Raising needs both halves: builds unserved <b>and</b> the pass reaching this budget
     * with demand at least that high. A pass that dispatched its allowance but never wanted
     * that much has spare allowance already, and a pass that wanted it and did not dispatch
     * it was stopped by something else.
     */
    @Test
    public void raisingNeedsThePassToHaveReachedTheBudgetAndWantedIt() {
        // dispatched the allowance, wanted less of it
        assertEquals(Tuner.PassBudgetMove.HOLD, Tuner.passBudgetMove(5, 3, 10, ALLOWANCE));
        // wanted far more than the allowance, dispatched less of it
        assertEquals(Tuner.PassBudgetMove.HOLD, Tuner.passBudgetMove(5, 41, 3, ALLOWANCE));
    }

    /**
     * <p>An idle budget comes down whatever its starvation counter says - a budget the pass
     * neither reached nor wanted cannot be what starved anything - and a budget the pass is
     * spending exactly, with nothing starved, holds rather than cutting the headroom a pool
     * has when its leases lapse together.
     */
    @Test
    public void anIdleBudgetComesDownASpentOneHolds() {
        assertEquals(Tuner.PassBudgetMove.LOWER, Tuner.passBudgetMove(0, 3, 2, ALLOWANCE));
        assertEquals(Tuner.PassBudgetMove.LOWER, Tuner.passBudgetMove(B_STARVED, 3, 2, ALLOWANCE));
        assertEquals(Tuner.PassBudgetMove.HOLD,
                     Tuner.passBudgetMove(0, ALLOWANCE, ALLOWANCE, ALLOWANCE));
    }

    /**
     * <p>No pass counters at all is no measurement. A budget that froze on an empty stat
     * could never be moved by its own signal again, and a partial one cannot attribute the
     * starvation to anything.
     */
    @Test
    public void noDataHoldsTheBudget() {
        double nan = Double.NaN;
        assertEquals(Tuner.PassBudgetMove.HOLD, Tuner.passBudgetMove(nan, nan, nan, CEILING));
        assertEquals(Tuner.PassBudgetMove.HOLD,
                     Tuner.passBudgetMove(A_STARVED, nan, A_STARTED, CEILING));
        assertEquals(Tuner.PassBudgetMove.HOLD,
                     Tuner.passBudgetMove(A_STARVED, A_URGENT_WANTED, nan, CEILING));
        assertEquals(Tuner.PassBudgetMove.HOLD,
                     Tuner.passBudgetMove(nan, A_URGENT_WANTED, A_STARTED, CEILING));
    }
}
