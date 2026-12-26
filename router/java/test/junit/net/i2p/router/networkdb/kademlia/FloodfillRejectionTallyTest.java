package net.i2p.router.networkdb.kademlia;

import static org.junit.Assert.*;

import java.util.EnumMap;
import java.util.Map;

import org.junit.Test;

/**
 * <p>Tests for the floodfill rejection tally: the reasons a selection refused its
 * candidates, ranked and wrapped onto one line.  A selection refuses hundreds of
 * candidates, so the tally replaces one log row per candidate and has to stay
 * readable and short while doing it.
 *
 * @since 0.9.72+
 */
public class FloodfillRejectionTallyTest {

    /**
     * <p>A tally with the given counts.
     *
     * @param why the reason to count
     * @param count how many candidates were refused for it
     * @param more further reason and count pairs, alternating
     * @return the tally, never null
     */
    private static Map<FloodfillPeerSelector.FloodfillRejection, Integer> tally(
            FloodfillPeerSelector.FloodfillRejection why, int count, Object... more) {
        Map<FloodfillPeerSelector.FloodfillRejection, Integer> map =
                new EnumMap<FloodfillPeerSelector.FloodfillRejection, Integer>(
                        FloodfillPeerSelector.FloodfillRejection.class);
        map.put(why, count);
        for (int i = 0; i + 1 < more.length; i += 2) {
            map.put((FloodfillPeerSelector.FloodfillRejection) more[i],
                    (Integer) more[i + 1]);
        }
        return map;
    }

    @Test
    public void testEmptyTallyIsNoText() {
        assertEquals("", FloodfillPeerSelector.rejectionTally(null));
        assertEquals("", FloodfillPeerSelector.rejectionTally(
                new EnumMap<FloodfillPeerSelector.FloodfillRejection, Integer>(
                        FloodfillPeerSelector.FloodfillRejection.class)));
    }

    @Test
    public void testSingleReasonIsOneSegment() {
        assertEquals("Stale RouterInfo: 96",
                     FloodfillPeerSelector.rejectionTally(
                             tally(FloodfillPeerSelector.FloodfillRejection.STALE_ROUTER_INFO, 96)));
    }

    @Test
    public void testReasonsRankedByCount() {
        String s = FloodfillPeerSelector.rejectionTally(
                tally(FloodfillPeerSelector.FloodfillRejection.SLOW_TIER, 3,
                      FloodfillPeerSelector.FloodfillRejection.STALE_ROUTER_INFO, 96,
                      FloodfillPeerSelector.FloodfillRejection.SAME_SUBNET, 22));
        // Largest first; the third segment does not fit the line and wraps.
        assertEquals("Stale RouterInfo: 96 * Same subnet, family or port: 22\n" +
                     "* Slow bandwidth tier: 3", s);
    }

    @Test
    public void testOnlyTheLargestReasonsAreNamed() {
        FloodfillPeerSelector.FloodfillRejection[] all =
                FloodfillPeerSelector.FloodfillRejection.values();
        Map<FloodfillPeerSelector.FloodfillRejection, Integer> map =
                new EnumMap<FloodfillPeerSelector.FloodfillRejection, Integer>(
                        FloodfillPeerSelector.FloodfillRejection.class);
        int count = all.length;
        for (FloodfillPeerSelector.FloodfillRejection why : all) {
            map.put(why, count--);
        }
        // The counts run from all.length down to 1, so the reasons left unnamed
        // are the smallest ones.
        int other = 0;
        for (int i = 1; i <= all.length - FloodfillPeerSelector.MAX_TALLY_REASONS; i++) {
            other += i;
        }
        String s = FloodfillPeerSelector.rejectionTally(map);
        int named = 0;
        for (FloodfillPeerSelector.FloodfillRejection why : all) {
            if (s.contains(why.label() + ":")) {
                named++;
            }
        }
        assertEquals("named reasons: " + s, FloodfillPeerSelector.MAX_TALLY_REASONS, named);
        assertTrue("the tail must be totalled, not dropped: " + s,
                   s.contains("Other reasons: " + other));
    }

    @Test
    public void testLongTallyWrapsInsideTheLineLimit() {
        Map<FloodfillPeerSelector.FloodfillRejection, Integer> map =
                new EnumMap<FloodfillPeerSelector.FloodfillRejection, Integer>(
                        FloodfillPeerSelector.FloodfillRejection.class);
        map.put(FloodfillPeerSelector.FloodfillRejection.SAME_SUBNET, 1234);
        map.put(FloodfillPeerSelector.FloodfillRejection.HEARD_RECENTLY, 1234);
        map.put(FloodfillPeerSelector.FloodfillRejection.UNRESPONSIVE, 1234);
        map.put(FloodfillPeerSelector.FloodfillRejection.STALE_ROUTER_INFO, 1234);
        String s = FloodfillPeerSelector.rejectionTally(map);
        assertTrue("four reasons of this length must wrap: " + s, s.contains("\n* "));
        for (String line : s.split("\n")) {
            assertTrue("line over the limit (" + line.length() + "): " + line,
                       line.length() <= FloodfillPeerSelector.TALLY_LINE_CHARS);
        }
        assertTrue("every named reason still present: " + s,
                   s.contains("Same subnet, family or port: 1234") &&
                   s.contains("Heard about too recently: 1234") &&
                   s.contains("Unresponsive floodfill: 1234") &&
                   s.contains("Stale RouterInfo: 1234"));
    }

    @Test
    public void testEveryReasonHasDistinctWords() {
        Map<String, FloodfillPeerSelector.FloodfillRejection> seen =
                new java.util.HashMap<String, FloodfillPeerSelector.FloodfillRejection>();
        for (FloodfillPeerSelector.FloodfillRejection why : FloodfillPeerSelector.FloodfillRejection.values()) {
            String label = why.label();
            assertFalse("two reasons print the same words: " + label, seen.containsKey(label));
            seen.put(label, why);
            assertTrue("label starts with a capital: " + label, Character.isUpperCase(label.charAt(0)));
        }
    }

    /**
     * <p>The row leads with a flat total, so the total has to be the sum of every
     * reason the tally names - including the reasons too small to be named, which
     * the tally folds into "Other reasons" but the total still counts.
     */
    @Test
    public void testTotalCountsEveryReason() {
        assertEquals(0, FloodfillPeerSelector.rejectedTotal(null));
        assertEquals(0, FloodfillPeerSelector.rejectedTotal(
                new EnumMap<FloodfillPeerSelector.FloodfillRejection, Integer>(
                        FloodfillPeerSelector.FloodfillRejection.class)));
        assertEquals(4, FloodfillPeerSelector.rejectedTotal(
                tally(FloodfillPeerSelector.FloodfillRejection.BAD_REPLY_HISTORY, 4)));
        Map<FloodfillPeerSelector.FloodfillRejection, Integer> many =
                tally(FloodfillPeerSelector.FloodfillRejection.BAD_REPLY_HISTORY, 4,
                      FloodfillPeerSelector.FloodfillRejection.HEARD_RECENTLY, 2);
        assertEquals(6, FloodfillPeerSelector.rejectedTotal(many));
        // The tally names at most MAX_TALLY_REASONS reasons; the total does not stop there.
        assertTrue(FloodfillPeerSelector.rejectionTally(many).contains("2"));
    }
}
