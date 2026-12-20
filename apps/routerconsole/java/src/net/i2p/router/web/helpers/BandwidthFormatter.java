package net.i2p.router.web.helpers;

import net.i2p.data.DataHelper;

/**
 * <p>One way to write a byte count or a byte rate, wherever the console shows one.
 * <p>
 * The scale is binary throughout: a transport counts bytes, the bandwidth
 * limiter's configuration is a number of 1024-byte blocks a second, and the
 * graphs are drawn on base 1024, so a decimal figure beside any of them is a
 * different quantity wearing the same letters. The unit is short (K, M, G) and
 * attached with no space, because these figures sit in narrow table cells and
 * ring centres; a rate names the bytes it counts and carries the per-second
 * suffix the bandwidth configuration page has always used for the same quantity
 * (Bps, KBps, MBps), so the figure a row reports and the figure the operator
 * typed into the limit box are spelled alike. Inside a ring the unit is a slash
 * instead (B/s, K/s, M/s), because the centre text is set inside the arc and the
 * shorter form is what keeps a wide value off it. No figure ends in a trailing
 * {@code .0}: a value that lands on a whole number of its unit carries no decimal
 * place, because the digit would claim a precision the rounding discarded.
 * <p>
 * Where one row reports both directions, the unit is written once after the pair,
 * attached to the last figure exactly as it is attached to a figure standing
 * alone ({@link #formatRatePair}, {@link #formatBytesPair}). A row that named the
 * unit twice made the reader pass it twice for one fact.
 * <p>
 * Nothing here is a measurement. Each method formats a number some counter
 * already produced; where a surface shows a rate, the javadoc of that surface
 * says which counter and over what window.
 *
 * @since 0.9.72+
 */
class BandwidthFormatter {

    /** <p>One kibibyte, the scale every figure here is divided on. */
    private static final double KIB = 1024d;

    /** <p>One mebibyte. */
    private static final double MIB = 1024d * 1024d;

    /** <p>Only a helper of static methods is ever called. */
    private BandwidthFormatter() { /* no instances */ }

    /**
     * <p>A byte count, on the binary scale the counters use, with a short unit
     * and no space: "512B", "1K", "484.5M". The letters do not say binary; the
     * scale does, and it is the scale of every counter in the tree.
     *
     * @param bytes the count to format
     * @return the formatted size, never null
     */
    static String formatBytes(long bytes) {
        // formatSize2 spells the units "Ki", "Mi", "Gi"; the page wants "K", "M",
        // "G". A count below 1K comes back as the bare number and keeps the B.
        String sized = DataHelper.formatSize2(bytes, false).replace(" ", "");
        return sized.endsWith("i") ? sized.substring(0, sized.length() - 1) : sized + "B";
    }

    /**
     * <p>A byte rate, on the same short binary scale as {@link #formatBytes}, with
     * the per-second suffix attached and no space: "512Bps", "368KBps", "1.2MBps".
     * Naming the bytes is what makes a rate and the cap beside it one quantity: the
     * bandwidth configuration page labels its limit boxes "KBps In" and "KBps Out",
     * and a row that wrote the same quantity as "Kps" asked the reader to work out
     * whether the two spellings meant the same thing.
     * <p>
     * A KBps figure carries no decimal place. A rate shown by the console is an
     * average over a completed window, so a decimal place would be precision the
     * measurement does not have; a sub-kibibyte rate is a whole number of bytes.
     * A megabyte figure carries one decimal place, and drops it when the value is a
     * whole number of mebibytes.
     *
     * @param bytesPerSecond the rate to format
     * @return the formatted rate, never null
     */
    static String formatRate(double bytesPerSecond) {
        return rate(bytesPerSecond, "KB", "MB", "ps");
    }

    /**
     * <p>A byte rate in the form drawn inside a ring: the same binary scale as
     * {@link #formatRate}, the unit written as a slash instead of a suffix, and the
     * letters shortened to match - "512B/s", "368K/s", "1.2M/s". The centre text of
     * a ring is set inside the arc, so the shorter unit is what keeps a wide value
     * off it, and a ring's own tooltip already writes its cap as "{0}/s".
     *
     * @param bytesPerSecond the rate to format
     * @return the formatted rate, never null
     */
    static String formatRatePerSecond(double bytesPerSecond) {
        return rate(bytesPerSecond, "K", "M", "/s");
    }

    /**
     * <p>The one scaling of a byte rate; the two public forms differ only in how
     * they spell the unit, so neither can drift from the other on the scale or on
     * the decimal places.
     *
     * @param bytesPerSecond the rate to format
     * @param kilo the unit letters at the kibibyte step, "KB" or "K"
     * @param mega the unit letters at the mebibyte step, "MB" or "M"
     * @param perSecond the unit's per-second part, "ps" or "/s"
     * @return the formatted rate, never null
     */
    private static String rate(double bytesPerSecond, String kilo, String mega,
                               String perSecond) {
        if (bytesPerSecond < KIB) {
            return (int) bytesPerSecond + "B" + perSecond;
        }
        long kib = Math.round(bytesPerSecond / KIB);
        if (kib < 1024) {
            return kib + kilo + perSecond;
        }
        return scaled(bytesPerSecond / MIB, 1) + mega + perSecond;
    }

