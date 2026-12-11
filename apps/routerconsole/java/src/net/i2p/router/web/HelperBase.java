package net.i2p.router.web;

import java.io.Writer;
import net.i2p.router.RouterContext;
import net.i2p.util.Log;

/**
 * <p>Base helper class for JSP helper beans.
 * Provides common functionality for router context access,
 * translation services, and UI helper methods.
 */
public abstract class HelperBase {
    /**
     * <p>
     * Constructor for JSP helper beans; a subclass calls the constructor taking its context and translator.
     */

    public HelperBase() {}

    /** <p>The router context. */
    protected RouterContext _context;
    /** <p>The writer for output. */
    protected Writer _out;
    /** <p>The log instance. */
    protected Log _log;

    /**
     * <p>Property key for advanced mode.
     * @since 0.9.33
     */
    public static final String PROP_ADVANCED = "routerconsole.advanced";
    /**
     * <p>Checked attribute for HTML checkboxes.
     * @since 0.9.33
     */
    public static final String CHECKED = " checked ";
    /**
     * <p>Selected attribute for HTML select options.
     * @since 0.9.43
     */
    public static final String SELECTED = " selected ";

    /**
     * <p>Configure this bean to query a particular router context.
     *
     * @param contextId beginning few characters of the routerHash, or null to pick
     *                  the first one we come across.
     */
    public void setContextId(String contextId) {
        try {
            _context = ContextHelper.getContext(contextId);
            _log = _context.logManager().getLog(getClass());
        } catch (Throwable t) {_log.error("Error in helper", t);}
    }

    /**
     * <p>Check if advanced mode is enabled.
     * @return true if advanced mode is enabled
     * @since 0.9.9
     */
    public boolean isAdvanced() {
        return _context.getBooleanProperty(PROP_ADVANCED);
    }

    /**
     * <p>Store the writer for output.
     * Renamed from setWriter, we really don't want setFoo(non-String)
     * to prevent {@code jsp.error.beans.property.conversion} 500 error for ?writer=foo.
     * @param out the writer to store
     * @since 0.8.2
     */
    public void storeWriter(Writer out) { _out = out; }

    /**
     * <p>Get the checked attribute for a boolean property.
     * @param prop the property name, must default to false
     * @return non-null, either "" or " checked "
     * @since 0.9.24 consolidated from various helpers
     */
    protected String getChecked(String prop) {
        if (_context.getBooleanProperty(prop)) {return CHECKED;}
        return "";
    }

    /**
     * <p>Translate a string.
     * @param s the string to translate
     * @return the translated string
     */
    public String _t(String s) {
        return Messages.getString(s, _context);
    }

    /**
     * <p>Translate a string with a parameter.
     * This is a lot more expensive than _t(s), so use sparingly.
     *
     * @param s string to be translated containing {0}
     *          The {0} will be replaced by the parameter.
     *          Single quotes must be doubled, i.e. ' -&gt; '' in the string.
     * @param o parameter, not translated.
     *          To translate parameter also, use _t("foo {0} bar", _t("baz"))
     *          Do not double the single quotes in the parameter.
     *          Use autoboxing to call with ints, longs, floats, etc.
     * @return the translated string
     */
    public String _t(String s, Object o) {
        return Messages.getString(s, o, _context);
    }

    /**
     * <p>Translate a string with two parameters.
     * @param s string to be translated containing {0} and {1}
     * @param o substituted for {0} in the string to be translated
     * @param o2 substituted for {1} in the string to be translated
     * @return the translated string
     * @since 0.7.14
     */
    public String _t(String s, Object o, Object o2) {
        return Messages.getString(s, o, o2, _context);
    }

    /**
     * <p>Translate a string with plural forms (ngettext).
     * @param s singular message key, used when n is 1
     * @param p plural message key, used when n is not 1
     * @param n the count to determine which form to use
     * @return the translated string
     * @since 0.7.14
     */
    public String ngettext(String s, String p, int n) {
        return Messages.getString(n, s, p, _context);
    }

    /**
     * <p>Mark a string for extraction by xgettext and translation.
     * Use this only in static initializers.
     * It does not translate!
     * @param s the string to mark
     * @return s, unchanged and untranslated
     */
    public static String _x(String s) {
        return s;
    }
}
