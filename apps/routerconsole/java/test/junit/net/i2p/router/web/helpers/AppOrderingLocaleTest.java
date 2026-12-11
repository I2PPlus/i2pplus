package net.i2p.router.web.helpers;

import static org.junit.Assert.*;

import java.util.Locale;

import org.junit.After;
import org.junit.Before;
import org.junit.Test;

import net.i2p.router.web.App;

/**
 * <p>Pins {@code HomeHelper.AppComparator}: the console's app list is ordered the
 * same way whatever the JVM's default locale.
 *
 * <p>The comparator folds both names with {@code toLowerCase()} and compares, and
 * its own javadoc has always said it ignores "case and the current locale" while
 * the code only ignored case. Under tr and az an ASCII 'I' folds to a dotless ı,
 * which sorts after every ASCII letter, so an app named for I2P moves to the far
 * end of the home page's app list on a router whose JVM runs with a Turkish
 * default locale.
 *
 * @since 0.9.72+
 */
public class AppOrderingLocaleTest {

    private Locale _saved;

    /**
     * <p>Runs the cases; the comparator under test carries no state. Saves the
     * default locale so a case that changes it cannot leak into another test.
     *
     * @since 0.9.72+
     */
    public AppOrderingLocaleTest() {}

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

    /**
     * <p>An app whose name starts with an upper-case I sorts before one starting with
     * 'J', in English.
     */
    @Test
    public void ordersByNameInEnglish() {
        Locale.setDefault(Locale.US);
        assertTrue(compare("I2P Services", "Jabber") < 0);
    }

    /**
     * <p>The same pair has to sort the same way in Turkish. This is the bug: the
     * default-locale fold turns "I2P Services" into a name starting with a dotless
     * ı, which compares greater than every ASCII letter, so the app jumps to the
     * end of the list.
     */
    @Test
    public void ordersByNameTheSameWayInTurkish() {
        Locale.setDefault(Locale.US);
        int inEnglish = compare("I2P Services", "Jabber");
        Locale.setDefault(new Locale("tr"));
        int inTurkish = compare("I2P Services", "Jabber");
        assertEquals("ordering must not move with the JVM locale",
                     Integer.signum(inEnglish), Integer.signum(inTurkish));
        assertTrue(inTurkish < 0);
    }

    /**
     * <p>Case is still ignored: the same name written upper or lower case compares
     * equal, in either locale.
     */
    @Test
    public void ignoresCaseInBothLocales() {
        Locale.setDefault(Locale.US);
        assertEquals(0, compare("Irc", "IRC"));
        Locale.setDefault(new Locale("tr"));
        assertEquals(0, compare("Irc", "IRC"));
    }

    /**
     * <p>A whole list keeps the same order, not just one pair - the home page builds
     * a {@code TreeSet} on this comparator, so a fold that moves one name moves
     * the whole ordering around it.
     */
    @Test
    public void wholeListOrdersTheSameWayInBothLocales() {
        String[] names = {"Irc", "I2P Services", "IRC", "jabber", "SusiDNS", "i2pcontrol"};
        Locale.setDefault(Locale.US);
        String[] inEnglish = names.clone();
        sort(inEnglish);
        Locale.setDefault(new Locale("az"));
        String[] inAzerbaijani = names.clone();
        sort(inAzerbaijani);
        assertArrayEquals(inEnglish, inAzerbaijani);
    }

    /**
     * <p>Compares two app names.
     *
     * @param left the left-hand name
     * @param right the right-hand name
     * @return the comparator's verdict for the two
     */
    private static int compare(String left, String right) {
        return new HomeHelper.AppComparator().compare(app(left), app(right));
    }

    /**
     * <p>Sorts an array of names with the comparator under test, in the same way the
     * home page does it - the page puts the apps in a {@code TreeSet} built on
     * this comparator, so the ordering of the whole list is what a reader sees.
     *
     * @param names the names to sort, in place
     */
    private static void sort(String[] names) {
        App[] apps = new App[names.length];
        for (int i = 0; i < names.length; i++) {
            apps[i] = app(names[i]);
        }
        java.util.Arrays.sort(apps, new HomeHelper.AppComparator());
        for (int i = 0; i < apps.length; i++) {
            names[i] = apps[i].name;
        }
    }

    /**
     * <p>A minimal app carrying only the name the comparator reads.
     *
     * @param name the app's display name
     * @return an app with that name and nothing else set
     */
    private static App app(String name) {
        return new App(name, "", "", "");
    }
}
