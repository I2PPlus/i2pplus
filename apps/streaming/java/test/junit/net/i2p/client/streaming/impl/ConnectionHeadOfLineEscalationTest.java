package net.i2p.client.streaming.impl;

import static org.junit.Assert.*;

import org.junit.Test;

/**
 * <p>What an established stream does when its head-of-line clock runs out while the
 * remote is still answering.
 *
 * <p>Two bounds end a head-of-line hole: a send count and a wall clock
 * ({@link Connection#HOL_DEADLINE_MS}). The count bound was already progress-aware -
 * {@link Connection#establishedCapClosesConnection(long, long, int)} holds the stream
 * while the remote keeps sending - but the clock bound closed the stream outright, and
 * it did not restart when the path changed: the liveness backstop re-anchors itself
 * when a stall is published and gives a replacement path its own budget, while the
 * clock kept running from the packet's first send.
 *
 * <p>Measured on a live router on 2026-12-22, during a 158 MB download that died at
 * 53 MB: 13 established streams closed at the clock bound in 19 minutes, at a mean
 * of 57 sends of a cap of 120 and a mean hold of 122s, with the peer last heard from
 * 8s earlier and 59 packets still queued. The count bound was reached by none of
 * them, so the clock alone ended transfers that had been carrying 729 KB/s minutes
 * earlier - and the stream was never moved onto another path on the way out.
 *
 * <p>These pin the replacement rule: while the remote is audible, the deadline is
 * answered by changing the path, once per trial the backstop already allows
 * ({@link Connection#STALL_PATH_TRIALS}), and a stream that has spent them is closed
 * as it was before. The clock is re-anchored by each change
 * ({@link Connection#headOfLineTrialAnchorMs(long, long)}), because a deadline that is
 * already spent when the pass ends spends the next trial in the same pass: measured on
 * a live router on 2026-12-23, on the stream carrying a 151.3 MB fetch, the escalation
 * row and the give-up row were written in the same millisecond.
 *
 * @since 0.9.72+
 */
public class ConnectionHeadOfLineEscalationTest {

    /** <p>A clock reading far from 0 so a zero default cannot pass. */
    private static final long NOW = 1_700_000_000_000L;

    /** <p>The hold measured on the streams this change is for: 122s past creation. */
    private static final long HELD_MS = 122_000L;

    /** <p>How long the peer of those streams had been silent: 8s. */
    private static final long PEER_SILENT_MS = 8_000L;

    /**
     * <p>One instance per test method, as JUnit builds a fresh test object for each
     * one; the class carries no per-test state, only the values the pure decisions
     * are called with.
     */
    public ConnectionHeadOfLineEscalationTest() {}

    // ---- headOfLineEscalationRoom ----

    /**
     * <p>The first two deadlines of one stall episode are answered with a new path,
     * the same number of trials the liveness backstop gives a held stream.
     */
    @Test
    public void testDeadlineIsAnsweredWithAPathWhileTrialsRemain() {
        assertTrue(Connection.headOfLineEscalationRoom(0, Connection.STALL_PATH_TRIALS));
        assertTrue(Connection.headOfLineEscalationRoom(1, Connection.STALL_PATH_TRIALS));
    }

    /**
     * <p>The allowance is spent: the third deadline closes the stream, so the
     * escalation cannot turn a head-of-line hole into an unbounded wait, and the
     * caller's own patience still bounds the transfer.
     */
    @Test
    public void testSpentAllowanceClosesAsBefore() {
        assertFalse(Connection.headOfLineEscalationRoom(Connection.STALL_PATH_TRIALS,
                                                       Connection.STALL_PATH_TRIALS));
        assertFalse("and never goes negative if the counter is read late",
                    Connection.headOfLineEscalationRoom(Connection.STALL_PATH_TRIALS + 3,
                                                        Connection.STALL_PATH_TRIALS));
    }

    /**
     * <p>A stack with the trials turned off keeps the old behaviour: the deadline
     * ends the stream outright, with no escalation to undo it.
     */
    @Test
    public void testNoTrialsConfiguredKeepsTheOldClose() {
        assertFalse(Connection.headOfLineEscalationRoom(0, 0));
        assertFalse(Connection.headOfLineEscalationRoom(0, -1));
    }

