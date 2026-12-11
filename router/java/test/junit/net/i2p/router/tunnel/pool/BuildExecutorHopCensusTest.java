package net.i2p.router.tunnel.pool;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import java.util.Arrays;

import org.junit.Test;

import net.i2p.data.Hash;

/**
 * <p>The hop list written when a build is dispatched.
 * <p>
 * Selection names the peers a build will ride, and the outcome rows name only
 * the hop we contacted, so the log never said which peers a build actually went
 * through. That is why a pool of peers that never answer could be measured as a
 * rate but never attributed: the asks had no record, only the failures did.
 * <p>
 * Our own hop is rendered as {@code [Us]} and never as a hash, per the house
 * rule that a log line carrying this router's own hash is an anonymity leak.
 *
 * @since 0.9.72+
 */
public class BuildExecutorHopCensusTest {

    /** <p>Runs the census formatting; it holds no state. */
    public BuildExecutorHopCensusTest() {
    }

    /**
     * <p>A hash with data set. {@code new Hash()} carries none, and a hash with no
     * data has no Base64 form at all, so it cannot stand in for a router here.
     *
     * @param seed the byte the digest is filled with, so each hash in a test is
     *             distinct and recognisable in the expected string
     * @return a 32-byte hash
     */
    private static Hash hash(byte seed) {
        byte[] data = new byte[32];
        Arrays.fill(data, seed);
        return new Hash(data);
    }

    /**
     * <p>A config with the given hops, in path order.
     *
     * @param peers the hops to name
     * @return a config mock reporting exactly those hops
     */
    private static PooledTunnelCreatorConfig cfgWith(Hash... peers) {
        PooledTunnelCreatorConfig cfg = mock(PooledTunnelCreatorConfig.class);
        when(cfg.getLength()).thenReturn(peers.length);
        for (int i = 0; i < peers.length; i++) {
            when(cfg.getPeer(i)).thenReturn(peers[i]);
        }
        return cfg;
    }

    /** <p>A build with no path to name reports nothing at all. */
    @Test
    public void noConfigOrSingleHopNamesNoHops() {
        assertEquals("", BuildExecutor.buildHopList(null, hash((byte) 0)));
        assertEquals("", BuildExecutor.buildHopList(cfgWith(hash((byte) 1)), hash((byte) 0)));
    }

    /**
     * <p>The hops come out in path order, bracketed and six characters long, so the
     * console linkifier parses each one and the list reads as a route rather
     * than a bag of peers.
     */
    @Test
    public void hopsAreBracketedInPathOrder() {
        Hash a = hash((byte) 1);
        Hash b = hash((byte) 2);
        Hash us = hash((byte) 3);
        String s = BuildExecutor.buildHopList(cfgWith(a, b, us), us);
        assertEquals(" * Hops: [" + a.toShortBase64() + "] -> [" + b.toShortBase64() +
                     "] -> [Us]", s);
        assertTrue(s.indexOf('[' + a.toShortBase64() + ']') <
                   s.indexOf('[' + b.toShortBase64() + ']'));
    }

    /**
     * <p>Our own hash never reaches the log, whichever end of the tunnel it sits
     * at - inbound builds put us at the far end, outbound ones at the near end.
     */
    @Test
    public void ownHashIsNeverEmitted() {
        Hash us = hash((byte) 7);
        Hash peer = hash((byte) 8);
        String inbound = BuildExecutor.buildHopList(cfgWith(peer, peer, us), us);
        String outbound = BuildExecutor.buildHopList(cfgWith(us, peer, peer), us);
        String usSix = us.toBase64().substring(0, 6);
        assertFalse(inbound, inbound.contains(usSix));
        assertFalse(outbound, outbound.contains(usSix));
        assertTrue(outbound, outbound.startsWith(" * Hops: [Us] -> "));
    }

    /** <p>A hop with no hash known yet is named as none rather than left out. */
    @Test
    public void missingHopIsNamedAsNone() {
        Hash peer = hash((byte) 9);
        String s = BuildExecutor.buildHopList(cfgWith(peer, null), hash((byte) 0));
        assertEquals(" * Hops: [" + peer.toShortBase64() + "] -> [none]", s);
    }

    /**
     * <p>With no context to ask, the caller passes a null own-hash and every hop is
     * shown as a peer - the census still reads, it just cannot mark our position.
     */
    @Test
    public void nullOwnHashStillListsThePath() {
        Hash a = hash((byte) 11);
        String s = BuildExecutor.buildHopList(cfgWith(a, a), null);
        assertEquals(" * Hops: [" + a.toShortBase64() + "] -> [" + a.toShortBase64() + "]", s);
    }

    /**
     * <p>A config the expiry report can name: the pool and destination the build was
     * for, and the reply id the dispatch row printed.
     *
     * @param replyId the reply id to report
     * @param peers the hops, in path order
     * @return a config mock reporting both
     */
    private static PooledTunnelCreatorConfig cfgForExpiry(long replyId, Hash... peers) {
        PooledTunnelCreatorConfig cfg = cfgWith(peers);
        when(cfg.getReplyMessageId()).thenReturn(replyId);
        when(cfg.toShortString()).thenReturn("Inbound Client tunnel [example.i2p / abcdefgh]");
        return cfg;
    }

    /**
     * <p>The unanswered row carries the two fields that join it to the dispatch row -
     * the reply id and the hop list. Without them the failure names one peer and
     * nothing says which path it died on, which is why an unanswered build could be
     * counted but never traced.
     */
    @Test
    public void unansweredRowNamesTheHopTheReplyIdAndThePath() {
        Hash gateway = hash((byte) 21);
        Hash middle = hash((byte) 22);
        Hash us = hash((byte) 23);
        PooledTunnelCreatorConfig cfg = cfgForExpiry(91534080L, gateway, middle, us);
        String s = BuildExecutor.unansweredBuildRow(cfg, gateway, us);
        assertEquals("Build request unanswered -> No reply from [" + gateway.toShortBase64() +
                     "]\n* Tunnel: Inbound Client tunnel [example.i2p / abcdefgh]" +
                     " * Reply ID: 91534080 * Hops: [" + gateway.toShortBase64() + "] -> [" +
                     middle.toShortBase64() + "] -> [Us]", s);
    }

    /** <p>Our own hash stays out of the unanswered row, as everywhere else. */
    @Test
    public void unansweredRowNeverEmitsOurOwnHash() {
        Hash us = hash((byte) 24);
        Hash gateway = hash((byte) 25);
        PooledTunnelCreatorConfig cfg = cfgForExpiry(7L, gateway, us);
        String s = BuildExecutor.unansweredBuildRow(cfg, gateway, us);
        assertFalse(s, s.contains(us.toBase64().substring(0, 6)));
        assertTrue(s, s.endsWith("-> [Us]"));
    }

    /**
     * <p>A build whose contacted hop is not known says so rather than naming a peer
     * it never asked.
     */
    @Test
    public void unansweredRowNamesNoHopWhenNoneWasContacted() {
        Hash us = hash((byte) 26);
        Hash gateway = hash((byte) 27);
        String s = BuildExecutor.unansweredBuildRow(cfgForExpiry(8L, gateway, us), null, us);
        assertTrue(s, s.startsWith("Build request unanswered -> No reply from [none]"));
    }

    /** <p>A single-hop build has no path to name, so the hops segment is left off. */
    @Test
    public void unansweredRowOmitsThePathForASingleHop() {
        Hash us = hash((byte) 28);
        String s = BuildExecutor.unansweredBuildRow(cfgForExpiry(9L, us), us, us);
        assertFalse(s, s.contains("Hops:"));
    }
}
