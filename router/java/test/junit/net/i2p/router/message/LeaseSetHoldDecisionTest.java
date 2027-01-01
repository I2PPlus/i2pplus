package net.i2p.router.message;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertTrue;

import org.junit.Test;

/**
 * <p>The pure decision behind holding a client send instead of failing it: {@link
 * OutboundClientMessageOneShotJob#leaseSetRetryHoldMs(long, long, long, long, long, long)}
 * says how long the send waits for the reason it could not search for the
 * destination's LeaseSet to lapse, or that it cannot afford to wait at all.
 * <p>
 * The gates that ask it used to throw the send away. A search already running
 * deduplicated the send into a NO_LEASESET death - 1,766 sends in one 62-minute
 * window - and the cooldown after a failed search refused a further 1,828, while
 * 784 of the 959 destinations whose search failed had a LeaseSet again inside the
 * window they were being refused in. Waiting costs no network work, because the
 * search is already paid for or already paced, so the only question is whether the
 * send still has room to be sent once the wait ends.
 *
 * @since 0.9.72+
 */
public class LeaseSetHoldDecisionTest {

    /**
     * <p>One instance per test method, as JUnit builds a fresh test object for
     * each one; the class carries no per-test state, only the bounds the pure
     * decision is called with.
     *
     * @since 0.9.72+
     */
    public LeaseSetHoldDecisionTest() {}

    /** <p>A fixed wall-clock instant, so the fixtures read as offsets. */
    private static final long NOW = 1_700_000_000_000L;

    /** <p>Longest single poll of a running search, as the production gate uses it. */
    private static final long POLL = 1_500;

    /** <p>Longest single wait for a cooldown window whose lapse is known. */
    private static final long MAX_WAIT = 10_000;

    /** <p>Shortest wait, so a window lapsing now cannot spin the job queue. */
    private static final long MIN = 250;

    /** <p>Time that must remain for the send itself once the wait ends. */
    private static final long MARGIN = 1_000;

    /** <p>A search ending inside one poll is waited out exactly to its marker, so a
     *  LeaseSet that lands early is used as soon as the search says it is done. */
    @Test
    public void waitsForTheSearchThatIsAlreadyRunning() {
        long end = NOW + 800;
        long exp = NOW + 30_000;
        assertEquals(800, OutboundClientMessageOneShotJob.leaseSetRetryHoldMs(end, NOW, exp,
                                                                             POLL, MIN, MARGIN));
    }

    /**
     * <p>A marker that lapsed between the gate reading it and this decision still
     * waits the floor, rather than re-queueing the job in the same millisecond.
     */
    @Test
    public void neverWaitsLessThanTheFloor() {
        long exp = NOW + 30_000;
        assertEquals(MIN, OutboundClientMessageOneShotJob.leaseSetRetryHoldMs(NOW - 50, NOW, exp,
                                                                             POLL, MIN, MARGIN));
        assertEquals(MIN, OutboundClientMessageOneShotJob.leaseSetRetryHoldMs(NOW, NOW, exp,
                                                                             POLL, MIN, MARGIN));
    }

    /**
     * <p>A search stamped with its full deadline is polled, not waited out: the
     * re-run re-reads the marker, so a search that finished early is noticed
     * within one poll instead of after the whole window.
     */
    @Test
    public void pollsASearchStampedWithItsWholeDeadline() {
        long exp = NOW + 30_000;
        assertEquals(POLL, OutboundClientMessageOneShotJob.leaseSetRetryHoldMs(NOW + 10_000, NOW, exp,
                                                                              POLL, MIN, MARGIN));
    }

