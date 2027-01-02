package net.i2p.router.tunnel;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import org.junit.Test;

import net.i2p.data.Hash;
import net.i2p.router.util.PeerLogFormatter;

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
        assertTrue(line, line.contains("* Tunnel: ZzzOT"));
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
        assertTrue(line, line.endsWith("* Tunnel: Exploratory"));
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
        assertTrue(ri, ri.contains("* Tunnel: ZzzOT"));
        assertFalse(ls.equals(ri));
    }

    /**
     * <p>The brackets on these lines are only ever around hashes - a message id or
     * a type in brackets reads as a broken link in the console log view. Only the
     * stored key is bracketed now: the tunnel's own destination is one of ours and
     * is not printed at all.
     */
    @Test
    public void onlyHashesAreBracketed() {
        String line = InboundMessageDistributor.routerInfoStoreLine(KEY, "ZzzOT", CLIENT);
        assertEquals(1, line.length() - line.replace("[", "").length());
        assertEquals(1, line.length() - line.replace("]", "").length());
        assertFalse(line, line.contains("[MsgID"));
        assertFalse(line, line.contains("[Tunnel"));
    }

    /**
     * <p>The tunnel label is the tunnel's name and nothing else. For a client tunnel
     * the destination hash beside it was one of our own - a permanent identifier of
     * ours in a log anyone with console access can read - and the nickname already
     * names the tunnel, so the label carries no hash to linkify.
     */
    @Test
    public void theTunnelLabelNamesTheTunnelAndCarriesNoHash() {
        assertEquals("ZzzOT", InboundMessageDistributor.tunnelLabel("ZzzOT", CLIENT));
        assertEquals("Exploratory", InboundMessageDistributor.tunnelLabel("NULL/EXPL", null));
        String line = InboundMessageDistributor.garlicLeaseSetLine(KEY, "ZzzOT", CLIENT);
        assertFalse(line, line.contains(CLIENT.toShortBase32()));
    }

    /**
     * <p>A store dropped off a client tunnel names the key it carried, the tunnel it
     * came down and the message, and the arrow points at the reason rather than at a
     * value. The live row spent three lines and put our own destination hash where
     * the tunnel's name belongs.
     */
    @Test
    public void aDroppedStoreNamesTheKeyTheTunnelAndTheReason() {
        String row = InboundMessageDistributor.clientTunnelDropRow(
                "Dropping a RouterInfo DatabaseStore message", "It came down a client tunnel",
                "ZzzOT", 4157278641L, KEY.toShortBase32());
        assertTrue(row, row.startsWith("Dropping a RouterInfo DatabaseStore message" +
                                       " -> It came down a client tunnel"));
        assertTrue(row, row.contains("* Key: [" + KEY.toShortBase32() + "]"));
        assertTrue(row, row.contains("* Tunnel: ZzzOT"));
        assertTrue(row, row.contains("* MsgID: 4157278641"));
    }

    /**
     * <p>A dropped message type carries no netdb key, and the row says nothing about
     * one - an empty segment is clutter, and the packer would spend columns on it.
     */
    @Test
    public void aDropWithNoKeyCarriesNoKeySegment() {
        String row = InboundMessageDistributor.forbiddenTypeDropRow(
                "DatabaseSearchReply", "ZzzOT", 7L);
        assertFalse(row, row.contains("Key:"));
        assertFalse(row, row.contains(" * *"));
        assertTrue(row, row.contains("Type: DatabaseSearchReply"));
    }

    /**
     * <p>The worst case the cap allows - a 32-character pool nickname and the longest
     * type name this class writes - still fits the log page, on two lines at most. The
     * live row this replaces rendered at 232 columns because nothing bounded the name.
     */
    @Test
    public void theWidestDropRowStillFitsThePage() {
        String nick = fill(PeerLogFormatter.NICKNAME_MAX, 'n');
        String row = InboundMessageDistributor.forbiddenTypeDropRow(
                "VariableTunnelBuildReply", nick, 4157278641L);
        String[] lines = row.split("\n");
        assertTrue(row, lines.length <= 2);
        for (String line : lines) {
            assertTrue(line + " is " + line.length() + " cols", line.length() <= 100);
        }
    }

    /** <p>A string of {@code n} copies of {@code c}, for a value at the cap.</p> */
    private static String fill(int n, char c) {
        StringBuilder sb = new StringBuilder(n);
        for (int i = 0; i < n; i++) {sb.append(c);}
        return sb.toString();
    }
}
