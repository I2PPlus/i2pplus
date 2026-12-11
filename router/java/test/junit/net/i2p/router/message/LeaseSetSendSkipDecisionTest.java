package net.i2p.router.message;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertTrue;

import org.junit.Test;

import net.i2p.router.message.OutboundCache.LsSkip;

/**
 * <p>The two pure decisions behind the LeaseSet send gate:
 * {@link OutboundCache#leaseSetSendSkip} - is this send suppressed, and by
 * which of the two mechanisms - and {@link OutboundCache#failCooldownMs} - how
 * long a failed lookup suppresses the destination.
 * <p>
 * The split the first one enforces is the point. A cooldown is a judgement
 * about a destination and suppresses every send until it expires; an in-flight
 * lookup is deduplication of work already running and must end when that
 * lookup ends. Suppressing on a fixed interval instead - the shape this
 * replaces - failed a page's parallel asset requests for the whole interval
 * even after the lookup had resolved in a few hundred ms.
 * <p>
 * The second decides the cooldown length from what the lookup learned, so a
 * search that never reached the network does not blackhole a destination we
 * browsed minutes ago. The window it measures against comes from
 * {@link OutboundClientMessageOneShotJob#leaseSetLookupTimeoutMs(int)}, which
 * tracks the deadline the search itself runs under; a fixed window wider than
 * that cap made the verdict branch unreachable.
 *
 * @since 0.9.72+
 */
public class LeaseSetSendSkipDecisionTest {

    /**
     * <p>One instance per test method, as JUnit builds a fresh test object for
     * each one; the class carries no per-test state, only the constants the
     * two pure decisions are called with.
     *
     * @since 0.9.72+
     */
    public LeaseSetSendSkipDecisionTest() {}

    /** <p>A fixed wall-clock instant, so the fixtures read as offsets. */
    private static final long NOW = 1_700_000_000_000L;

    /** <p>The production fail cooldown for a lookup that learned something. */
    private static final long FULL = OutboundCache.LS_FAIL_COOLDOWN_MS;

    /** <p>The production fail cooldown for a lookup that never reached the network. */
    private static final long SHORT = OutboundCache.LS_TRANSIENT_FAIL_COOLDOWN_MS;

    /**
     * <p>The lookup window a full search is given at the Tuner's highest cap:
     * {@code MAX_LS_LOOKUP_TIME} tops out at 15s and the job adds its grace.
     * Derived from the production helper so the slack-boundary cases below are
     * always measured against the real window.
     */
    private static final long WINDOW =
            OutboundClientMessageOneShotJob.leaseSetLookupTimeoutMs(15_000);

    /** <p>The production slack that marks a search as having run its window. */
    private static final long SLACK = OutboundCache.LOOKUP_WINDOW_SLACK_MS;

    /** <p>No cooldown and no lookup running: the send proceeds. */
    @Test
    public void testNothingSuppressed() {
        assertEquals(LsSkip.NONE, OutboundCache.leaseSetSendSkip(null, null, NOW));
    }

    /** <p>A cooldown whose end has passed is no longer a cooldown. */
    @Test
    public void testExpiredCooldownProceeds() {
        assertEquals(LsSkip.NONE, OutboundCache.leaseSetSendSkip(NOW - 1, null, NOW));
    }

    /** <p>A live cooldown suppresses, and names itself as the reason. */
    @Test
    public void testLiveCooldownIsCooldown() {
        assertEquals(LsSkip.COOLDOWN, OutboundCache.leaseSetSendSkip(NOW + FULL, null, NOW));
    }

    /** <p>The cooldown end is exclusive: at the end instant the send proceeds. */
    @Test
    public void testCooldownEndIsExclusive() {
        assertEquals(LsSkip.NONE, OutboundCache.leaseSetSendSkip(NOW, null, NOW));
    }

    /** <p>One millisecond before the end is still suppressed - the boundary is exact. */
    @Test
    public void testOneMsBeforeCooldownEndStillSuppresses() {
        assertEquals(LsSkip.COOLDOWN, OutboundCache.leaseSetSendSkip(NOW + 1, null, NOW));
    }

    /** <p>A lookup running for this destination deduplicates the send. */
    @Test
    public void testInFlightLookupIsInFlight() {
        assertEquals(LsSkip.IN_FLIGHT, OutboundCache.leaseSetSendSkip(null, NOW + WINDOW, NOW));
    }

    /** <p>The in-flight end is exclusive, so a lookup that just finished cannot suppress. */
    @Test
    public void testInFlightEndIsExclusive() {
        assertEquals(LsSkip.NONE, OutboundCache.leaseSetSendSkip(null, NOW, NOW));
    }

    /**
     * <p>The regression this whole change exists for: a lookup that resolved in
     * 366 ms (the measured live average) clears its marker, and the page's
     * parallel asset requests proceed immediately afterwards. Under the fixed
     * 30-second probe interval they were failed for the rest of the interval
     * even though the LeaseSet was already in hand.
     */
    @Test
    public void testSendProceedsOneMsAfterLookupResolves() {
        long resolved = NOW + 366;
        assertEquals(LsSkip.NONE, OutboundCache.leaseSetSendSkip(null, resolved, resolved + 1));
    }

