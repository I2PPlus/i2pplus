package net.i2p.router.tunnel.pool;

import org.junit.Test;

import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

/**
 * <p>The row a client pool writes when it cannot choose a first hop and the shortfall
 * fallback has to fill one.
 * <p>The pool name used to be spliced into the sentence and the tunnel shape was a
 * parenthetical at the end. A destination nickname is whatever the operator typed - 32
 * characters in the live rows - so 20 of these rows reached 119 characters on one router,
 * and the part that says which end of the tunnel was filled was what fell off the page.
 *
 * @since 0.9.72+
 */
public class ClientFirstHopFallbackRowTest {

    /** <p>The column an emitted log line may not pass. */
    private static final int MAX_LINE = 100;

    /** <p>The nickname from the live rows - a torrent name the operator gave the pool. */
    private static final String NICK = "I2PSnark - internet_security.pdf";

    /**
     * <p>Runs the cases. The row is a static of {@link ClientPeerSelector}, so no pool, peer
     * or router is needed.
     */
    public ClientFirstHopFallbackRowTest() {
    }

    /**
     * <p>The finding and what the router does about it are the head line; the pool, the
     * direction and the hop count follow as labelled segments.
     */
    @Test
    public void theFindingComesBeforeThePool() {
        String row = ClientPeerSelector.firstHopFallbackRow(NICK, false, 2);
        String head = row.substring(0, row.indexOf('\n'));
        assertTrue(head, head.equals("No first hop for the client pool -> "
                                     + "The shortfall fallback fills it"));
        assertFalse("no nickname in the sentence: " + head, head.contains("I2PSnark"));
        assertTrue("the pool is named: " + row, row.contains("Pool: '" + NICK + '\''));
    }

    /**
     * <p>The live worst case fits the page: a 32-character nickname, an inbound pool and a
     * three-hop tunnel.
     */
    @Test
    public void theLiveRowFitsThePage() {
        String row = ClientPeerSelector.firstHopFallbackRow(NICK, true, 3);
        for (String line : row.split("\n")) {
            assertTrue("line runs " + line.length() + " chars: " + line, line.length() <= MAX_LINE);
        }
    }

    /**
     * <p>The direction is a labelled segment, not a bare word in a parenthetical - the
     * parenthetical read as part of the pool's name, and brackets are the form the console
     * log viewer parses as a hash.
     */
    @Test
    public void theDirectionIsLabelledAndDistinguishable() {
        String outbound = ClientPeerSelector.firstHopFallbackRow(NICK, false, 2);
        String inbound = ClientPeerSelector.firstHopFallbackRow(NICK, true, 2);
        assertTrue(outbound, outbound.contains("Direction: Outbound"));
        assertTrue(inbound, inbound.contains("Direction: Inbound"));
        assertFalse("no parenthetical: " + outbound, outbound.contains("("));
        assertTrue(outbound, outbound.contains("Hops: 2"));
    }

    /**
     * <p>A pool with no nickname says so. The old row printed the word {@code null} where the
     * name should have been, which reads as a destination rather than as a gap.
     */
    @Test
    public void anUnnamedPoolSaysSo() {
        String row = ClientPeerSelector.firstHopFallbackRow("", false, 2);
        assertTrue(row, row.contains("Pool: not named"));
        assertFalse("an empty quoted label: " + row, row.contains("''"));
        assertFalse(row, ClientPeerSelector.firstHopFallbackRow(null, false, 2).contains("null"));
    }
}
