package net.i2p.router.networkdb.kademlia;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import org.junit.Test;

/**
 * <p>The rows written when a floodfill verification or the store check behind it times out.
 *
 * <p>Both wrote their second value onto a continuation line whatever the head held, so the row
 * a live router logged on 2026-12-30 - {@code Floodfill Verify of 'skank.i2p' [qiii4iqr] timed
 * out -> Trying another floodfill} and {@code Ignored: [CCWPn4]} - spent two lines on 100
 * columns of text. The packer decides the break now, and the store row names the same value
 * {@code Ignored:} instead of {@code Router:}, which sat beside a head already carrying a
 * bracketed tag for a different object.
 *
 * @since 0.9.72+
 */
public class FloodfillVerifyTimeoutRowTest {

    /**
     * <p>Runs the row cases; every value under test is passed in, so the instance holds no
     * state.
     */
    public FloodfillVerifyTimeoutRowTest() {
    }

    /** <p>The longest a rendered log line may run, as the house rules set it. */
    private static final int MAX_LINE = 100;

    /** <p>The entry and the unanswered peer exactly as the live router wrote them. */
    private static final String WHAT = "'skank.i2p' [qiii4iqr]";

    private static final String PEER = "CCWPn4";

    /**
     * <p>The measured row fits the column, so it is one line. The old row broke after the head
     * regardless, and the reader paid a line for a segment that had nowhere else to go.
     */
    @Test
    public void theMeasuredRowFitsOneLine() {
        String row = FloodfillVerifyStoreJob.verifyTimeoutRow(WHAT, PEER);
        assertEquals("one line: " + row, 1, row.split("\n").length);
        assertEquals("Floodfill Verify of " + WHAT + " timed out -> Trying another floodfill" +
                     " * Ignored: [" + PEER + "]", row);
        assertTrue("line runs " + row.length() + " chars: " + row, row.length() <= MAX_LINE);
    }

    /**
     * <p>A long tunnel name pushes the segment over the column, and there the break is right -
     * packing is not the same as never wrapping. The bracketed hash is indivisible, so it moves
     * whole onto the continuation line.
     */
    @Test
    public void aLongNameWrapsWithoutSplittingTheHash() {
        String row = FloodfillVerifyStoreJob.verifyTimeoutRow(
                     "'I2PTunnel HTTP Client' [qiii4iqr]", PEER);
        String[] lines = row.split("\n");
        assertEquals("two lines: " + row, 2, lines.length);
        for (String line : lines) {
            assertTrue("line runs " + line.length() + " chars: " + line, line.length() <= MAX_LINE);
        }
        assertTrue("the hash is whole on its line: " + lines[1],
                   lines[1].contains("Ignored: [" + PEER + "]"));
    }

    /**
     * <p>The store-check row names the peer the next attempt will skip, the same word the
     * verify row uses. It used to label the same value {@code Router:} under a head whose only
     * bracketed tag is the lease set being verified, so the row carried two bracketed-looking
     * values with different meanings and no way to tell them apart.
     */
    @Test
    public void theStoreRowNamesThePeerAsIgnoredNotRouter() {
        String row = FloodfillVerifyStoreJob.storeCheckTimeoutRow("qiii4iqr", "[" + PEER + "]");
        assertTrue("the peer is named as the one skipped: " + row, row.contains("* Ignored: [" + PEER + "]"));
        assertFalse("no second Router label: " + row, row.contains("Router:"));
        assertTrue("the blame is stated: " + row, row.contains("-> Proceeding to the flood check without blaming"));
    }

    /**
     * <p>A store check can time out before any peer is picked. The old row printed the sentinel
     * {@code None selected yet} under the {@code Router:} label; the words stay, because a
     * reader needs to know the timeout happened with nobody to blame.
     */
    @Test
    public void noPeerSelectedSaysSoInWords() {
        String row = FloodfillVerifyStoreJob.storeCheckTimeoutRow("qiii4iqr", "No peer selected yet");
        assertTrue("the empty case is named: " + row, row.contains("* Ignored: No peer selected yet"));
        assertFalse("no bare brackets: " + row, row.contains("[]"));
    }

    /**
     * <p>Both rows keep the house spine - the event, then the arrow, then what the router did -
     * with the measurements after it.
     */
    @Test
    public void theFindingPrecedesTheArrowAndTheValuesFollow() {
        String row = FloodfillVerifyStoreJob.verifyTimeoutRow(WHAT, PEER);
        int arrow = row.indexOf("->");
        assertTrue("the entry is named before the arrow: " + row, row.indexOf(WHAT) < arrow);
        assertTrue("the outcome follows the arrow: " + row, row.indexOf("Trying another floodfill") > arrow);
        assertTrue("the value follows the outcome: " + row, row.indexOf("Ignored:") > arrow);
    }
}
