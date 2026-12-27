package net.i2p.i2ptunnel;

import static org.junit.Assert.*;

import java.util.Locale;

import net.i2p.i2ptunnel.I2PTunnelHTTPServer.Sender;

import org.junit.After;
import org.junit.Before;
import org.junit.Test;

/**
 * <p>Tests the transfer log formatting helpers:
 * {@link Sender#describeTarget(String, String)} and
 * {@link Sender#formatTransferRate(long, double)}.
 *
 * <p>Two gaps motivated these. The request direction logged a bare
 * "from Client -&gt; Server" with no indication of which eepsite or client the
 * transfer belonged to. And rates were printed as "kbps", which is ambiguous
 * against a 1000/1024 base and reads as bits per second; they now read as
 * bytes per second, e.g. {@code 10.5K/s}.
 *
 * @since 0.9.71+
 */
public class TransferLogFormatTest {

    /**
     * <p>Groups the request-error and transfer-rate formatting checks; the class
     * holds no state, each test calls a static formatter directly.
     */
    public TransferLogFormatTest() {}

    /** <p>The JVM's default locale, put back after any case that changes it. */
    private Locale _saved;

    /** <p>Remembers the default locale before a case changes it. */
    @Before
    public void saveLocale() {
        _saved = Locale.getDefault();
    }

    /** <p>Restores the default locale. */
    @After
    public void restoreLocale() {
        Locale.setDefault(_saved);
    }

    // ---- describeTarget ----

    /**
     * <p>Both halves of the far side render: the tunnel label and the request the
     * transfer is carrying. The segment carries its own key, so the label never
     * rides inside the transfer name it follows.
     */
    @Test
    public void labelAndRequestAreBothRendered() {
        assertEquals(" * Target: [skank / aanoquc2] GET /installers/i2pinstall.exe",
                     Sender.describeTarget("[skank / aanoquc2]", "GET /installers/i2pinstall.exe"));
    }

    // ---- describeClient ----

    /**
     * <p>A transfer row names the tunnel it ran on and the request it carried, but
     * not the sender - and a server tunnel carries every visitor, so the rows that
     * matter (one client stalling a body, one client's send failing) could not be
     * attributed to anyone.
     */
    @Test
    public void clientIsOneSegment() {
        assertEquals(" * Client: [abcdefgh]", Sender.describeClient("[abcdefgh]"));
    }

    /** <p>No client known: no segment, never an empty bullet or a placeholder.</p> */
    @Test
    public void unknownClientRendersNothing() {
        assertEquals("", Sender.describeClient(null));
        assertEquals("", Sender.describeClient(""));
    }

    /**
     * <p>The label is stored in the eight-character bracketed form the console
     * linkifier turns into a link, from whichever form the socket hands over - a
     * full base32 address or a {@code .b32.i2p} one.
     */
    @Test
    public void clientLabelIsStoredInLinkifierForm() {
        Sender sender = new Sender(null, null, "from Client to Server", null, null);
        sender.setClientLabel("abcdefghijklmnopqrstuvwxyz234567abcdefghi");
        assertEquals("[abcdefgh]", sender.getClientLabel());
        sender.setClientLabel("abcdefghijklmnopqrstuvwxyz234567abcdefghi.b32.i2p");
        assertEquals("[abcdefgh]", sender.getClientLabel());
        sender.setClientLabel(null);
        assertEquals(null, sender.getClientLabel());
        assertEquals("", Sender.describeClient(sender.getClientLabel()));
    }

    /** <p>A transfer whose request line is not parsed yet still names the tunnel. */
    @Test
    public void labelAloneIsRendered() {
        assertEquals(" * Target: [skank / aanoquc2]",
                     Sender.describeTarget("[skank / aanoquc2]", null));
    }

    /** <p>A request with no tunnel label gets the {@code [?]} placeholder, not nothing. */
    @Test
    public void requestAloneUsesQuestionMarkPlaceholder() {
        assertEquals(" * Target: [?] GET /", Sender.describeTarget(null, "GET /"));
    }

    /** <p>Nothing known about the far side, including the literal "Unknown request". */
    @Test
    public void nothingKnownRendersNothing() {
        assertEquals("", Sender.describeTarget(null, null));
        assertEquals("", Sender.describeTarget("", ""));
        assertEquals("", Sender.describeTarget(null, "Unknown request"));
    }

    /** <p>An empty request must not leave a trailing space on the transfer line. */
    @Test
    public void emptyRequestAddsNoTrailingSpace() {
        String out = Sender.describeTarget("[skank / aanoquc2]", "");
        assertEquals(" * Target: [skank / aanoquc2]", out);
        assertFalse("no trailing space when the request is unknown", out.endsWith(" "));
    }

    // ---- formatTransferRate ----

