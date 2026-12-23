package net.i2p.router.tunnel.pool;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertTrue;

import java.util.HashMap;
import java.util.Map;

import net.i2p.data.Hash;

import org.junit.Test;

/**
 * <p>Pins the per-hop tally row for failed tunnel test rounds.
 * <p>The test cycle has always charged a peer's profile for a round that failed and
 * exported nothing, so "our selection is picking peers that eat our test rounds"
 * was a claim with no reading. Measured on a live router on 2026-12-23, 197
 * outbound rounds failed against 209 that passed while the far endpoint of every
 * probed failure was an established session - the population this row names by
 * peer. Whether that is a network or a handful of peers is decided entirely by the
 * ordering and the total, so both are pinned here.
 *
 * @since 0.9.72+
 */
public class TunnelPoolManagerTestHopTallyTest {

    /** <p>JUnit fixture object; every test calls the static helper directly. */
    public TunnelPoolManagerTestHopTallyTest() {
    }

    /** <p>A Hash from a short label, zero-padded to the 32 bytes a Hash requires. */
    private static Hash hashOf(String label) {
        byte[] data = new byte[32];
        byte[] seed = label.getBytes();
        System.arraycopy(seed, 0, data, 0, Math.min(seed.length, data.length));
        return new Hash(data);
    }

    /** <p>One peer, for tests that need a single named hop. */
    private static final Hash ONE = hashOf("tally-hop-one");

    /** <p>A second peer with the same charge, to pin tie ordering. */
    private static final Hash TWO = hashOf("tally-hop-two");

    /** <p>A third peer carrying fewer rounds. */
    private static final Hash THREE = hashOf("tally-hop-three");

    /** <p>A map in the shape the tally is called with. */
    private static Map<Hash, Integer> credits(Object... pairs) {
        Map<Hash, Integer> m = new HashMap<Hash, Integer>();
        for (int i = 0; i < pairs.length; i += 2) {
            m.put((Hash) pairs[i], Integer.valueOf(((Integer) pairs[i + 1]).intValue()));
        }
        return m;
    }

    /**
     * <p>The row opens with the event, the arrow, then the total and how many peers
     * it is spread over - the denominator that says whether the failures are a
     * network or a few peers.
     * @since 0.9.72+
     */
    @Test
    public void rowOpensWithTotalAndPeerCount() {
        String line = TunnelPoolManager.testFailedHopTallyLine(credits(ONE, 40));
        assertTrue(line, line.startsWith("Tunnel test failures by hop -> 40 rounds across 1 peer"));
    }

    /**
     * <p>The heaviest peer is named first - the whole point of the row is to point
     * at the peer to stop selecting.
     * @since 0.9.72+
     */
    @Test
    public void heaviestPeerIsNamedFirst() {
        String line = TunnelPoolManager.testFailedHopTallyLine(credits(ONE, 3, TWO, 17));
        int first = line.indexOf('[');
        int second = line.indexOf('[', first + 1);
        String two = '[' + TWO.toBase64().substring(0, 6) + "]: 17";
        String one = '[' + ONE.toBase64().substring(0, 6) + "]: 3";
        assertTrue(line, line.startsWith(
                       "Tunnel test failures by hop -> 20 rounds across 2 peers"));
        assertTrue(line, line.substring(first, second).contains(two));
        assertTrue(line, line.substring(second).contains(one));
    }

    /**
     * <p>Equal charges break by hash, not by insertion order, so a peer cannot
     * drift between positions from one row to the next.
     * @since 0.9.72+
     */
    @Test
    public void tiesAreBrokenByHash() {
        String a = TunnelPoolManager.testFailedHopTallyLine(credits(ONE, 5, TWO, 5));
        String b = TunnelPoolManager.testFailedHopTallyLine(credits(TWO, 5, ONE, 5));
        assertEquals(a, b);
    }

    /**
     * <p>Only the top peers are named; the rest are counted so the reader knows how
     * much of the total the named peers do not explain.
     * @since 0.9.72+
     */
    @Test
    public void excessPeersAreCountedNotNamed() {
        Map<Hash, Integer> m = new HashMap<Hash, Integer>();
        for (int i = 0; i < 12; i++) {
            m.put(hashOf("many-hop-" + i), Integer.valueOf(12 - i));
        }
        String line = TunnelPoolManager.testFailedHopTallyLine(m);
        assertTrue(line, line.contains("12 peers"));
        assertTrue(line, line.contains("Peers not named: 7"));
        int named = 0;
        int at = line.indexOf('[');
        while (at >= 0) {
            named++;
            at = line.indexOf('[', at + 1);
        }
        assertEquals(TunnelPoolManager.TEST_FAILED_HOP_TOP_PEERS, named);
    }

    /**
     * <p>No emitted line runs past the house limit, even with every named peer
     * present: the peers pack onto continuation lines rather than one long row.
     * @since 0.9.72+
     */
    @Test
    public void noEmittedLineIsOverLong() {
        Map<Hash, Integer> m = new HashMap<Hash, Integer>();
        for (int i = 0; i < 8; i++) {
            m.put(hashOf("wide-hop-" + i), Integer.valueOf(40 - i));
        }
        for (String s : TunnelPoolManager.testFailedHopTallyLine(m).split("\n")) {
            assertTrue(s + " (" + s.length() + ")", s.length() <= 100);
        }
    }

    /**
     * <p>A single peer explains the whole tally, which is the case the row exists to
     * catch: 40 rounds, one hop.
     * @since 0.9.72+
     */
    @Test
    public void onePeerExplainingEverythingIsVisible() {
        String line = TunnelPoolManager.testFailedHopTallyLine(credits(THREE, 40));
        assertTrue(line, line.contains("40 rounds across 1 peer"));
        assertTrue(line, line.contains('[' + THREE.toBase64().substring(0, 6) + "]: 40"));
    }
}
