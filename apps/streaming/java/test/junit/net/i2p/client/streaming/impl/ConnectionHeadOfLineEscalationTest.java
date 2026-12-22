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
 * while the remote keeps sending - but the clock bound closed the stream outright,
 * and unlike the liveness backstop it never restarts when the path changes: the
 * backstop re-anchors itself when a stall is published and gives a replacement path
 * its own budget, while the clock keeps running from the packet's first send.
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
 * as it was before.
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
                                                   Connection.STALL_PATH_TRIALS);
        for (String part : line.split("\n")) {
            assertTrue("no emitted line over 100 chars: " + part, part.length() <= 100);
            assertFalse("no line ends on a dangling arrow: " + part, part.trim().endsWith("->"));
        }
        assertTrue(line.contains("Head-of-line deadline reached, changing the path"));
        assertTrue(line.contains("Sends: 57"));
        assertTrue(line.contains("Held: 122s"));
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
                                                  1, Connection.STALL_PATH_TRIALS);
        String close = Connection.establishedCloseLine("[Stream 7]", 57, 120, HELD_MS,
                                                       PEER_SILENT_MS);
        assertFalse(esc.contains("given up"));
        assertTrue(close.contains("given up, closing"));
    }
}