    /**
     * <p>An inbound and an outbound rate side by side, both on the unit the larger
     * of the two needs, so a reader can compare them: "306 / 182KBps",
     * "0.7 / 1MBps". The unit is written once, after the pair, attached to the
     * second figure - both figures say the same thing and a row that named it
     * twice made the reader pass it twice for one fact.
     * <p>
     * When the smaller direction is too small to hold a digit at that unit it keeps
     * its own instead: "90Bps / 12KBps". A shared unit would print
     * it as a bare 0.0, which reads as an idle direction rather than a small one.
     * <p>
     * A direction keeps its decimal place only below ten of the unit. Above ten the
     * figure is a whole number of kilobytes or megabytes a second and the digit is
     * noise in an average; below ten it is the only precision the figure has.
     *
     * @param inbound the inbound rate in bytes per second
     * @param outbound the outbound rate in bytes per second
     * @return the two rates, separated by a slash, never null
     */
    static String formatRatePair(double inbound, double outbound) {
        double unit = rateUnitOf(Math.max(inbound, outbound));
        if (unit == 1) {
            return (int) inbound + " / " + (int) outbound + "Bps";
        }
        // Below a tenth of the unit, one decimal place is all the smaller direction
        // would get, and it would be a 0.0.
        if (Math.min(inbound, outbound) >= unit / 10) {
            return rateNumber(inbound, unit) + " / " + rateNumber(outbound, unit) +
                   rateUnit(unit);
        }
        return rateSide(inbound) + " / " + rateSide(outbound);
    }

    /**
     * <p>An inbound and an outbound byte count side by side, on the unit the larger
     * of the two needs and with that unit written once: "1.3 / 1.4G". When
     * the two counts are a different order of magnitude each names its own unit,
     * as in {@link #formatRatePair}.
     *
     * @param inbound the inbound count in bytes
     * @param outbound the outbound count in bytes
     * @return the two counts, separated by a slash, never null
     */
    static String formatBytesPair(long inbound, long outbound) {
        return pair(formatBytes(inbound), formatBytes(outbound));
    }

    /**
     * <p>Two figures already formatted, joined with the unit written once if the
     * two agree. This is the shape every pair on the console takes.
     *
     * @param inbound the formatted inbound figure, unit last
     * @param outbound the formatted outbound figure, unit last
     * @return the pair, the unit written once when the two agree
     */
    private static String pair(String inbound, String outbound) {
        int inEnd = unitStart(inbound);
        int outEnd = unitStart(outbound);
        String inUnit = inbound.substring(inEnd);
        if (inUnit.equals(outbound.substring(outEnd))) {
            return inbound.substring(0, inEnd) + " / " + outbound.substring(0, outEnd) +
                   inUnit;
        }
        return inbound.substring(0, inEnd) + inUnit + " / " +
               outbound.substring(0, outEnd) + outbound.substring(outEnd);
    }

    /**
     * <p>Where a formatted figure's unit begins: the first character of the run of
     * letters it ends with, or its length when it ends in a digit.
     *
     * @param formatted the figure, as one of the formatters here writes it
     * @return the index of the unit's first character
     */
    private static int unitStart(String formatted) {
        int i = formatted.length();
        while (i > 0 && Character.isLetter(formatted.charAt(i - 1))) {
            i--;
        }
        return i;
    }

    /**
     * <p>The unit letters for one of the two rate units this class scales to, in the
     * suffixed form {@link #formatRatePair} writes - the pair form is only used for
     * rows and tooltips, never inside a ring.
     *
     * @param unit the divisor used, {@link #KIB} or {@link #MIB}
     * @return the unit's letters with the per-second suffix on the end
     */
    private static String rateUnit(double unit) {
        return unit == KIB ? "KBps" : "MBps";
    }

    /**
     * <p>The largest rate unit a figure reaches: 1 for a sub-kibibyte rate, then
     * {@link #KIB} or {@link #MIB}.
     *
     * @param bytesPerSecond the rate to scale
     * @return the divisor that brings the figure down to at most three digits
     */
    private static double rateUnitOf(double bytesPerSecond) {
        return bytesPerSecond < KIB ? 1 : (bytesPerSecond < MIB ? KIB : MIB);
    }

    /**
     * <p>One direction of a pair, on its own unit, for the case where the two
     * directions are too far apart to share one.
     *
     * @param bytesPerSecond the rate to format
     * @return the figure with its own unit
     */
    private static String rateSide(double bytesPerSecond) {
        double unit = rateUnitOf(bytesPerSecond);
        if (unit == 1) {
            return (int) bytesPerSecond + "Bps";
        }
        return rateNumber(bytesPerSecond, unit) + rateUnit(unit);
    }

    /**
     * <p>Format a scaled rate with the chosen number of decimal places, and never a
     * trailing {@code .0}: a figure that lands on a whole number of the unit says
     * so with the digits it has, and the decimal place would claim a precision the
     * rounding just threw away.
     *
     * @param value the value already divided by its unit
     * @param precision the decimal places to print
     * @return the number on its own, without the unit
     */
    private static String scaled(double value, int precision) {
        String text = String.format("%." + precision + "f", value);
        return text.endsWith(".0") ? text.substring(0, text.length() - 2) : text;
    }

    /**
     * <p>One direction of a pair as a number on a given unit: one decimal place
     * while it is below ten of that unit, none at or above it.
     *
     * @param bytesPerSecond the rate to scale
     * @param unit the divisor the pair agreed on
     * @return the number on its own, without the unit
     */
    private static String rateNumber(double bytesPerSecond, double unit) {
        return scaled(bytesPerSecond / unit, bytesPerSecond / unit < 10 ? 1 : 0);
    }
}
