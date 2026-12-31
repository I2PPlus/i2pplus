package net.i2p.router.transport.udp;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;

import org.junit.Test;

/**
 * <p>The row one SSU2 send pass writes when it gives up on outbound messages to a peer.
 * <p>The pass used to write a row for every message in the failed set, so one lost burst filled
 * a line per message: 150 of those rows in a 44-minute live window, the busiest single-line
 * family in the log. One row now names the count and the handful of ids worth correlating.
 *
 * @since 0.9.72+
 */
public class PeerStateFailedMessagesRowTest {

    /**
     * <p>A fixture group for the failed-send rows; it holds no state.
     *
     * @since 0.9.72+
     */
    public PeerStateFailedMessagesRowTest() {}

    /**
     * <p>The finding carries the count, because the count is the measurement and the ids are
     * only there to correlate with the DEBUG rows that name a message.
     */
    @Test
    public void theFindingCarriesTheCount() {
        String row = PeerState.messagesRow(
                "Unable to send a direct message to [q4WW9V] -> Dropping 14 messages", ids(14));
        assertTrue(row, row.contains("-> Dropping 14 messages"));
        assertFalse(row, row.contains("Dropping it"));
    }

    /**
     * <p>Fourteen messages used to be fourteen rows. One row names the first
     * {@value PeerState#MSGID_LIMIT} ids and counts the rest, so the reader gets the size of the
     * burst and something to grep for.
     */
    @Test
    public void onePassIsOneRowAndNamesTheIdsItCan() {
        String row = PeerState.messagesRow(
                "Unable to send a direct message to [q4WW9V] -> Dropping 14 messages", ids(14));
        String[] lines = row.split("\n");
        assertEquals(row, 2, lines.length);
        assertTrue(row, row.contains("MsgIDs: "));
        assertEquals(row, PeerState.MSGID_LIMIT, row.substring(row.indexOf("MsgIDs: ")).split(", ").length);
        assertTrue(row, row.contains("More MsgIDs: " + (14 - PeerState.MSGID_LIMIT)));
        for (String line : lines) {
            assertTrue(line + " is " + line.length() + " cols", line.length() <= 100);
        }
    }

    /**
     * <p>A burst at the limit names every id and says nothing about a remainder - a row that
     * counts what is already listed asks the reader to do arithmetic.
     */
    @Test
    public void aBurstAtTheLimitNamesEveryId() {
        String row = PeerState.messagesRow(
                "Unable to send a direct message to [q4WW9V] -> Dropping 3 messages", ids(3));
        assertEquals(row, 1, row.split("\n").length);
        assertTrue(row, row.contains("MsgIDs: 1000, 1001, 1002"));
        assertFalse(row, row.contains("More MsgIDs"));
    }

    /**
     * <p>The widest id the transport can hand out, at the limit. The row names only as many as
     * the column holds and counts the rest, so no rendered line goes over the page however wide
     * the values are.
     */
    @Test
    public void theWidestIdsStillFitThePage() {
        List<Long> wide = new ArrayList<>();
        for (int i = 0; i < PeerState.MSGID_LIMIT; i++) {
            wide.add(Long.MAX_VALUE);
        }
        String row = PeerState.messagesRow(
                "Message expired before it reached [q4WW9V] -> Failing 6 messages", wide);
        String[] lines = row.split("\n");
        assertTrue(row, lines.length <= 3);
        for (String line : lines) {
            assertTrue(line + " is " + line.length() + " cols", line.length() <= 100);
        }
        // 19 digits each: only four fit the id line, and the other two are counted, not listed.
        assertTrue(row, row.contains("More MsgIDs: 2"));
        assertEquals(row, 4, row.substring(row.indexOf("MsgIDs: ")).split(", ").length);
    }

    /**
     * <p>No messages, no breakdown: a head with a dangling separator reads as a value that was
     * dropped on the way to the page.
     */
    @Test
    public void anEmptyPassNamesNothing() {
        String row = PeerState.messagesRow(
                "Unable to send a direct message to [q4WW9V] -> Dropping 0 messages",
                Collections.<Long>emptyList());
        assertEquals("Unable to send a direct message to [q4WW9V] -> Dropping 0 messages", row);
        assertFalse(row, row.endsWith("*"));
    }

    /**
     * <p>One arrow, aimed at the outcome, and the peer named once - the ids are segments, not a
     * second sentence.
     */
    @Test
    public void oneArrowAndOneMentionOfThePeer() {
        String row = PeerState.messagesRow(
                "Message expired before it reached [q4WW9V] -> Failing 9 messages", ids(9));
        assertEquals(row, 1, row.split("->").length - 1);
        assertEquals(row, 1, row.split("\\[q4WW9V\\]").length - 1);
        assertFalse(row, row.contains("MsgID: "));
    }

    /**
     * <p>A message id list in the order the pass found it, so the first id named is the first
     * message that failed.
     */
    @Test
    public void theIdsStayInTheOrderThePassFoundThem() {
        List<Long> in = Arrays.asList(7L, 3L, 11L, 5L);
        String row = PeerState.messagesRow(
                "Unable to send a direct message to [q4WW9V] -> Dropping 4 messages", in);
        int at = row.indexOf("MsgIDs: 7, 3, 11, 5");
        assertTrue(row, at > 0);
    }

    /**
     * <p>@param n how many ids to make
     * @return ids with distinct, plausible values, never null
     */
    private static List<Long> ids(int n) {
        List<Long> rv = new ArrayList<>(n);
        for (int i = 0; i < n; i++) {
            rv.add(1000L + i);
        }
        return rv;
    }
}
