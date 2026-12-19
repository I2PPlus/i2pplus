package net.i2p.router.web.helpers;

import org.junit.Test;

import static org.junit.Assert.assertEquals;

/**
 * <p>Pins the console's one byte and rate formatting: binary scale, short units,
 * no space, a rate pair on one shared unit, and no trailing decimal zero.
 *
 * @since 0.9.72+
 */
public class BandwidthFormatterTest {

    /**
     * <p>Runs the cases; the formatter holds nothing between them.
     */
    public BandwidthFormatterTest() {
    }

    /**
     * <p>Sizes carry a short binary unit and no space: K, M and G, with B only
     * below 1K. The scale stays binary even though the letter does not say so,
     * because that is what the transports count and what the bandwidth limiter's
     * configuration is measured in. K carries no decimal place, M and G one.
     */
    @Test
    public void sizesCarryTheirUnit() {
        assertEquals("0B", BandwidthFormatter.formatBytes(0));
        assertEquals("512B", BandwidthFormatter.formatBytes(512));
        assertEquals("1K", BandwidthFormatter.formatBytes(1024));
        assertEquals("1K", BandwidthFormatter.formatBytes(1234));
        assertEquals("1M", BandwidthFormatter.formatBytes(1024 * 1024));
        assertEquals("484.5M", BandwidthFormatter.formatBytes(508_000_000L));
        assertEquals("1.5G", BandwidthFormatter.formatBytes(1610612736L));
    }

    /**
     * <p>A rate carries the same short binary unit as the byte totals beside it,
     * with the console's per-second suffix and no space, and a Kps figure carries
     * no decimal place: every rate the console shows is an average over a completed
     * window, so a decimal place is not information.
     */
    @Test
    public void ratesCarryTheirUnit() {
        assertEquals("0Bps", BandwidthFormatter.formatRate(0));
        assertEquals("1023Bps", BandwidthFormatter.formatRate(1023));
        assertEquals("1Kps", BandwidthFormatter.formatRate(1024));
        assertEquals("495Kps", BandwidthFormatter.formatRate(506900));
        assertEquals("1Mps", BandwidthFormatter.formatRate(1048575));
        assertEquals("a configured 1024 Kps cap is one mebibyte a second",
                     "1Mps", BandwidthFormatter.formatRate(1024 * 1024));
        assertEquals("1.2Mps", BandwidthFormatter.formatRate(1_258_291));
    }

    /**
     * <p>A ring's centre writes the same rate with the slash unit, so the two forms
     * cannot drift apart on scale or precision: only the per-second spelling
     * differs, and it is one shorter, which is what keeps a wide value inside the
     * arc.
     */
    @Test
    public void aRingWritesTheSameRateWithTheSlashUnit() {
        assertEquals("0B/s", BandwidthFormatter.formatRatePerSecond(0));
        assertEquals("1023B/s", BandwidthFormatter.formatRatePerSecond(1023));
        assertEquals("1K/s", BandwidthFormatter.formatRatePerSecond(1024));
        assertEquals("495K/s", BandwidthFormatter.formatRatePerSecond(506900));
        assertEquals("1M/s", BandwidthFormatter.formatRatePerSecond(1048575));
        for (double bps : new double[] {0, 512, 1024, 506_900, 1_048_575, 1024 * 1024}) {
            String suffixed = BandwidthFormatter.formatRate(bps);
            String slashed = BandwidthFormatter.formatRatePerSecond(bps);
            assertEquals(suffixed + " vs " + slashed,
                         suffixed.substring(0, suffixed.length() - "ps".length()),
                         slashed.substring(0, slashed.length() - "/s".length()));
        }
    }

    /**
     * <p>Both directions of one row are scaled to the unit the larger of the two
     * needs, so the two figures can be compared at a glance and one row cannot
     * read as "755Kps / 1Mps". That unit is then written once, after the pair,
     * with the narrow space the console puts between a figure and its unit.
     */
    @Test
    public void aPairSharesOneUnit() {
        assertEquals("525 / 601Kps", BandwidthFormatter.formatRatePair(537_414, 615_863));
        assertEquals("0.7 / 1Mps", BandwidthFormatter.formatRatePair(772_723, 1_057_435));
        assertEquals("755 / 684Kps", BandwidthFormatter.formatRatePair(772_723, 700_000));
        assertEquals("512 / 900Bps", BandwidthFormatter.formatRatePair(512, 900));
        assertEquals("0 / 0Bps", BandwidthFormatter.formatRatePair(0, 0));
    }

    /**
     * <p>A direction keeps its decimal place only below ten of the unit, and never
     * a trailing {@code .0}. Above ten the figure is a whole number of kilobytes a
     * second and the digit is noise in an average; below ten it is the only
     * precision the figure has; a {@code .0} claims back what the rounding threw away.
     */
    @Test
    public void onlySmallValuesKeepADecimal() {
        assertEquals("9.5 / 3Kps", BandwidthFormatter.formatRatePair(9728, 3072));
        assertEquals("10 / 3Kps", BandwidthFormatter.formatRatePair(10_240, 3072));
        assertEquals("10 / 9.6Kps", BandwidthFormatter.formatRatePair(10_342, 9_830));
        assertEquals("306 / 182Kps", BandwidthFormatter.formatRatePair(313_344, 186_368));
    }

    /**
     * <p>A direction below a tenth of the shared unit keeps its own unit instead:
     * "0.0" reads as an idle direction, and there is no digit left to argue with.
     * A direction that still lands on a tenth keeps the shared unit, because that
     * figure is accurate - 900 B/s is 0.9K.
     */
    @Test
    public void anUnevenPairNamesBothUnits() {
        assertEquals("90Bps / 12Kps", BandwidthFormatter.formatRatePair(90, 12_000));
        assertEquals("0Bps / 1.5Kps", BandwidthFormatter.formatRatePair(0, 1_500));
        assertEquals("900Bps / 1.2Mps", BandwidthFormatter.formatRatePair(900, 1_258_291));
        assertEquals("11 / 0.7Kps", BandwidthFormatter.formatRatePair(11_264, 700));
    }

    /**
     * <p>The same shape for a pair of byte counts, so a row of lifetime totals
     * reads as two figures and one unit.
     */
    @Test
    public void aBytePairSharesOneUnit() {
        assertEquals("1.3 / 1.4G", BandwidthFormatter.formatBytesPair(1_395_861_248L,
                                                                             1_503_238_551L));
        assertEquals("900B / 1.3G",
                     BandwidthFormatter.formatBytesPair(900, 1_395_861_248L));
        assertEquals("0 / 0B", BandwidthFormatter.formatBytesPair(0, 0));
    }
}
