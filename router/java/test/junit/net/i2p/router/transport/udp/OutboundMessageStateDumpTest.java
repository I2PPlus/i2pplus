package net.i2p.router.transport.udp;

import static org.junit.Assert.*;
import static org.mockito.Mockito.*;

import net.i2p.data.i2np.I2NPMessage;
import net.i2p.router.RouterContext;
import net.i2p.router.RouterTestHelper;

import org.junit.Assume;
import org.junit.BeforeClass;
import org.junit.Test;

/**
 * <p>Tests for how an outbound SSU2 message renders in the volley and retransmit
 * logs - the dump used to wrap the message ID and the fragment lists in square
 * brackets, which the console log viewer reads as a truncated hash, and to
 * separate its values with semicolons rather than the house separator.
 */
public class OutboundMessageStateDumpTest {

    /**
     * <p>Builds one message state per case, against a mocked peer so the fragment
     * size is the only peer fact the constructor needs.
     */
    public OutboundMessageStateDumpTest() {
    }

    /** <p>The context the message state reads its clock and expiration from. */
    private static RouterContext _ctx;

    /**
     * <p>Grabs the context both cases assume, so a run with no router context
     * skips rather than fails.
     */
    @BeforeClass
    public static void checkContext() {
        _ctx = RouterTestHelper.getContext();
    }

    /**
     * <p>A single-fragment message: no brackets anywhere, the message ID named
     * rather than bracketed, every value on the house separator, and the size and
     * the wait carrying units.
     */
    @Test
    public void testSingleFragmentDumpHasNoBrackets() {
        Assume.assumeTrue("No RouterContext available", _ctx != null);
        OutboundMessageState state = new OutboundMessageState(_ctx, message(889), peer(1000));
        String dump = state.toString();
        assertTrue(dump, dump.startsWith("\n* MsgID: 1852045368"));
        assertTrue(dump, dump.contains(" * Type: "));
        assertTrue(dump, dump.contains(" * Size: 882B"));
        assertTrue(dump, dump.contains(" * Since queued: "));
        assertFalse(dump, dump.contains("["));
        assertFalse(dump, dump.contains("; "));
    }

    /**
     * <p>A fragmented message: the unacked, size and send-count lists are values of
     * their own segments, not bracketed arrays.
     */
    @Test
    public void testFragmentListsAreNotBracketed() {
        Assume.assumeTrue("No RouterContext available", _ctx != null);
        OutboundMessageState state = new OutboundMessageState(_ctx, message(889), peer(300));
        String dump = state.toString();
        assertTrue(dump, dump.contains(" * UnACKed: 0 1 2"));
        assertTrue(dump, dump.contains(" * Fragment sizes: 305 300 277"));
        assertTrue(dump, dump.contains(" * Fragment sends:"));
        assertFalse(dump, dump.contains("["));
        assertFalse(dump, dump.contains("; "));
    }

    /**
     * <p>The fragment lists are only worth a row while something is still
     * unacknowledged, so once every fragment is acked the detail is empty and the
     * caller prints the message on one line.
     */
    @Test
    public void testFragmentDetailEmptyWhenComplete() {
        Assume.assumeTrue("No RouterContext available", _ctx != null);
        OutboundMessageState state = new OutboundMessageState(_ctx, message(889), peer(1000));
        assertFalse(state.fragmentDetail().isEmpty());
        state.acked(0);
        assertEquals("", state.fragmentDetail());
        assertFalse(state.toString().contains("UnACKed"));
    }

    /**
     * <p>The tag is what a caller puts after an arrow, so it opens with a value and
     * carries no leading separator, and it never wraps.
     */
    @Test
    public void testMessageTagIsOneLineWithNoLeadingSeparator() {
        Assume.assumeTrue("No RouterContext available", _ctx != null);
        OutboundMessageState state = new OutboundMessageState(_ctx, message(889), peer(1000));
        String tag = state.messageTag();
        assertTrue(tag, tag.startsWith("MsgID: "));
        assertFalse(tag, tag.contains("\n"));
        assertTrue(tag, tag.contains(" * Volleys: "));
    }

    /**
     * <p>The message the state fragments: 889 bytes on the wire, so 882 after the
     * header the state strips.
     *
     * @param size the raw message size, in bytes
     * @return a message with an id, a type and a size
     */
    private static I2NPMessage message(int size) {
        I2NPMessage msg = mock(I2NPMessage.class);
        when(msg.getUniqueId()).thenReturn(1852045368L);
        when(msg.getType()).thenReturn(25);
        when(msg.getMessageSize()).thenReturn(size);
        return msg;
    }

    /**
     * <p>The peer the state asks for its fragment size.
     *
     * @param fragmentSize what that peer reports, in bytes
     * @return a peer state stub
     */
    private static PeerState peer(int fragmentSize) {
        PeerState peer = mock(PeerState.class);
        when(peer.fragmentSize()).thenReturn(fragmentSize);
        return peer;
    }
}
