package org.rrd4j.graph;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNotEquals;

import java.util.Calendar;
import java.util.Locale;
import java.util.TimeZone;
import org.junit.Test;

/**
 * <p>Tests that {@link SimpleTimeLabelFormat} renders a label in the locale it is given.
 *
 * <p>The class has two branches: an strftime pattern goes through
 * {@link String#format(Locale, String, Object...)}, which honours the locale argument, and a
 * simple date pattern goes through {@link java.text.SimpleDateFormat}. Only the second branch
 * ever read the names from the JVM default instead, so the same graph asked in two ways got its
 * month names in two different languages. Both branches are pinned to the argument here.
 */
public class SimpleTimeLabelFormatLocaleTest {

    /**
     * <p>Runs the label-format checks; it holds no state.
     *
     * @since 0.9.72+
     */
    public SimpleTimeLabelFormatLocaleTest() {}

    /** <p>A fixed instant, so no test depends on the current date or the default time zone. */
    private static Calendar sample() {
        Calendar cal = Calendar.getInstance(TimeZone.getTimeZone("UTC"));
        cal.clear();
        cal.set(2026, Calendar.NOVEMBER, 30, 12, 0, 0);
        return cal;
    }

    /** <p>The simple-date-format branch uses the locale it is passed, not the JVM default. */
    @Test
    public void simplePatternUsesTheGivenLocale() {
        Calendar cal = sample();
        String french = new SimpleTimeLabelFormat("MMMM").format(cal, Locale.FRENCH);
        String english = new SimpleTimeLabelFormat("MMMM").format(cal, Locale.ENGLISH);
        assertEquals("novembre", french);
        assertEquals("November", english);
        assertNotEquals(french, english);
    }

    /**
     * <p>Both branches name the month the same way for one locale — the strftime spelling of the
     * full month name is {@code %B}, the simple date format spelling is {@code MMMM}.
     */
    @Test
    public void bothBranchesAgreeForOneLocale() {
        Calendar cal = sample();
        for (Locale locale : new Locale[] { Locale.ENGLISH, Locale.FRENCH, Locale.GERMAN }) {
            String fromStrftime = new SimpleTimeLabelFormat("%B").format(cal, locale);
            String fromSimple = new SimpleTimeLabelFormat("MMMM").format(cal, locale);
            assertEquals(locale + ": the two branches must name the month alike",
                         fromStrftime, fromSimple);
        }
    }

    /** <p>A numeric-only pattern is the same in every locale, so nothing else shifts. */
    @Test
    public void numericPatternIsLocaleIndependent() {
        Calendar cal = sample();
        String label = new SimpleTimeLabelFormat("HH:mm").format(cal, Locale.FRENCH);
        assertEquals("12:00", label);
    }
}
