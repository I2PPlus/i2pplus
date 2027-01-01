package net.i2p.router.tunnel.pool;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import net.i2p.data.Hash;

import org.junit.Test;

/**
 * <p>The peer named on a build-expiry report.
 *
 * <p>Every other fact on that report describes the build that died: which pool it
 * belonged to, how long it was to be, who had to relay the request. The one fact a
 * reader can act on is which router took the request and never answered it, and
 * that fact used to live only on the send line, at INFO, which the log ring keeps
 * for minutes while a build expires 15s later. These cases pin that the peer is
 * named, in the form the console links, and that it costs the first line nothing.
 */
public class BuildExpiryReportTest {

    /**
     * <p>Test case for the asked-peer segment. Nothing is held, so each case calls
     * the static helper directly.
     */
    public BuildExpiryReportTest() {
    }

    /**
     * <p>A build with no contacted hop - a length-1 outbound config, a length-0
     * inbound one - names nobody rather than printing an empty label.
     */
    @Test
    public void testNoContactedHopNamesNobody() {
        assertEquals("", BuildExecutor.askedPeerSegment(null));
    }

    /**
     * <p>The peer is a router, so it is the six-character base64 form, bracketed.
     * The eight-character base32 form is a destination, and the console
     * linkifier would send a reader to the wrong object.
     */
    @Test
    public void testPeerIsTheBracketedSixCharacterRouterForm() {
        Hash peer = hash(7);
        String segment = BuildExecutor.askedPeerSegment(peer);
        assertEquals("Asked: [" + peer.toShortBase64() + "]", segment);
        assertEquals(6, peer.toShortBase64().length());
    }

    /**
     * <p>The segment carries no separator of its own. The packer owns where a row breaks,
     * and a segment that hard-codes its own line break answers that question in the wrong
     * place - it cannot move back onto the head's line when there is room for it, and it
     * cannot be joined to its neighbours.
     */
    @Test
    public void testSegmentCarriesNoSeparator() {
        String segment = BuildExecutor.askedPeerSegment(hash(9));
        assertFalse("the packer owns the line breaks: " + segment, segment.contains("\n"));
        assertFalse("the packer owns the separators: " + segment, segment.startsWith(" * "));
        assertTrue("the peer is still labelled: " + segment, segment.startsWith("Asked: ["));
    }

    /**
     * <p>The measured row. A pool nickname is free text the operator chose, and the report
     * was joined by hand: "Inbound build expired unanswered -&gt; Pool: I2P INTERNAL PROXY 6
     * * Tunnel length: 4 hops * Gateway: The remote peer" ran 113 columns before the asked
     * peer was even reached, and 73 rows of one 78-minute window ran 104 to 113. The packer
     * breaks between segments and never inside a value, so the longest nickname in the ring
     * keeps the report's shape and nothing is cut.
     */
    @Test
    public void testALongPoolNameStaysInsideThePage() {
        String row = BuildExecutor.expiredBuildRow(true, "I2P INTERNAL PROXY 6", 4,
                                                   "The remote peer", hash(11), null);
        for (String line : row.split("\n")) {
            assertTrue("line runs " + line.length() + " chars: " + line, line.length() <= 100);
        }
        assertTrue("the pool name is not cut: " + row, row.contains("Pool: I2P INTERNAL PROXY 6"));
        assertTrue("the peer is still on the row: " + row, row.contains("Asked: ["));
    }

    /**
     * <p>The longest nickname in a live ring - 77 characters of free text the operator chose
     * - is cut to what the head's line has room for, so the tunnel length, the gateway and
     * the peer we asked stay on the row instead of past the page. The cut is marked, and the
     * budget is the constant rather than a number counted for this fixture.
     */
    @Test
    public void testAnOverlongPoolNameIsCutToTheHeadBudget() {
        String nickname = "I2PSnark - Young_A.,_Yung _M.Malicious_cryptography_ Exposing_cryptovirology";
        assertTrue("the fixture is longer than the measured one: " + nickname.length(),
                   nickname.length() > BuildExecutor.POOL_NAME_LIMIT);
        String row = BuildExecutor.expiredBuildRow(false, nickname, 3, "Us", hash(31), null);
        String[] lines = row.split("\n");
        assertEquals(row, 2, lines.length);
        for (String line : lines) {
            assertTrue("line runs " + line.length() + " chars: " + line, line.length() <= 100);
        }
        assertTrue("the cut is marked: " + lines[0], lines[0].endsWith(TRUNCATION));
        assertTrue("the rest of the row is intact: " + lines[1],
                   lines[1].contains("Tunnel length: 3 hops") && lines[1].contains("Gateway: Us") &&
                   lines[1].contains("Asked: ["));
    }

    /** <p>The marker that says a pool name was cut, spelled as the row writes it. */
    private static final String TRUNCATION = "...";

    /**
     * <p>A report that fits is still one line - the packer does not wrap what fits, so fixing
     * the long-nickname case does not spend a second line on every expiry.
     */
    @Test
    public void testAShortReportStaysOnOneLine() {
        String row = BuildExecutor.expiredBuildRow(false, null, 3, "Us", null, null);
        assertEquals("one line: " + row, 1, row.split("\n").length);
        assertEquals("the direction leads and the pool is labelled: " + row,
                     "Outbound build expired unanswered -> Pool: Exploratory" +
                     " * Tunnel length: 3 hops * Gateway: Us", row);
    }

    /**
     * <p>An unknown tunnel length says so, and the request ID is only on the row when there
     * is one to name - a printed 0 reads as a real message ID.
     */
    @Test
    public void testUnknownLengthAndUnsetIdSayNothingExtra() {
        String row = BuildExecutor.expiredBuildRow(true, "ZzzOT", 0, "Unknown", null, null);
        assertTrue("the length is named as unknown: " + row,
                   row.contains("Tunnel length: unknown"));
        assertFalse("no bare zero for the length: " + row, row.contains("length: 0"));
        assertFalse("an unset ID is not printed: " + row, row.contains("Request MsgID"));
        assertFalse("no empty Asked label: " + row, row.contains("Asked:"));
    }

    /**
     * <p>A hash the netdb does not hold, padded to length so no context is needed.
     *
     * @param b the byte to vary per caller
     * @return a hash whose first byte is b
     */
    private static Hash hash(int b) {
        byte[] data = new byte[Hash.HASH_LENGTH];
        data[0] = (byte) b;
        Hash h = new Hash();
        h.setData(data);
        return h;
    }
}
