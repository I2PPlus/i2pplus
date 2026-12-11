package org.klomp.snark;

import static org.junit.Assert.*;

import java.io.ByteArrayInputStream;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.util.Set;

import net.i2p.I2PAppContext;

import org.junit.Test;

/**
 * <p>Tests for the TrackerInfo peer set contract: getPeers() never returns null and never
 * returns a set a caller can modify.
 *
 * <p>A failure response carries no peer list at all, and a successful one is built from a
 * freshly decoded HashSet. Callers iterate the result without checking, so a null or a
 * mutable set is a latent NPE or a data race, not a style problem.
 *
 * @since 0.9.71+
 */
public class TrackerInfoTest {

    /**
     * <p>Test instance; every test parses one tracker response and reads back the
     * peer set and the log form it produces.
     */
    public TrackerInfoTest() {
    }

    private static final byte[] MY_ID = new byte[20];
    private static final byte[] INFOHASH = new byte[20];
    /** <p>The eight-character hash form {@link SnarkLogFormatter#infoHash(byte[])} emits. */
    private static final String HASH8 = I2PSnarkUtil.toHex(INFOHASH).substring(0, 8);

    private static TrackerInfo parse(String bencoded) throws Throwable {
        InputStream in = new ByteArrayInputStream(bencoded.getBytes(StandardCharsets.ISO_8859_1));
        I2PSnarkUtil util = new I2PSnarkUtil(I2PAppContext.getGlobalContext());
        return new TrackerInfo(in, MY_ID, INFOHASH, null, util);
    }

    /**
     * <p>A 32-byte compact peer entry, as a tracker sends it.
     *
     * @param fill the byte value repeated for all 32 bytes of the entry
     * @return the 32 fill characters as ISO-8859-1 text, one peer entry
     */
    private static String compactPeer(char fill) {
        StringBuilder sb = new StringBuilder(32);
        for (int i = 0; i < 32; i++) {
            sb.append(fill);
        }
        return sb.toString();
    }

    /**
     * <p>A failure response has no peers, and must still hand back an empty set.
     *
     * @throws Throwable on tracker response parse failure
     */
    @Test
    public void testFailureResponseHasEmptyPeerSet() throws Throwable {
        TrackerInfo info = parse("d14:failure reason7:go awaye");
        assertEquals("go away", info.getFailureReason());
        assertNotNull(info.getPeers());
        assertTrue(info.getPeers().isEmpty());
        assertEquals(0, info.getPeerCount());
    }

    /**
     * <p>A success response with no peers key hands back an empty set.
     *
     * @throws Throwable on tracker response parse failure
     */
    @Test
    public void testNoPeersKeyGivesEmptySet() throws Throwable {
        TrackerInfo info = parse("d8:intervali1800ee");
        assertNull(info.getFailureReason());
        assertNotNull(info.getPeers());
        assertTrue(info.getPeers().isEmpty());
        assertEquals(1800, info.getInterval());
    }

    /**
     * <p>A compact peer list is decoded and handed back unmodifiable.
     *
     * @throws Throwable on tracker response parse failure
     */
    @Test
    public void testCompactPeersAreUnmodifiable() throws Throwable {
        TrackerInfo info = parse("d8:intervali1800e5:peers32:" + compactPeer('a') + "e");
        Set<Peer> peers = info.getPeers();
        assertNotNull(peers);
        assertEquals(1, peers.size());
        assertEquals(1, info.getPeerCount());
        try {
            peers.add(null);
            fail("peer set must be unmodifiable");
        } catch (UnsupportedOperationException expected) {
            // expected
        }
    }

    /**
     * <p>Two compact peer entries are both decoded.
     *
     * @throws Throwable on tracker response parse failure
     */
    @Test
    public void testTwoCompactPeers() throws Throwable {
        TrackerInfo info =
                parse("d8:intervali900e5:peers64:" + compactPeer('a') + compactPeer('b') + "e");
        assertEquals(2, info.getPeers().size());
    }

    /**
     * <p>The peer count still reflects the scrape numbers when they exceed the peer list size.
     * The sum has one subtracted because it counts us as well.
     *
     * @throws Throwable on tracker response parse failure
     */
    @Test
    public void testPeerCountPrefersTheLargerScrape() throws Throwable {
        TrackerInfo info =
                parse("d8:intervali1800e5:peers32:" + compactPeer('a') + "8:completei50ee");
        assertEquals(1, info.getPeers().size());
        assertEquals(50, info.getSeedCount());
        assertEquals(49, info.getPeerCount());
    }

