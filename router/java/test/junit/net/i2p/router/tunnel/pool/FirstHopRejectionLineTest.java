package net.i2p.router.tunnel.pool;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import java.util.HashMap;
import java.util.Map;

import org.junit.Test;

import net.i2p.data.DataHelper;
import net.i2p.data.Hash;

/**
 * <p>What the router says about a first-hop candidate the quality loop threw away.
 *
 * <p>The three rejections each worded the same action differently - two said
 * "Selecting a replacement", one said "Retrying selection" - and the stale one
 * named a four-hour window in a parenthetical while the code compares against a
 * window that ranges from one to eight hours with the Tuner multiplier on top. On
 * the last build that line ran 2,226 times in eleven minutes at info, one record
 * per rejected candidate, with no bound on the rate.
 *
 * @since 0.9.72+
 */
public class FirstHopRejectionLineTest {

    /**
     * <p>Runs the cases. The line builder and the limiter are static and take the
     * peer, the reason and the clock directly, so no selector, pool or router is
     * needed.
     */
    public FirstHopRejectionLineTest() {
    }

    /** <p>A peer hash with predictable bytes. */
    private static final Hash PEER = peerHash();

    /** <p>The three reasons the quality loop rejects a candidate for. */
    private static final String[] REASONS = {"It failed as a first hop before",
                                             "It is on shared selection cooldown",
                                             "No contact in the last 1h"};

    /** <p>A router hash with fixed bytes. */
    private static Hash peerHash() {
        byte[] data = new byte[Hash.HASH_LENGTH];
        for (int i = 0; i < data.length; i++) {data[i] = (byte) i;}
        return new Hash(data);
    }

    /**
     * <p>The reason is the arrow's target and the action is a segment beside it, for
     * every reason, so the three records scan the same way.
     */
    @Test
    public void everyReasonPointsAtTheReason() {
        for (String reason : REASONS) {
            String s = ClientPeerSelector.firstHopRejectedLine(PEER, reason);
            assertTrue(s, s.startsWith("First hop [" + PEER.toShortBase64() + "] rejected -> " + reason));
            assertTrue(s, s.endsWith(" * Selecting a replacement"));
            assertEquals(s, 1, s.split("->", -1).length - 1);
        }
    }

    /**
     * <p>The window in the stale reason is the one the branch holds, not a constant:
     * a narrow window and a wide one render differently, and neither is the fixed
     * four hours the old line claimed.
     */
    @Test
    public void theStaleReasonCarriesTheRealWindow() {
        String narrowWindow = DataHelper.formatDuration(60L * 60 * 1000);
        String wideWindow = DataHelper.formatDuration(8L * 60 * 60 * 1000);
        String narrow = staleReason(narrowWindow);
        String wide = staleReason(wideWindow);
        assertFalse("a one hour and an eight hour cutoff read the same",
                    narrowWindow.equals(wideWindow));
        String narrowLine = ClientPeerSelector.firstHopRejectedLine(PEER, narrow);
        String wideLine = ClientPeerSelector.firstHopRejectedLine(PEER, wide);
        assertTrue(narrowLine, narrowLine.contains(narrowWindow));
        assertTrue(wideLine, wideLine.contains(wideWindow));
        assertFalse(narrowLine, narrowLine.contains("4hrs"));
        assertFalse(wideLine, wideLine.contains("4hrs"));
    }

    /**
     * <p>The stale reason as the call site builds it, from a window in milliseconds.
     *
     * @param window the activity window, already formatted
     * @return the reason for a stale candidate
     */
    private static String staleReason(String window) {
        return "No contact in the last " + window;
    }

    /**
     * <p>The peer hash keeps its brackets because the log viewer resolves it; nothing
     * else on the line is bracketed.
     */
    @Test
    public void onlyThePeerHashIsBracketed() {
        for (String reason : REASONS) {
            String s = ClientPeerSelector.firstHopRejectedLine(PEER, reason);
            assertEquals(reason, 1, s.chars().filter(c -> c == '[').count());
            assertEquals(reason, 1, s.chars().filter(c -> c == ']').count());
        }
    }

    /**
     * <p>Every emitted line fits the log budget and no arrow dangles at the end of a
     * line, including the widest window the activity window can take.
     */
    @Test
    public void everyEmittedLineFitsTheBudget() {
        String widest = staleReason(DataHelper.formatDuration(4L * 8 * 60 * 60 * 1000));
        for (String reason : REASONS) {
            String s = ClientPeerSelector.firstHopRejectedLine(PEER, reason);
            assertTrue(s + " (" + s.length() + ')', s.length() <= 100);
            assertFalse("dangling arrow: " + s, s.endsWith("->"));
        }
        String s = ClientPeerSelector.firstHopRejectedLine(PEER, widest);
        assertTrue(s + " (" + s.length() + ')', s.length() <= 100);
    }

