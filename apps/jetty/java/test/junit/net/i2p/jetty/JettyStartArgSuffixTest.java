package net.i2p.jetty;

import static org.junit.Assert.*;

import java.util.Locale;

import org.junit.After;
import org.junit.Before;
import org.junit.Test;

/**
 * <p>Pins {@code JettyStart.matchesSuffix(String, String)}: the suffix test on a
 * startup argument must not depend on the JVM's default locale.
 *
 * <p>JettyStart walks its arguments three times - once to find the gzip config,
 * once for the rewrite config, and once to pick out the {@code .properties}
 * files to load - and each time it folds the argument with {@code toLowerCase()}
 * and compares. Under tr and az an ASCII 'I' folds to a dotless ı, so an
 * argument written in upper case, or one whose path contains an upper-case I
 * next to a suffix that also has one, stops matching: a {@code .PROPERTIES}
 * argument is then handed to the XML configuration parser instead of the
 * properties loader, and the gzip and rewrite handlers are quietly left out.
 *
 * @since 0.9.72+
 */
public class JettyStartArgSuffixTest {

    private Locale _saved;

    /**
     * <p>Runs the cases; the rule under test is a static function. Saves the default
     * locale so a case that changes it cannot leak into another test.
     *
     * @since 0.9.72+
     */
    public JettyStartArgSuffixTest() {}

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
     * <p>The ordinary case, in the ordinary locale: an argument ending in the suffix
     * matches, and one that does not, does not.
     */
    @Test
    public void matchesTheSuffixItIsGiven() {
        Locale.setDefault(Locale.US);
        assertTrue(JettyStart.matchesSuffix("/i2p/jetty-gzip.xml", "jetty-gzip.xml"));
        assertFalse(JettyStart.matchesSuffix("/i2p/jetty-rewrite.xml", "jetty-gzip.xml"));
    }

    /**
     * <p>The fold is case-insensitive: an upper-case {@code .PROPERTIES} argument is
     * still a properties file. This is where the default-locale fold breaks -
     * under Turkish the 'I' inside PROPERTIES becomes a dotless ı, the argument
     * no longer ends in ".properties", and the properties loader never runs.
     */
    @Test
    public void upperCasePropertiesArgumentStillMatchesInTurkish() {
        Locale.setDefault(new Locale("tr"));
        assertTrue(JettyStart.matchesSuffix("/i2p/eepget.PROPERTIES", ".properties"));
        assertTrue(JettyStart.matchesSuffix("/i2p/CONFIG.properties", ".properties"));
    }

    /**
     * <p>A path carrying an upper-case I is normal on every install, and the fold
     * must not rewrite it into something the suffix tests can no longer see.
     */
    @Test
    public void upperCaseDirectoryInPathStillMatchesInTurkish() {
        Locale.setDefault(new Locale("tr"));
        assertTrue(JettyStart.matchesSuffix("/I2P/jetty-gzip.xml", "jetty-gzip.xml"));
        assertTrue(JettyStart.matchesSuffix("/I2P/conf/eepget.PROPERTIES", ".properties"));
    }

    /**
     * <p>Azerbaijani folds the same way as Turkish, so the same argument has to hold
     * there too.
     */
    @Test
    public void upperCasePropertiesArgumentStillMatchesInAzerbaijani() {
        Locale.setDefault(new Locale("az"));
        assertTrue(JettyStart.matchesSuffix("/i2p/eepget.PROPERTIES", ".properties"));
    }

    /**
     * <p>A non-matching argument stays non-matching in a Turkish locale too - the
     * fix makes the test locale-independent, it does not make it match anything.
     */
    @Test
    public void nonMatchingArgumentStillDoesNotMatchInTurkish() {
        Locale.setDefault(new Locale("tr"));
        assertFalse(JettyStart.matchesSuffix("/i2p/jetty.xml", "jetty-gzip.xml"));
        assertFalse(JettyStart.matchesSuffix("", ".properties"));
    }
}
