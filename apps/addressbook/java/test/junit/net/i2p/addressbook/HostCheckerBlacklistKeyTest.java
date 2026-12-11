package net.i2p.addressbook;

import static org.junit.Assert.*;

import java.util.Locale;

import org.junit.After;
import org.junit.Before;
import org.junit.Test;

/**
 * <p>Pins {@code HostChecker.blacklistKey(String)}: the fold a blacklisted host is
 * stored with, and the fold the lookup uses, must be the same one and must not
 * depend on the JVM's default locale.
 *
 * <p>The blacklist file is read once and its entries are kept in a set; a host is
 * looked up by folding the name being checked. Both sides used the default
 * locale, and under tr and az an ASCII 'I' folds to a dotless ı rather than an
 * 'i'. A host the operator wrote as "Istanbul" in the file and a check for
 * "istanbul" then land on different keys, so the exclusion silently stops
 * applying and the addressbook pings a host it was told to leave alone.
 *
 * @since 0.9.72+
 */
public class HostCheckerBlacklistKeyTest {

    private Locale _saved;

    /**
     * <p>Runs the cases; the rule under test is a static function. Saves the default
     * locale so a case that changes it cannot leak into another test.
     *
     * @since 0.9.72+
     */
    public HostCheckerBlacklistKeyTest() {}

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
     * <p>The key for a host is its trimmed, lower-case form - the ordinary case, in
     * the ordinary locale.
     */
    @Test
    public void keyIsTrimmedLowercase() {
        Locale.setDefault(Locale.US);
        assertEquals("example.org", HostChecker.blacklistKey("  Example.ORG "));
    }

    /**
     * <p>Under Turkish, the default-locale fold turns an ASCII 'I' into a dotless ı,
     * so the stored form and the looked-up form of the same host stop being equal.
     * This is the bug: the file entry and the check disagree, and the host is not
     * recognised as blacklisted.
     */
    @Test
    public void keyIsTheSameHostInTurkishAsInEnglish() {
        Locale.setDefault(new Locale("tr"));
        assertEquals("istanbul", HostChecker.blacklistKey("Istanbul"));
        assertEquals("istanbul", HostChecker.blacklistKey("ISTANBUL"));
        assertEquals("istanbul", HostChecker.blacklistKey("istanbul"));
    }

    /**
     * <p>The two sides of the lookup must agree with each other, not merely be
     * lower-case: the file entry and the host being checked fold to one key.
     */
    @Test
    public void storedFormAndLookedUpFormAgreeInTurkish() {
        Locale.setDefault(new Locale("tr"));
        String fromFile = HostChecker.blacklistKey("Istanbul.example");
        String fromCheck = HostChecker.blacklistKey("ISTANBUL.EXAMPLE");
        assertEquals(fromFile, fromCheck);
    }

    /**
     * <p>Azerbaijani folds the same way as Turkish, and the dotted capital I folds to
     * an 'i' plus a combining mark under the default locale, which changes the
     * length of the key as well as its letters.
     */
    @Test
    public void keyIsStableInAzerbaijaniToo() {
        Locale.setDefault(new Locale("az"));
        assertEquals("istanbul", HostChecker.blacklistKey("ISTANBUL"));
    }

    /**
     * <p>An entry that is only whitespace folds to the empty string, which is what
     * the loader tests for before adding it to the set.
     */
    @Test
    public void blankEntryFoldsToEmpty() {
        Locale.setDefault(new Locale("tr"));
        assertEquals("", HostChecker.blacklistKey("   "));
    }
}
