package net.i2p.util;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import java.util.regex.Pattern;

import org.junit.Test;

/**
 * <p>The tails EepGet appends to its failure rows - one line per failed attempt, one
 * when the whole transfer gives up. Both report the file on disk, because that is
 * what the next run resumes from: the cumulative byte counter of one {@code fetch()}
 * call repeats the same figure for every attempt that died before its body began,
 * which reads as a slow transfer when nothing moved at all.
 *
 * <p>A tail also drops a figure it would repeat. One measured run of six attempts
 * printed the same 27.4 MB three times over - in the cause message, in the attempt
 * figure and in the file figure - across three lines per attempt.
 */
public class EepGetFailureRowTest {

    /**
     * <p>JUnit fixture object; every test drives a static helper of {@link EepGet}, so
     * the instance carries no state.
     */
    public EepGetFailureRowTest() {
    }

    /** <p>A byte figure with its unit written tight against the number. */
    private static final Pattern SIZED_FIGURE = Pattern.compile("\\d+(\\.\\d+)?(B|KB|MB|GB|TB)");

    /** <p>The reason leads the tail, in parentheses, so the row reads as one sentence. */
    @Test
    public void testTheReasonLeadsTheAttemptTail() {
        assertEquals("(Disconnected)", EepGet.attemptFailureRow(0, 0, "Disconnected"));
    }

    /** <p>A resumed head and the bytes this attempt added are both named, apart. */
    @Test
    public void testAnAttemptTailNamesTheAttemptAndTheFile() {
        assertEquals("(Disconnected) * This attempt: 17.7KB * On disk: 85.8MB",
                     EepGet.attemptFailureRow(18114, 89943355, "Disconnected"));
    }

    /**
     * <p>The measured case: attempts 4 through 8 each printed "Transferred 18114
     * bytes", the cumulative total, while each of them wrote nothing. An attempt
     * that moved no bytes has no attempt figure to report, and the file position
     * is what is left to say.
     */
    @Test
    public void testAnAttemptThatWroteNothingSaysSo() {
        String reason = "Proxy could not reach the destination, status 504";
        String row = EepGet.attemptFailureRow(0, 89925241, reason);
        assertEquals("(" + reason + ") * On disk: 85.8MB", row);
        assertFalse("an attempt that wrote nothing reports an attempt figure: " + row,
                    row.contains("This attempt"));
    }

    /**
     * <p>A file that is only what this attempt wrote has no resumed head to account
     * for, so the file figure repeats the attempt figure and is left off.
     */
    @Test
    public void testAnAttemptThatWroteTheWholeFileSaysItOnce() {
        String row = EepGet.attemptFailureRow(28_731_392L, 28_731_392L, "Disconnected");
        assertEquals("(Disconnected) * This attempt: 27.4MB", row);
        assertFalse("the same figure twice on one row: " + row, row.contains("On disk"));
    }

    /**
     * <p>Every byte figure carries its unit, in the scaled form rather than a raw
     * count, and no tail ends in whitespace.
     */
    @Test
    public void testTheTailsCarryUnitsAndNoTrailingSpace() {
        for (String row : new String[] {EepGet.attemptFailureRow(1, 2, "Disconnected"),
                                        EepGet.transferFailureRow(2, 3),
                                        EepGet.transferFailureRow(2, -1)}) {
            assertFalse(row, row.endsWith(" "));
            assertTrue("no unit on a figure: " + row, SIZED_FIGURE.matcher(row).find());
        }
        assertTrue(EepGet.attemptFailureRow(1, 2, "Disconnected").contains("1B"));
    }

    /** <p>A known total is reported as what is still missing from the file. */
    @Test
    public void testATransferTailReportsWhatIsMissing() {
        assertEquals("On disk: 85.8MB * Missing: 99.3MB",
                     EepGet.transferFailureRow(89925241, 104110471));
    }

    /**
     * <p>A transfer that never got a response with a length has no total to subtract
     * from, so the missing figure is left off rather than guessed at.
     */
    @Test
    public void testAnUnknownTotalIsLeftOffNotGuessed() {
        assertEquals("On disk: 0B", EepGet.transferFailureRow(0, -1));
    }

    /** <p>A file that never started is still reported, as zero. */
    @Test
    public void testAnEmptyFileIsReportedAsEmpty() {
        assertEquals("(Disconnected)", EepGet.attemptFailureRow(0, 0, "Disconnected"));
        assertEquals("On disk: 0B * Missing: 100B", EepGet.transferFailureRow(0, 100));
    }
}