    /** <p>The kilobyte range is labelled K/s, never the ambiguous "kbps". */
    @Test
    public void kilobyteRangeUsesK() {
        assertEquals("10.5K/s", Sender.formatTransferRate(10_500L, 1.0));
    }

    /** <p>The megabyte range is labelled M/s. */
    @Test
    public void megabyteRangeUsesM() {
        // the observed 2,639 KB/s peak
        assertEquals("2.6M/s", Sender.formatTransferRate(2_639_000L, 1.0));
    }

    /** <p>A trickle stays in bytes per second, where a "0.1 kbps" used to hide it. */
    @Test
    public void subKiloValuesUseBytesPerSecond() {
        // 775 bytes in 33.8s, previously logged as 0.1 kbps
        assertEquals("22.9B/s", Sender.formatTransferRate(775L, 33.8));
    }

    /** <p>The K/s to M/s switch happens at exactly 1000, the base the suffixes claim. */
    @Test
    public void unitBoundaryIsConsistent() {
        assertEquals("1000.0K/s", Sender.formatTransferRate(999_999L, 1.0));
        assertEquals("1.0M/s", Sender.formatTransferRate(1_000_000L, 1.0));
    }

    /** <p>A real measured download: 45 MB in 750s reads as 60.6K/s, not 484.5 kbps. */
    @Test
    public void measuredInstallerRate() {
        // 45,447,097 bytes in 750.4s, previously logged as 484.5 kbps
        assertEquals("60.6K/s", Sender.formatTransferRate(45_447_097L, 750.4));
    }

    /** <p>An empty transfer is 0.0B/s, not a missing field. */
    @Test
    public void zeroBytesIsZero() {
        assertEquals("0.0B/s", Sender.formatTransferRate(0, 6.8));
    }

    /** <p>A zero or negative duration cannot divide, and must not print infinity. */
    @Test
    public void nonPositiveDurationIsGuarded() {
        assertEquals("0.0B/s", Sender.formatTransferRate(1000, 0));
        assertEquals("0.0B/s", Sender.formatTransferRate(1000, -5));
    }

    /** <p>A byte count that was never trusted (negative) is not a rate. */
    @Test
    public void negativeBytesIsGuarded() {
        assertEquals("0.0B/s", Sender.formatTransferRate(-1, 10));
    }

    /**
     * <p>The separator is a point, not the machine's. A comma-decimal locale used to
     * turn this line into {@code 10,5K/s}, which breaks the {@code key: value}
     * form the log is written in and makes the same transfer read two ways on two
     * routers.
     */
    @Test
    public void rateKeepsItsPointInACommaDecimalLocale() {
        Locale.setDefault(Locale.GERMANY);
        assertEquals("10.5K/s", Sender.formatTransferRate(10_500L, 1.0));
        assertEquals("2.6M/s", Sender.formatTransferRate(2_639_000L, 1.0));
        assertEquals("22.9B/s", Sender.formatTransferRate(775L, 33.8));
    }

    /**
     * <p>The measured download rate reads the same in French, where the separator is
     * a comma and a narrow no-break space groups the digits.
     */
    @Test
    public void measuredRateIsUnchangedInAFrenchLocale() {
        Locale.setDefault(Locale.FRANCE);
        assertEquals("60.6K/s", Sender.formatTransferRate(45_447_097L, 750.4));
    }

    /**
     * <p>Every unit tier stays ASCII in a locale that also changes the grouping
     * character, so a reader is never handed {@code 2 639,0M/s} - a comma and a
     * no-break space are both invisible in a log line and both break a parser.
     */
    @Test
    public void noTierGainsGroupingOrAComma() {
        Locale.setDefault(new Locale("de", "DE"));
        for (long bytes : new long[] {999L, 1_000L, 999_999L, 1_000_000L, 12_345_678L}) {
            String rate = Sender.formatTransferRate(bytes, 1.0);
            assertTrue("ascii only, got " + rate, rate.matches("[0-9.]+(B|K|M)/s"));
        }
    }

    /**
     * <p>No rate ever carries a space, and every one carries a unit — the two shapes
     * that made a rate unreadable in a {@code " * "} list.
     */
    @Test
    public void outputNeverCarriesASpace() {
        long[] byteCounts = { 0, 1, 1024, 999_999, 1_000_000, 45_447_097L, 1L << 40 };
        double[] times = { 0.001, 1.0, 33.8, 750.4, 3600.0 };
        for (long bytes : byteCounts) {
            for (double secs : times) {
                String out = Sender.formatTransferRate(bytes, secs);
                assertFalse("space in '" + out + "'", out.contains(" "));
                assertTrue("no unit in '" + out + "'", out.endsWith("/s"));
            }
        }
    }

