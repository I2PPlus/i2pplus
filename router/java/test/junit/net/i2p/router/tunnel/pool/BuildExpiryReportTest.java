package net.i2p.router.tunnel.pool;

import static org.junit.Assert.assertEquals;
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
        assertEquals("\n* Asked: [" + peer.toShortBase64() + "]", segment);
        assertEquals(6, peer.toShortBase64().length());
    }

    /**
     * <p>The segment opens its own line, because the first line is already at the
     * house length with the pool, the hop count and the gateway, and a value
     * appended there would push the peer off the end of a line nobody can read.
     */
    @Test
    public void testSegmentStartsItsOwnLine() {
        String segment = BuildExecutor.askedPeerSegment(hash(9));
        assertTrue(segment, segment.startsWith("\n* "));
        assertTrue("the segment must not wrap inside the hash: " + segment,
                   !segment.substring(1).contains("\n"));
        // First line of a typical report plus this segment stays inside the house
        // limit, which is why the segment is this short.
        String firstLine = "Outbound build expired unanswered -> Exploratory" +
                           " * 3 hops * Gateway: us";
        assertTrue(firstLine, firstLine.length() <= 100);
        assertTrue(firstLine + segment, (firstLine + segment).length() <= 120);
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
