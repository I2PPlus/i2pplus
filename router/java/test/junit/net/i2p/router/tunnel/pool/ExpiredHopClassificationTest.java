package net.i2p.router.tunnel.pool;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import org.junit.Test;

/**
 * <p>Classification of the hops of a build that expired unanswered.
 *
 * <p>Build timeouts are the largest unexplained loss on this router (1165 against 560
 * rejections over 55 minutes), and the existing per-hop dump was only reachable at DEBUG,
 * which this router does not run. The classification is what makes the compact one-line
 * report answer the question the timeout count cannot: whether the loss is concentrated at
 * the gateway, at the far end, or spread across hops.
 *
 * @since 0.9.71+
 */
public class ExpiredHopClassificationTest {

    // ---- classifyExpiredHop -------------------------------------------------

    @Test
    public void unassignedHop() {
        assertEquals(BuildExecutor.HOP_NEVER_ASSIGNED,
            BuildExecutor.classifyExpiredHop(false, false, false, true, false, false, false));
    }

    @Test
    public void selfAtGatewayIsExpected() {
        assertEquals(BuildExecutor.HOP_SELF_EXPECTED,
            BuildExecutor.classifyExpiredHop(true, true, true, true, true, true, true));
    }

    /** <p>Our own identity at a non-gateway index is a selection fault, not a peer failure. */
    @Test
    public void selfAwayFromGatewayIsUnexpected() {
        assertEquals(BuildExecutor.HOP_SELF_UNEXPECTED,
            BuildExecutor.classifyExpiredHop(true, true, false, true, false, false, false));
    }

    @Test
    public void unreachablePeer() {
        assertEquals(BuildExecutor.HOP_UNREACHABLE,
            BuildExecutor.classifyExpiredHop(true, false, false, true, true, false, false));
    }

    /** <p>The signature that matters: connection is up, build request ignored. */
    @Test
    public void establishedPeerIsSilent() {
        assertEquals(BuildExecutor.HOP_ESTABLISHED_SILENT,
            BuildExecutor.classifyExpiredHop(true, false, false, true, false, true, false));
    }

    @Test
    public void unfinishedHandshake() {
        assertEquals(BuildExecutor.HOP_HANDSHAKE_UNFINISHED,
            BuildExecutor.classifyExpiredHop(true, false, false, true, false, false, true));
    }

    @Test
    public void healthyPeer() {
        assertEquals(BuildExecutor.HOP_REACHABLE,
            BuildExecutor.classifyExpiredHop(true, false, false, true, false, false, false));
    }

    /**
     * <p>A hop the request was never sent to reports that, whatever its transport state
     * is. We hold no session to most middle hops by design, so reading an established
     * session to one as "silent" indicted a peer that never saw the build.
     */
    @Test
    public void hopNeverContactedIsNotAttributedToItsTransportState() {
        assertEquals(BuildExecutor.HOP_NOT_CONTACTED,
            BuildExecutor.classifyExpiredHop(true, false, false, false, false, true, false));
        assertEquals(BuildExecutor.HOP_NOT_CONTACTED,
            BuildExecutor.classifyExpiredHop(true, false, false, false, false, false, false));
        assertEquals(BuildExecutor.HOP_NOT_CONTACTED,
            BuildExecutor.classifyExpiredHop(true, false, false, false, false, false, true));
    }

    /**
     * <p>Unreachable outranks everything but our own placement: a peer we had already
     * written off indicts selection, whether or not it was the hop we asked.
     */
    @Test
    public void unreachableOutranksContactAndConnectionFlags() {
        assertEquals(BuildExecutor.HOP_UNREACHABLE,
            BuildExecutor.classifyExpiredHop(true, false, false, true, true, true, true));
        assertEquals(BuildExecutor.HOP_UNREACHABLE,
            BuildExecutor.classifyExpiredHop(true, false, false, false, true, true, true));
    }

    /** <p>An unassigned hop has no connection state, so it must not be read as any of them. */
    @Test
    public void unassignedOutranksEverything() {
        assertEquals(BuildExecutor.HOP_NEVER_ASSIGNED,
            BuildExecutor.classifyExpiredHop(false, false, true, true, true, true, true));
    }