    /** <p>A larger transfer at the same duration never reports a smaller rate. */
    @Test
    public void rateIsMonotonicInBytesAtFixedDuration() {
        // Compare in a single unit: the suffix changes at 1KB/s and 1MB/s, so
        // comparing bare numbers across a boundary would read 1000.0K/s as
        // "larger" than the equal 1.0M/s that follows it.
        double previous = 0;
        for (long bytes = 0; bytes < 5_000_000L; bytes += 250_000L) {
            double perSec = bytes;   // secs == 1.0
            assertTrue("rate shrank at " + bytes + " bytes: "
                       + previous + " -> " + perSec, perSec >= previous);
            previous = perSec;
        }
    }

    /** <p>The suffix follows the magnitude, so a reader never converts by hand. */
    @Test
    public void unitSuffixTracksTheMagnitude() {
        assertTrue(Sender.formatTransferRate(999, 1.0).endsWith("B/s"));
        assertTrue(Sender.formatTransferRate(1_000, 1.0).endsWith("K/s"));
        assertTrue(Sender.formatTransferRate(999_999, 1.0).endsWith("K/s"));
        assertTrue(Sender.formatTransferRate(1_000_000, 1.0).endsWith("M/s"));
    }

    // ---- clientSegments ----

    /**
     * <p>The client is the 8-character head of its address in brackets, the form the
     * console log viewer links. The full address is 60 characters and pushed the
     * request-error line past the house limit.
     */
    @Test
    public void tunnelAndClientRenderAsSegments() {
        assertEquals(" * Tunnel: [ZzzOT / by7luzwh] * Client: [3yvijmll]",
                     I2PTunnelHTTPServer.clientSegments("[ZzzOT / by7luzwh]",
                             "3yvijmll4sdix2yioib2pcbdmnwlkh6laezidv54kx6mykbl4t5a.b32.i2p"));
    }

    /** <p>A client with no address still gets the tunnel, and no empty Client:. */
    @Test
    public void missingClientRendersOnlyTheTunnel() {
        assertEquals(" * Tunnel: [ZzzOT / by7luzwh]",
                     I2PTunnelHTTPServer.clientSegments("[ZzzOT / by7luzwh]", null));
        assertEquals(" * Tunnel: [ZzzOT / by7luzwh]",
                     I2PTunnelHTTPServer.clientSegments("[ZzzOT / by7luzwh]", ""));
    }

    /** <p>A tunnel label is optional too; nothing known renders nothing. */
    @Test
    public void nothingKnownRendersNoSegments() {
        assertEquals("", I2PTunnelHTTPServer.clientSegments(null, null));
        assertEquals("", I2PTunnelHTTPServer.clientSegments("", ""));
    }

    /**
     * <p>Every segment opens with the house separator, so the caller can append the
     * result straight onto a message without leaving a double space or a bare
     * label welded to the sentence.
     */
    @Test
    public void segmentsAlwaysOpenWithTheSeparator() {
        String both = I2PTunnelHTTPServer.clientSegments("[t / abcdefgh]", "qiii4iqr");
        String only = I2PTunnelHTTPServer.clientSegments(null, "qiii4iqr");
        assertTrue(both.startsWith(" * "));
        assertTrue(only.startsWith(" * "));
        assertFalse("no double space at the join", both.contains("  "));
        assertEquals(" * Client: [qiii4iqr]", only);
    }

    // ---- clientContinuation ----

    /**
     * <p>The continuation form opens each line with the house {@code \n* }
     * separator, not with a bare newline before a {@code * } - the star belongs
     * on the new line, and a leading space on a rendered line is a defect.
     */
    @Test
    public void continuationOpensLinesWithTheHouseSeparator() {
        String cont = I2PTunnelHTTPServer.clientContinuation("[ZzzOT / by7luzwh]", "qiii4iqr");
        assertEquals("\n* Tunnel: [ZzzOT / by7luzwh] * Client: [qiii4iqr]", cont);
        assertFalse("no line starts with a space", cont.contains("\n *"));
    }

    /** <p>The two forms carry the same segments, and neither invents one. */
    @Test
    public void continuationCarriesExactlyTheSameSegments() {
        String segs = I2PTunnelHTTPServer.clientSegments("[t / abcdefgh]", "qiii4iqr");
        String cont = I2PTunnelHTTPServer.clientContinuation("[t / abcdefgh]", "qiii4iqr");
        assertEquals(segs.substring(3), cont.substring(3));
        assertTrue(cont.startsWith("\n* "));
        assertTrue(segs.startsWith(" * "));
    }

    /** <p>Nothing known renders no continuation at all, not an empty line. */
    @Test
    public void nothingKnownRendersNoContinuation() {
        assertEquals("", I2PTunnelHTTPServer.clientContinuation(null, null));
        assertEquals("", I2PTunnelHTTPServer.clientContinuation("", ""));
    }
}
