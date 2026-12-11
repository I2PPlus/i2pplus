package net.i2p.router.tunnel;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import org.junit.BeforeClass;
import org.junit.Test;
import org.junit.Assume;

import net.i2p.data.Hash;
import net.i2p.data.TunnelId;
import net.i2p.data.i2np.DatabaseLookupMessage;
import net.i2p.data.i2np.I2NPMessage;
import net.i2p.data.i2np.TunnelDataMessage;
import net.i2p.router.RouterContext;
import net.i2p.router.RouterTestHelper;

/**
 * <p>What the outbound tunnel endpoint says about a message it forwards.
 *
 * <p>The per-message line ran at info - 3,580 records in an 18-minute ring - and
 * glued the outbound tunnel id straight onto the bracketed router hash,
 * {@code Forwarding to [3ddrsE]:123456789}, so the console linkifier saw a
 * token that is neither a router hash nor a lease set and rendered the id as
 * dead text. Both this line and the throttled ones beside it reported the
 * message type as a bare number: {@code Type: 4} is only a finding if you have
 * the spec open.
 *
 * @since 0.9.72+
 */
public class OutboundTunnelEndpointForwardTest {

    /**
     * <p>Runs the cases. The helpers under test are static and hold nothing, so no
     * tunnel or endpoint is needed.
     */
    public OutboundTunnelEndpointForwardTest() {
    }

    /** <p>Context the messages are built with. */
    private static RouterContext _ctx;

    /** <p>A hash to forward to, and the tunnel id it is forwarded down. */
    private static final Hash PEER = peerHash();

    /**
     * <p>Builds the context and the fixtures.
     */
    @BeforeClass
    public static void globalSetUp() {
        _ctx = RouterTestHelper.newContext();
        Assume.assumeTrue("No RouterContext available", _ctx != null);
    }

    /** <p>A peer hash with predictable bytes. */
    private static Hash peerHash() {
        byte[] data = new byte[Hash.HASH_LENGTH];
        for (int i = 0; i < data.length; i++) {data[i] = (byte) 7;}
        return new Hash(data);
    }

    /** <p>A tunnel to forward down, with the given id. */
    private static TunnelId tunnel(long id) {
        return new TunnelId(id);
    }

    /** <p>A message of the given type, with a known id. */
    private static I2NPMessage message(I2NPMessage msg, long id) {
        msg.setUniqueId(id);
        return msg;
    }

    /**
     * <p>The line names the tunnel it came in on and the peer it is going to, with
     * the router hash bracketed on its own.
     */
    @Test
    public void theLineNamesTheTunnelAndThePeer() {
        String line = OutboundTunnelEndpoint.forwardLine("local hop", PEER, tunnel(123456789),
                                                         message(new DatabaseLookupMessage(_ctx), 42));
        assertTrue(line, line.startsWith("Full message received from outbound tunnel local hop" +
                                         " -> Forwarding to [" + PEER.toShortBase64() + "]"));
        assertEquals(6, PEER.toShortBase64().length());
    }

    /**
     * <p>The outbound tunnel id is a value of its own, not characters appended to
     * the hash - the form the linkifier can parse is the bracketed hash alone.
     */
    @Test
    public void theTunnelIdIsNotGluedToTheHash() {
        String line = OutboundTunnelEndpoint.forwardLine("local hop", PEER, tunnel(123456789),
                                                         message(new DatabaseLookupMessage(_ctx), 42));
        assertTrue(line, line.contains(" * Tunnel: 123456789"));
        assertFalse(line, line.contains("]:"));
        assertFalse(line, line.contains("]1"));
    }

    /**
     * <p>A message sent directly, with no tunnel out, says so by not naming one.
     */
    @Test
    public void aDirectSendNamesNoTunnel() {
        String line = OutboundTunnelEndpoint.forwardLine("3 hops", PEER, null,
                                                         message(new DatabaseLookupMessage(_ctx), 42));
        assertFalse(line, line.contains("Tunnel:"));
        assertTrue(line, line.contains("-> Forwarding to [" + PEER.toShortBase64() + "]"));
    }

    /**
     * <p>The type is named in words with its number beside it, on both the debug
     * line and the throttled info lines that share the helper.
     */
    @Test
    public void theTypeIsNamedInWordsWithItsNumber() {
        String line = OutboundTunnelEndpoint.forwardLine("local hop", PEER, tunnel(1),
                                                         message(new DatabaseLookupMessage(_ctx), 42));
        assertTrue(line, line.contains("* Type: DatabaseLookupMessage (" +
                                       DatabaseLookupMessage.MESSAGE_TYPE + ")"));
        assertTrue(line, line.contains(" * MsgID: 42"));
    }

    /**
     * <p>Two different message types render as two different names - the number
     * alone used to leave a reader to guess which was which.
     */
    @Test
    public void differentTypesGetDifferentNames() {
        String lookup = OutboundTunnelEndpoint.typeName(new DatabaseLookupMessage(_ctx));
        String data = OutboundTunnelEndpoint.typeName(new TunnelDataMessage(_ctx));
        assertEquals("DatabaseLookupMessage (" + DatabaseLookupMessage.MESSAGE_TYPE + ")", lookup);
        assertEquals("TunnelDataMessage (" + TunnelDataMessage.MESSAGE_TYPE + ")", data);
        assertFalse(lookup.equals(data));
    }

    /**
     * <p>The number is still there to grep for, and it is the message's own type
     * number, not a label.
     */
    @Test
    public void theNumberStaysGreppable() {
        I2NPMessage msg = new TunnelDataMessage(_ctx);
        String name = OutboundTunnelEndpoint.typeName(msg);
        assertTrue(name, name.endsWith("(" + msg.getType() + ")"));
        assertFalse(name, name.endsWith(": " + msg.getType()));
    }
}
