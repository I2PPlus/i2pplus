package net.i2p.util;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import org.junit.Test;

/**
 * <p>What stops eepget from retrying.
 *
 * <p>Pins {@link EepGet#unproductiveAttempts(int, boolean)} and
 * {@link EepGet#retryBudgetExhausted(int, int, int, long)}. The old rule counted
 * every attempt, so a 185 MB download that resumed on every attempt was abandoned
 * at 89.9 MB with 104 MB left, after 11 attempts that had moved it 31 MB. An
 * attempt that moved bytes is not a step toward giving up, so it resets the count
 * instead of adding to it, and a separate ceiling keeps the loop finite when
 * every attempt is productive.
 *
 * @since 0.9.72+
 */
public class EepGetRetryBudgetTest {

    /** <p>The shipped complete-fails cap, so the pins move only if the policy does. */
    private static final int COMPLETE_FAILS = EepGet.DEFAULT_MAX_COMPLETE_FAILS;

    /** <p>The shipped rounds ceiling, same reason. */
    private static final int ROUNDS = EepGet.MAX_PRODUCTIVE_ROUNDS;

    /**
     * <p>Builds nothing - the decisions under test are static.
     */
    public EepGetRetryBudgetTest() {
    }

    /** <p>An attempt that moved body bytes never counts against the budget. */
    @Test
    public void testAnAttemptThatMovedBytesResetsTheCount() {
        assertEquals(0, EepGet.unproductiveAttempts(0, true));
        assertEquals("a long streak is wiped out by one resume", 0, EepGet.unproductiveAttempts(9, true));
    }

    /** <p>An attempt that moved nothing is one step toward giving up. */
    @Test
    public void testAnAttemptThatMovedNothingCounts() {
        assertEquals(1, EepGet.unproductiveAttempts(0, false));
        assertEquals(2, EepGet.unproductiveAttempts(1, false));
        assertEquals(10, EepGet.unproductiveAttempts(9, false));
    }

    /**
     * <p>The measured 185 MB run: 11 attempts, three of which moved the file
     * (58.9 MB, 30 KB and 30.9 MB), so the longest streak without data was six
     * and the fetch should have kept going instead of stopping at 89.9 MB with
     * 104 MB left.
     */
    @Test
    public void testAResumingDownloadDoesNotExhaustItsBudget() {
        int numRetries = 10;
        int unproductive = 0;
        int attempts = 0;
        // advanced = the attempt wrote body bytes, as the fetch loop measures it
        boolean[] advanced = {true, false, false, false, false, false,
                              false, true, false, false, true};
        for (boolean adv : advanced) {
            attempts++;
            unproductive = EepGet.unproductiveAttempts(unproductive, adv);
            assertFalse("stopped after attempt " + attempts + " with 104 MB left",
                        EepGet.retryBudgetExhausted(unproductive, attempts, numRetries, 58_914_320L));
        }
        assertEquals("the last attempt moved bytes, so the streak is clear", 0, unproductive);
    }

    /** <p>A streak longer than the budget ends the fetch even while resuming works. */
    @Test
    public void testAStreakPastTheBudgetEndsTheFetch() {
        int numRetries = 10;
        assertFalse(EepGet.retryBudgetExhausted(numRetries, numRetries, numRetries, 1000L));
        assertTrue(EepGet.retryBudgetExhausted(numRetries + 1, numRetries + 1, numRetries, 1000L));
    }

    /**
     * <p>Productive attempts do not count against the budget, so a second ceiling
     * bounds the loop: {@value EepGet#MAX_PRODUCTIVE_ROUNDS} budgets worth of
     * attempts, however good each one is.
     */
    @Test
    public void testAnEndlesslyResumingFetchStillStops() {
        int numRetries = 10;
        int ceiling = numRetries * ROUNDS;
        assertFalse(EepGet.retryBudgetExhausted(0, ceiling, numRetries, 1000L));
        assertTrue(EepGet.retryBudgetExhausted(0, ceiling + 1, numRetries, 1000L));
        assertTrue("and the ceiling holds for a large budget",
                   EepGet.retryBudgetExhausted(0, Integer.MAX_VALUE, numRetries, 1000L));
    }

    /**
     * <p>With nothing on disk, the older complete-fails cap applies even when the
     * retry budget is larger - a server that never answered is not a download
     * worth an hour of attempts.
     */
    @Test
    public void testNothingOnDiskUsesTheCompleteFailsCap() {
        int numRetries = COMPLETE_FAILS * 4;
        assertFalse(EepGet.retryBudgetExhausted(1, COMPLETE_FAILS, numRetries, 0L));
        assertTrue(EepGet.retryBudgetExhausted(1, COMPLETE_FAILS + 1, numRetries, 0L));
        // a resumed baseline lifts that cap, and the streak rule alone applies
        assertFalse(EepGet.retryBudgetExhausted(1, COMPLETE_FAILS + 1, numRetries, 1L));
    }

    /** <p>A budget of zero means one attempt, with or without progress. */
    @Test
    public void testZeroRetriesMeansOneAttempt() {
        assertTrue(EepGet.retryBudgetExhausted(1, 1, 0, 0L));
        assertTrue("the rounds ceiling bounds a zero budget too",
                   EepGet.retryBudgetExhausted(0, 1, 0, 0L));
    }
}
