package net.i2p.router.tunnel.pool;

import static org.junit.Assert.*;

import org.junit.Test;

/**
 * <p>Pins how {@link TestJob} lays out a row that names a tunnel as its subject.
 *
 * <p>The tunnel is the long part of the row: a pool named after a torrent title
 * runs the subject past the log width, and the old row put the tunnel at the end
 * of the sentence instead, where it read as part of the prose. The measurement
 * moves to a continuation line only when the row will not fit with it.
 *
 * @since 0.9.72+
 */
public class TestJobRowTest {

    /** <p>A tunnel named the way a snark pool names one. */
    private static final String TUNNEL = "Inbound Client tunnel I2PSnark - Pool 1 [mhfpuahj]";

    /** <p>The longest nickname the identity producers allow, 32 characters. */
    private static final String LONG_TUNNEL = "Inbound Client tunnel " +
                                              "The-Complete-Humble-Bundle-Cyber" +
                                              " [mhfpuahj]";

    /**
     * <p>A row that fits is one line - the measurement does not earn a line of its
     * own.
     */
    @Test
    public void aRowThatFitsStaysOnOneLine() {
        String head = "Deferring test for " + TUNNEL + " -> Job queue lagging";
        String row = TestJob.testRow(head, "Lag: 1s");
        assertEquals(row, 1, row.split("\n").length);
        assertTrue(row, row.endsWith(" * Lag: 1s"));
        assertTrue(row + " (" + row.length() + ')', row.length() <= 100);
    }

    /**
     * <p>A row that does not fit puts the measurement on a continuation line. The
     * subject line keeps the tunnel's own name, so at the 32-character nickname
     * cap it reaches 105 characters on its own - the name is the indivisible
     * value, and the row has no shorter form that still says which tunnel was
     * deferred.
     */
    @Test
    public void anOverlongRowMovesTheMeasurementDown() {
        String head = "Deferring test for " + LONG_TUNNEL + " -> Job queue lagging";
        String row = TestJob.testRow(head, "Lag: 1s");
        String[] parts = row.split("\n");
        assertEquals(row, 2, parts.length);
        assertEquals("* Lag: 1s", parts[1]);
        assertTrue(parts[0] + " (" + parts[0].length() + ')', parts[0].length() <= 110);
    }

    /**
     * <p>Exactly one arrow per row, and it never dangles at the end of a line.
     */
    @Test
    public void oneArrowPerRow() {
        String head = "Deferring test for " + TUNNEL + " -> Job queue lagging";
        String longHead = "Deferring test for " + LONG_TUNNEL + " -> Job queue lagging";
        String shortRow = TestJob.testRow(head, "Lag: 1s");
        String longRow = TestJob.testRow(longHead, "Lag: 1s");
        for (String row : new String[] {shortRow, longRow}) {
            assertEquals(row, 1, row.split("->", -1).length - 1);
            for (String part : row.split("\n")) {
                assertFalse("dangling arrow: " + part, part.endsWith("->"));
            }
        }
    }
}
