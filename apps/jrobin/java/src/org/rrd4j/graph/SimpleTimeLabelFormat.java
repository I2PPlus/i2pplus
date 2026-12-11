package org.rrd4j.graph;

import java.text.SimpleDateFormat;
import java.util.Calendar;
import java.util.Locale;

/**
 * <p>
 * Simple time label using a format similar to {@code strftime}. For more details on the supported
 * conversions see the Date/Time Conversions section for {@link java.util.Formatter}. Examples:
 *
 * <ul>
 *   <li>strftime pattern: {@code %Y-%m-%dT%H:%M:%S}
 *   <li>simple date format pattern: {@code yyyy'-'MM'-'dd'T'HH':'mm':'ss}
 * </ul>
 */
public class SimpleTimeLabelFormat implements TimeLabelFormat {
    /**
     * <p>The pattern to render with - an strftime pattern or a
     * simple date format.
     */
    private final String format;

    /**
     * <p>Create a new instance using a format string that is either an strftime patter or a simple
     * date format pattern.
     *
     * @param format an strftime pattern, or a simple date format pattern if it has no %
     */
    public SimpleTimeLabelFormat(String format) {
        // escape strftime like format string
        this.format = format.replaceAll("%([^%])", "%1\\$t$1");
    }
    /**
     * <p>Renders a calendar with the strftime pattern, or with a simple date format
     * when the pattern has no {@code %}.
     */

    @Override
    public String format(Calendar calendar, Locale locale) {
        if (format.contains("%")) {
            // strftime like format string
            return String.format(locale, format, calendar);
        } else {
            // the caller's locale, as the strftime branch above uses: a label's month
            // and weekday names must not come from a different locale per branch
            SimpleDateFormat sdf = new SimpleDateFormat(format, locale);
            sdf.setCalendar(calendar);
            return sdf.format(calendar.getTime());
        }
    }
}
