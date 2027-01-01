package net.i2p.router.transport.udp;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import org.junit.Test;

/**
 * <p>The row for a fragment number too large for the message it arrived on, the one
 * this site writes on an attacker-supplied value.
 * <p>The row used to name the peer and the message id on a continuation line of their
 * own under a 43-column sentence, spending two rendered lines on 90 characters, and it
 * labelled the peer {@code Peer:} where every other row in the transport labels it
 * {@code Router:}.
 *
 * @since 0.9.72+
 */
public class SSUInboundFragmentRowTest {

    /** <p>The column an emitted log line may not pass. */
    private static final int MAX_LINE = 100;

    /**
     * <p>Runs the cases. The row is a static of {@link InboundMessageState}, so no
     * message, peer or router context is needed.
     */
    public SSUInboundFragmentRowTest() {
    }

    /**
     * <p>One rendered line at the widest the path can produce: the largest fragment
     * number an int holds and a 64-bit message id.
     */
    @Test
    public void theRowIsOneLineAtItsWidest() {
        String row = InboundMessageState.invalidFragmentRow(Integer.MAX_VALUE, "[abc123]",
                                                           Long.MAX_VALUE);
        assertEquals(row, 1, row.split("\n").length);
        assertTrue("line runs " + row.length() + " chars: " + row, row.length() <= MAX_LINE);
    }

    /**
     * <p>The peer is a bracketed router hash, the only form the console linkifier
     * parses, and it carries the label the rest of the transport uses.
     */
    @Test
    public void thePeerIsABracketedHashUnderTheTransportLabel() {
        String row = InboundMessageState.invalidFragmentRow(64, "[abc123]", 4711L);
        assertTrue(row, row.contains("Router: [abc123]"));
        assertFalse("a label no other row uses: " + row, row.contains("Peer:"));
        assertTrue(row, row.contains("MsgID: 4711"));
    }

    /**
     * <p>The finding leads and the arrow points at what the router did with the
     * fragment. The ceiling is not printed: it is a constant, so no row could ever
     * vary it, and the fragment number the peer sent is the only value in play.
     */
    @Test
    public void theFindingLeadsAndTheConstantCeilingIsNotPrinted() {
        String row = InboundMessageState.invalidFragmentRow(64, "[abc123]", 4711L);
        assertTrue(row, row.startsWith("Invalid fragment number 64 -> Dropping it"));
        assertFalse("a constant the row cannot vary: " + row, row.contains("of 64"));
    }
}