    /**
     * <p>The first rejection for a reason is written, and the ones right after it are
     * not - the quality loop can reject a dozen candidates in one pass.
     */
    @Test
    public void theFirstRejectionForAReasonIsWritten() {
        Map<String, Long> times = new HashMap<>();
        long now = 1_700_000_000_000L;
        assertTrue(ClientPeerSelector.shouldLogFirstHopRejection(times, REASONS[0], now));
        assertFalse(ClientPeerSelector.shouldLogFirstHopRejection(times, REASONS[0], now + 1000));
        assertFalse(ClientPeerSelector.shouldLogFirstHopRejection(times, REASONS[0],
                                                                  now + ClientPeerSelector.FIRST_HOP_LOG_INTERVAL_MS - 1));
    }

    /**
     * <p>The interval is measured from the last write, not from the first, and each
     * reason is limited on its own - a burst of cooldown rejections must not
     * silence the stale ones beside it.
     */
    @Test
    public void theIntervalRunsFromTheLastWritePerReason() {
        Map<String, Long> times = new HashMap<>();
        long now = 1_700_000_000_000L;
        long interval = ClientPeerSelector.FIRST_HOP_LOG_INTERVAL_MS;
        assertTrue(ClientPeerSelector.shouldLogFirstHopRejection(times, REASONS[0], now));
        assertTrue(ClientPeerSelector.shouldLogFirstHopRejection(times, REASONS[2], now));
        assertTrue(ClientPeerSelector.shouldLogFirstHopRejection(times, REASONS[0], now + interval));
        assertFalse(ClientPeerSelector.shouldLogFirstHopRejection(times, REASONS[0], now + interval + 1000));
        assertTrue(ClientPeerSelector.shouldLogFirstHopRejection(times, REASONS[0], now + 2 * interval));
        assertEquals("one entry per reason", 2, times.size());
        assertEquals("the write time is the last write", Long.valueOf(now + 2 * interval), times.get(REASONS[0]));
    }

    // ---------- shouldLogWithinInterval ----------

    /**
     * <p>The limiter takes its interval: the same key at a 10s interval writes
     * again 10s later, not 60s later.
     */
    @Test
    public void theIntervalIsNotBakedIntoTheLimiter() {
        Map<String, Long> times = new HashMap<>();
        long now = 1_700_000_000_000L;
        assertTrue(ClientPeerSelector.shouldLogWithinInterval(times, "k", now, 10_000));
        assertFalse(ClientPeerSelector.shouldLogWithinInterval(times, "k", now + 9_000, 10_000));
        assertTrue(ClientPeerSelector.shouldLogWithinInterval(times, "k", now + 10_000, 10_000));
    }

    // ---------- shouldWarnNoFirstHop ----------

    /**
     * <p>Nothing is written during the startup silence, and the silence does not
     * consume the slot - the first line after it is written at once.
     */
    @Test
    public void nothingWrittenDuringStartupSilence() {
        Map<String, Long> times = new HashMap<>();
        long now = 1_700_000_000_000L;
        long silence = ClientPeerSelector.NO_FIRST_HOP_WARN_SILENCE_MS;
        assertFalse(ClientPeerSelector.shouldWarnNoFirstHop(silence, times, "pool", now));
        assertEquals("the silence does not stamp the pool", 0, times.size());
        assertTrue(ClientPeerSelector.shouldWarnNoFirstHop(silence + 1, times, "pool", now));
    }

    /**
     * <p>One line per pool per interval, and a second pool is limited on its own -
     * the measured 24,000 lines in two hours came from nine pools each writing
     * on every selection.
     */
    @Test
    public void oneLinePerPoolPerInterval() {
        Map<String, Long> times = new HashMap<>();
        long now = 1_700_000_000_000L;
        long uptime = ClientPeerSelector.NO_FIRST_HOP_WARN_SILENCE_MS + 1;
        long interval = ClientPeerSelector.NO_FIRST_HOP_WARN_INTERVAL_MS;
        assertTrue(ClientPeerSelector.shouldWarnNoFirstHop(uptime, times, "zzzot inbound", now));
        assertFalse(ClientPeerSelector.shouldWarnNoFirstHop(uptime, times, "zzzot inbound", now + 1000));
        // A second pool is limited on its own, and so is the other direction.
        assertTrue(ClientPeerSelector.shouldWarnNoFirstHop(uptime, times, "zzzot outbound", now));
        assertFalse(ClientPeerSelector.shouldWarnNoFirstHop(uptime, times, "zzzot outbound",
                                                            now + interval - 1));
        assertTrue(ClientPeerSelector.shouldWarnNoFirstHop(uptime, times, "zzzot outbound", now + interval));
        assertTrue(ClientPeerSelector.shouldWarnNoFirstHop(uptime, times, "snark inbound", now));
        assertEquals("one entry per pool and direction", 3, times.size());
    }
}
