package net.i2p.router.tunnel;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

import org.junit.BeforeClass;
import org.junit.Test;
import org.junit.Assume;

import net.i2p.I2PAppContext;
import net.i2p.data.Hash;
import net.i2p.data.TunnelId;

/**
 * <p>How a fragmented message describes itself in the log.
 *
 * <p>The message id, the tunnel it arrived on and every fragment slot were all
 * wrapped in square brackets - {@code [MsgID 12345]}, {@code [TunnelId 12345]},
 * {@code Fragment [0] 1234 bytes} - and brackets are the one form the console log
 * viewer parses as a hash, so each of those reads as a broken link. The detail
 * dump also built its target line by hand while a helper for the same line sat
 * unused beside it.
 *
 * @since 0.9.72+
 */
public class FragmentedMessageDumpTest {

    /**
     * <p>Runs the cases. The dumps are built from one message and one fragment.
     */
    public FragmentedMessageDumpTest() {
    }

    /** <p>Context the message is built with. */
    private static I2PAppContext _ctx;

    /** <p>The message id under test. */
    private static final long MSG_ID = 1234567890L;

    /** <p>A target router with predictable bytes. */
    private static final Hash PEER = peerHash();

    /**
     * <p>Builds the context.
     */
    @BeforeClass
    public static void globalSetUp() {
        _ctx = I2PAppContext.getGlobalContext();
        Assume.assumeTrue("No I2PAppContext available", _ctx != null);
    }

    /** <p>A router hash with fixed bytes. */
    private static Hash peerHash() {
        byte[] data = new byte[Hash.HASH_LENGTH];
        for (int i = 0; i < data.length; i++) {data[i] = (byte) i;}
        return new Hash(data);
    }

    /**
     * <p>A message holding one fragment, addressed to a router and a tunnel.
     *
     * @return the message, complete but not yet assembled
     */
    private static FragmentedMessage message() {
        FragmentedMessage msg = new FragmentedMessage(_ctx, MSG_ID);
        byte[] payload = new byte[] {1, 2, 3, 4, 5};
        msg.receive(payload, 0, payload.length, true, PEER, new TunnelId(12345L));
        return msg;
    }

    /**
     * <p>The message id is a segment beside the finding, not a bracketed value the
     * log viewer tries to link.
     */
    @Test
    public void theMessageIdIsASegmentNotABracket() {
        String s = message().idString();
        assertEquals(" * MsgID: " + MSG_ID, s);
        assertFalse("bracketed: " + s, s.contains("[") || s.contains("]"));
    }

    /**
     * <p>The bare form is for {@link net.i2p.util.Log#packRow}, which writes the separators
     * itself - a segment that arrives already carrying one is printed twice, and the packer
     * measures it, so the leading separator also steals two characters of the line.
     */
    @Test
    public void theBareIdSegmentCarriesNoSeparator() {
        String seg = message().idSegment();
        assertEquals("MsgID: " + MSG_ID, seg);
        assertFalse("a leading separator: [" + seg + ']', seg.startsWith(" "));
        assertEquals(" * " + message().idSegment(), message().idString());
    }

    /**
     * <p>The target line keeps the brackets on the one value the log viewer can
     * resolve - the six-character router hash - and drops them from the tunnel id.
     */
    @Test
    public void theTargetLineBracketsOnlyTheHash() {
        String s = message().targetString();
        assertNotNull(s);
        assertTrue(s, s.startsWith("Target: [" + PEER.toShortBase64() + "]"));
        assertTrue(s, s.endsWith(" * Tunnel: 12345"));
        assertFalse(s, s.contains("[TunnelId"));
        assertEquals("one opening bracket", 1, s.chars().filter(c -> c == '[').count());
        assertEquals("one closing bracket", 1, s.chars().filter(c -> c == ']').count());
    }

    /**
     * <p>A message with no recorded target has no target line at all, rather than
     * one that says nothing.
     */
    @Test
    public void noTargetMeansNoTargetLine() {
        FragmentedMessage msg = new FragmentedMessage(_ctx, MSG_ID);
        byte[] payload = new byte[] {1, 2, 3};
        msg.receive(0, payload, 0, payload.length, true);
        assertNull(msg.targetString());
        assertFalse(msg.detailString(), msg.detailString().contains("Target"));
    }

    /**
     * <p>Each fragment slot is named by its number and a colon, the same shape as
     * every other key in the line, and the byte count carries its unit.
     */
    @Test
    public void theFragmentSlotsAreNamedNotBracketed() {
        String s = message().detailString();
        assertTrue(s, s.contains("Fragment 0: 5 bytes"));
        assertFalse("bracketed slot: " + s, s.contains("Fragment ["));
        assertFalse("bracketed tally: " + s, s.contains("Last received: ["));
    }

    /**
     * <p>The detail dump reuses the target helper instead of rebuilding the same
     * line, so the two cannot drift apart.
     */
    @Test
    public void theDetailDumpReusesTheTargetHelper() {
        FragmentedMessage msg = message();
        String detail = msg.detailString();
        assertTrue(detail, detail.contains(msg.targetString()));
    }

    /**
     * <p>The full dump leads with the message id on its own line, which is the
     * handle every related line is grepped by.
     */
    @Test
    public void theDumpLeadsWithTheMessageId() {
        String s = message().toString();
        assertTrue(s, s.startsWith("MsgID: " + MSG_ID + "\n* "));
        assertFalse("bracketed id: " + s, s.contains("[MsgID"));
    }
}
