package net.i2p.servlet.filters;

import java.io.IOException;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import javax.servlet.Filter;
import javax.servlet.FilterChain;
import javax.servlet.FilterConfig;
import javax.servlet.ServletException;
import javax.servlet.ServletRequest;
import javax.servlet.ServletRequestWrapper;
import javax.servlet.ServletResponse;
import javax.servlet.http.HttpServletRequest;
import javax.servlet.http.HttpServletRequestWrapper;
import javax.servlet.http.HttpServletResponse;
import javax.servlet.http.HttpServletResponseWrapper;
import javax.servlet.http.HttpSession;
import org.eclipse.jetty.http.HttpField;
import org.eclipse.jetty.http.HttpFields;
import org.eclipse.jetty.server.Request;
import org.eclipse.jetty.server.Response;
import net.i2p.I2PAppContext;
import net.i2p.util.Log;

/**
 * <p>Adds SameSite=Lax to the cookies a webapp sends, as defense-in-depth behind
 * the Origin check the console applies to state-changing POSTs.
 * <p>Two kinds of cookie, and they leave the router by different doors.
 * <p>A cookie a servlet sets goes out through the servlet response, so wrapping
 * that response catches it: {@link #addSameSite} runs on every {@code Set-Cookie}
 * the webapp writes.
 * <p>The session cookie does not pass through a servlet at all. The Jetty shipped
 * here has no SameSite support - the attribute appears in none of its classes - and
 * its session handler writes the cookie into the container's own response object,
 * not the servlet's, so no response wrapper can see it. It is caught instead by
 * rewriting the headers the container has queued, at the moment the session comes
 * into being: the filter hands the chain a request wrapper whose
 * {@link HttpServletRequest#getSession()} stamps as soon as the session exists,
 * which is before the page writes a byte and so before the headers are committed.
 * A session already created before this filter runs is stamped on entry, and a
 * response already committed is left alone - its headers are on the wire.
 * <p>Register it once per webapp. The console's own descriptor does, and
 * {@code RouterConsoleRunner.initialize()} adds it to every webapp the console
 * starts, plugin wars included, so a plugin that declares no filter of its own is
 * covered anyway.
 */
public class SameSiteCookieFilter implements Filter {
    /** <p>Logger for this class. */
    private static final Log _log = I2PAppContext.getGlobalContext().logManager().getLog(SameSiteCookieFilter.class);

    /**
     * <p>The header a cookie is written into. Matched case-insensitively: the
     * container writes it one way and a servlet is free to write it another.
     */
    private static final String SET_COOKIE_HEADER = "Set-Cookie";

    /**
     * <p>The filter holds no configuration - {@link #init} is a nop and the logger is static - so a
     * bare instance is ready for the container to call {@link #doFilter} on.
     */
    public SameSiteCookieFilter() {}

    @Override
    public void init(FilterConfig filterConfig) throws ServletException { /* nop */ }

    @Override
    public void doFilter(ServletRequest request, ServletResponse response,
                         FilterChain chain)
            throws IOException, ServletException {
        HttpServletRequest httpRequest = (HttpServletRequest) request;
        HttpServletResponse httpResponse = (HttpServletResponse) response;

        // A session the container minted before this filter was reached has its
        // cookie queued already.
        hardenContainerCookies(httpRequest);

        HttpServletResponse wrapped = new HttpServletResponseWrapper(httpResponse) {
            @Override
            public void addHeader(String name, String value) {
                if (name != null && name.equalsIgnoreCase("Set-Cookie")) {
                    if (_log.shouldDebug()) {_log.debug("Set-Cookie header: " + value);}
                    String withSameSite = addSameSite(value);
                    if (!withSameSite.equals(value)) {
                        if (_log.shouldDebug()) {_log.debug("Added SameSite to: " + withSameSite);}
                        value = withSameSite;
                    }
                }
                super.addHeader(name, value);
            }

            @Override
            public void setHeader(String name, String value) {
                if (name != null && name.equalsIgnoreCase("Set-Cookie")) {
                    if (_log.shouldDebug()) {_log.debug("Set-Cookie header (set): " + value);}
                    String withSameSite = addSameSite(value);
                    if (!withSameSite.equals(value)) {
                        if (_log.shouldDebug()) {_log.debug("Added SameSite to: " + withSameSite);}
                        value = withSameSite;
                    }
                }
                super.setHeader(name, value);
            }
        };

        chain.doFilter(new SessionCookieRequest(httpRequest), wrapped);
    }