    /**
     * <p>A cooldown window is not polled - its lapse is a known instant - so the wait
     * runs to the cap and the re-probe starts two or three passes into a 30s
     * cooldown, inside the minute a client message is worth.
     */
    @Test
    public void waitsOutAKnownCooldownWindow() {
        long exp = NOW + 60_000;
        assertEquals(MAX_WAIT, OutboundClientMessageOneShotJob.leaseSetRetryHoldMs(NOW + 30_000, NOW,
                                                                                  exp, MAX_WAIT, MIN,
                                                                                  MARGIN));
        // a short cooldown is waited out in one pass, with room left to send
        assertEquals(5_000, OutboundClientMessageOneShotJob.leaseSetRetryHoldMs(NOW + 5_000, NOW, exp,
                                                                               MAX_WAIT, MIN, MARGIN));
    }

    /**
     * <p>A send with no room left to actually send is failed now, not held into its
     * own expiry, where it would die as EXPIRED having said nothing to the caller.
     */
    @Test
    public void refusesToHoldASendThatCannotAffordIt() {
        // wait 1.5s, and only 2s of the send's life is left: 500ms for the send
        // itself, under the margin it must reserve
        long exp = NOW + 2_000;
        assertEquals(-1, OutboundClientMessageOneShotJob.leaseSetRetryHoldMs(NOW + 10_000, NOW, exp,
                                                                            POLL, MIN, MARGIN));
        // a 30s cooldown a short-deadline send will never reach
        assertEquals(-1, OutboundClientMessageOneShotJob.leaseSetRetryHoldMs(NOW + 30_000, NOW,
                                                                            NOW + 8_000, MAX_WAIT,
                                                                            MIN, MARGIN));
    }

    /**
     * <p>The margin is exact: leaving precisely enough time for the send is enough,
     * mirroring the inclusive comparison the gate is written with.
     */
    @Test
    public void holdsWhileTheSendMarginStillFits() {
        long exp = NOW + POLL + MARGIN;
        assertEquals(POLL, OutboundClientMessageOneShotJob.leaseSetRetryHoldMs(NOW + 10_000, NOW, exp,
                                                                              POLL, MIN, MARGIN));
        long tight = NOW + MIN + MARGIN;
        assertEquals(MIN, OutboundClientMessageOneShotJob.leaseSetRetryHoldMs(NOW + 100, NOW, tight,
                                                                             POLL, MIN, MARGIN));
    }

    /**
     * <p>A clock that moved backwards past the window's lapse cannot produce a
     * negative wait: the floor is what the job queue sees.
     */
    @Test
    public void aClockShiftLeftStillWaitsTheFloor() {
        long exp = NOW + 30_000;
        assertEquals(MIN, OutboundClientMessageOneShotJob.leaseSetRetryHoldMs(NOW - 60_000, NOW, exp,
                                                                             POLL, MIN, MARGIN));
    }

    /**
     * <p>The hold row says what the send is waiting on, how long the retry is away, and
     * how many times this message has already been held - and it fits on the subject's
     * own line, which the hand-joined version did not.
     */
    @Test
    public void theHoldRowFitsTheSubjectLine() {
        String row = OutboundClientMessageOneShotJob.leaseSetHoldRow("[abcdefghij]",
                                                                    "LeaseSet search",
                                                                    "1.5s", 2);
        assertEquals(row, 1, row.split("\n").length);
        assertTrue(row, row.startsWith("[abcdefghij] -> Holding the send"));
        assertTrue(row, row.contains(" * Reason: LeaseSet search"));
        assertTrue(row, row.contains(" * Retry in: 1.5s * Waits: 2"));
        assertTrue(row + " (" + row.length() + ')', row.length() <= 100);
    }

    /**
     * <p>A long reason cannot push the row past the page - the packer moves it to a
     * continuation line rather than letting one line run on.
     */
    @Test
    public void aLongReasonMovesDownNotPastThePage() {
        String row = OutboundClientMessageOneShotJob.leaseSetHoldRow(
                "[abcdefghij]", "the floodfill holding the LeaseSet is rate-limiting us",
                "45s", 12);
        for (String part : row.split("\n")) {
            assertTrue(part + " (" + part.length() + ')', part.length() <= 100);
        }
    }

}
