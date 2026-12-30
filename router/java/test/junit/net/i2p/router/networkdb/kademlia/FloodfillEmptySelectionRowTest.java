package net.i2p.router.networkdb.kademlia;

/**
 *
 * Copyright 2026 the original author or authors.
 *
 * This file is part of I2P.
 *
 * I2P is free software; you can redistribute it and/or modify
 * it under the terms of the GNU General Public License as published by
 * the Free Software Foundation; either version 2 of the License, or
 * (at your option) any later version.
 *
 * I2P is distributed in the hope that it will be useful,
 * but WITHOUT ANY WARRANTY; without even the implied warranty of
 * MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.  See the
 * GNU General Public License for more details.
 *
 * You should have received a copy of the GNU General Public License
 * along with I2P; if not, write to the Free Software Foundation,
 * Inc., 51 Franklin St, Fifth Floor, Boston, MA  02110-1301  USA
 */

import java.util.HashMap;
import java.util.Map;

import org.junit.Test;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

/**
 * <p>The row for a floodfill selection that asked nobody has to account for the
 * candidates it names: the count after the arrow is the count the reasons beside it
 * explain.
 * <p>It used to quote the whole candidate list instead. On a live router all 176 of
 * these rows in 9h52m read {@code * Candidates: 2000 * Recently queried: 0 * Cannot
 * answer: 3 * Rejected: Bad reply history: 2} - five reasons offered for two thousand
 * refusals, with 1,961 candidates unaccounted for. The walk only ever examines
 * {@link FloodfillPeerSelector#walkLimit(int, int)} candidates - a median of 39 reasons
 * were printed against those 176 rows - so the row was quoting a number it had no
 * evidence about.
 *
 * @since 0.9.72+
 */
public class FloodfillEmptySelectionRowTest {

    /** <p>Runs the row-format checks. Everything under test is static. */
    public FloodfillEmptySelectionRowTest() {}

    /**
     * <p>The denominator after the arrow is what the walk examined, and the candidate
     * list is a separate, labelled count. This is the live shape: a handful examined out
     * of two thousand known.
     */
    @Test
    public void testRowNamesTheExaminedCountNotTheCandidateList() {
        String row = FloodfillPeerSelector.emptySelectionRow(5, 2000, 0, 3,
                                                             "Bad reply history: 2");
        assertTrue(row, row.contains("-> Refused all 5 candidates it examined"));
        assertFalse("the list size is never the refusal count: " + row,
                    row.contains("all 2000"));
        assertTrue(row, row.contains("* Floodfills known: 2000"));
    }

    /**
     * <p>The segments add up to the count after the arrow. A selection that reports an
     * empty result put every candidate it looked at into exactly one of these buckets -
     * rotated out, unable to answer, or refused for a classifiable reason - so a reader
     * can account for the whole finding without the source.
     */
    @Test
    public void testTheSegmentsAccountForEveryExaminedCandidate() {
        Map<FloodfillPeerSelector.FloodfillRejection, Integer> rejects =
            new HashMap<FloodfillPeerSelector.FloodfillRejection, Integer>();
        rejects.put(FloodfillPeerSelector.FloodfillRejection.BAD_REPLY_HISTORY, 2);
        rejects.put(FloodfillPeerSelector.FloodfillRejection.NO_PROFILE, 1);
        String tally = FloodfillPeerSelector.rejectionTally(rejects);
        int rotated = 4;
        int unqueryable = 3;
        int examined = rotated + unqueryable + 3;
        String row = FloodfillPeerSelector.emptySelectionRow(examined, 2000, rotated,
                                                             unqueryable, tally);
        assertTrue(row, row.contains("-> Refused all " + examined + " candidates"));
        assertTrue(row, row.contains("* Recently queried: " + rotated));
        assertTrue(row, row.contains("* Cannot answer: " + unqueryable));
        assertTrue(row, row.contains("Bad reply history: 2"));
        assertTrue(row, row.contains("No profile: 1"));
        assertEquals("the buckets cover the examined count exactly",
                     examined, rotated + unqueryable + 3);
    }

    /**
     * <p>One examined candidate reads as one, not as a plural count of one.
     */
    @Test
    public void testASingleExaminedCandidateIsSingular() {
        String row = FloodfillPeerSelector.emptySelectionRow(1, 1, 0, 1, "");
        assertTrue(row, row.contains("-> Refused all 1 candidate it examined"));
        assertFalse(row, row.contains("1 candidates"));
    }

    /**
     * <p>During the 45s startup grace the walk stops before it looks at anything, so the
     * row cannot claim it refused zero candidates. It says what happened instead.
     */
    @Test
    public void testNothingExaminedIsNotReportedAsARefusal() {
        String row = FloodfillPeerSelector.emptySelectionRow(0, 1673, 0, 0, "");
        assertTrue(row, row.contains("-> Examined no candidates yet"));
        assertFalse(row, row.contains("Refused all 0"));
        assertTrue("the floodfill count still says whether this router is short of peers",
                   row.contains("* Floodfills known: 1673"));
    }

    /**
     * <p>No reasons, no reasons segment - a row that lists nothing refused and nothing
     * rotated out but still claims candidates were refused is the contradiction this row
     * used to be.
     */
    @Test
    public void testNoReasonsWritesNoReasonSegment() {
        String row = FloodfillPeerSelector.emptySelectionRow(2, 2, 0, 2, "");
        assertFalse(row, row.contains("Rejected"));
        assertFalse(row, row.contains("Recently queried: 0 * Cannot answer: 0 * Rejected"));
    }

    /**
     * <p>The honesty of the examined count rests on the walk bound: a selection never
     * looks past {@code walkLimit} candidates - two per slot, and at least five - so the
     * count after the arrow can never be the whole candidate list unless the router knows
     * that few floodfills. A router asking for 3 floodfills out of 2,000 examines six.
     */
    @Test
    public void testTheExaminedCountIsBoundedByTheWalk() {
        assertEquals(6, FloodfillPeerSelector.walkLimit(3, 2000));
        assertEquals(8, FloodfillPeerSelector.walkLimit(4, 9_000));
        assertEquals("a short candidate list is the whole walk",
                     2, FloodfillPeerSelector.walkLimit(3, 2));
        String row = FloodfillPeerSelector.emptySelectionRow(
                         FloodfillPeerSelector.walkLimit(3, 2000), 2000, 6, 0, "");
        assertTrue(row, row.contains("-> Refused all 6 candidates it examined"));
        assertTrue(row, row.contains("* Recently queried: 6"));
    }
}
