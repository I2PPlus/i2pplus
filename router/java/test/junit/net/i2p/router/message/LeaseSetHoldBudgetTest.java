package net.i2p.router.message;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertTrue;

import org.junit.Test;

/**
 * <p>The pure decision behind how many waits one send may spend
 * ({@link OutboundClientMessageOneShotJob#leaseSetHoldLimit(long, long, int)}).
 * <p>
 * The budget used to be a fixed 8 waits, justified in its own comment by "a search is
 * given about 16s" - but 8 polls of 1.5s is 12s, so a send parked behind a LeaseSet
 * search ran out of its own budget some 4s before the search it was waiting for could
 * answer, and died exactly as it did before the hold existed. The live router shows the
 * pair: 6,315 sends dropped as in-flight duplicates and 3,428 as cooldown refusals,
 * while the same hold succeeded 70,628 times, and the log writes the drop beside the
 * answer - "Skipping send to [x] -&gt; LeaseSet lookup in flight, 17s remaining" next to
 * "Send FAIL to [x] after 18099ms -&gt; No remote LeaseSet". Each was a streaming SYN
 * the caller then retransmitted for seconds.
 * <p>
 * The budget is therefore sized from the window in front of the send. Pure and static,
 * so no router is needed.
 *
 * @since 0.9.72+
 */
public class LeaseSetHoldBudgetTest {

    /** <p>Longest single poll of a running search, as the production gate uses it. */
    private static final long POLL = 1_500;

    /** <p>Longest single wait for a cooldown window whose lapse is known. */
    private static final long COOLDOWN_STEP = 10_000;

    /** <p>Floor the production gate passes. */
    private static final int MIN_HOLDS = 4;

    /**
     * <p>The measured case: a search with 17s left, polled every 1.5s, needs 12 waits
     * to cover it and one more in case a wait is cut short by the send's own deadline.
     * The fixed 8 this replaced was 4s short of the window, which is the 18,099 ms
     * "No remote LeaseSet" the answer arrived at.
     */
    @Test
    public void theBudgetCoversTheSearchBeingWaitedFor() {
        int waits = OutboundClientMessageOneShotJob.leaseSetHoldLimit(17_000, POLL, MIN_HOLDS);
        assertEquals(13, waits);
        assertTrue("13 waits of 1.5s must cover the 17s search window", waits * POLL >= 17_000);
    }

    /**
     * <p>A cooldown window is waited out in known-length steps, so the budget is the
     * window over that step: a 30s cooldown is three waits, and the +1 covers a wait
     * cut short by the send's own deadline.
     */
    @Test
    public void theBudgetCoversAKnownCooldownWindow() {
        assertEquals(4, OutboundClientMessageOneShotJob.leaseSetHoldLimit(30_000,
                                                                        COOLDOWN_STEP, MIN_HOLDS));
        // one wait would cover a 10s cooldown, so the floor governs and the send gets
        // its four chances regardless
        assertEquals(MIN_HOLDS, OutboundClientMessageOneShotJob.leaseSetHoldLimit(10_000,
                                                                                COOLDOWN_STEP,
                                                                                MIN_HOLDS));
    }

    /**
     * <p>A window that has already lapsed still gets a wait - the floor - because the
     * send has to be re-run to notice, and a tiny window is not a reason to fail it.
     */
    @Test
    public void aLapsedOrTinyWindowStillGetsItsChance() {
        assertEquals(MIN_HOLDS,
                     OutboundClientMessageOneShotJob.leaseSetHoldLimit(0, POLL, MIN_HOLDS));
        assertEquals(MIN_HOLDS,
                     OutboundClientMessageOneShotJob.leaseSetHoldLimit(-60_000, POLL, MIN_HOLDS));
        assertEquals(MIN_HOLDS,
                     OutboundClientMessageOneShotJob.leaseSetHoldLimit(500, POLL, MIN_HOLDS));
    }

    /**
     * <p>A cadence of zero cannot divide, and must not turn into an unbounded budget:
     * the floor is the answer.
     */
    @Test
    public void aCadenceOfZeroFallsBackToTheFloor() {
        assertEquals(MIN_HOLDS,
                     OutboundClientMessageOneShotJob.leaseSetHoldLimit(60_000, 0, MIN_HOLDS));
        assertEquals(MIN_HOLDS,
                     OutboundClientMessageOneShotJob.leaseSetHoldLimit(60_000, -1, MIN_HOLDS));
    }

    /**
     * <p>The budget grows with the window and never shrinks below the floor, so a
     * longer search is waited out longer rather than being cut by a constant.
     */
    @Test
    public void aLongerWindowBuysMoreWaitsNotFewer() {
        int shortWindow = OutboundClientMessageOneShotJob.leaseSetHoldLimit(3_000, POLL, MIN_HOLDS);
        int longWindow = OutboundClientMessageOneShotJob.leaseSetHoldLimit(30_000, POLL, MIN_HOLDS);
        assertTrue(shortWindow + " < " + longWindow, shortWindow < longWindow);
        assertTrue(longWindow * POLL >= 30_000);
    }
}