    /**
     * <p>A cooldown that has expired must not suppress, even with a lookup marker
     * still live: the two gates are independent, and the marker's own end is
     * what bounds the deduplication.
     */
    @Test
    public void testExpiredCooldownWithLiveLookupDeduplicates() {
        assertEquals(LsSkip.IN_FLIGHT, OutboundCache.leaseSetSendSkip(NOW - 1, NOW + WINDOW, NOW));
    }

    /**
     * <p>A destination we have decided we cannot reach is suppressed for the
     * cooldown even while a fresh probe is running: the cooldown is the
     * stronger statement, and reporting the reason as COOLDOWN is what keeps
     * the two stats separable.
     */
    @Test
    public void testCooldownBeatsInFlight() {
        assertEquals(LsSkip.COOLDOWN, OutboundCache.leaseSetSendSkip(NOW + FULL, NOW + WINDOW, NOW));
    }

    /** <p>Both gates expired: the send proceeds. */
    @Test
    public void testBothExpiredProceeds() {
        assertEquals(LsSkip.NONE, OutboundCache.leaseSetSendSkip(NOW - 1, NOW - 1, NOW));
    }

    /** <p>A destination proved unusable earns the full cooldown: no retry can fix it. */
    @Test
    public void testProvedUnusableTakesFullCooldown() {
        assertEquals(FULL, OutboundCache.failCooldownMs(true, 0, WINDOW));
        assertEquals(FULL, OutboundCache.failCooldownMs(true, 1, WINDOW));
    }

    /** <p>A search that ran its whole window learned that the network has no answer. */
    @Test
    public void testFullWindowFailureTakesFullCooldown() {
        assertEquals(FULL, OutboundCache.failCooldownMs(false, WINDOW, WINDOW));
    }

    /** <p>Landing exactly on the slack boundary counts as having run the window. */
    @Test
    public void testWindowMinusSlackTakesFullCooldown() {
        assertEquals(FULL, OutboundCache.failCooldownMs(false, WINDOW - SLACK, WINDOW));
    }

    /** <p>One millisecond short of the slack boundary is an early abort, not a verdict. */
    @Test
    public void testOneMsShortOfSlackTakesShortCooldown() {
        assertEquals(SHORT, OutboundCache.failCooldownMs(false, WINDOW - SLACK - 1, WINDOW));
    }

    /**
     * <p>The live shape this fixes: failed LeaseSet lookups were averaging 2,088 ms
     * against a 25-second window - they never reached a verdict - and each one
     * was suppressing its destination for 30 seconds.
     */
    @Test
    public void testMeasuredEarlyAbortTakesShortCooldown() {
        assertEquals(SHORT, OutboundCache.failCooldownMs(false, 2088, WINDOW));
    }

    /** <p>No search ran at all (the negative-cache shortcut): nothing was learned. */
    @Test
    public void testNoSearchTakesShortCooldown() {
        assertEquals(SHORT, OutboundCache.failCooldownMs(false, 0, WINDOW));
    }

    /** <p>The short cooldown must stay strictly shorter, or the split buys nothing. */
    @Test
    public void testShortCooldownIsStrictlyShorter() {
        assertTrue(SHORT < FULL);
        assertTrue(SHORT > 0);
    }

    /**
     * <p>The slack has to be a positive slice of the window: zero would make every
     * failure that timed out read as a verdict, and a window-sized slack would
     * make none of them one.
     */
    @Test
    public void testSlackIsAPositiveSliceOfTheWindow() {
        assertTrue(SLACK > 0);
        assertTrue(SLACK < WINDOW);
    }

    // ---------- the window itself tracks the search's own deadline ----------

    /**
     * <p>The window handed to {@link OutboundCache#failCooldownMs} is the Tuner's
     * search cap plus the job's grace, so the "ran its whole window" test lands
     * exactly on the deadline the search actually runs under. The old fixed 25s
     * was never reachable against a 15s cap: no failure could read as a verdict,
     * so every one took the short cooldown and the next SYN was instant-failed
     * without a search at all.
     */
    @Test
    public void testWindowTracksTheSearchCap() {
        assertEquals(17_000, OutboundClientMessageOneShotJob.leaseSetLookupTimeoutMs(15_000));
        assertEquals(12_000, OutboundClientMessageOneShotJob.leaseSetLookupTimeoutMs(10_000));
    }

    /**
     * <p>A search truncated by the Tuner cap is a verdict about the network, not an
     * early abort. Measured before the fix: failed lookups averaged 2,088 ms
     * against a 25s window, so the verdict branch was unreachable in practice.
     */
    @Test
    public void testSearchTruncatedAtTheCapIsAVerdict() {
        long window = OutboundClientMessageOneShotJob.leaseSetLookupTimeoutMs(15_000);
        assertEquals(FULL, OutboundCache.failCooldownMs(false, 15_000, window));
        assertEquals(SHORT, OutboundCache.failCooldownMs(false, 14_999, window));
    }

    /**
     * <p>The floor keeps a Tuner value at its minimum from shrinking the window past
     * the grace, and a nonsensical cap cannot make it negative.
     */
    @Test
    public void testWindowHasAFloor() {
        assertEquals(5_000, OutboundClientMessageOneShotJob.leaseSetLookupTimeoutMs(3_000));
        assertEquals(5_000, OutboundClientMessageOneShotJob.leaseSetLookupTimeoutMs(0));
        assertEquals(5_000, OutboundClientMessageOneShotJob.leaseSetLookupTimeoutMs(-1));
    }
}