    /**
     * <p>A response with no interval is rejected, as before.
     *
     * @throws Throwable on tracker response parse failure
     */
    @Test(expected = Exception.class)
    public void testMissingIntervalRejected() throws Throwable {
        parse("d5:peers0:e");
    }

    /**
     * <p>A failure reply quotes the tracker's own words after the arrow, beside the
     * torrent it refused. The reply reached us, so the caller's lead says the
     * announce was refused, not that the request failed, and the reason carries
     * no shouty label and no nested key.
     *
     * @throws Throwable on tracker response parse failure
     */
    @Test
    public void testFailureFormQuotesTheTrackersReason() throws Throwable {
        TrackerInfo info = parse("d14:failure reason7:go awaye");
        assertEquals(" -> Infohash: " + HASH8 + " * Reason: go away", info.logForm());
    }

    /**
     * <p>The re-announce interval is a duration from the house formatter, so a short
     * tracker interval is printed as 30s, not as the 0 that whole-minute
     * arithmetic gives.
     *
     * @throws Throwable on tracker response parse failure
     */
    @Test
    public void testSuccessFormCarriesADuration() throws Throwable {
        TrackerInfo info = parse("d8:intervali30e5:peers0:e");
        assertEquals(" -> Infohash: " + HASH8 + " * Interval: 30s", info.logForm());
    }

    /**
     * <p>The swarm counts are labelled as counts of objects and joined with the
     * house separator, and an empty peer list adds no segment of its own.
     *
     * @throws Throwable on tracker response parse failure
     */
    @Test
    public void testSuccessFormLabelsTheCounts() throws Throwable {
        TrackerInfo info =
                parse("d8:intervali1800e8:completei5e10:incompletei2e5:peers0:e");
        assertEquals(" -> Infohash: " + HASH8 + " * Interval: 30m * Seeds: 5 * Leeches: 2",
                     info.logForm());
    }

    /**
     * <p>A peer list is counted, not listed, and the whole reply is one line. The
     * destinations a tracker hands back are not what an announce line is read for
     * - the size of the swarm is - and the list of them ran the line past the
     * width limit. One count, no addresses, no continuation line.
     *
     * @throws Throwable on tracker response parse failure
     */
    @Test
    public void testPeersAreCountedNotListed() throws Throwable {
        TrackerInfo info = parse(
                "d8:intervali1800e5:peers64:" + compactPeer('a') + compactPeer('b') + "e");
        String s = info.logForm();
        assertEquals(" -> Infohash: " + HASH8 + " * Interval: 30m * Peers: 2", s);
        // one line - the count joins the interval on the same line
        assertEquals(0, s.chars().filter(c -> c == '\n').count());
        assertFalse(s, s.contains("["));
    }

    /**
     * <p>Every reply names its torrent, so no announce line can be written without
     * it - the reply is built from the info hash the announce asked about.
     *
     * @throws Throwable on tracker response parse failure
     */
    @Test
    public void testEveryFormNamesTheTorrent() throws Throwable {
        String failed = parse("d14:failure reason7:go awaye").logForm();
        assertTrue(failed, failed.contains("Infohash: " + HASH8));
        assertTrue(parse("d8:intervali30e5:peers0:e").logForm().contains("Infohash: " + HASH8));
    }

    /**
     * <p>The tracker's own words are text from the network, so a newline in them
     * writes a log line the router never logged, and their length is bounded only
     * by the tracker. Both are handled where the reason is stored, so the log
     * form, the getter and the IOException a failed announce throws all carry the
     * same capped, control-character-free text.
     *
     * @throws Throwable on tracker response parse failure
     */
    @Test
    public void testForgedReasonIsCappedAndStripped() throws Throwable {
        // a newline in the middle of a short reason becomes a space, so the
        // tracker cannot start a line of its own
        String forged = parse("d14:failure reason17:go away\n* Fake: 1e")
                .getFailureReason();
        assertEquals("go away * Fake: 1", forged);

        // and a long reason is cut, so the line cannot be as long as the tracker
        // likes - the tail past the cap never reaches the log at all
        StringBuilder reason = new StringBuilder("refused ");
        while (reason.length() < 140) {
            reason.append('x');
        }
        reason.append("\n* Forged by the tracker");
        TrackerInfo info = parse("d14:failure reason" + reason.length() + ':' + reason + "e");
        String stored = info.getFailureReason();
        assertEquals(100, stored.length());
        assertFalse(stored, stored.contains("\n"));
        assertFalse(stored, stored.contains("Forged"));
        String form = info.logForm();
        assertEquals(0, form.chars().filter(c -> c == '\n').count());
        assertTrue(form, form.startsWith(" -> Infohash: " + HASH8 + " * Reason: refused "));
    }
}
