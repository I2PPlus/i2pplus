package net.i2p.util;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertTrue;

import org.junit.Test;

/**
 * The rows EepGet prints when an attempt fails and when the whole transfer gives
 * up. Both report the file on disk, because that is what the next run resumes
 * from - the cumulative byte counter of one {@code fetch()} call repeats the same
 * figure for every attempt that died before its body began, which reads as a slow
 * transfer when nothing moved at all.
 */
public class EepGetFailureRowTest {

    /** A resumed file plus the bytes this attempt added, both named. */
    @Test
    public void testAnAttemptRowNamesTheAttemptAndTheFile() {
        assertEquals(" • This attempt: 18114 bytes * On disk: 89943355 bytes",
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
        assertTrue(row, row.contains("This attempt: 0 bytes"));
        assertTrue(row, row.contains("On disk: 89925241 bytes"));
    }

    /** Every byte figure carries its unit, and no row ends in whitespace. */
    @Test
    public void testTheRowsCarryUnitsAndNoTrailingSpace() {
        for (String row : new String[] {EepGet.attemptFailureRow(1, 2),
                                        EepGet.transferFailureRow(2, 3),
                                        EepGet.transferFailureRow(2, -1)}) {
            assertTrue(row, row.endsWith("bytes"));
            assertTrue(row, row.contains(" bytes"));
        }
    }

    /** A known total is reported as what is still missing from the file. */
    @Test
    public void testATransferRowReportsWhatIsMissing() {
        assertEquals(" • On disk: 89925241 bytes * Missing: 104110471 bytes",
                     EepGet.transferFailureRow(89925241, 104110471));
    }

    /**
     * A transfer that never got a response with a length has no total to subtract
     * from, so the missing figure is left off rather than guessed at.
     */
    @Test
    public void testAnUnknownTotalIsLeftOffNotGuessed() {
        assertEquals(" • On disk: 0 bytes", EepGet.transferFailureRow(0, -1));
    }

    /** A file that never started is still reported, as zero bytes. */
    @Test
    public void testAnEmptyFileIsReportedAsEmpty() {
        assertEquals(" • This attempt: 0 bytes * On disk: 0 bytes",
                     EepGet.attemptFailureRow(0, 0));
        assertEquals(" • On disk: 0 bytes * Missing: 100 bytes",
                     EepGet.transferFailureRow(0, 100));
    }
}
