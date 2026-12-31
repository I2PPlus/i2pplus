package org.klomp.snark;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import org.junit.Test;

/**
 * <p>The rows Snark writes when a peer sends a block that matches nothing it asked for.
 * <p>One event used to write two rows: {@link PeerState#getOutstandingRequest} reported the
 * mismatch and {@link PeerConnectionIn} reported "no request matched it" for the same block on the
 * way past it, three lines of the log page for one bad block, and neither row gave the size of
 * what arrived.
 *
 * @since 0.9.72+
 */
public class PeerStateUnrequestedBlockRowTest {

    /**
     * <p>A fixture group for the unmatched-block rows; it holds no state.
     *
     * @since 0.9.72+
     */
    public PeerStateUnrequestedBlockRowTest() {}

    /**
     * <p>The two cases are different findings - nothing was ever asked for that piece, against a
     * piece we asked for but a chunk that matches no request in flight - and the rows say which.
     */
    @Test
    public void theTwoRowsTellTheTwoCasesApart() {
        String unasked = PeerState.unaskedBlockRow("[abcdefgh]", 3, 16384, 16384);
        String unmatched = PeerState.unmatchedBlockRow("[abcdefgh]", 3, 16384, 16384);
        assertTrue(unasked, unasked.contains("-> No request was sent for this piece"));
        assertTrue(unmatched, unmatched.contains("-> It matches no request we sent"));
        assertFalse(unasked, unasked.equals(unmatched));
    }

    /**
     * <p>The block is named by piece, offset and size, in the same segments a request line uses,
     * and the size is there - the old pair of rows both left it out.
     */
    @Test
    public void theBlockIsNamedWithItsSize() {
        String row = PeerState.unaskedBlockRow("[abcdefgh]", 3, 16384, 16384);
        String[] lines = row.split("\n");
        assertEquals(row, 2, lines.length);
        assertEquals(row, "* Piece: 3 * Offset: 16384 bytes * Size: 16384 bytes", lines[1]);
    }

    /**
     * <p>One arrow, aimed at the finding, and the peer named once on the head line. The old rows
     * pointed the arrow at the peer - {@code -> Peer: [abcdefgh] * Piece: 3} - which reports
     * nothing about what happened.
     */
    @Test
    public void theArrowPointsAtTheFindingNotAtThePeer() {
        String row = PeerState.unmatchedBlockRow("[abcdefgh]", 3, 16384, 16384);
        assertEquals(row, 1, row.split("->").length - 1);
        assertEquals(row, 1, row.split("\\[abcdefgh\\]").length - 1);
        assertFalse(row, row.contains("Peer: ["));
    }

    /**
     * <p>Two lines per event, and both fit the log page at the largest values a torrent reaches -
     * a large piece index, an offset near the end of a 32 MiB piece, and a full-size block.
     */
    @Test
    public void eachRowSpendsTwoLinesAndFitsThePage() {
        String[] rows = {PeerState.unaskedBlockRow("[abcdefgh]", 9999, 33554432, 16384),
                         PeerState.unmatchedBlockRow("[abcdefgh]", 9999, 33554432, 16384)};
        for (String row : rows) {
            String[] lines = row.split("\n");
            assertEquals(row, 2, lines.length);
            for (String line : lines) {
                assertTrue(line + " is " + line.length() + " chars", line.length() <= 100);
            }
        }
    }
}
