package net.i2p.util;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertTrue;

import org.junit.Test;

/**
 * <p>What an eepget progress line reports when a fetch resumes.
 *
 * <p>Pins {@link EepGet#progressReceivedBytes(long, long)}: the byte figure and
 * the percentage have to carry the bytes already on disk, or a resumed fetch of
 * a 350 MB file already a twelfth down restarts the readout at 0K and 0.0% and
 * climbs as though nothing had transferred yet.
 *
 * @since 0.9.72+
 */
public class EepGetProgressDisplayTest {

    private static final long FILE = 364_222_106L;
    private static final long RESUMED = 12_404_418L;

    /**
     * <p>Builds nothing; the figure under test is static and this class holds no
     * state.
     */
    public EepGetProgressDisplayTest() {
    }

    /** <p>A resumed fetch reports the bytes on disk plus this attempt's writes. */
    @Test
    public void testResumeShowsTheResumePoint() {
        assertEquals(RESUMED + 40_960, EepGet.progressReceivedBytes(40_960, RESUMED));
    }

    /**
     * <p>At the very first progress mark of a resumed fetch the readout is already
     * at the resume point - 12.4 MB, not 40K.
     */
    @Test
    public void testFirstMarkOfResumeIsNotEmpty() {
        long shown = EepGet.progressReceivedBytes(40_960, RESUMED);
        assertTrue("the first mark must show the resumed bytes, not the attempt's",
                   shown > RESUMED);
    }

    /** <p>A fetch that started over reports only what it has written. */
    @Test
    public void testFreshFetchShowsOnlyItsOwnBytes() {
        assertEquals(40_960, EepGet.progressReceivedBytes(40_960, 0));
        assertEquals(0, EepGet.progressReceivedBytes(0, 0));
    }

    /**
     * <p>A server that refused the range discards the resume offset before the
     * first mark, so the readout correctly restarts at zero.
     */
    @Test
    public void testRefusedRangeRestartsTheReadout() {
        assertEquals(40_960, EepGet.progressReceivedBytes(40_960, 0));
    }

    /**
     * <p>The percentage at the first mark of a resumed fetch is the file's real
     * fraction, not the attempt's.
     */
    @Test
    public void testPercentageCarriesTheResumePoint() {
        double attemptOnly = 100d * 40_960 / FILE;
        double withResume = 100d * EepGet.progressReceivedBytes(40_960, RESUMED) / FILE;
        assertTrue("the resumed fetch must not read as if it started from zero",
                   withResume > attemptOnly * 100);
        assertEquals(3.41, withResume, 0.01);
    }

    /** <p>A negative resume offset never subtracts from the figure shown. */
    @Test
    public void testNegativeResumeOffsetIgnored() {
        assertEquals(40_960, EepGet.progressReceivedBytes(40_960, -1));
    }
}
