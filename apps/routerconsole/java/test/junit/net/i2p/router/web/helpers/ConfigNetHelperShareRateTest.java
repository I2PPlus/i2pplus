package net.i2p.router.web.helpers;

import static org.junit.Assert.*;

import java.util.Locale;

import org.junit.After;
import org.junit.Before;
import org.junit.Test;

/**
 * <p>Whether a whole-number share rate is recognised without reading its decimal
 * separator (§S-04).
 * The console formats numbers in the reader's own locale, so the share rate on
 * the config page is rendered with a comma by a German or Russian JVM. The code
 * dropped the redundant fraction by matching the text {@code ".00"} - a shape
 * only {@code Locale.US} produces - so on those consoles a share of exactly
 * 12.288 KB/s worth of megabits, or any whole number, was printed with its
 * fraction still attached. These cases pin that the decision is made on the
 * value, in whatever locale the console happens to run in.
 */
public class ConfigNetHelperShareRateTest {

    /** <p>The locale the JVM had before the test replaced it. */
    private Locale _saved;

    /** <p>Runs the cases; it holds no state of its own. */
    public ConfigNetHelperShareRateTest() {
    }

    /** <p>Remembers the machine's locale so each case may replace it. */
    @Before
    public void setUp() {
        _saved = Locale.getDefault();
    }

    /** <p>Puts the remembered locale back. */
    @After
    public void tearDown() {
        Locale.setDefault(_saved);
    }

    /**
     * <p>A whole-number rate is shown without a fraction, in a locale that writes
     * the separator as a comma - the case the string match missed.
     */
    @Test
    public void wholeRateHasNoFractionInACommaLocale() {
        Locale.setDefault(Locale.GERMANY);
        String s = ConfigNetHelper.formatShareRate(10f);
        assertEquals("10", s);
        assertTrue(s, s.indexOf(',') < 0);
        assertTrue(s, s.indexOf('.') < 0);
    }

    /**
     * <p>The same holds in the dot locale the old match happened to work in, so
     * the fix does not change what an English console shows.
     */
    @Test
    public void wholeRateHasNoFractionInADotLocale() {
        Locale.setDefault(Locale.US);
        assertEquals("10", ConfigNetHelper.formatShareRate(10f));
    }

    /**
     * <p>A rate with a fraction keeps two decimals, written the way the reader's
     * locale writes them.
     */
    @Test
    public void aFractionKeepsTwoDecimalsInTheReadersStyle() {
        Locale.setDefault(Locale.GERMANY);
        assertEquals("15,63", ConfigNetHelper.formatShareRate(15.625f));
        Locale.setDefault(Locale.US);
        assertEquals("15.63", ConfigNetHelper.formatShareRate(15.625f));
    }

    /**
     * <p>The rates the bandwidth presets actually produce are not whole numbers,
     * and none of them is allowed to lose or gain a digit between locales -
     * only the separator may differ.
     */
    @Test
    public void aPresetRateDiffersOnlyByItsSeparator() {
        Locale.setDefault(Locale.US);
        String dot = ConfigNetHelper.formatShareRate(2000f / 1024f * 8);
        Locale.setDefault(Locale.GERMANY);
        String comma = ConfigNetHelper.formatShareRate(2000f / 1024f * 8);
        assertEquals(dot.replace('.', ','), comma);
    }
}
