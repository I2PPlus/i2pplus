package net.i2p.servlet.filters;

import java.util.ArrayList;
import java.util.Collections;
import java.util.Enumeration;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.regex.Pattern;

import javax.servlet.http.HttpServletRequest;
import javax.servlet.http.HttpServletRequestWrapper;

import net.i2p.I2PAppContext;
import net.i2p.util.Log;
import net.i2p.util.SystemVersion;

/**
 * <p>Request wrapper to prevent XSS attacks.
 *
 * @since 0.9.14
 */
public class XSSRequestWrapper extends HttpServletRequestWrapper {
    /**
     * <p>Whitelist of characters allowed in a parameter value, adapted from the
     * OWASP ESAPI validation patterns.
     *
     * See also: <a href="https://github.com/ESAPI/esapi-java-legacy/blob/develop/configuration/esapi/ESAPI.properties">ESAPI.properties</a>
     */
    private static final String NON_WIN_PATTERN = "^[\\p{L}\\p{Nd}.,:\\-\\/+=~\\[\\]?@_ \r\n]*$";
    /** <p>As above, with backslash added for Windows paths. */
    private static final String WIN_PATTERN     = "^[\\p{L}\\p{Nd}.,:\\-\\/+=~\\[\\]?@_ \r\n\\\\]*$";
    /** <p>Compiled whitelist for parameter values. */
    private static final Pattern parameterValuePattern = Pattern.compile(SystemVersion.isWindows() ? WIN_PATTERN : NON_WIN_PATTERN);
    /** <p>Whitelist for header values, ASCII letters and common punctuation. */
    private static final Pattern headerValuePattern = Pattern.compile("^[a-zA-Z0-9()\\-=\\*\\.\\?;,+\\/:&_ \"]*$");
    /** <p>Parameter prefix marking a value to pass through unfiltered. */
    private static final String NOFILTER = "nofilter_";

    /**
     * <p>Wraps a request so its parameters and headers are filtered of XSS payloads.
     *
     * @param servletRequest the request being wrapped, whose parameters and headers are filtered
     */
    public XSSRequestWrapper(HttpServletRequest servletRequest) {
        super(servletRequest);
    }

    /**
     * <p>Parameter names starting with "nofilter_" will not be filtered.
     * @return the parameter values
     */
    @Override
    public String[] getParameterValues(String parameter) {
        String[] values = super.getParameterValues(parameter);
        if (parameter.startsWith(NOFILTER))
            return values;

        if (values == null) {
            return null;
        }

        int count = values.length;
        String[] encodedValues = new String[count];
        int good = 0;
        for (int i = 0; i < count; i++) {
            String value = values[i];
            String v2 = stripXSS(value, parameterValuePattern);
            if (v2 != null) {
                encodedValues[good++] = v2;
            } else if (value != null) {
                Log log = I2PAppContext.getGlobalContext().logManager().getLog(XSSRequestWrapper.class);
                if (log.shouldWarn()) {
                    log.warn("URL \"" + getServletPath() + "\" Stripped param \"" +
                             parameter + "\" : \"" + value + '"');
                }
            }
        }
        if (good <= 0)
            return null;
        if (good < count) {
            // shrink array
            String[] rv = new String[good];
            System.arraycopy(encodedValues, 0, rv, 0, good);
            encodedValues = rv;
        }
        return encodedValues;
    }

    /**
     * <p>Parameter names starting with "nofilter_" will not be filtered.
     * @return the value submitted for this parameter once it has been checked
     *         against the whitelist, or null if the parameter is absent or its
     *         value did not match and was dropped
     */
    @Override
    public String getParameter(String parameter) {
        String value = super.getParameter(parameter);
        if (parameter.startsWith(NOFILTER))
            return value;
        String rv = stripXSS(value, parameterValuePattern);
        if (value != null && rv == null) {
            Log log = I2PAppContext.getGlobalContext().logManager().getLog(XSSRequestWrapper.class);
            if (log.shouldWarn()) {
                log.warn("URL \"" + getServletPath() + "\" Stripped param \"" +
                         parameter + "\" : \"" + value + '"');
            }
        }
        return rv;
    }

    /**
     * <p>The parameter names that still have a value.
     * <p>
     * A value that fails the whitelist is dropped, so a name can be present in the
     * request and have nothing to read. Enumerating it and then reading it gives
     * null, which callers that compare the value do not expect, so the name is left
     * out here and the two accessors agree.
     *
     * @return the names of the parameters that survived filtering, non-null
     * @since 0.9.72+
     */
    @Override
    public Enumeration<String> getParameterNames() {
        Enumeration<String> names = super.getParameterNames();
        if (names == null)
            return Collections.emptyEnumeration();
        List<String> rv = new ArrayList<>(16);
        while (names.hasMoreElements()) {
            String name = names.nextElement();
            if (name.startsWith(NOFILTER) || hasFilteredValue(name))
                rv.add(name);
        }
        return Collections.enumeration(rv);
    }

    /**
     * <p>Whether a parameter still has a usable value once the whitelist has run.
     * Checked without the warning the accessor logs, so listing the names does not
     * report the same dropped parameter twice.
     *
     * @param name the parameter to check
     * @return true if at least one value survived filtering
     */
    private boolean hasFilteredValue(String name) {
        String[] values = super.getParameterValues(name);
        if (values == null)
            return false;
        for (String value : values) {
            if (stripXSS(value, parameterValuePattern) != null)
                return true;
        }
        return false;
    }

    /**
     * <p>Parameter names starting with "nofilter_" will not be filtered.
     * @return the parameter map
     */
    @Override
    public Map<String, String[]> getParameterMap() {
        Map<String, String[]> rv = new HashMap<>();
        for (Enumeration<String> keys = getParameterNames(); keys.hasMoreElements(); ) {
             String k = keys.nextElement();
             String[] v = getParameterValues(k);
             if (v != null)
                 rv.put(k, v);
        }
        return Collections.unmodifiableMap(rv);
    }

    /**
     * <p>Header with XSS patterns stripped.
     *
     * @return the value of the named header once it has been checked against the
     * whitelist, or null if the header is absent or its value did not
     * match and was dropped
     */
    @Override
    public String getHeader(String name) {
        String value = super.getHeader(name);
        String rv = stripXSS(value, headerValuePattern);
        if (value != null && rv == null) {
            Log log = I2PAppContext.getGlobalContext().logManager().getLog(XSSRequestWrapper.class);
            log.logAlways(Log.WARN, "URL \"" + getServletPath() + "\" Stripped header \"" + name + "\" : \"" + value + '"');
        }
        return rv;
    }

    /**
     * <p>Removes cross-site scripting constructs from a value.
     *
     * @param value the value to clean
     * @param whitelistPattern characters that are always safe
     * @return the value to use
     */
    private static String stripXSS(String value, Pattern whitelistPattern) {
        if (value != null) {
            // Remove bad parameters entirely.
            // NOTE: This doesn't consider whether null is acceptable.
            if (!whitelistPattern.matcher(value).matches()) {
                value = null;
            }
        }
        return value;
    }
}
