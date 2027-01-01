package org.klomp.snark;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import java.util.Arrays;

import org.junit.Test;

/**
 * <p>Pins how {@link Storage} writes its two failure rows.
 *
 * <p>Both were joined by hand with a fixed continuation marker before the first value, so
 * the piece row spent a second line on text that fills one - 99 characters carry the
 * finding, the piece number and the error's words - and the file row put the failure behind
 * a path that can run past the page. Both now hand their parts to
 * {@link net.i2p.util.Log#packRow}, and the error arrives as a bare segment from
 * {@link net.i2p.util.Log#errorSegment} rather than as a segment that carries its own
 * separator, which the packer would write twice.
 *
 * @since 0.9.72+
 */
public class StorageRowTest {

    /**
     * <p>Runs the cases. Both rows are statics of the storage taking plain values, so no
     * torrent, file handle or router context is needed.
     */
    public StorageRowTest() {
    }

    /**
     * <p>The out-of-memory row fits one line for any piece number a torrent reaches - the
     * finding, the piece and the error's words are 99 characters together, where the
     * hand-placed break spent two lines on them.
     */
    @Test
    public void thePieceBufferRowFitsOneLine() {
        String row = Storage.pieceBufferFailRow(42, "Error: Java heap space");
        assertEquals(row, 1, row.split("\n").length);
        assertEquals("[Snark] Piece buffer allocation failed -> Dropping the request" +
                     " * Piece: 42 * Error: Java heap space", row);
    }

    /**
     * <p>A longer error's words move down rather than pushing the row off the page, and the
     * piece number stays with the finding.
     */
    @Test
    public void aLongErrorMessageMovesDownNotOffThePage() {
        String row = Storage.pieceBufferFailRow(42, "Error: Requested 1073741824 bytes");
        String[] lines = row.split("\n");
        assertEquals(row, 2, lines.length);
        assertEquals("[Snark] Piece buffer allocation failed -> Dropping the request" +
                     " * Piece: 42", lines[0]);
        assertEquals("* Error: Requested 1073741824 bytes", lines[1]);
    }

    /**
     * <p>The sync row gives the path the line it needs and puts the failure beside it below
     * - the finding is what the first line carries, and a path that runs long costs the
     * reader a line, not the finding.
     */
    @Test
    public void theFileSyncRowGivesThePathItsOwnRoom() {
        String row = Storage.fileSyncFailRow("/home/user/Downloads/a-torrent-name.mkv",
                                             "Error: No space left on device");
        String[] lines = row.split("\n");
        assertEquals(row, 2, lines.length);
        assertEquals("[Snark] Syncing a torrent file failed -> " +
                     "Pieces may need re-check after a crash", lines[0]);
        assertEquals("* File: /home/user/Downloads/a-torrent-name.mkv" +
                     " * Error: No space left on device", lines[1]);
    }

    /**
     * <p>The error segment is written once. The old rows appended
     * {@code SnarkLogFormatter.error()}, which arrives already carrying its separator, and
     * a packer that adds one of its own writes it twice.
     */
    @Test
    public void theErrorSegmentIsNotDoubled() {
        String row = Storage.pieceBufferFailRow(7, "Error: Java heap space");
        assertFalse(row, row.contains(" *  * "));
        assertFalse(row, row.startsWith(" * "));
        assertEquals(row, 1, row.split("->", -1).length - 1);
    }

    /** <p>The widest an emitted log line may run, per the house logging rules. */
    private static final int PAGE = 100;

    /**
     * <p>Both rows keep every line inside the page, with a path that runs past it on its
     * own - an indivisible value is allowed its own line, never a break in the middle.
     */
    @Test
    public void everyLineKeepsThePageWhereAValueAllowsIt() {
        String row = Storage.pieceBufferFailRow(123456, "Error: Java heap space");
        for (String line : row.split("\n")) {
            assertTrue(line + " (" + line.length() + ')', line.length() <= PAGE);
            assertFalse("dangling arrow: " + line, line.endsWith("->"));
        }
        char[] path = new char[200];
        Arrays.fill(path, 'x');
        String sync = Storage.fileSyncFailRow(new String(path),
                                              "Error: No space left on device");
        String[] lines = sync.split("\n");
        assertEquals(sync, 3, lines.length);
        assertTrue(lines[1], lines[1].startsWith("* File: xxxx"));
        assertEquals("* Error: No space left on device", lines[2]);
    }
}