    /**
     * <p>The measured case, end to end through the three predicates the call site
     * composes: the clock bound has fired, the remote is inside both silence bounds,
     * and the escalation room is the only thing left that decides - so a stream
     * whose peer answered 8s ago is kept and moved.
     */
    @Test
    public void testMeasuredCloseWouldNowEscalate() {
        long created = NOW - HELD_MS;
        long lastReceivedOn = NOW - PEER_SILENT_MS;
        long silenceBound = Connection.holdSilenceBoundMs(Connection.STALL_GRACE_MS, 400, 0,
                                                          Connection.HOL_DEADLINE_MS);
        assertTrue("the clock bound has fired",
                   Connection.headOfLineDeadlineExceeded(created, NOW, Connection.HOL_DEADLINE_MS));
        assertFalse("the peer is inside the recovery envelope",
                    Connection.remoteSilentPastHoldBound(NOW, lastReceivedOn, silenceBound));
        assertFalse("and inside the remote's own inactivity window",
                    Connection.establishedCapClosesConnection(NOW, lastReceivedOn, 10 * 60 * 1000));
        assertTrue("so the deadline is answered with another path",
                   Connection.headOfLineEscalationRoom(0, Connection.STALL_PATH_TRIALS));
    }

    /**
     * <p>A remote silent past the recovery envelope is not making progress in either
     * direction, so the deadline still ends the stream on the first pass - the
     * escalation is for a hole in one direction on one path, not for a peer that
     * stopped answering.
     */
    @Test
    public void testSilentRemoteIsNotEscalated() {
        long silenceBound = Connection.holdSilenceBoundMs(Connection.STALL_GRACE_MS, 400, 0,
                                                          Connection.HOL_DEADLINE_MS);
        assertTrue("the measured 8s is inside the bound, minutes of silence is not",
                   Connection.remoteSilentPastHoldBound(NOW, NOW - silenceBound - 1, silenceBound));
        assertTrue("and a stream that has never been heard from is closed by the cap test",
                   Connection.establishedCapClosesConnection(NOW, 0, 10 * 60 * 1000));
    }

    /**
     * <p>The escalation allowance is the backstop's own trial count, not a second
     * number tuned beside it: the decision is stateless, so the reset that makes the
     * allowance per stall episode is one counter write where forward ACK progress
     * resumes, and a stream that recovers and stalls an hour later is decided from 0
     * again.
     */
    @Test
    public void testAllowanceIsTheBackstopsOwnTrialCount() {
        assertTrue("a fresh episode has room again",
                   Connection.headOfLineEscalationRoom(0, Connection.STALL_PATH_TRIALS));
        assertFalse("the same episode, allowance spent",
                    Connection.headOfLineEscalationRoom(Connection.STALL_PATH_TRIALS,
                                                        Connection.STALL_PATH_TRIALS));
    }

    // ---- holEscalationLine ----

    /**
     * <p>The row names what happened, what the router did about it, and the two
     * measurements that say whether the escalation is paying: how long the packet
     * held the window and how recently the peer was heard. Both carry units, the
     * trial tally names what it counts, and no emitted line runs long.
     */
    @Test
    public void testEscalationRowCarriesTheMeasurements() {
        String line = Connection.holEscalationLine("[Stream 7 for [abc123]]", 57, HELD_MS,
                                                   PEER_SILENT_MS, 1,
                                                   Connection.STALL_PATH_TRIALS, false);
        for (String part : line.split("\n")) {
            assertTrue("no emitted line over 100 chars: " + part, part.length() <= 100);
            assertFalse("no line ends on a dangling arrow: " + part, part.trim().endsWith("->"));
        }
        assertTrue(line.contains("Head-of-line deadline reached, changing the path"));
        assertTrue(line.contains("Sends: 57"));
        assertTrue(line.contains("Held on this path: 122s"));
        assertTrue(line.contains("Peer silent: 8s"));
        assertTrue(line.contains("Paths tried: 1 of 2"));
    }

    /**
     * <p>The escalation is not a close, so its row must not reuse the close wording:
     * a reader comparing the log against {@code stream.con.stallHoldSpent} has to be
     * able to tell a path change from a give-up.
     */
    @Test
    public void testEscalationRowIsNotTheCloseRow() {
        String esc = Connection.holEscalationLine("[Stream 7]", 57, HELD_MS, PEER_SILENT_MS,
                                                  1, Connection.STALL_PATH_TRIALS, false);
        String close = Connection.establishedCloseLine("[Stream 7]", 57, 120, HELD_MS,
                                                       PEER_SILENT_MS, 1,
                                                       Connection.STALL_PATH_TRIALS);
        assertFalse(esc.contains("given up"));
        assertTrue(close.contains("given up, closing"));
    }

