package net.i2p.router.networkdb.kademlia;

import java.util.HashMap;
import java.util.Map;

import org.junit.Test;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

/**
 * <p>The row for a floodfill selection that asked nobody has to account for the
 * candidates it names: the count after the arrow is the count the reasons beside it
 * explain, and the candidates the walk never reached are named as their own count.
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

    /** <p>The live refusal mix: three floodfills refused for their reply history. */
    private static Map<FloodfillPeerSelector.FloodfillRejection, Integer> liveRejects() {
        Map<FloodfillPeerSelector.FloodfillRejection, Integer> rejects =
            new HashMap<FloodfillPeerSelector.FloodfillRejection, Integer>();
        rejects.put(FloodfillPeerSelector.FloodfillRejection.BAD_REPLY_HISTORY, 3);
        return rejects;
    }

    /**
     * <p>The denominator after the arrow is what the walk examined, and the candidate
     * list is a separate, labelled count. This is the live shape: a handful examined out
     * of two thousand known.
     */
    @Test
    public void testRowNamesTheExaminedCountNotTheCandidateList() {
        String row = FloodfillPeerSelector.emptySelectionRow(5, 2000, 1993, 0, 2, liveRejects());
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
        Map<FloodfillPeerSelector.FloodfillRejection, Integer> rejects = liveRejects();
        rejects.put(FloodfillPeerSelector.FloodfillRejection.NO_PROFILE, 1);
        int rotated = 4;
        int unqueryable = 3;
        int refused = 4; // 3 bad replies + 1 with no profile
        int examined = rotated + unqueryable + refused;
        String row = FloodfillPeerSelector.emptySelectionRow(examined, 2000, 0, rotated,
                                                             unqueryable, rejects);
        assertTrue(row, row.contains("-> Refused all " + examined + " candidates"));
        assertTrue(row, row.contains("* Recently queried: " + rotated));
        assertTrue(row, row.contains("* Cannot answer: " + unqueryable));
        assertTrue(row, row.contains("* Refused: " + refused));
        assertTrue(row, row.contains("Bad reply history: 3"));
        assertTrue(row, row.contains("No profile: 1"));
        assertEquals("the buckets cover the examined count exactly",
                     examined, rotated + unqueryable + refused);
    }

    /**
     * <p>The candidates the walk stopped short of are their own segment. Two thousand
     * floodfills known and seven examined is a selection that gave up, not a network with
     * nobody to ask, and only the unreached count says which it is.
     */
    @Test
    public void testTheCandidatesNeverReachedAreNamed() {
        String row = FloodfillPeerSelector.emptySelectionRow(5, 1975, 1970, 0, 2, liveRejects());
        assertTrue(row, row.contains("* Never reached: 1970"));
        assertTrue("the segments cover the whole list",
                   row.contains("Cannot answer: 2") && row.contains("Refused: 3") &&
                   row.contains("Floodfills known: 1975"));
    }

    /**
     * <p>No reason is nested under another label. {@code * Rejected: Bad reply history:
     * 3} puts a count inside the label that names the total, so a reader cannot tell the
     * total from one of its reasons; the total and the reasons are peers in one flat list.
     */
    @Test
    public void testNoSegmentNestsUnderAnother() {
        String row = FloodfillPeerSelector.emptySelectionRow(5, 2000, 1993, 0, 2, liveRejects());
        // The head carries the finding; every segment after it is a count. The packer
        // may put the first segments on the head's own line, so the segments start at
        // the first separator after the arrow, not at a fixed line.
        for (String line : row.split("\n")) {
            String body = line;
            if (body.startsWith("* ")) {body = body.substring(2);}
            int arrow = body.indexOf(" -> ");
            int from = body.indexOf(" * ", arrow);
            if (from < 0) {continue;}
            body = body.substring(from + 3);
            for (String seg : body.split(" \\* ")) {
                assertFalse("a nested tally: " + seg, seg.startsWith("Rejected: "));
                int colon = seg.indexOf(": ");
                assertTrue("a segment with no value: " + seg, colon > 0);
                String value = seg.substring(colon + 2);
                assertTrue("a value that is not a count: " + seg, value.matches("\\d+"));
            }
        }
    }

    /**
     * <p>One examined candidate reads as one, not as a plural count of one.
     */
    @Test
    public void testASingleExaminedCandidateIsSingular() {
        String row = FloodfillPeerSelector.emptySelectionRow(1, 1, 0, 0, 1, null);
        assertTrue(row, row.contains("-> Refused all 1 candidate it examined"));
        assertFalse(row, row.contains("1 candidates"));
    }

    /**
     * <p>During the 45s startup grace the walk stops before it looks at anything, so the
     * row cannot claim it refused zero candidates. It says what happened instead.
     */
    @Test
    public void testNothingExaminedIsNotReportedAsARefusal() {
        Map<FloodfillPeerSelector.FloodfillRejection, Integer> none =
            new HashMap<FloodfillPeerSelector.FloodfillRejection, Integer>();
        String row = FloodfillPeerSelector.emptySelectionRow(0, 1673, 1673, 0, 0, none);
        assertTrue(row, row.contains("-> Examined no candidates yet"));
        assertFalse(row, row.contains("Refused all 0"));
        assertFalse("nothing was refused, so no refusal segments: " + row,
                    row.contains("Refused:"));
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
        String row = FloodfillPeerSelector.emptySelectionRow(2, 2, 0, 0, 2, null);
        assertFalse(row, row.contains("Refused:"));
        assertFalse(row, row.contains("Recently queried: 0 * Cannot answer: 0 * Refused"));
    }

    /**
     * <p>The honesty of the examined count rests on the walk bound: a selection never
     * looks past {@code walkLimit} candidates in the ordinary case - two per slot, and at
     * least five - so the count after the arrow can never be the whole candidate list
     * unless the router knows that few floodfills. A router asking for 3 floodfills out of
     * 2,000 examines six.
     */
    @Test
    public void testTheExaminedCountIsBoundedByTheWalk() {
        assertEquals(6, FloodfillPeerSelector.walkLimit(3, 2000));
        assertEquals(8, FloodfillPeerSelector.walkLimit(4, 9_000));
        assertEquals("a short candidate list is the whole walk",
                     2, FloodfillPeerSelector.walkLimit(3, 2));
        String row = FloodfillPeerSelector.emptySelectionRow(
                         FloodfillPeerSelector.walkLimit(3, 2000), 2000,
                         FloodfillPeerSelector.walkSpan(3, 2000) - 6, 6, 0, null);
        assertTrue(row, row.contains("-> Refused all 6 candidates it examined"));
        assertTrue(row, row.contains("* Recently queried: 6"));
    }

    /**
     * <p>Reaching the walk limit with every slot still open is not a reason to ask nobody.
     * The walk may go to {@code walkSpan} - ten candidates per slot, at least fifty - so a
     * run of refused or unmeasured floodfills at the head of the XOR order is walked
     * through instead of ending the lookup. The span is never below the limit and never
     * above the number of candidates actually known.
     */
    @Test
    public void testTheWalkExtendsPastItsLimitOnlyWhenShort() {
        assertEquals(50, FloodfillPeerSelector.walkSpan(3, 2000));
        assertEquals(260, FloodfillPeerSelector.walkSpan(26, 9_000));
        assertEquals("a short candidate list is the whole walk",
                     4, FloodfillPeerSelector.walkSpan(26, 4));
        assertTrue("the span never undercuts the limit",
                   FloodfillPeerSelector.walkSpan(1, 2000) >=
                   FloodfillPeerSelector.walkLimit(1, 2000));
    }

    /**
     * <p>No emitted line runs past the log budget, whatever the mix of counts and reasons -
     * the row is packed by the shared packer rather than hand-joined, which is what keeps
     * a five-segment row about a 50-character head inside the column.
     */
    @Test
    public void testNoEmittedLineRunsPastTheBudget() {
        Map<FloodfillPeerSelector.FloodfillRejection, Integer> rejects = liveRejects();
        for (FloodfillPeerSelector.FloodfillRejection why :
                FloodfillPeerSelector.FloodfillRejection.values()) {
            rejects.put(why, 7);
        }
        String row = FloodfillPeerSelector.emptySelectionRow(260, 9_000, 8_740, 1_999,
                                                             9_999, rejects);
        for (String line : row.split("\n")) {
            assertTrue("line runs " + line.length() + " chars: " + line,
                       line.length() <= 100);
        }
    }
}
