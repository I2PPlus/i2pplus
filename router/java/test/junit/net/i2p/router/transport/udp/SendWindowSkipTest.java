package net.i2p.router.transport.udp;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import org.junit.Assume;
import org.junit.BeforeClass;
import org.junit.Test;

import net.i2p.data.i2np.I2NPMessage;
import net.i2p.router.RouterContext;
import net.i2p.router.RouterTestHelper;

/**
 * <p>What happens when a fragment does not fit the send window left for a pass.
 *
 * <p>The path reported itself at info once per fragment per pass - 28,731
 * records in an 18-minute ring, the largest producer left at the default level -
 * and named only the room that was left, never the size that did not fit into
 * it, so the reader could not tell a window a few bytes short from one nowhere
 * near the fragment. Running short of window is ordinary flow control, so the
 * line is now debug detail and the count lives in the stat
 * {@code udp.sendWindowFragmentSkipped}.
 *
 * @since 0.9.72+
 */
public class SendWindowSkipTest {

    /**
     * <p>Builds one message state per case against a mocked peer, so the fragment
     * size and overhead are the only peer facts involved.
     */
    public SendWindowSkipTest() {
    }

    /** <p>The context the message state reads its clock and the stat from. */
    private static RouterContext _ctx;

    /**
     * <p>Grabs the context the cases assume and registers the stat the way
     * {@link OutboundMessageFragments} does, so a sample written under a
     * misspelled stat name is not counted.
     */
    @BeforeClass
    public static void checkContext() {
        _ctx = RouterTestHelper.getContext();
        if (_ctx != null) {
            _ctx.statManager().createRequiredRateStat(OutboundMessageState.STAT_FRAGMENT_SKIPPED,
                    "Fragments held back", "Transport [UDP]", new long[] {60 * 1000});
        }
    }

    /**
     * <p>The message the state fragments.
     *
     * @param size the raw message size, in bytes
     * @return a message with an id and a size
     */
    private static I2NPMessage message(int size) {
        I2NPMessage msg = mock(I2NPMessage.class);
        when(msg.getUniqueId()).thenReturn(1852045368L);
        when(msg.getType()).thenReturn(25);
        when(msg.getMessageSize()).thenReturn(size);
        return msg;
    }

    /**
     * <p>The peer the state takes its fragmenting facts from.
     *
     * @param fragmentSize what that peer reports, in bytes
     * @param overhead per-fragment overhead the state adds to each fragment, in bytes
     * @return a peer state stub
     */
    private static PeerState peer(int fragmentSize, int overhead) {
        PeerState peer = mock(PeerState.class);
        when(peer.fragmentSize()).thenReturn(fragmentSize);
        when(peer.fragmentOverhead()).thenReturn(overhead);
        return peer;
    }

    /**
     * <p>Samples counted by the skip stat so far.
     *
     * @return the lifetime event count, 0 if the stat is missing
     */
    private static long skips() {
        return _ctx.statManager().getRate(OutboundMessageState.STAT_FRAGMENT_SKIPPED).getLifetimeEventCount();
    }

    /**
     * <p>A 882-byte message in three fragments (305, 300 and 277 bytes) against a
     * window of 400 bytes with 20 bytes of overhead: the last fragment fits, the
     * other two do not, and both of those are counted.
     */
    @Test
    public void everyFragmentWithNoRoomIsCounted() {
        Assume.assumeTrue("No RouterContext available", _ctx != null);
        OutboundMessageState state = new OutboundMessageState(_ctx, message(889), peer(300, 20));
        long before = skips();
        int allowed = state.getSendSize(400);
        assertEquals(297, allowed);
        assertEquals(before + 2, skips());
    }

    /**
     * <p>A window big enough for the whole message counts nothing - the stat is the
     * short-window path, not a send counter.
     */
    @Test
    public void aWindowWithRoomForEverythingCountsNothing() {
        Assume.assumeTrue("No RouterContext available", _ctx != null);
        OutboundMessageState state = new OutboundMessageState(_ctx, message(889), peer(300, 20));
        long before = skips();
        int allowed = state.getSendSize(1200);
        assertEquals(942, allowed);
        assertEquals(before, skips());
    }

    /**
     * <p>The line names which fragment was held back, out of how many, and carries
     * both numbers that explain the skip - the room left and the size that did
     * not fit - each with its unit.
     */
    @Test
    public void theLineCarriesTheRoomLeftAndTheSizeThatDidNotFit() {
        String line = OutboundMessageState.sendWindowSkipLine(1, 3, 1852045368L, 103, 320);
        assertTrue(line, line.contains("* Fragment: 2 of 3"));
        assertTrue(line, line.contains("* Room left: 103 bytes"));
        assertTrue(line, line.contains("* Fragment size: 320 bytes"));
        assertTrue(line, line.contains("* MsgID: 1852045368"));
    }

    /**
     * <p>The first fragment is reported as fragment 1, not index 0 - the old line
     * printed the loop index, so "fragment 0" read as a counting error.
     */
    @Test
    public void fragmentsAreNumberedFromOne() {
        String line = OutboundMessageState.sendWindowSkipLine(0, 3, 7L, 10, 20);
        assertTrue(line, line.contains("* Fragment: 1 of 3"));
    }

    /**
     * <p>Nothing on the line is bracketed: the old line wrapped the message id in
     * brackets, the one form the console log viewer reads as a truncated hash.
     */
    @Test
    public void nothingOnTheLineIsBracketed() {
        String line = OutboundMessageState.sendWindowSkipLine(2, 4, 99L, 5, 40);
        assertFalse(line, line.contains("["));
        assertFalse(line, line.contains("]"));
        assertFalse(line, line.contains("[MsgID"));
    }

    /**
     * <p>The arrow points at the reason and the measurements ride the row as
     * segments - the old line led with the window value and put the action after the
     * arrow, then hand-broke the segments onto a line of their own even though they
     * fit under the head.
     */
    @Test
    public void theArrowPointsAtTheReason() {
        String row = OutboundMessageState.sendWindowSkipLine(1, 3, 9L, 1, 2);
        assertEquals("Skipping a fragment -> No room left in the send window" +
                     " * Fragment: 2 of 3 * Room left: 1 bytes" +
                     "\n* Fragment size: 2 bytes * MsgID: 9", row);
        assertFalse(row, row.contains("Send window limited to"));
        assertEquals(row, 1, row.split("->", -1).length - 1);
    }

    /**
     * <p>Every emitted line stays inside the 100-character log budget with the
     * largest values the path can produce: 64 fragments, a window of a few
     * thousand bytes, and a 64-bit message id.
     */
    @Test
    public void everyEmittedLineFitsTheBudget() {
        String line = OutboundMessageState.sendWindowSkipLine(63, 64, 9999999999L, 4321, 539);
        for (String part : line.split("\n")) {
            assertTrue(part + " (" + part.length() + ")", part.length() <= 100);
        }
    }
}