    /**
     * <p>Adds SameSite to the cookies the container has queued for this request's
     * response, the session cookie above all.
     * <p>Done through the container's response object rather than the servlet's,
     * because that is where the session handler writes the cookie. The rewrite is
     * skipped once the response is committed: the headers have been written by then
     * and editing the queue changes nothing.
     *
     * @param request the request being filtered, a wrapper or the container's own
     */
    static void hardenContainerCookies(HttpServletRequest request) {
        Request base = containerRequest(request);
        if (base == null) {
            return;
        }
        Response response = base.getResponse();
        if (response.isCommitted()) {
            return;
        }
        HttpFields fields = response.getHttpFields();
        List<String> cookies = null;
        boolean changed = false;
        for (HttpField field : fields) {
            if (!SET_COOKIE_HEADER.equalsIgnoreCase(field.getName())) {
                continue;
            }
            String value = field.getValue();
            String hardened = addSameSite(value);
            if (cookies == null) {
                cookies = new ArrayList<>(4);
            }
            cookies.add(hardened);
            if (!hardened.equals(value)) {
                changed = true;
            }
        }
        if (!changed) {
            return;
        }
        // All of them are replaced in one pass: remove() takes every Set-Cookie
        // with it, so patching one at a time would drop the cookies queued before
        // the one being rewritten.
        fields.remove(SET_COOKIE_HEADER);
        for (String cookie : cookies) {
            fields.add(SET_COOKIE_HEADER, cookie);
        }
    }

    /**
     * <p>The container's request behind any wrappers another filter put on it.
     *
     * @param request the request this filter was handed
     * @return Jetty's own request, or null if this is not running under it
     */
    private static Request containerRequest(HttpServletRequest request) {
        ServletRequest rv = request;
        while (rv instanceof ServletRequestWrapper) {
            rv = ((ServletRequestWrapper) rv).getRequest();
        }
        return rv instanceof Request ? (Request) rv : null;
    }

    /**
     * <p>The Set-Cookie value with {@code SameSite=Lax} added, unless the value
     * already names a SameSite attribute of its own.
     *
     * <p>The attribute is looked for case-insensitively, and that fold names a
     * locale instead of following the machine's. A cookie attribute name is
     * case-insensitive on the wire, so a servlet is free to write it in caps,
     * and "SAMESITE" folds under a Turkish default locale to a dotless ı: the
     * attribute goes unseen, a second one is appended after it, and a browser
     * keeps the last SameSite in a cookie - so this filter's Lax quietly
     * replaces the webapp's None.
     *
     * @param value the Set-Cookie value as the servlet wrote it
     * @return the value to send, with the attribute added when it was missing
     * @since 0.9.72+
     */
    public static String addSameSite(String value) {
        if (value.toLowerCase(Locale.US).contains("samesite")) {return value;}
        return value + "; SameSite=Lax";
    }

    /**
     * <p>Hands out the session and then stamps the cookie the container queued for
     * it.
     * <p>The session is created on demand, usually by the page's implicit session
     * object, and the container writes its cookie at that moment - not when the
     * filter chain starts. Stamping on the request's own {@code getSession()} is
     * what puts the rewrite between the cookie and the first byte of the body,
     * which is the only window in which the queued headers still reach the wire.
     *
     * @since 0.9.72+
     */
    private static class SessionCookieRequest extends HttpServletRequestWrapper {

        /**
         * <p>Wraps the request the filter is passing down the chain.
         *
         * @param request the request to delegate to
         */
        SessionCookieRequest(HttpServletRequest request) {
            super(request);
        }

        /**
         * <p>The session, created if there is none, with the container's cookie for
         * it stamped before it is sent.
         *
         * @return the session, never null
         */
        @Override
        public HttpSession getSession() {
            HttpSession rv = super.getSession();
            hardenContainerCookies(this);
            return rv;
        }

        /**
         * <p>The session, with the container's cookie for it stamped whenever one
         * exists to send.
         *
         * @param create true to make a session if the request has none
         * @return the session, or null if there is none and none was created
         */
        @Override
        public HttpSession getSession(boolean create) {
            HttpSession rv = super.getSession(create);
            if (rv != null) {
                hardenContainerCookies(this);
            }
            return rv;
        }
    }

    @Override
    public void destroy() { /* nop */ }
}