    /** <p>Established and connecting together should still read as established, not handshaking. */
    @Test
    public void establishedOutranksConnecting() {
        assertEquals(BuildExecutor.HOP_ESTABLISHED_SILENT,
            BuildExecutor.classifyExpiredHop(true, false, false, true, false, true, true));
    }

    // ---- isActionableHop ----------------------------------------------------

    @Test
    public void actionableClassifications() {
        assertTrue(BuildExecutor.isActionableHop(BuildExecutor.HOP_UNREACHABLE));
        assertTrue(BuildExecutor.isActionableHop(BuildExecutor.HOP_ESTABLISHED_SILENT));
        assertTrue(BuildExecutor.isActionableHop(BuildExecutor.HOP_HANDSHAKE_UNFINISHED));
        assertTrue(BuildExecutor.isActionableHop(BuildExecutor.HOP_NEVER_ASSIGNED));
        assertTrue(BuildExecutor.isActionableHop(BuildExecutor.HOP_SELF_UNEXPECTED));
    }

    /** <p>A benign hop explains nothing, so it must not be counted as a finding. */
    @Test
    public void benignClassificationsAreNotActionable() {
        assertFalse(BuildExecutor.isActionableHop(BuildExecutor.HOP_REACHABLE));
        assertFalse(BuildExecutor.isActionableHop(BuildExecutor.HOP_SELF_EXPECTED));
        assertFalse(BuildExecutor.isActionableHop(BuildExecutor.HOP_NOT_CONTACTED));
    }

    @Test
    public void unknownClassificationIsNotActionable() {
        assertFalse(BuildExecutor.isActionableHop(null));
        assertFalse(BuildExecutor.isActionableHop(""));
        assertFalse(BuildExecutor.isActionableHop("something else"));
    }

    /**
     * <p>Every classification must be either actionable or benign - never both, never neither.
     * A token that fell out of the first two tests' coverage would otherwise be silently
     * invisible in the report.
     */
    @Test
    public void everyClassificationIsExactlyOneKind() {
        String[] all = {
            BuildExecutor.HOP_NEVER_ASSIGNED,
            BuildExecutor.HOP_SELF_EXPECTED,
            BuildExecutor.HOP_SELF_UNEXPECTED,
            BuildExecutor.HOP_UNREACHABLE,
            BuildExecutor.HOP_ESTABLISHED_SILENT,
            BuildExecutor.HOP_HANDSHAKE_UNFINISHED,
            BuildExecutor.HOP_REACHABLE,
            BuildExecutor.HOP_NOT_CONTACTED,
        };
        for (String classification : all) {
            String verdict = classification + " actionable=" + BuildExecutor.isActionableHop(classification);
            if (BuildExecutor.HOP_REACHABLE.equals(classification)
                || BuildExecutor.HOP_SELF_EXPECTED.equals(classification)
                || BuildExecutor.HOP_NOT_CONTACTED.equals(classification)) {
                assertFalse(verdict, BuildExecutor.isActionableHop(classification));
            } else {
                assertTrue(verdict, BuildExecutor.isActionableHop(classification));
            }
        }
    }

    /**
     * <p>Across a whole tunnel, only the hops that can explain the expiry should be counted.
     * Here we sit at the gateway (Hop2, expected) but also appear at Hop1, which never
     * legitimately happens and is therefore the one actionable finding.
     */
    @Test
    public void onlyUnexpectedSelfPlacementCountsAcrossTheTunnel() {
        int gatewayHop = 2;
        boolean[] self = {false, true, true};
        int actionable = 0;
        for (int hop = 0; hop < 3; hop++) {
            String c = BuildExecutor.classifyExpiredHop(true, self[hop], hop == gatewayHop,
                hop == 1, false, false, false);
            if (BuildExecutor.isActionableHop(c)) { actionable++; }
        }
        assertEquals("only the unexpected self placement counts", 1, actionable);
    }

    /** <p>The same tunnel without the anomaly has nothing actionable to report. */
    @Test
    public void aHealthyShapeHasNoActionableHops() {
        int gatewayHop = 2;
        boolean[] self = {false, false, true};
        int actionable = 0;
        for (int hop = 0; hop < 3; hop++) {
            String c = BuildExecutor.classifyExpiredHop(true, self[hop], hop == gatewayHop,
                hop == 1, false, false, false);
            if (BuildExecutor.isActionableHop(c)) { actionable++; }
        }
        assertEquals("nothing to explain", 0, actionable);
    }
}
