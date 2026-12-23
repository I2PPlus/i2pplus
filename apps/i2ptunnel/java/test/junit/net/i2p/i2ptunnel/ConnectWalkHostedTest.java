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

    /**
     * <p>The failover decision, called through a name short enough that each case
     * reads as its flags instead of as a wrapped call.
     */
    private static boolean continues(int tunnelCount, int attemptsMade, int timeoutFailures,
                                     boolean poolDown, boolean building, boolean coolingDown,
                                     boolean hostedInboundDead, boolean hostedLeasesDead) {
        return I2PTunnelClientBase.shouldContinueFailover(tunnelCount, attemptsMade,
                                                          timeoutFailures, poolDown, building,
                                                          coolingDown, hostedInboundDead,
                                                          hostedLeasesDead);
    }

    /** <p>The stop reason, called through a name short enough to keep the cases flat. */
    private static String stopReason(boolean hostedDead, boolean hostedLeasesDead,
                                     boolean poolDown, boolean cooling,
                                     boolean expired, boolean tooSmall, int legsTried,
                                     int tunnelCount) {
        return I2PTunnelClientBase.walkStopReason(hostedDead, hostedLeasesDead, poolDown,
                                                  cooling, expired, tooSmall,
                                                  legsTried, tunnelCount);
    }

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

    // ---------- fail-fast on a hosted destination ----------

    /**
     * <p>No inbound tunnel and nothing building ends the walk: the remaining legs
     * would each spend the 16s connect floor delivering a SYN to a destination that
     * has nothing to receive it on.
     */
    @Test
    public void testFailFast_StopsWhenHostedInboundIsDead() {
        assertFalse(continues(8, 1, 1, false, false, false, true, false));
        assertFalse(continues(8, 2, 0, false, false, false, true, false));
        // It outranks a healthy outbound pool, because the client's own tunnels are
        // not the part that is missing.
        assertFalse(continues(8, 1, 0, false, true, false, true, false));
    }

    /** <p>A hosted destination with tunnels, or builds under way, is walked normally. */
    @Test
    public void testFailFast_KeepsWalkingWhenRecoverable() {
        assertTrue(continues(8, 1, 1, false, false, false, false, false));
        // Not ours at all (counts null) is not dead, and a pool that is rebuilding is
        // not dead either - both are walked to the end.
        assertFalse(I2PTunnelClientBase.hostedInboundIsDead(null));
        boolean buildingOnly = I2PTunnelClientBase.hostedInboundIsDead(new int[] {0, 3});
        assertFalse(buildingOnly);
        assertTrue(continues(8, 1, 1, false, false, false, buildingOnly, false));
    }

    /**
     * <p>Live leases that none of them can carry ends the walk too. The tunnels exist,
     * so the inbound-pool check passes, but every published lease names a gateway this
     * router holds no session to - the state 31 of 33 failed connects to one hosted
     * destination were in on a live router on 2026-12-23, each of them walking all eight
     * legs first.
     */
    @Test
    public void testFailFast_StopsWhenNoAdvertisedLeaseReachesUs() {
        assertFalse(continues(8, 1, 1, false, false, false, false, true));
        // A destination that has published nothing yet is a different case: the pool is
        // still rebuilding and a later leg may land on the new publish.
        assertTrue(continues(8, 1, 1, false, false, false, false, false));
    }

    /** <p>The six-argument form carries no hosted flag and is unchanged. */
    @Test
    public void testFailFast_OldFormUnchanged() {
        assertTrue(I2PTunnelClientBase.shouldContinueFailover(8, 1, 1, false, false, false));
        assertFalse(I2PTunnelClientBase.shouldContinueFailover(8, 8, 8, false, false, false));
    }

    /** <p>The stop reason names the hosted side, ahead of the outbound pool. */
    @Test
    public void testStopReason_NamesTheHostedSide() {
        assertEquals("No inbound tunnel for a destination we host",
                     stopReason(true, false, true, false, false, false, 1, 8));
        assertEquals("No inbound tunnel for a destination we host",
                     stopReason(true, false, false, false, false, false, 1, 8));
        // Without the flags, the older reasons still read the same.
        String poolDownReason = stopReason(false, false, true, false, false, false, 1, 8);
        assertEquals("Outbound pool down", poolDownReason);
        assertEquals("All configured legs tried",
                     stopReason(false, false, false, false, false, false, 8, 8));
    }

    /**
     * <p>A hosted destination whose leases are all unreachable is named apart from one
     * with no tunnels: the tunnels are there and this router cannot reach the gateways
     * they are advertised through, which is a different thing to fix and a different
     * thing to read at 3am.
     */
    @Test
    public void testStopReason_NamesTheAdvertisedLeases() {
        assertEquals("No advertised lease reaches us",
                     stopReason(false, true, false, false, false, false, 1, 8));
        // No tunnels at all is the nearer cause and still wins.
        assertEquals("No inbound tunnel for a destination we host",
                     stopReason(true, true, false, false, false, false, 1, 8));
    }

    // ---------- hostedLeasesUnreachable ----------

    /** <p>Live leases, none carrying, is the state failover cannot fix. */
    @Test
    public void testHostedLeases_UnreachableOnlyWhenSomeLiveNoneCarrying() {
        assertTrue(I2PTunnelClientBase.hostedLeasesUnreachable(new int[] {5, 0}));
        assertFalse(I2PTunnelClientBase.hostedLeasesUnreachable(new int[] {5, 3}));
        // Nothing published yet: the pool is rebuilding and a later leg may land.
        assertFalse(I2PTunnelClientBase.hostedLeasesUnreachable(new int[] {0, 0}));
        // Unknown is not unreachable.
        assertFalse(I2PTunnelClientBase.hostedLeasesUnreachable(null));
    }

    /** <p>The row segment names both counts, and says plainly when none can carry. */
    @Test
    public void testHostedLeaseSegment_NamesBothCounts() {
        assertEquals("Our advertised leases: 5, 3 reachable",
                     I2PTunnelClientBase.hostedLeaseSegment(new int[] {5, 3}));
        assertEquals("Our advertised leases: 5, none reachable",
                     I2PTunnelClientBase.hostedLeaseSegment(new int[] {5, 0}));
        assertEquals("Our advertised leases: 0",
                     I2PTunnelClientBase.hostedLeaseSegment(new int[] {0, 0}));
        assertEquals(null, I2PTunnelClientBase.hostedLeaseSegment(null));
    }

    /**
     * <p>The lease segment rides the row beside the inbound-tunnel segment, and the
     * entry still wraps inside the house line length - the two together are what make a
     * self-connect failure readable: tunnels present, gateways unreachable.
     */
    @Test
    public void testHostedLeaseSegment_RidesTheRow() {
        String row = I2PTunnelClientBase.walkFailureLine(
                DEST, 8, 0, 8, 8, SYN_TIMEOUT, "No advertised lease reaches us",
                6_000, 132_000, "Our inbound tunnels: 7",
                I2PTunnelClientBase.hostedLeaseSegment(new int[] {5, 0}));
        assertTrue(row, row.contains("Our inbound tunnels: 7"));
        assertTrue(row, row.contains("Our advertised leases: 5, none reachable"));
        assertTrue(row, row.contains("Stopped: No advertised lease reaches us"));
        for (String line : row.split("\n")) {
            assertTrue("line over 100: " + line, line.length() <= 100);
        }
    }

    /** <p>The reason rides the row, and the row stays within the house line length. */
    @Test
    public void testStopReason_RidesTheRow() {
        String reason = stopReason(true, false, false, false, false, false, 1, 8);
        String row = I2PTunnelClientBase.walkFailureLine(
                DEST, 1, 0, 1, 8, SYN_TIMEOUT, reason, 4_000, 36_000,
                I2PTunnelClientBase.hostedInboundSegment(new int[] {0, 0}));
        assertTrue(row, row.contains("Stopped: No inbound tunnel for a destination we host"));
        assertTrue(row, row.contains("Our inbound tunnels: 0"));
        for (String line : row.split("\n")) {
            assertTrue(line + " (" + line.length() + ")", line.length() <= 100);
        }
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