    // ---- headOfLineSilenceTrialRoom ----

    /**
     * <p>A remote that has gone silent still gets a path trial. Measured on a live
     * router on 2026-12-24, 33 of 34 established streams were given up with 0 of 2
     * paths tried, the remote silent for 2 to 4 minutes in most of them - silence was
     * read only as a dead destination, never as the acknowledgements that keep the
     * remote sending.
     */
    @Test
    public void testSilentRemoteStillGetsATrial() {
        assertTrue(Connection.headOfLineSilenceTrialRoom(0, Connection.STALL_PATH_TRIALS));
    }

    /**
     * <p>The silent case is bounded below the audible one, so a destination that is
     * really gone pays one extra trial window rather than the whole allowance. The
     * second trial stays available to a remote that is still answering.
     */
    @Test
    public void testSilentRemoteGetsFewerTrialsThanAnAudibleOne() {
        assertTrue(Connection.SILENCE_STALL_PATH_TRIALS < Connection.STALL_PATH_TRIALS);
        assertFalse(Connection.headOfLineSilenceTrialRoom(1, Connection.STALL_PATH_TRIALS));
        assertTrue(Connection.headOfLineEscalationRoom(1, Connection.STALL_PATH_TRIALS));
    }

    /**
     * <p>A disabled allowance disables the silent trial with it - a trial allowance of
     * zero or less means the deadline closes the stream, as it did before the
     * escalation existed.
     */
    @Test
    public void testSilentTrialRespectsADisabledAllowance() {
        assertFalse(Connection.headOfLineSilenceTrialRoom(0, 0));
        assertFalse(Connection.headOfLineSilenceTrialRoom(0, -1));
    }

    // ---- silenceTrialAnchorMs ----

    /**
     * <p>A silent trial is judged on a shorter window than an audible one, or a
     * destination that is really gone buys two more minutes of a blocked caller. On
     * the live bounds - a 120s deadline, a silence bound floored at twice the 30s
     * grace - the trial is judged 30s after it starts.
     */
    @Test
    public void testSilentTrialIsJudgedOnTheSilenceBound() {
        long anchor = Connection.silenceTrialAnchorMs(100_000L, Connection.HOL_DEADLINE_MS,
                                                      60_000L, Connection.STALL_GRACE_MS);
        assertEquals(10_000L, anchor);
        assertFalse(Connection.headOfLineDeadlineExceeded(anchor, 129_000L,
                                                         Connection.HOL_DEADLINE_MS));
        assertTrue(Connection.headOfLineDeadlineExceeded(anchor, 130_000L,
                                                        Connection.HOL_DEADLINE_MS));
    }

    /**
     * <p>The window is floored however tight the silence bound, and capped by the
     * deadline itself - a silent trial is never judged instantly and never outlives
     * the deadline an audible trial gets.
     */
    @Test
    public void testSilentTrialWindowIsFlooredAndCapped() {
        long tight = Connection.silenceTrialAnchorMs(0L, Connection.HOL_DEADLINE_MS, 1_000L,
                                                     Connection.STALL_GRACE_MS);
        assertEquals(-(Connection.HOL_DEADLINE_MS - Connection.MIN_SILENCE_TRIAL_MS), tight);
        assertEquals(0L, Connection.silenceTrialAnchorMs(0L, Connection.HOL_DEADLINE_MS,
                                                         300_000L, Connection.STALL_GRACE_MS));
        assertEquals(0L, Connection.silenceTrialAnchorMs(0L, 0L, 60_000L,
                                                         Connection.STALL_GRACE_MS));
    }

    /**
     * <p>The row for a silent trial says so: a reader comparing it against the close
     * row has to be able to tell a path change taken on a quiet remote from one taken
     * on a remote that is still answering, and no emitted line may run long.
     */
    @Test
    public void testSilentTrialRowNamesTheSilence() {
        String line = Connection.holEscalationLine("[Stream 7 for [abc123]]", 62, HELD_MS,
                                                   180_000L, 1, Connection.STALL_PATH_TRIALS,
                                                   true);
        assertTrue(line.contains("with the remote silent, changing the path"));
        assertTrue(line.contains("Peer silent: 3m"));
        for (String part : line.split("\n")) {
            assertTrue("no emitted line over 100 chars: " + part, part.length() <= 100);
        }
    }

