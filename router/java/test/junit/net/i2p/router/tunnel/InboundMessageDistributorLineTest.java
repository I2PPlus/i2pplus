package net.i2p.router.tunnel;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import org.junit.Test;

import net.i2p.data.Hash;

/**
 * <p>What the inbound message distributor says about a clove it unwraps.
 *
 * <p>The LeaseSet line ran at info once per LeaseSet - 3,335 records in an
 * 18-minute ring - under the label "Sent to", which said neither that the
 * message was queued for a pending lookup nor whose tunnel it had come down.
 * The tunnel was named by the internal marker "NULL/EXPL" when it was one of
 * our own, which reads as a failure, and the neighbouring drop lines wrapped the
 * message id in brackets, the one form the console linkifier reads as a hash.
 *
 * @since 0.9.72+
 */
public class InboundMessageDistributorLineTest {

    /**
     * <p>Runs the cases. The helpers under test are static and hold nothing, so no
     * distributor or clove is needed.
     */
    public InboundMessageDistributorLineTest() {
    }

    /** <p>A hash whose bytes are all one value, so its rendering is predictable. */
    private static Hash hash(byte b) {
        byte[] data = new byte[Hash.HASH_LENGTH];
        for (int i = 0; i < data.length; i++) {data[i] = b;}
        return new Hash(data);
    }

    /** <p>The netdb key the store message carries. */
    private static final Hash KEY = hash((byte) 1);

    /** <p>The client whose tunnel the clove came down. */
    private static final Hash CLIENT = hash((byte) 2);

    /**
     * <p>A LeaseSet down a client tunnel names the key and the client, both as
     * bracketed eight-character base32 hashes, and says what happened to it.
     */
    @Test
    public void aLeaseSetDownAClientTunnelNamesTheKeyAndTheClient() {
        String line = InboundMessageDistributor.garlicLeaseSetLine(KEY, "ZzzOT", CLIENT);
        assertTrue(line, line.startsWith("LeaseSet DatabaseStore received" +
                                         " -> Queued it so a pending lookup can match it"));
        assertTrue(line, line.contains("* Key: [" + KEY.toShortBase32() + "]"));
        assertTrue(line, line.contains("* Tunnel: ZzzOT [" + CLIENT.toShortBase32() + "]"));
        assertEquals(8, KEY.toShortBase32().length());
    }

    /**
     * <p>One of our own exploratory tunnels is named as what it is. The stored
     * nickname for that distributor is the internal marker "NULL/EXPL", which a
     * reader at 3am takes for a fault.
     */
    @Test
    public void anExploratoryTunnelIsNamedExploratoryNotByTheInternalMarker() {
        String line = InboundMessageDistributor.garlicLeaseSetLine(KEY, "NULL/EXPL", null);
        assertTrue(line, line.endsWith("* Tunnel: exploratory"));
        assertFalse(line, line.contains("NULL"));
        assertFalse(line, line.contains("EXPL"));
    }

    /**
     * <p>A RouterInfo store reads the same way, and says which store it is - the
     * two lines are not interchangeable.
     */
    @Test
    public void aRouterInfoStoreReadsTheSameWayAndSaysWhichItIs() {
        String ls = InboundMessageDistributor.garlicLeaseSetLine(KEY, "ZzzOT", CLIENT);
        String ri = InboundMessageDistributor.routerInfoStoreLine(KEY, "ZzzOT", CLIENT);
        assertTrue(ri, ri.startsWith("RouterInfo DatabaseStore received" +
                                     " -> Queued it so a pending lookup can match it"));
        assertTrue(ri, ri.contains("* Key: [" + KEY.toShortBase32() + "]"));
        assertTrue(ri, ri.contains("* Tunnel: ZzzOT [" + CLIENT.toShortBase32() + "]"));
        assertFalse(ls.equals(ri));
    }

    /**
     * <p>The brackets on these lines are only ever around hashes - a message id or
     * a type in brackets reads as a broken link in the console log view.
     */
    @Test
    public void onlyHashesAreBracketed() {
        String line = InboundMessageDistributor.routerInfoStoreLine(KEY, "ZzzOT", CLIENT);
        assertEquals(2, line.length() - line.replace("[", "").length());
        assertEquals(2, line.length() - line.replace("]", "").length());
        assertFalse(line, line.contains("[MsgID"));
        assertFalse(line, line.contains("[Tunnel"));
    }

    /**
     * <p>The tunnel label is one value, not a label with a hash glued to it without
     * a separator, so the linkifier sees the hash on its own.
     */
    @Test
    public void theTunnelLabelSeparatesTheNicknameFromTheHash() {
        assertEquals("ZzzOT [" + CLIENT.toShortBase32() + "]",
                     InboundMessageDistributor.tunnelLabel("ZzzOT", CLIENT));
        assertEquals("exploratory", InboundMessageDistributor.tunnelLabel("NULL/EXPL", null));
    }
}
