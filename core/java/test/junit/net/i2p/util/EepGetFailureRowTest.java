package net.i2p.util;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import java.util.regex.Pattern;

import org.junit.Test;

/**
 * The rows EepGet prints when an attempt fails and when the whole transfer gives
 * up. Both report the file on disk, because that is what the next run resumes
 * from - the cumulative byte counter of one {@code fetch()} call repeats the same
 * figure for every attempt that died before its body began, which reads as a slow
 * transfer when nothing moved at all.
 */
public class EepGetFailureRowTest {

    /** A byte figure with its unit written tight against the number. */
    private static final Pattern SIZED_FIGURE = Pattern.compile("\\d+(\\.\\d+)?(B|KB|MB|GB|TB)");

    /** A resumed file plus the bytes this attempt added, both named. */
    @Test
    public void testAnAttemptRowNamesTheAttemptAndTheFile() {
        assertEquals(" • This attempt: 17.7KB * On disk: 85.8MB",
                     EepGet.attemptFailureRow(18114, 89943355));
    }

    /**
     * The measured case: attempts 4 through 8 each printed "Transferred 18114
     * bytes", the cumulative total, while each of them wrote nothing. The attempt
     * figure is 0 and the file is where it was.
     */
    @Test
    public void testAnAttemptThatWroteNothingSaysSo() {
        String row = EepGet.attemptFailureRow(0, 89925241);
        assertTrue(row, row.contains("This attempt: 0B"));
        assertTrue(row, row.contains("On disk: 85.8MB"));
    }

    /**
     * Every byte figure carries its unit, in the scaled form rather than a raw
     * count, and no row ends in whitespace.
     */
    @Test
    public void testTheRowsCarryUnitsAndNoTrailingSpace() {
        for (String row : new String[] {EepGet.attemptFailureRow(1, 2),
                                        EepGet.transferFailureRow(2, 3),
                                        EepGet.transferFailureRow(2, -1)}) {
            assertFalse(row, row.endsWith(" "));
            assertTrue("no unit on a figure: " + row, SIZED_FIGURE.matcher(row).find());
        }
        assertTrue(EepGet.attemptFailureRow(1, 2),
                   EepGet.attemptFailureRow(1, 2).contains("1B"));
    }

    /** A known total is reported as what is still missing from the file. */
    @Test
    public void testATransferRowReportsWhatIsMissing() {
        assertEquals(" • On disk: 85.8MB * Missing: 99.3MB",
                     EepGet.transferFailureRow(89925241, 104110471));
    }

    /**
     * A transfer that never got a response with a length has no total to subtract
     * from, so the missing figure is left off rather than guessed at.
     */
    @Test
    public void testAnUnknownTotalIsLeftOffNotGuessed() {
        assertEquals(" • On disk: 0B", EepGet.transferFailureRow(0, -1));
    }

    /** A file that never started is still reported, as zero. */
    @Test
    public void testAnEmptyFileIsReportedAsEmpty() {
        assertEquals(" • This attempt: 0B * On disk: 0B",
                     EepGet.attemptFailureRow(0, 0));
        assertEquals(" • On disk: 0B * Missing: 100B",
                     EepGet.transferFailureRow(0, 100));
    }
}