    // ---- headOfLineTrialAnchorMs ----

    /**
     * <p>Before the first path change of an episode the clock runs from the packet's
     * creation, as it always did.
     */
    @Test
    public void testNoPathChangeKeepsThePacketAnchor() {
        long created = NOW - HELD_MS;
        assertEquals(created, Connection.headOfLineTrialAnchorMs(created, 0));
        assertEquals(created, Connection.headOfLineTrialAnchorMs(created, -1));
    }

    /**
     * <p>After a path change the clock runs from the change, so the replacement path
     * is judged on the time it was given. The later of the two wins, which is also
     * what makes a packet created after the change keep its own clock.
     */
    @Test
    public void testPathChangeReAnchorsTheClock() {
        long created = NOW - 200_000L;
        long changedPathOn = NOW - 30_000L;
        assertEquals(changedPathOn, Connection.headOfLineTrialAnchorMs(created, changedPathOn));
        long createdAfter = NOW - 5_000L;
        assertEquals(createdAfter, Connection.headOfLineTrialAnchorMs(createdAfter, changedPathOn));
    }

    /**
     * <p>A packet with no clock of its own and no path change still has no clock - the
     * deadline must not fire on an anchor of 0, which would read as 1970.
     */
    @Test
    public void testNoAnchorOnEitherSideStaysNoClock() {
        assertEquals(0, Connection.headOfLineTrialAnchorMs(0, 0));
        assertEquals(-1, Connection.headOfLineTrialAnchorMs(-1, 0));
        assertFalse(Connection.headOfLineDeadlineExceeded(
                        Connection.headOfLineTrialAnchorMs(0, 0), NOW, Connection.HOL_DEADLINE_MS));
    }

    /**
     * <p>The measured defect, end to end. On the stream carrying a 151.3 MB fetch, the
     * row that changed the path and the row that gave up were written in the same
     * millisecond of the same retransmit pass: the packet that escalated left the
     * deadline already spent, so the next packet in that pass read it as spent too and
     * closed the stream with a trial still in hand and no send on the new path.
     * <p>With the anchor re-anchored by the escalation, the second packet of the same
     * pass is not past the deadline and the stream is held instead of closed.
     */
    @Test
    public void testSecondPacketOfTheSamePassIsNotAlreadyExpired() {
        long escalatedOn = NOW;
        long firstPacketCreated = NOW - 120_000L;
        long secondPacketCreated = NOW - 120_000L;
        // The first packet: past the deadline on the packet's own clock, so it
        // escalates and re-anchors.
        assertTrue(Connection.headOfLineDeadlineExceeded(
                       Connection.headOfLineTrialAnchorMs(firstPacketCreated, 0),
                       NOW, Connection.HOL_DEADLINE_MS));
        // The second packet, judged in the same pass, after the anchor was written.
        long anchor = Connection.headOfLineTrialAnchorMs(secondPacketCreated, escalatedOn);
        assertFalse("the new path has not been judged yet",
                    Connection.headOfLineDeadlineExceeded(anchor, NOW, Connection.HOL_DEADLINE_MS));
        // And a full deadline later it is judged, so the escalation cannot run forever.
        long later = escalatedOn + Connection.HOL_DEADLINE_MS;
        assertTrue(Connection.headOfLineDeadlineExceeded(anchor, later,
                                                        Connection.HOL_DEADLINE_MS));
    }

    /**
     * <p>Re-anchoring does not remove the trial bound: two escalations is still the
     * whole allowance, so the most a hole can cost is the deadline once per trial, and
     * the liveness backstop still ends the stream.
     */
    @Test
    public void testReAnchoringKeepsTheTrialBound() {
        int trials = Connection.STALL_PATH_TRIALS;
        assertTrue(Connection.headOfLineEscalationRoom(0, trials));
        assertTrue(Connection.headOfLineEscalationRoom(1, trials));
        assertFalse(Connection.headOfLineEscalationRoom(2, trials));
    }
}
