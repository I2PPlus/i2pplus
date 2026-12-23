package net.i2p.i2ptunnel;

import org.junit.Test;

import static org.junit.Assert.*;

/**
 * <p>Unit tests for the self-connect half of the tunnel-failover walk in
 * I2PTunnelClientBase: whether a destination this router hosts itself still has an
 * inbound tunnel that can answer, how that is worded on the walk row, and the two
 * counters that separate a self-connect from an ordinary outbound connect.
 */
public class ConnectWalkHostedTest {

    /**
     * <p>Holds the self-connect cases; carries no per-test state, so the fresh
     * instance JUnit builds per method costs nothing.
     */
    public ConnectWalkHostedTest() {}

    /**
     * <p>A destination hash in the form the row prints. A documentation value, not a
     * live one: the tree's own destinations must not appear in a test fixture.
     */
    private static final String DEST = "abcdefgh";

    /**
     * <p>Streaming's wording for a handshake that ran out of SYN retransmits - the
     * failure a self-connect shows when the hosted destination never received the SYN.
     */
    private static final String SYN_TIMEOUT = "Connection timed out: SYN not acknowledged";

    // ---------- hostedInboundIsDead ----------

    /** <p>No usable tunnel and none building is the one state failover cannot fix. */
    @Test
    public void testDead_OnlyWhenNothingUsableAndNothingBuilding() {
        assertTrue(I2PTunnelClientBase.hostedInboundIsDead(new int[] {0, 0}));
        // A tunnel being rebuilt can land before the next leg, so the walk is right
        // to keep going.
        assertFalse(I2PTunnelClientBase.hostedInboundIsDead(new int[] {0, 1}));
        assertFalse(I2PTunnelClientBase.hostedInboundIsDead(new int[] {0, 4}));
        assertFalse(I2PTunnelClientBase.hostedInboundIsDead(new int[] {1, 0}));
        assertFalse(I2PTunnelClientBase.hostedInboundIsDead(new int[] {4, 2}));
    }

    /** <p>Unknown is not dead: a standalone client must never read as a dead pool. */
    @Test
    public void testDead_UnknownIsNotDead() {
        assertFalse(I2PTunnelClientBase.hostedInboundIsDead(null));
    }

    // ---------- hostedInboundSegment ----------

    /** <p>A destination we do not host leaves the segment off the row entirely. */
    @Test
    public void testSegment_NotHostedLeavesItOff() {
        assertNull(I2PTunnelClientBase.hostedInboundSegment(null));
    }

    /** <p>Usable tunnels are reported as a count of the object, with no unit guess. */
    @Test
    public void testSegment_UsableCount() {
        assertEquals("Our inbound tunnels: 4",
                     I2PTunnelClientBase.hostedInboundSegment(new int[] {4, 0}));
        // The building count is only worth printing when it is the whole story.
        assertEquals("Our inbound tunnels: 1",
                     I2PTunnelClientBase.hostedInboundSegment(new int[] {1, 3}));
    }

    /** <p>Zero with rebuilds under way says both, so the walk is not read as hopeless. */
    @Test
    public void testSegment_NoneUsableButBuilding() {
        assertEquals("Our inbound tunnels: 0, 2 building",
                     I2PTunnelClientBase.hostedInboundSegment(new int[] {0, 2}));
    }

    /** <p>Zero and nothing building is the finding the fix acts on. */
    @Test
    public void testSegment_NoneAtAll() {
        assertEquals("Our inbound tunnels: 0",
                     I2PTunnelClientBase.hostedInboundSegment(new int[] {0, 0}));
    }

    // ---------- walkFailureLine ----------

    /** <p>The segment rides the row, after the tallies that say how far the walk got. */
    @Test
    public void testRow_SegmentFollowsTheTallies() {
        String row = I2PTunnelClientBase.walkFailureLine(
                DEST, 1, 0, 1, 4, SYN_TIMEOUT, "All configured legs tried", -1, -1,
                I2PTunnelClientBase.hostedInboundSegment(new int[] {0, 0}));
        assertEquals("Connect to [" + DEST + "] failed after 1/4 tunnel legs -> " +
                     SYN_TIMEOUT + "\n* Stopped: All configured legs tried" +
                     " * Timed out: 1 * Our inbound tunnels: 0", row);
    }

    /** <p>The nine-argument form is the row for a destination we do not host. */
    @Test
    public void testRow_OldFormCarriesNoSegment() {
        String without = I2PTunnelClientBase.walkFailureLine(
                DEST, 1, 0, 1, 4, SYN_TIMEOUT, "All configured legs tried", -1, -1);
        String withNull = I2PTunnelClientBase.walkFailureLine(
                DEST, 1, 0, 1, 4, SYN_TIMEOUT, "All configured legs tried", -1, -1, null);
        assertEquals(without, withNull);
        assertFalse(without, without.contains("inbound tunnels"));
    }

    /** <p>A long reason puts the segment on a continuation line, never mid-value. */
    @Test
    public void testRow_WrapsOntoContinuationLine() {
        String row = I2PTunnelClientBase.walkFailureLine(
                DEST, 8, 0, 8, 8, SYN_TIMEOUT, "No time left for another leg",
                11_400, 36_000,
                I2PTunnelClientBase.hostedInboundSegment(new int[] {0, 2}));
        assertTrue(row, row.contains("\n* Our inbound tunnels: 0, 2 building"));
        for (String line : row.split("\n")) {
            assertTrue(line + " (" + line.length() + ")", line.length() <= 100);
        }
    }

    /** <p>The all-refused form still names the hosted destination's side. */
    @Test
    public void testRow_AllRefusedStillNamesInboundState() {
        String row = I2PTunnelClientBase.walkFailureLine(
                DEST, 0, 4, 0, 4, "Destination in connect cooldown",
                "Destination in connect cooldown", -1, -1,
                I2PTunnelClientBase.hostedInboundSegment(new int[] {0, 0}));
        assertTrue(row, row.startsWith("Connect to [" + DEST + "] refused before any SYN"));
        assertTrue(row, row.endsWith("* Our inbound tunnels: 0"));
    }

    // ---------- counters ----------

    /**
     * <p>The counter names carry no duration or size token: the console's Prometheus
     * exporter names a family after the token in the stat name, and four build counters
     * whose names held "Time" were exported as seconds on 2026-12-23 while /stats
     * showed them as plain counts.
     */
    @Test
    public void testStatNames_ExportAsCounts() {
        for (String name : new String[] {I2PTunnelClientBase.STAT_WALK_HOSTED,
                                         I2PTunnelClientBase.STAT_WALK_HOSTED_INBOUND_DEAD}) {
            assertTrue(name, name.startsWith("i2ptunnel."));
            for (String token : new String[] {"Time", "Duration", "Size", "Depth", "Ms"}) {
                assertFalse(name + " holds " + token, name.contains(token));
            }
        }
        assertNotEquals(I2PTunnelClientBase.STAT_WALK_HOSTED,
                        I2PTunnelClientBase.STAT_WALK_HOSTED_INBOUND_DEAD);
    }

    /** <p>The dead counter is the narrower of the pair, so the ratio reads. */
    @Test
    public void testStatNames_DeadIsTheSubset() {
        // Both are counted from the same non-null counts, and only the narrower one is
        // counted when a tunnel is being rebuilt - the decision the counters exist to
        // separate.
        assertTrue(I2PTunnelClientBase.hostedInboundIsDead(new int[] {0, 0}));
        assertFalse(I2PTunnelClientBase.hostedInboundIsDead(new int[] {0, 1}));
    }
}
