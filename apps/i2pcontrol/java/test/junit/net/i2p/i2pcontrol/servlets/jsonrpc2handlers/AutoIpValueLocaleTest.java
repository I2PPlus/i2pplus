package net.i2p.i2pcontrol.servlets.jsonrpc2handlers;

import static org.junit.Assert.*;

import java.util.Locale;

import org.junit.After;
import org.junit.Before;
import org.junit.Test;

/**
 * <p>Pins {@code NetworkSettingHandler.autoIpValue(String)}: the fold an auto-IP
 * parameter goes through before it is compared and saved must not depend on the
 * JVM's default locale.
 *
 * <p>The handler folds the value the JSON-RPC client sent, compares it with
 * {@code equals()} against a fixed set of ASCII literals, and writes it to
 * {@code router.config} where the transport compares it again - so the fold on
 * the client's value and the fold on the stored one have to be the same one,
 * and both have to stay ASCII. No accepted value contains an ASCII {@code I}
 * today, so this is a guard rather than a live bug: under tr and az an ASCII
 * {@code I} folds to a dotless {@code ı}, and whoever widens either accepted
 * set inherits a silently rejected setting if the fold is left to the default
 * locale.
 *
 * @since 0.9.72+
 */
public class AutoIpValueLocaleTest {

    /** <p>The JVM's default locale, put back after any case that changes it. */
    private Locale _saved;

    /**
     * <p>Runs the cases; the rule under test is a static function. Saves the
     * default locale so a case that changes it cannot leak into another test.
     *
     * @since 0.9.72+
     */
    public AutoIpValueLocaleTest() {}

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

    /** <p>The ordinary case, in the ordinary locale: trimmed and lower-cased. */
    @Test
    public void valueIsTrimmedAndLowercased() {
        Locale.setDefault(Locale.US);
        assertEquals("always", NetworkSettingHandler.autoIpValue("  ALWAYS "));
        assertEquals("local,upnp,ssu", NetworkSettingHandler.autoIpValue("LOCAL,UPNP,SSU"));
    }

    /**
     * <p>The NTCP accepted set is still reachable from an upper-case input under
     * Turkish. None of these values carries an ASCII {@code I}, so the default
     * locale happens to fold them correctly; the point of the case is that the
     * comparison and the saved value come from one ASCII fold.
     */
    @Test
    public void ntcpValuesStillMatchInTheTurkishLocale() {
        Locale.setDefault(new Locale("tr"));
        assertEquals("always", NetworkSettingHandler.autoIpValue("ALWAYS"));
        assertEquals("true", NetworkSettingHandler.autoIpValue("TRUE"));
        assertEquals("false", NetworkSettingHandler.autoIpValue("FALSE"));
    }

    /**
     * <p>The SSU accepted set likewise, including the mixed-case form a client may
     * send: every accepted value is ASCII, so the fold has to stay ASCII for the
     * {@code equals()} comparisons on both the client's value and the stored one
     * to line up.
     */
    @Test
    public void ssuValuesStillMatchInTheTurkishLocale() {
        Locale.setDefault(new Locale("tr"));
        assertEquals("ssu", NetworkSettingHandler.autoIpValue("SSU"));
        assertEquals("local,ssu", NetworkSettingHandler.autoIpValue("LOCAL,SSU"));
        assertEquals("upnp,ssu", NetworkSettingHandler.autoIpValue("UPNP,SSU"));
        assertEquals("local,upnp,ssu", NetworkSettingHandler.autoIpValue("Local,Upnp,Ssu"));
    }

    /**
     * <p>Azerbaijani folds the same way as Turkish, so the same input has to hold
     * there too.
     */
    @Test
    public void valueIsStableInAzerbaijaniToo() {
        Locale.setDefault(new Locale("az"));
        assertEquals("local,upnp,ssu", NetworkSettingHandler.autoIpValue("LOCAL,UPNP,SSU"));
    }

    /**
     * <p>The fold is the same one on both sides of the comparison: the value the
     * handler compares against {@code router.config} and the value it writes
     * there are produced identically, in any locale.
     */
    @Test
    public void savedFormAndComparedFormAgreeInTurkish() {
        Locale.setDefault(new Locale("tr"));
        String fromClient = NetworkSettingHandler.autoIpValue("LOCAL,UPNP,SSU");
        String fromConfig = NetworkSettingHandler.autoIpValue("local,upnp,ssu");
        assertEquals(fromConfig, fromClient);
    }

    /**
     * <p>A value that is only whitespace folds to the empty string, which is not in
     * either accepted set and is therefore rejected rather than saved.
     */
    @Test
    public void blankValueFoldsToEmpty() {
        Locale.setDefault(new Locale("tr"));
        assertEquals("", NetworkSettingHandler.autoIpValue("   "));
    }

    /**
     * <p>The fold stays ASCII. No accepted value carries an ASCII {@code I} today -
     * always, true, false, ssu and the local/upnp prefixes - so this is a guard,
     * not a regression pin: under tr or az an ASCII {@code I} folds to a dotless
     * {@code ı}, which matches nothing, and whoever widens either accepted set
     * inherits a silently rejected setting if the fold is left to the default
     * locale.
     *
     * @since 0.9.72+
     */
    @Test
    public void foldStaysAsciiForAValueCarryingAnUpperAsciiI() {
        Locale.setDefault(Locale.US);
        String inEnglish = NetworkSettingHandler.autoIpValue("ISTANBUL");
        Locale.setDefault(new Locale("tr"));
        assertEquals(inEnglish, NetworkSettingHandler.autoIpValue("ISTANBUL"));
        assertEquals("istanbul", NetworkSettingHandler.autoIpValue("ISTANBUL"));
    }
}
