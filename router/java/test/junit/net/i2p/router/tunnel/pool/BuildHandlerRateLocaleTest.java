package net.i2p.router.tunnel.pool;

import static org.junit.Assert.*;

import java.util.Locale;

import org.junit.After;
import org.junit.Before;
import org.junit.Test;

/**
 * <p>Pins {@code BuildHandler.formatBandwidth(int)}: the allocated bandwidth on the
 * tunnel-join log line keeps a point as its decimal separator whatever the JVM's
 * default locale is.
 *
 * <p>The formatter used {@code String.format()} with no locale, so the join line
 * read {@code Allocated: 1.50MB/s} on one router and {@code Allocated:
 * 1,50MB/s} on an identical one started under a comma-decimal locale. A comma
 * sits inside a {@code key: value} segment, breaks anything parsing the line,
 * and the two forms cannot be grepped for alike.
 *
 * @since 0.9.72+
 */
public class BuildHandlerRateLocaleTest {

    /** <p>The JVM's default locale, put back after any case that changes it. */
    private Locale _saved;

    /**
     * <p>Runs the cases; the formatter under test is a static. Saves the default
     * locale so a case that changes it cannot leak into another test.
     *
     * @since 0.9.72+
     */
    public BuildHandlerRateLocaleTest() {}

    /** <p>Remembers the JVM default locale before any case changes it. */
    @Before
    public void saveLocale() {
        _saved = Locale.getDefault();
    }

    /** <p>Puts the JVM default locale back. */
    @After
    public void restoreLocale() {
        Locale.setDefault(_saved);
    }

    /** <p>The ordinary case, in the ordinary locale: each tier gets its unit. */
    @Test
    public void eachTierGetsItsUnit() {
        Locale.setDefault(Locale.US);
        assertEquals("512B/s", BuildHandler.formatBandwidth(512));
        assertEquals("65.54KB/s", BuildHandler.formatBandwidth(65_536));
        assertEquals("1.50MB/s", BuildHandler.formatBandwidth(1_500_000));
        assertEquals("1.00GB/s", BuildHandler.formatBandwidth(1_000_000_000));
    }

    /**
     * <p>A comma-decimal locale must not move the separator. This is the bug: the
     * join line logged {@code 1,50MB/s} on a German-locale JVM.
     */
    @Test
    public void separatorStaysAPointInAGermanLocale() {
        Locale.setDefault(Locale.GERMANY);
        assertEquals("1.50MB/s", BuildHandler.formatBandwidth(1_500_000));
        assertEquals("65.54KB/s", BuildHandler.formatBandwidth(65_536));
    }

    /**
     * <p>A locale that groups digits as well as separating them must add neither -
     * a no-break space inside a value is invisible in the log viewer and splits
     * one value into two tokens.
     */
    @Test
    public void noGroupingSeparatorIsAddedEither() {
        Locale.setDefault(Locale.FRANCE);
        for (int bps : new int[] {512, 65_536, 1_500_000, 1_000_000_000}) {
            String out = BuildHandler.formatBandwidth(bps);
            assertTrue("ascii only, got " + out, out.matches("[0-9.]+(B|KB|MB|GB)/s"));
        }
    }

    /**
     * <p>The rendered rate for one value is the same string in every locale, so a
     * rate can be grepped out of logs written by routers on different machines.
     */
    @Test
    public void oneRateRendersIdenticallyInEveryLocaleTested() {
        String[] out = new String[4];
        Locale[] locales = {Locale.US, Locale.GERMANY, Locale.FRANCE, new Locale("tr")};
        for (int i = 0; i < locales.length; i++) {
            Locale.setDefault(locales[i]);
            out[i] = BuildHandler.formatBandwidth(123_456_789);
        }
        for (int i = 1; i < out.length; i++) {
            assertEquals(locales[i] + " differs from en_US", out[0], out[i]);
        }
        assertEquals("123.46MB/s", out[0]);
    }
}
