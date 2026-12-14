package net.i2p.client.streaming.impl;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import org.junit.Test;

/**
 * <p>Tests the two rules that make a held send-stall recover instead of hang: the
 * first pass of the hold marks the destination so the router moves it onto another
 * outbound tunnel, and the hold ends once that replacement path has spent its own
 * give-up budget.
 *
 * <p>Both rules were missing. A stream whose peer kept answering was held with
 * nothing asked of the pool and no terminal bound, so on a live router on
 * 2026-12-04 one stream retransmitted one packet 50 times over 91s and stayed held
 * until the peer fell silent for a full five-minute inactivity window - a 47MB
 * download behind it froze at 467KB and never resumed, and nothing closed the
 * stream for the client to retry. The mark is bounded to one per stall episode
 * because a mark re-raised after the router has acted on it condemns the tunnel
 * the router just switched to: measured as 33 stall switches for one destination
 * in 19 minutes, the stream's packets split across both paths.
 *
 * @since 0.9.72+
 */
public class ConnectionStallHoldBoundTest {

    /** <p>The shipped give-up budget for one unacked packet, {@code stallGiveupMs}. */
    private static final long BUDGET = 90_000L;

    /** <p>When the stuck head-of-line packet's path started being measured. */
    private static final long ANCHOR = 100_000L;

    /** <p>The inactivity window the held stream would otherwise wait out. */
    private static final int WINDOW = 300_000;

    /**
     * <p>A stream is tried on the path it stalled on plus one replacement, so the
     * hold gets exactly one more budget than the stall that opened it.
     */
    @Test
    public void oneReplacementPathPerHold() {
        assertEquals(2, Connection.STALL_PATH_TRIALS);
    }

    /**
     * <p>The hold is still inside its trial until the replacement path has had a
     * full budget of its own: at the boundary the stream is held, one ms later it
     * is closed.
     */
    @Test
    public void holdEndsAfterTheReplacementSpendsItsBudget() {
        long firstGiveUp = ANCHOR + BUDGET + 1;
        assertFalse("the hold has just opened",
                    Connection.stallHoldSpent(BUDGET, firstGiveUp, ANCHOR,
                                              Connection.STALL_PATH_TRIALS));
        assertFalse("still inside the replacement's trial",
                    Connection.stallHoldSpent(BUDGET, ANCHOR + 2 * BUDGET, ANCHOR,
                                              Connection.STALL_PATH_TRIALS));
        assertTrue("the replacement has spent its budget",
                   Connection.stallHoldSpent(BUDGET, ANCHOR + 2 * BUDGET + 1, ANCHOR,
                                             Connection.STALL_PATH_TRIALS));
    }

    /**
     * <p>The measured failure: a stream held at 91s of stall, peer answering 62s
     * ago, on a 5m inactivity window. The old code held it until the window ran
     * out at 5m; the bound closes it at 3m, inside the window either way, so the
     * application gets a closed stream it can retry instead of a zombie.
     */
    @Test
    public void measuredZombieClosesInsideThreeMinutes() {
        long lastHeard = ANCHOR + 91_000L - 62_000L;
        // 91s in: held, not fatal - the peer is answering and the trial is unspent
        long now = ANCHOR + 91_000L;
        assertFalse(Connection.sendStallIsFatal(BUDGET, now, ANCHOR, lastHeard, WINDOW));
        assertFalse(Connection.stallHoldSpent(BUDGET, now, ANCHOR, Connection.STALL_PATH_TRIALS));
        // 3m in: the peer is still answering, and the hold is spent anyway
        now = ANCHOR + 181_000L;
        assertFalse("the peer alone would hold it forever: " + (now - lastHeard),
                    Connection.sendStallIsFatal(BUDGET, now, ANCHOR, lastHeard, WINDOW));
        assertTrue(Connection.stallHoldSpent(BUDGET, now, ANCHOR, Connection.STALL_PATH_TRIALS));
    }

