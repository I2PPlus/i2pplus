package net.i2p.router;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertTrue;

import org.junit.Test;

/**
 * <p>The row for runner threads with no registered runner behind them.
 * <p>A live router wrote this five times in the window sampled and every one of them took two
 * lines of the log page for 90 characters of text: the head carried the finding, then a
 * continuation carried the two counts under a {@code Registered:} label. All three numbers fit
 * beside the finding, and a row that fits is a row the log page shows whole.
 *
 * @since 0.9.72+
 */
public class JobQueueScalerOrphanRowTest {

    /**
     * <p>A fixture group for the orphan-runner row; it holds no state.
     *
     * @since 0.9.72+
     */
    public JobQueueScalerOrphanRowTest() {}

    /**
     * <p>The measured case - 29 threads over 22 registered runners - is one line, with the
     * orphan count riding the finding.
     */
    @Test
    public void theMeasuredRowIsOneLine() {
        String row = JobQueueScaler.orphanRunnerRow(22, 29);
        assertEquals("Runner threads exceed the registered runners -> Orphans: 7 * " +
                     "Runners: 22 * Threads: 29", row);
        assertEquals(row, 1, row.split("\n").length);
    }

    /**
     * <p>Every count says what it counts: the gap, the runners the registry holds, and the
     * threads alive, so the row can be read without the source beside it.
     */
    @Test
    public void everyCountIsNamed() {
        String row = JobQueueScaler.orphanRunnerRow(18, 19);
        assertTrue(row, row.contains("Orphans: 1"));
        assertTrue(row, row.contains("Runners: 18"));
        assertTrue(row, row.contains("Threads: 19"));
    }

    /**
     * <p>Whatever the counts, the row stays on one line and inside the log page. The widest
     * fixture is a four-digit pool, which is far past what this scaler runs.
     */
    @Test
    public void theRowStaysInsideThePage() {
        int[][] pairs = new int[][] {{0, 1}, {22, 29}, {9999, 10000}};
        for (int[] pair : pairs) {
            String row = JobQueueScaler.orphanRunnerRow(pair[0], pair[1]);
            assertTrue(row + " is " + row.length() + " chars", row.length() <= 100);
            assertEquals(row, 1, row.split("\n").length);
        }
    }
}
