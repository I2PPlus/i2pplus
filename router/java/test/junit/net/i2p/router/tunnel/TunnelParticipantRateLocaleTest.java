package net.i2p.router.tunnel;

import static org.junit.Assert.*;

import java.util.Locale;

import org.junit.After;
import org.junit.Before;
import org.junit.Test;

/**
 * <p>Pins {@code TunnelParticipant.formatBandwidth(int)}: the bandwidth the
 * participant logs at init and on every re-allocation keeps a point as its
 * decimal separator whatever the JVM's default locale is.
 *
 * <p>The formatter used {@code String.format()} with no locale, so on a router
 * whose JVM starts under a comma-decimal locale the allocation line read
 * {@code Allocated: 1.50MB/s} on one machine and {@code Allocated: 1,50MB/s} on
 * an identical one. A comma sits inside a {@code key: value} segment and breaks
 * anything that parses the line, and the two forms cannot be grepped for alike.
 *
 * @since 0.9.72+
 */
public class TunnelParticipantRateLocaleTest {

    /** <p>The JVM's default locale, put back after any case that changes it. */
    private Locale _saved;

    /**
     * <p>Runs the cases; the formatter under test is a static. Saves the default
     * locale so a case that changes it cannot leak into another test.
     *
     * @since 0.9.72+
     */
    public TunnelParticipantRateLocaleTest() {}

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
        assertEquals("999B/s", TunnelParticipant.formatBandwidth(999));
        assertEquals("1.00KB/s", TunnelParticipant.formatBandwidth(1000));
        assertEquals("1.50MB/s", TunnelParticipant.formatBandwidth(1_500_000));
        assertEquals("2.00GB/s", TunnelParticipant.formatBandwidth(2_000_000_000));
    }

    /**
     * <p>A comma-decimal locale must not move the separator. This is the bug: the
     * same allocation logged {@code 1,50MB/s} on a German-locale JVM.
     */
    @Test
    public void separatorStaysAPointInAGermanLocale() {
        Locale.setDefault(Locale.GERMANY);
        assertEquals("1.50MB/s", TunnelParticipant.formatBandwidth(1_500_000));
        assertEquals("1.00KB/s", TunnelParticipant.formatBandwidth(1000));
        assertEquals("2.00GB/s", TunnelParticipant.formatBandwidth(2_000_000_000));
    }

    /**
     * <p>A locale that groups digits as well as separating them must add neither.
     * A no-break space inside a value is invisible in the log viewer and splits
     * one value into two tokens.
     */
    @Test
    public void noGroupingSeparatorIsAddedEither() {
        Locale.setDefault(Locale.FRANCE);
        for (int bps : new int[] {999, 1000, 1_500_000, 2_000_000_000}) {
            String out = TunnelParticipant.formatBandwidth(bps);
            assertTrue("ascii only, got " + out, out.matches("[0-9.]+(B|KB|MB|GB)/s"));
        }
    }

    /**
     * <p>The tier boundaries are numeric, not locale-dependent: the switch to KB/s
     * is at 1000 and to MB/s at 1,000,000 in every locale.
     */
    @Test
    public void tierBoundariesDoNotMoveWithTheLocale() {
        Locale.setDefault(Locale.US);
        String inEnglish = TunnelParticipant.formatBandwidth(999_999);
        Locale.setDefault(new Locale("de", "DE"));
        assertEquals(inEnglish, TunnelParticipant.formatBandwidth(999_999));
        assertEquals("1.00MB/s", TunnelParticipant.formatBandwidth(1_000_000));
    }
}
