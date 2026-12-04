package net.i2p.router.message;

import static org.junit.Assert.assertEquals;

import org.junit.Test;

/**
 * The pure decision behind holding a client send while a LeaseSet search for the
 * same destination is already running: {@link
 * OutboundClientMessageOneShotJob#leaseSetSearchHoldMs(long, long, long, long, long, long)}.
 * <p>
 * The gate that asks it used to throw the send away. A second send to a
 * destination whose search was still running was deduplicated, the message died
 * with NO_LEASESET, and the caller resent into the same running search - 1,766
 * sends in one 62-minute window, most of them streaming SYNs that then burned
 * 8-61s before reporting "SYN not acknowledged". Holding costs no network work,
 * because the search is already paid for, so the only question is whether this
 * send still has room to be sent once the wait ends.
 *
 * @since 0.9.72+
 */
public class LeaseSetSearchHoldDecisionTest {

    /**
     * One instance per test method, as JUnit builds a fresh test object for
     * each one; the class carries no per-test state, only the bounds the pure
     * decision is called with.
     *
     * @since 0.9.72+
     */
    public LeaseSetSearchHoldDecisionTest() {}

    /** A fixed wall-clock instant, so the fixtures read as offsets. */
    private static final long NOW = 1_700_000_000_000L;

    /** Longest single wait, as the production gate uses it. */
    private static final long POLL = 1_500;

    /** Shortest wait, so a marker stamped now cannot spin the job queue. */
    private static final long MIN = 250;

    /** Time that must remain for the send itself once the wait ends. */
    private static final long MARGIN = 1_000;

    /**
     * A search ending inside one poll is waited out exactly to its marker, so a
     * LeaseSet that lands early is used as soon as the search says it is done.
     */
    @Test
    public void waitsForTheSearchThatIsAlreadyRunning() {
        long end = NOW + 800;
        long exp = NOW + 30_000;
        assertEquals(800, OutboundClientMessageOneShotJob.leaseSetSearchHoldMs(end, NOW, exp,
                                                                              POLL, MIN, MARGIN));
    }

    /**
     * A marker that lapsed between the gate reading it and this decision still
     * waits the floor, rather than re-queueing the job in the same millisecond.
     */
    @Test
    public void neverWaitsLessThanTheFloor() {
        long exp = NOW + 30_000;
        assertEquals(MIN, OutboundClientMessageOneShotJob.leaseSetSearchHoldMs(NOW - 50, NOW, exp,
                                                                             POLL, MIN, MARGIN));
        assertEquals(MIN, OutboundClientMessageOneShotJob.leaseSetSearchHoldMs(NOW, NOW, exp,
                                                                             POLL, MIN, MARGIN));
    }

    /**
     * A search stamped with its full deadline is polled, not waited out: the
     * re-run re-reads the marker, so a search that finished early is noticed
     * within one poll instead of after the whole window.
     */
    @Test
    public void pollsASearchStampedWithItsWholeDeadline() {
        long exp = NOW + 30_000;
        assertEquals(POLL, OutboundClientMessageOneShotJob.leaseSetSearchHoldMs(NOW + 10_000, NOW, exp,
                                                                               POLL, MIN, MARGIN));
    }

    /**
     * A send with no room left to actually send is failed now, not held into its
     * own expiry, where it would die as EXPIRED having said nothing to the caller.
     */
    @Test
    public void refusesToHoldASendThatCannotAffordIt() {
        // wait 1.5s, and only 2s of the send's life is left: 500ms for the send
        // itself, under the margin it must reserve
        long exp = NOW + 2_000;
        assertEquals(-1, OutboundClientMessageOneShotJob.leaseSetSearchHoldMs(NOW + 10_000, NOW, exp,
                                                                             POLL, MIN, MARGIN));
    }

    /**
     * The margin is exact: leaving precisely enough time for the send is enough,
     * mirroring the inclusive comparison the gate is written with.
     */
    @Test
    public void holdsWhileTheSendMarginStillFits() {
        long exp = NOW + POLL + MARGIN;
        assertEquals(POLL, OutboundClientMessageOneShotJob.leaseSetSearchHoldMs(NOW + 10_000, NOW, exp,
                                                                               POLL, MIN, MARGIN));
        long tight = NOW + MIN + MARGIN;
        assertEquals(MIN, OutboundClientMessageOneShotJob.leaseSetSearchHoldMs(NOW + 100, NOW, tight,
                                                                              POLL, MIN, MARGIN));
    }

    /**
     * A clock that moved backwards past the marker cannot produce a negative
     * wait: the floor is what the job queue sees.
     */
    @Test
    public void aClockShiftLeftStillWaitsTheFloor() {
        long exp = NOW + 30_000;
        assertEquals(MIN, OutboundClientMessageOneShotJob.leaseSetSearchHoldMs(NOW - 60_000, NOW, exp,
                                                                              POLL, MIN, MARGIN));
    }
}
