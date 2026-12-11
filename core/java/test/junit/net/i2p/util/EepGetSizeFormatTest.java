package net.i2p.util;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;

import org.junit.Test;

/**
 * <p>The byte ladder EepGet prints every size figure in: the largest unit that
 * shows at least one of itself, the unit written tight against the number with
 * no space, and one decimal at KB and MB, two at GB, three at TB.
 *
 * <p>A raw count is unreadable in a failure row - a run of attempts on a 185 MB
 * fetch printed "This attempt: 50201746 bytes * On disk: 50201746 bytes", and
 * the figure that mattered, that the attempt moved 47.9 MB of a 185 MB file, had
 * to be counted out by hand.
 *
 * @since 0.9.72+
 */
public class EepGetSizeFormatTest {

    /** <p>A bare byte count carries no scale and no decimals. */
    @Test
    public void testBytesBelowOneKAreCounted() {
        assertEquals("0B", EepGet.formatSize(0));
        assertEquals("1B", EepGet.formatSize(1));
        assertEquals("512B", EepGet.formatSize(512));
        assertEquals("1023B", EepGet.formatSize(1023));
    }

    /** <p>KB and MB are printed to one decimal. */
    @Test
    public void testKilobytesAndMegabytesUseOneDecimal() {
        assertEquals("1.0KB", EepGet.formatSize(1024));
        assertEquals("50.0KB", EepGet.formatSize(50 * 1024));
        assertEquals("17.7KB", EepGet.formatSize(18114));
        assertEquals("1.0MB", EepGet.formatSize(1024 * 1024));
        assertEquals("47.9MB", EepGet.formatSize(50_201_746));
        assertEquals("185.0MB", EepGet.formatSize(185L * 1024 * 1024));
    }

    /** <p>GB is printed to two decimals, TB to three. */
    @Test
    public void testLargerUnitsGainADecimalEach() {
        assertEquals("1.00GB", EepGet.formatSize(1024L * 1024 * 1024));
        assertEquals("5.00GB", EepGet.formatSize(5L * 1024 * 1024 * 1024));
        assertEquals("1.000TB", EepGet.formatSize(1024L * 1024 * 1024 * 1024));
        assertEquals("1.364TB", EepGet.formatSize(1_500_000_000_000L));
    }

    /** <p>The unit letter is never separated from the number by a space. */
    @Test
    public void testNoSpaceBeforeTheUnit() {
        long[] sizes = {0, 512, 18114, 50_201_746, 5L * 1024 * 1024 * 1024,
                        1_500_000_000_000L};
        for (long size : sizes) {
            String s = EepGet.formatSize(size);
            assertFalse("space in " + s, s.contains(" "));
        }
    }

    /**
     * <p>Rounding at a unit's own precision can reach 1,024 of that unit, and
     * 1024.0KB is not a figure anyone reads: it is carried up a step instead.
     */
    @Test
    public void testRoundingUpCarriesToTheNextUnit() {
        // 1,048,575 is 1,023.999 KB, which would print as 1024.0KB
        assertEquals("1.0MB", EepGet.formatSize(1_048_575));
        // 1,073,741,823 is 1,023.9999 MB, which would print as 1024.0MB
        assertEquals("1.00GB", EepGet.formatSize(1_073_741_823));
    }

    /** <p>A figure the server never stated is marked, not guessed at. */
    @Test
    public void testUnknownIsMarked() {
        assertEquals("----", EepGet.formatSize(-1));
    }
}
