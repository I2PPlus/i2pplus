package net.i2p.router.tunnel.pool;

import static org.junit.Assert.*;

import org.junit.Test;

/**
 * <p>Pins how long a hop may keep a build request waiting on a next-hop lookup.
 *
 * <p>The lookup grant ({@link BuildHandler}'s next-hop lookup timeout) is a
 * request to the netdb, not a bound on the wait: the search job runs to its own
 * adaptive RouterInfo cap and can requeue, so the callback that ends the wait
 * lands whenever it likes. Measured live on 2026-12-04 over 896 rejected builds:
 * the hop waited a median 6000ms, p90 12734ms and a maximum 17463ms, while the
 * Tuner holds the originator's build reply timeout at 5000ms. 568 of the 896
 * rejections (63%) therefore landed after the originator had given up on the
 * build, 172 of them more than 10s after, and each one held a build-handler queue
 * entry and one of the 64 next-hop lookup slots for a tunnel nobody was waiting
 * for. The deadline below bounds the wait by the budget the originator itself
 * publishes - the same bound {@link BuildHandler#shouldRetryLookup} and
 * {@link BuildHandler#pendingLookupMaxAge} already apply to the retry and to the
 * pending queue.
 *
 * @since 0.9.72+
 */
public class BuildHandlerLookupBudgetTest {

    /** <p>Tuner-default per-attempt grant for one next-hop lookup. */
    private static final int LOOKUP_MS = 5 * 1000;
    /** <p>Live Tuner value of the originator's build reply timeout. */
    private static final int REPLY_MS = 5 * 1000;
    /** <p>Initial attempt plus {@link BuildHandler#MAX_NEXT_HOP_LOOKUP_RETRIES}. */
    private static final int ATTEMPTS = BuildHandler.MAX_NEXT_HOP_LOOKUP_RETRIES + 1;
    /** <p>Grace so a callback already in flight wins the race. */
    private static final long MARGIN_MS = 2 * 1000L;
    /**
     * <p>A share of 100% is the rule as it stood before the share existed: the
     * lookup may hold the whole reply budget. The pins below that use it are
     * about the chain and the budget, not about the share.
     */
    private static final int FULL_SHARE = 100;
    /** <p>The share the router ships with. */
    private static final int SHARE = BuildHandler.DEFAULT_LOOKUP_BUDGET_SHARE_PERCENT;
    /** <p>Arbitrary wall-clock start of the lookup chain. */
    private static final long START = 1_700_000_000_000L;

    /**
     * <p>The live case: a 5s grant, two attempts allowed, and an originator that
     * gives up on the reply after 5s. The chain may not spend more than the
     * reply budget, so the request is rejected 7s after the lookup began rather
     * than whenever the netdb finally calls back.
     */
    @Test
    public void testDeadlineUsesTheReplyBudgetNotTheChainLength() {
        assertEquals(START + REPLY_MS + MARGIN_MS,
                     BuildHandler.nextHopLookupDeadline(START, LOOKUP_MS, ATTEMPTS,
                                                        REPLY_MS, FULL_SHARE, MARGIN_MS));
    }

    /**
     * <p>A longer reply budget does not stretch the wait past the attempts the
     * request actually has: two 5s attempts end the chain at 10s.
     */
    @Test
    public void testDeadlineNeverOutrunsTheAttemptChain() {
        assertEquals(START + ATTEMPTS * LOOKUP_MS + MARGIN_MS,
                     BuildHandler.nextHopLookupDeadline(START, LOOKUP_MS, ATTEMPTS,
                                                        15 * 1000, FULL_SHARE, MARGIN_MS));
    }

    /** <p>No reply timeout configured: the chain length is the only bound. */
    @Test
    public void testDeadlineFallsBackToTheChainWhenNoBudgetIsConfigured() {
        assertEquals(START + ATTEMPTS * LOOKUP_MS + MARGIN_MS,
                     BuildHandler.nextHopLookupDeadline(START, LOOKUP_MS, ATTEMPTS,
                                                        0, SHARE, MARGIN_MS));
        assertEquals(START + ATTEMPTS * LOOKUP_MS + MARGIN_MS,
                     BuildHandler.nextHopLookupDeadline(START, LOOKUP_MS, ATTEMPTS,
                                                        -1, SHARE, MARGIN_MS));
    }

    /**
     * <p>The budget deadline must fire before the slot-release deadline, or it frees
     * nothing: the slot deadline is the leak guard at the end of the whole chain,
     * and with the reply timeout at 5s it sits at 12s.
     */
    @Test
    public void testBudgetDeadlinePrecedesTheSlotDeadline() {
        long budget = BuildHandler.nextHopLookupDeadline(START, LOOKUP_MS, ATTEMPTS,
                                                         REPLY_MS, FULL_SHARE, MARGIN_MS);
        long slot = START + ATTEMPTS * LOOKUP_MS + MARGIN_MS;
        assertTrue("budget deadline " + (budget - START) + "ms must precede slot deadline " +
                   (slot - START) + "ms", budget < slot);
    }

