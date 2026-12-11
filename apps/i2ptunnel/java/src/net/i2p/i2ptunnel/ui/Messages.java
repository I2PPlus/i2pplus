package net.i2p.i2ptunnel.ui;

import net.i2p.I2PAppContext;
import net.i2p.util.Translate;

/**
 * <p>Translate strings for this package.
 * This is for the strings in the UI. Bundles are in the war.
 * Note that there are separate bundles for the proxy error messages
 * in the jar, which are not accessed by this class.
 * @since 0.7.9
 */
public class Messages {
    /** <p>The bundle holding the tunnel manager's translated strings */
    private static final String BUNDLE_NAME = "net.i2p.i2ptunnel.web.messages";
    /** <p>Supplies the locale the translated strings are looked up in. */
    private final I2PAppContext _context;

    /**
     * <p>Create a messages instance using the global context.
     */
    public Messages() {
        _context = I2PAppContext.getGlobalContext();
    }

    /**
     * <p>Lang in {@code routerconsole.lang} property, else current locale.
     *
     * @param key the translation key
     * @return the translated string
     */
    public String _t(String key) {
        return Translate.getString(key, _context, BUNDLE_NAME);
    }

    /**
     * <p>Static translation method.
     *
     * @param key the translation key
     * @param ctx the I2P app context
     * @return the translated string
     */
    public static String _t(String key, I2PAppContext ctx) {
        return Translate.getString(key, ctx, BUNDLE_NAME);
    }

    /**
     * <p>Translate a string with a parameter
     * This is a lot more expensive than getString(s, ctx), so use sparingly.
     *
     * @param s string to be translated containing {0}
     * The {0} will be replaced by the parameter.
     * Single quotes must be doubled, i.e. ' -&gt; '' in the string.
     * @param o parameter, not translated.
     * To translate parameter also, use _t("foo {0} bar", _t("baz"))
     * Do not double the single quotes in the parameter.
     * Use autoboxing to call with ints, longs, floats, etc.
     * @return the translated string
     */
    public String _t(String s, Object o) {
        return Translate.getString(s, o, _context, BUNDLE_NAME);
    }

    /**
     * <p>Translate a string with two parameters.
     *
     * @param s string to be translated containing {0} and {1}
     * @param o1 substituted for {0}
     * @param o2 substituted for {1}
     * @return the translated string
     * @since 0.9.26
     */
    public String _t(String s, Object o1, Object o2) {
        return Translate.getString(s, o1, o2, _context, BUNDLE_NAME);
    }

    /**
     * <p>translate (ngettext).
     *
     * @param s the singular form
     * @param p the plural form
     * @param n the count for pluralization
     * @param ctx the I2P app context
     * @return the translated string
     * @since 0.9.7
     */
    public static String ngettext(String s, String p, int n, I2PAppContext ctx) {
        return Translate.getString(n, s, p, ctx, BUNDLE_NAME);
    }

    /**
     * <p>translate (ngettext).
     *
     * @param s the singular form
     * @param p the plural form
     * @param n the count for pluralization
     * @return the translated string
     * @since 0.9.47
     */
    public String ngettext(String s, String p, int n) {
        return Translate.getString(n, s, p, _context, BUNDLE_NAME);
    }
}
