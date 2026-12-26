package net.i2p.router.networkdb.kademlia;

import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import org.junit.Test;

/**
 * <p>Whether a floodfill selection has anything to report, the gate in front of
 * the "Floodfill sort results" row, {@link FloodfillPeerSelector#selectionHasFindings}.
 * <p>
 * A selection that examined nothing and refused nothing produced a row that was
 * only the label - one restart wrote 1,617 of those bare rows in five minutes,
 * and a reader skimming the log learns nothing from them. A row that carries a
 * number for any tier, for the peers held back by the query cooldown, for the
 * peers that cannot answer a lookup, or for a refusal reason, is kept.
 *
 * @since 0.9.72+
 */
public class FloodfillSelectionFindingsTest {

    /**
     * <p>Test case carrying the reporting cases. Every case passes numbers to a
     * static helper, so the instance holds no state and needs no router.
     */
    public FloodfillSelectionFindingsTest() {
    }

    /**
     * <p>No peers handed over, none held back, none refused - the bare label is
     * what the restart wrote thousands of, and it is not logged.
     */
    @Test
    public void testAnEmptySelectionIsNotLogged() {
        assertFalse(FloodfillPeerSelector.selectionHasFindings(0, 0, 0, 0, 0, ""));
    }

    /**
     * <p>Any tier with a peer in it is worth a row, including a BAD-only tier -
     * the unhealthy peers a search was still forced to ask is a finding.
     */
    @Test
    public void testAnyTierIsAFinding() {
        assertTrue(FloodfillPeerSelector.selectionHasFindings(1, 0, 0, 0, 0, ""));
        assertTrue(FloodfillPeerSelector.selectionHasFindings(0, 1, 0, 0, 0, ""));
        assertTrue(FloodfillPeerSelector.selectionHasFindings(0, 0, 1, 0, 0, ""));
    }

    /**
     * <p>Peers the query cooldown held back, peers that cannot answer a lookup,
     * and a non-empty rejection tally each explain why the tiers are short, so
     * each one earns the row on its own.
     */
    @Test
    public void testTheExplanationsAreFindingsToo() {
        assertTrue(FloodfillPeerSelector.selectionHasFindings(0, 0, 0, 1, 0, ""));
        assertTrue(FloodfillPeerSelector.selectionHasFindings(0, 0, 0, 0, 1, ""));
        assertTrue(FloodfillPeerSelector.selectionHasFindings(0, 0, 0, 0, 0, "Too young: 3"));
    }
}