    /**
     * <p>A hop that is only allowed one attempt is bounded by that attempt, not by
     * the two-attempt chain the retry would have made.
     */
    @Test
    public void testSingleAttemptChainIsBoundedByOneGrant() {
        assertEquals(START + LOOKUP_MS + MARGIN_MS,
                     BuildHandler.nextHopLookupDeadline(START, LOOKUP_MS, 1,
                                                        15 * 1000, FULL_SHARE, MARGIN_MS));
    }

    /**
     * <p>The measured shape: the 896 rejections of that window, bucketed by the
     * second they reported waiting. A 5s reply budget plus the 2s grace ends the
     * wait at 7s, which cuts the 311 rejections (35%) that landed past it - time
     * spent on a build its originator had already abandoned - while the median
     * case, which resolves in the 6s bucket, is untouched.
     */
    @Test
    public void testMeasuredRejectionsCutByTheDeadline() {
        // bucket second -> rejections, from the live ring on 2026-12-04
        int[] waitedS = {0, 1, 2, 3, 4, 5, 6, 7, 8, 9, 10, 11, 12, 13, 14, 15};
        int[] counts = {144, 27, 61, 53, 43, 120, 137, 89, 27, 23, 32, 32, 30, 28, 25, 25};
        int total = 0;
        for (int c : counts) {
            total += c;
        }
        assertEquals(896, total);
        long deadlineMs = BuildHandler.nextHopLookupDeadline(0, LOOKUP_MS, ATTEMPTS,
                                                             REPLY_MS, FULL_SHARE,
                                                             MARGIN_MS);
        long deadlineS = deadlineMs / 1000L;
        assertEquals(7L, deadlineS);
        int cut = 0;
        for (int i = 0; i < waitedS.length; i++) {
            if (waitedS[i] >= deadlineS) {cut += counts[i];}
        }
        assertEquals("rejections past the 7s deadline", 311, cut);
        // the median bucket resolves inside the deadline and keeps its lookup
        assertTrue("the 6s bucket must survive", counts[6] > 0);
    }

    /**
     * <p>The shipped share halves the wait, and that is the point: the reject is not
     * the end of the build - the hop that receives it reselects and tries again -
     * and a lookup that held the whole reply budget leaves that retry starting
     * already expired.
     */
    @Test
    public void testDefaultShareLeavesTheCallerRoomToRetry() {
        long deadline = BuildHandler.nextHopLookupDeadline(START, LOOKUP_MS, ATTEMPTS,
                                                          REPLY_MS, SHARE, MARGIN_MS);
        assertEquals(START + REPLY_MS / 2 + MARGIN_MS, deadline);
        assertTrue("reject at " + (deadline - START) + "ms must land inside the " +
                   REPLY_MS + "ms the caller still has", deadline - START < REPLY_MS);
    }

    /**
     * <p>The same measured window at the shipped share: the wait ends at 4.5s
     * instead of 7s, so the rejections that reported waiting 5s or longer - 568 of
     * the 896, 63% - are cut, while a lookup that resolves inside its grant
     * (about 145ms on average, {@code tunnel.nextHopLookupSuccessTime}) is untouched.
     */
    @Test
    public void testMeasuredRejectionsCutByTheDefaultShare() {
        // bucket second -> rejections, from the live ring on 2026-12-04
        int[] waitedS = {0, 1, 2, 3, 4, 5, 6, 7, 8, 9, 10, 11, 12, 13, 14, 15};
        int[] counts = {144, 27, 61, 53, 43, 120, 137, 89, 27, 23, 32, 32, 30, 28, 25, 25};
        long deadlineMs = BuildHandler.nextHopLookupDeadline(0, LOOKUP_MS, ATTEMPTS,
                                                             REPLY_MS, SHARE, MARGIN_MS);
        assertEquals(4500L, deadlineMs);
        int cut = 0;
        for (int i = 0; i < waitedS.length; i++) {
            if (waitedS[i] * 1000L >= deadlineMs) {cut += counts[i];}
        }
        assertEquals("rejections past the 4.5s deadline", 568, cut);
    }

    /**
     * <p>The share is clamped where it is applied, so a config value
     * outside the usable range cannot arm a search with no chance of answering,
     * or let one hold a budget the caller still needs.
     */
    @Test
    public void testLookupBudgetIsClampedToAUsableShare() {
        assertEquals(5000L, BuildHandler.nextHopLookupBudgetMs(2 * REPLY_MS, 50));
        assertEquals(2 * REPLY_MS, BuildHandler.nextHopLookupBudgetMs(2 * REPLY_MS, 100));
        // above the ceiling a lookup may not take more than the whole budget
        assertEquals(2 * REPLY_MS, BuildHandler.nextHopLookupBudgetMs(2 * REPLY_MS, 250));
        // at or below the floor the floor keeps the search worth arming
        long floor = 2 * REPLY_MS * BuildHandler.MIN_LOOKUP_BUDGET_SHARE_PERCENT / 100;
        assertEquals(floor, BuildHandler.nextHopLookupBudgetMs(2 * REPLY_MS, 0));
        assertEquals(floor, BuildHandler.nextHopLookupBudgetMs(2 * REPLY_MS, -25));
        // no reply budget configured - the caller uses the chain length
        assertEquals(0L, BuildHandler.nextHopLookupBudgetMs(0, SHARE));
        assertEquals(0L, BuildHandler.nextHopLookupBudgetMs(-1, SHARE));
    }
}