    /** <p>A disabled budget or an unknown anchor leaves the hold unmeasurable. */
    @Test
    public void disabledBudgetOrUnknownAnchorNeverEndsTheHold() {
        long now = ANCHOR + 10L * BUDGET;
        assertFalse(Connection.stallHoldSpent(0, now, ANCHOR, Connection.STALL_PATH_TRIALS));
        assertFalse(Connection.stallHoldSpent(-1, now, ANCHOR, Connection.STALL_PATH_TRIALS));
        assertFalse(Connection.stallHoldSpent(BUDGET, now, 0, Connection.STALL_PATH_TRIALS));
        assertFalse(Connection.stallHoldSpent(BUDGET, now, -1, Connection.STALL_PATH_TRIALS));
    }

    /** <p>A trial count below one would close the stream the moment it is held. */
    @Test
    public void noTrialsDisablesTheBound() {
        long now = ANCHOR + BUDGET + 1;
        assertFalse(Connection.stallHoldSpent(BUDGET, now, ANCHOR, 0));
        assertFalse(Connection.stallHoldSpent(BUDGET, now, ANCHOR, -1));
        // one trial is the stall itself: the hold gets nothing beyond it
        assertTrue(Connection.stallHoldSpent(BUDGET, now, ANCHOR, 1));
    }

    /**
     * <p>A re-anchored path ages from the hand-over, and the bound is measured from
     * the same anchor the stall was, so a stream that was already moved once still
     * gets one full replacement - never two more.
     */
    @Test
    public void boundFollowsTheAnchorNotThePacket() {
        long reanchored = ANCHOR + 30_000L;
        long now = reanchored + 2 * BUDGET + 1;
        assertTrue(Connection.stallHoldSpent(BUDGET, now, reanchored,
                                             Connection.STALL_PATH_TRIALS));
        // measured from the older packet creation instead, this would have closed
        // 30s of the replacement's trial early
        assertFalse(Connection.stallHoldSpent(BUDGET, reanchored + BUDGET, ANCHOR,
                                              Connection.STALL_PATH_TRIALS));
    }

    /** <p>The first hold of a connection always marks the destination. */
    @Test
    public void firstHoldMarksTheDestination() {
        assertTrue(Connection.publishStallOnHold(ANCHOR + 30_000L, 0));
        assertTrue(Connection.publishStallOnHold(0, 0));
        assertTrue(Connection.publishStallOnHold(ANCHOR, -1));
    }

    /**
     * <p>Later passes of the same stall episode do not re-mark. The router acts on
     * the mark by switching the destination's tunnel pair, and a mark raised after
     * that switch blames the tunnel it just chose, so the pair alternates for the
     * rest of the cooldown instead of moving once.
     */
    @Test
    public void laterPassesOfOneEpisodeDoNotReMark() {
        long episodeStart = ANCHOR + 30_000L;
        long marked = episodeStart + 60_000L;
        assertFalse(Connection.publishStallOnHold(episodeStart, marked));
        assertFalse(Connection.publishStallOnHold(episodeStart, marked + 1));
    }

    /**
     * <p>A new stall episode - forward ACK progress resumed, then the run of
     * unacknowledged firings began again - gets its own mark, and a stream with no
     * recorded episode keeps the one it already wrote rather than marking every
     * pass.
     */
    @Test
    public void eachEpisodeMarksOnce() {
        long first = ANCHOR;
        long marked = first + 60_000L;
        long second = marked + 120_000L;
        assertTrue("a later episode re-marks", Connection.publishStallOnHold(second, marked));
        assertFalse("no episode recorded: the mark stands",
                    Connection.publishStallOnHold(0, marked));
        // one mark per episode, walked pass by pass
        long published = 0;
        int marks = 0;
        for (long pass = first; pass <= second + 90_000L; pass += 3_000L) {
            long episode = pass < marked + 120_000L ? first : second;
            if (Connection.publishStallOnHold(episode, published)) {
                marks++;
                published = pass;
            }
        }
        assertEquals("one mark per episode, not one per pass", 2, marks);
    }
}
