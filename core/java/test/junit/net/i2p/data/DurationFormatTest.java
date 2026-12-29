package net.i2p.data;

import static org.junit.Assert.assertEquals;

import org.junit.Test;

/**
 * <p>The unit {@link DataHelper#formatDuration(long)} picks for a duration, and the
 * decimals it keeps.
 *
 * <p>The formatter printed every duration under five seconds in milliseconds, so a live
 * router's store-validation rows read "Published: 1613ms ago" and a send's row could read
 * "4900ms". A reader comparing that against a timeout of seconds does the arithmetic in
 * their head; the unit that matches the comparison is seconds to one decimal.
 *
 * @since 0.9.72+
 */
public class DurationFormatTest {

    /** <p>Holds no state; the formatter is a static taking the duration. */
    public DurationFormatTest() {
    }

    /** <p>Below a second, milliseconds are the unit the reader needs.</p> */
    @Test
    public void underASecondUsesMilliseconds() {
        assertEquals("0ms", DataHelper.formatDuration(0));
        assertEquals("500ms", DataHelper.formatDuration(500));
        assertEquals("999ms", DataHelper.formatDuration(999));
    }

    /**
     * <p>A second or more is seconds, to one decimal at most. The measured live value -
     * 1,613 ms since a RouterInfo was published - used to print as "1613ms".
     */
    @Test
    public void aSecondOrMoreUsesSecondsToOneDecimal() {
        assertEquals("1s", DataHelper.formatDuration(1000));
        assertEquals("1.6s", DataHelper.formatDuration(1613));
        assertEquals("4.9s", DataHelper.formatDuration(4900));
    }

    /** <p>A whole number of seconds prints without a decimal point.</p> */
    @Test
    public void wholeSecondsCarryNoDecimal() {
        assertEquals("2s", DataHelper.formatDuration(2000));
        assertEquals("30s", DataHelper.formatDuration(30_000));
        assertEquals("60s", DataHelper.formatDuration(60_000));
    }

    /**
     * <p>The band edges round rather than truncate, so a value just under a boundary does
     * not read as the boundary below it - "4999ms" used to be the largest figure the old
     * millisecond band would print.
     */
    @Test
    public void bandEdgesRoundUp() {
        assertEquals("5s", DataHelper.formatDuration(4999));
        assertEquals("180s", DataHelper.formatDuration(179_999));
    }

    /**
     * <p>The seconds band runs to three minutes, the minute band to two hours, as it
     * always has - only the millisecond band's reach changed.
     */
    @Test
    public void coarseUnitsAreUnchanged() {
        assertEquals("5m", DataHelper.formatDuration(5 * 60_000L));
        assertEquals("60m", DataHelper.formatDuration(60 * 60_000L));
        assertEquals("2h", DataHelper.formatDuration(2 * 60 * 60_000L));
        assertEquals("3d", DataHelper.formatDuration(3L * 24 * 60 * 60_000L));
    }

    /**
     * <p>A negative duration still renders - callers subtract two clocks and do not always
     * know which is ahead - and the tenth rounding does not put the decimal point inside
     * the digits.
     */
    @Test
    public void aNegativeDurationStillRenders() {
        assertEquals("-500ms", DataHelper.formatDuration(-500));
        assertEquals("-1.6s", DataHelper.formatDuration(-1613));
        assertEquals("-30m", DataHelper.formatDuration(-30 * 60_000L));
    }
}
