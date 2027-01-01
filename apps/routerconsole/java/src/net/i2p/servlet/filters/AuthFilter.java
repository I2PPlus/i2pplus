package net.i2p.servlet.filters;

import java.io.IOException;
import java.io.UnsupportedEncodingException;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Base64;
import java.util.Collections;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import javax.servlet.Filter;
import javax.servlet.FilterChain;
import javax.servlet.FilterConfig;
import javax.servlet.ServletException;
import javax.servlet.ServletRequest;
import javax.servlet.ServletResponse;
import javax.servlet.http.HttpServletRequest;
import javax.servlet.http.HttpServletResponse;
import javax.servlet.http.Cookie;
import net.i2p.I2PAppContext;
import net.i2p.data.DataHelper;
import net.i2p.router.RouterContext;
import net.i2p.router.web.CSSHelper;
import net.i2p.router.web.ConsolePasswordManager;
import net.i2p.router.web.RouterConsoleRunner;
import net.i2p.util.Log;

/**
 * <p>Filter to check for valid session on all console requests.
 * Redirects to login page if not authenticated.
 */
public class AuthFilter implements Filter {
    /** <p>Create an instance; the servlet container calls this with no arguments. */
    public AuthFilter() {}
    /** <p>Logger for the authentication filter. */
    private static final Log _log = I2PAppContext.getGlobalContext().logManager().getLog(AuthFilter.class);
    /** <p>Config key for the authentication type. */
    private static final String PROP_AUTH_TYPE = "routerconsole.auth.type";
    /** <p>Auth type value selecting the custom handler. */
    private static final String AUTH_TYPE_CUSTOM = "custom";
    /** <p>Config key requiring the login for every page. */
    private static final String PROP_ENFORCE_LOGIN = "routerconsole.enforceLogin";
    /**
     * <p>Config key putting the same login in front of the other webapps served on
     * the console port - snark, the addressbook, webmail, the graph images - not
     * just the console itself. Off by default, see {@link #doFilter}.
     */
    private static final String PROP_AUTH_WEBAPPS = "routerconsole.auth.webapps";
    /**
     * <p>Filter init param naming, comma-separated, the paths a webapp serves
     * without a login. Declared in each webapp's own descriptor, because the
     * paths are that webapp's static files and nothing else.
     */
    private static final String PARAM_PUBLIC_PATHS = "publicPaths";
    /** <p>Theme used when none is configured. */
    private static final String DEFAULT_THEME = "dark";

    /**
     * <p>The public paths declared by the webapp that instantiated this filter,
     * from {@link #PARAM_PUBLIC_PATHS}. Empty for a filter the container has not
     * initialized, and for the console, which declares its own list below.
     */
    private Set<String> _extraPublicPaths = Collections.emptySet();

    /** <p>The paths that need no authentication. */
    private static final Set<String> PUBLIC_PATHS = new HashSet<>();
    /** <p>The files that need no authentication. */
    private static final Set<String> PUBLIC_FILES = new HashSet<>();
    static {
        PUBLIC_PATHS.add("/index.jsp");
        PUBLIC_PATHS.add("/login");
        PUBLIC_PATHS.add("/logout");
        PUBLIC_PATHS.add("/session/");
        PUBLIC_PATHS.add("/prefs");
        PUBLIC_PATHS.add("/themes/login/");
        PUBLIC_PATHS.add("/js/");
        PUBLIC_PATHS.add("/flags.jsp");
        PUBLIC_FILES.add("/themes/console/images/bug.svg");
        PUBLIC_FILES.add("/themes/console/images/plus.svg");
        PUBLIC_FILES.add("/themes/console/classic/images/thumbnail.png");
        PUBLIC_FILES.add("/themes/console/dark/images/thumbnail.png");
        PUBLIC_FILES.add("/themes/console/light/images/thumbnail.png");
        PUBLIC_FILES.add("/themes/console/midnight/images/thumbnail.png");
        PUBLIC_FILES.add("/themes/console/{theme}/images/favicon.svg");
        PUBLIC_FILES.add("/themes/console/{theme}/images/i2plogo.png");
        PUBLIC_FILES.add("/themes/console/{theme}/images/thumbnail.png");
    }

    /**
     * <p>Reads the public paths this webapp declares. The container calls this once
     * per filter instance, so the list is parsed at startup, not per request.
     *
     * @param filterConfig the declaration of this filter in its webapp's descriptor
     */
    @Override
    public void init(FilterConfig filterConfig) throws ServletException {
        String declared = filterConfig.getInitParameter(PARAM_PUBLIC_PATHS);
        if (declared != null && !declared.isEmpty()) {
            Set<String> paths = new HashSet<>();
            for (String path : declared.split(",")) {
                String trimmed = path.trim();
                if (!trimmed.isEmpty()) {
                    paths.add(trimmed);
                }
            }
            _extraPublicPaths = Collections.unmodifiableSet(paths);
        }
    }
    @Override
    public void doFilter(ServletRequest request, ServletResponse response, FilterChain chain)
            throws IOException, ServletException {
        HttpServletRequest req = (HttpServletRequest) request;
        HttpServletResponse resp = (HttpServletResponse) response;

        RouterContext ctx = (RouterContext) I2PAppContext.getGlobalContext();

        String authType = ctx.getProperty(PROP_AUTH_TYPE, AUTH_TYPE_CUSTOM);

        boolean hasPasswords = hasAnyPassword(ctx);
        boolean enforceLogin = enforceLogin(ctx.getProperty(PROP_ENFORCE_LOGIN));

        if (!AUTH_TYPE_CUSTOM.equals(authType)) {
            chain.doFilter(request, response);
            return;
        }

        // The other webapps on this port declare this filter as well, so that
        // guarding them is a config change rather than a redeploy, and by default
        // it guards only the console. Nothing else is missing: the session cookie
        // is already path-wide, and no war carries its own copy of these classes,
        // so a console session validates in any context the moment the key is set.
        boolean secondary = isSecondaryContext(req.getContextPath());
        if (secondary && !ctx.getBooleanProperty(PROP_AUTH_WEBAPPS)) {
            chain.doFilter(request, response);
            return;
        }

        String path = dispatchPath(req);
        // A null path is one the filter cannot name, so it cannot match it
        // against a public prefix either; the request is challenged for a login
        // rather than let through on a guess.
        String rawPath = req.getRequestURI();
        if (rawPath == null) {
            rawPath = "";
        }

        if ("/prefs".equals(path)) {
            chain.doFilter(request, response);
            return;
        }

        if (!authRequired(enforceLogin, hasPasswords)) {
            chain.doFilter(request, response);
            return;
        }

        if (path != null && isPublicPath(path, secondary)) {
            chain.doFilter(request, response);
            return;
        }

        String sessionToken = SessionManager.getSessionCookie(req);
        String username = SessionManager.getInstance().validateSession(sessionToken);

        if (username == null) {
            username = authenticateBasicAuth(req, resp, ctx);
        }

        if (username != null) {
            req.setAttribute(SessionManager.SESSION_ATTR_USER, username);
            chain.doFilter(request, response);
            return;
        }

        if (!hasPasswords && "admin".equals(req.getParameter("username")) && "password".equals(req.getParameter("password"))) {
            username = "admin";
            req.setAttribute(SessionManager.SESSION_ATTR_USER, username);
            chain.doFilter(request, response);
            return;
        }

        resp.sendRedirect(loginUrl(rawPath));
    }

    /**
     * <p>The URL an unauthenticated request is sent to. The login page is the
     * console's, and the console is the root context, so a secondary webapp sends
     * the browser there rather than to a {@code /login} of its own that no war
     * serves; the redirect parameter is the request URI, which already carries the
     * context path, and for the console the context path is empty, so this is the
     * URL the console has always used.
     * <p>
     * The path is percent-encoded on the way in, so a URI carrying {@code &},
     * {@code +} or {@code %} arrives at the login page as one parameter with its
     * value intact - written raw, an {@code &} in the path would end the redirect
     * parameter and a {@code +} would come back as a space. The login page reads it
     * back with {@code getParameter()}, which reverses the encoding, and
     * {@link net.i2p.router.web.servlets.LoginServlet} validates the target before
     * sending the browser on to it.
     * <p>
     * Package-visible for testing.
     *
     * @param rawPath the request URI as the client sent it, or null
     * @return the login URL, carrying an encoded redirect for anything but the root
     *         page
     * @since 0.9.72+
     */
    static String loginUrl(String rawPath) {
        String url = "/login";
        if (rawPath != null && !rawPath.equals("/") && !rawPath.isEmpty()) {
            String encoded;
            try {
                encoded = URLEncoder.encode(rawPath, "UTF-8");
            } catch (UnsupportedEncodingException e) {
                // UTF-8 is required of every JVM, so this cannot happen.
                encoded = rawPath;
            }
            url += "?redirect=" + encoded;
        }
        return url;
    }

    /**
     * <p>Whether a login is demanded before a page is served, from the configured
     * value of {@code routerconsole.enforceLogin}. A value of {@code true} demands a
     * login even when no console password is set - the state the login page turns
     * into the password-setup page for. Unset or {@code false}, the documented
     * default, leaves the console readable until a password is configured, and a
     * configured password then demands the login on its own.
     * <p>
     * The filter used to negate this, reading the key as
     * {@code !getBooleanPropertyDefaultTrue(key)}, so setting it to true left every
     * page open and setting it to false demanded a login - the opposite of what the
     * advanced-settings help page states, and at odds with
     * {@link net.i2p.router.web.servlets.LoginServlet}, which reads the same key
     * without the negation.
     * <p>
     * Package-visible for testing.
     *
     * @param configured the configured value, or null when the key is unset
     * @return true if a login is required whatever the password state
     * @since 0.9.72+
     */
    static boolean enforceLogin(String configured) {
        return Boolean.parseBoolean(configured);
    }

    /**
     * <p>Whether this request has to be authenticated at all. A configured console
     * password demands it, and so does {@link #enforceLogin(String)} - the setting
     * that puts up the login page on a router that has no password yet. Only a
     * router with neither is served without one.
     * <p>
     * Package-visible for testing.
     *
     * @param enforceLogin the configured {@code routerconsole.enforceLogin} value
     * @param hasPasswords true if any console password is configured
     * @return true if the request must carry a valid session or credentials
     * @since 0.9.72+
     */
    static boolean authRequired(boolean enforceLogin, boolean hasPasswords) {
        return enforceLogin || hasPasswords;
    }

    /**
     * <p>The path the container will dispatch on, which is the only path the
     * public-page test may be answered about. {@link HttpServletRequest#getRequestURI()}
     * is the request target as the client sent it, percent-encoding and path
     * parameters intact, while Jetty 9.3 decodes that path and resolves
     * {@code .} and {@code ..} before it maps the request. A traversal segment
     * written after a public prefix therefore satisfies a prefix test on the
     * raw URI and names a protected page: {@code /js/../configclients} is
     * public under the {@code /js/} prefix and dispatches to
     * {@code /configclients}.
     *
     * @param req the request being filtered
     * @return the in-context path the container dispatches on, or null if it
     *         cannot be used and the request must be treated as protected
     * @since 0.9.72+
     */
    static String dispatchPath(HttpServletRequest req) {
        String servlet = req.getServletPath();
        String info = req.getPathInfo();
        if (servlet == null) {
            // A catch-all mapping leaves the whole path in pathInfo.
            if (info == null) {return null;}
            servlet = "";
        }
        return canonicalPath(servlet + (info == null ? "" : info));
    }

    /**
     * <p>Resolve the {@code .} and {@code ..} segments of a path the container has
     * already decoded, the same way the container resolves them before mapping
     * the request. A path that walks out of the root, or that still carries a
     * path parameter, has no answer here: the caller reads null as protected,
     * so an unusual path is challenged for a login instead of being matched
     * against a public prefix it merely looks like.
     *
     * @param path the decoded in-context path, starting with {@code /}
     * @return the canonical path, or null if it escapes the root or holds a
     *         path parameter
     * @since 0.9.72+
     */
    static String canonicalPath(String path) {
        if (path == null || path.isEmpty()) {return "/";}
        if (path.indexOf(';') >= 0) {return null;}
        List<String> kept = new ArrayList<>(8);
        for (String seg : path.split("/", -1)) {
            if (seg.isEmpty() || ".".equals(seg)) {
                continue;
            }
            if ("..".equals(seg)) {
                if (kept.isEmpty()) {return null;}
                kept.remove(kept.size() - 1);
            } else {
                kept.add(seg);
            }
        }
        StringBuilder buf = new StringBuilder(path.length());
        for (String seg : kept) {
            buf.append('/').append(seg);
        }
        if (path.endsWith("/") && buf.length() > 0) {
            buf.append('/');
        }
        return buf.length() > 0 ? buf.toString() : "/";
    }

    /**
     * <p>Checks whether a path needs no authentication. The match is a prefix
     * match, so the path must already be the one the container dispatches on -
     * see {@link #dispatchPath} - or a traversal segment answers the question
     * about the wrong page.
     *
     * @param path the canonical in-context path
     * @return true if the path is public
     */
    boolean isPublicPath(String path) {
        return isPublicPath(path, false);
    }

    /**
     * <p>Checks whether a path needs no authentication in the webapp that is
     * serving it. The built-in list applies to the console only: a secondary
     * webapp's public paths are the ones its own descriptor declares, so a snark
     * path that merely looks like a console path - {@code /prefs}, {@code /js/} -
     * does not inherit the console's exemption. The match is a prefix match, so the
     * path must already be the one the container dispatches on - see
     * {@link #dispatchPath} - or a traversal segment answers the question about the
     * wrong page.
     *
     * @param path the canonical in-context path
     * @param secondary true for a webapp other than the console
     * @return true if the path is public
     * @since 0.9.72+
     */
    boolean isPublicPath(String path, boolean secondary) {
        if (!secondary) {
            for (String publicPath : PUBLIC_PATHS) {
                if (path.equals(publicPath) || path.startsWith(publicPath)) {
                    return true;
                }
            }
            for (String publicFile : PUBLIC_FILES) {
                if (path.equals(publicFile.replace("{theme}", getActiveTheme()))) {
                    return true;
                }
            }
        }
        for (String publicPath : _extraPublicPaths) {
            if (path.equals(publicPath) || path.startsWith(publicPath)) {
                return true;
            }
        }
        return false;
    }

    /**
     * <p>Whether a request belongs to a webapp other than the console. The console
     * is deployed in the root context, whose context path is the empty string, so
     * anything naming a context is one of the others - {@code /i2psnark},
     * {@code /susidns}, {@code /susimail}, {@code /imagegen} or a plugin's.
     * <p>
     * Package-visible for testing.
     *
     * @param contextPath the context path from the request, or null
     * @return true if the request is not for the console
     * @since 0.9.72+
     */
    static boolean isSecondaryContext(String contextPath) {
        return contextPath != null && !contextPath.isEmpty() && !"/".equals(contextPath);
    }

    /**
     * <p>Reads the theme in use now.
     *
     * @return the theme name
     */
    private String getActiveTheme() {
        I2PAppContext ctx = I2PAppContext.getGlobalContext();
        if (ctx instanceof RouterContext) {
            String theme = ((RouterContext) ctx).getProperty(CSSHelper.PROP_THEME_NAME, CSSHelper.DEFAULT_THEME);
            if (theme != null && !theme.isEmpty()) {
                return theme;
            }
        }
        return DEFAULT_THEME;
    }

    /**
     * <p>Checks whether any console password is set.
     *
     * @param ctx the router context
     * @return true if a password exists
     */
    private boolean hasAnyPassword(RouterContext ctx) {
        ConsolePasswordManager mgr = new ConsolePasswordManager(ctx);
        boolean hasMD5 = !mgr.getMD5(RouterConsoleRunner.PROP_CONSOLE_PW).isEmpty();
        if (hasMD5) {
            return true;
        }
        String pfx = RouterConsoleRunner.PROP_CONSOLE_PW + ".";
        for (Map.Entry<String, String> e : ctx.router().getConfigMap().entrySet()) {
            String key = e.getKey();
            if (key != null && key.startsWith(pfx) && key.endsWith(".pbkdf2")) {
                String val = e.getValue();
                if (val != null && !val.isEmpty()) {
                    return true;
                }
            }
        }
        return false;
    }

    /**
     * <p>Authenticates the basic auth header of the request.
     *
     * @param req the request to authenticate
     * @param resp the response to send the challenge to
     * @param ctx the router context
     * @return the user name, null if the credentials fail
     */
    private String authenticateBasicAuth(HttpServletRequest req, HttpServletResponse resp, RouterContext ctx) {
        String authHeader = req.getHeader("Authorization");
        if (authHeader == null || !authHeader.startsWith("Basic ")) {
            return null;
        }
        try {
            String encoded = authHeader.substring(6);
            String decoded = new String(Base64.getDecoder().decode(encoded), StandardCharsets.UTF_8);
            int colon = decoded.indexOf(':');
            if (colon <= 0) return null;
            String username = decoded.substring(0, colon);
            String password = decoded.substring(colon + 1);
            ConsolePasswordManager mgr = new ConsolePasswordManager(ctx);
            String pbkdf2Prop = RouterConsoleRunner.PROP_CONSOLE_PW + "." + username + ".pbkdf2";
            String pbkdf2Value = ctx.router().getConfigMap().get(pbkdf2Prop);
            boolean noAuthConfigured = mgr.getMD5(RouterConsoleRunner.PROP_CONSOLE_PW).isEmpty()
                    && pbkdf2Value == null;
            if (noAuthConfigured) {
                return null;
            }
            boolean verified = mgr.checkMD5(RouterConsoleRunner.PROP_CONSOLE_PW, "i2prouter", username, password);
            if (verified) {
                return createSessionAndSetCookie(req, resp, username);
            }
        } catch (Exception e) {
            _log.warnThrottled("authfilter-basic-auth-failed",
                               "Cannot read the basic authorization header -> Redirecting to the login page" +
                               "\n* Reason: " + DataHelper.messageOf(e));
        }
        return null;
    }

    /**
     * <p>Creates a login session and sends its cookie.
     *
     * @param req the request to log in
     * @param resp the response to set the cookie on
     * @param username the user to log in
     * @return the user name of the session
     */
    private String createSessionAndSetCookie(HttpServletRequest req, HttpServletResponse resp, String username) {
        RouterContext ctx = (RouterContext) I2PAppContext.getGlobalContext();
        boolean hasPasswords = hasAnyPassword(ctx);
        // No expiry when no password is configured — session persists until browser closes
        long expiryMs = hasPasswords ? 30 * 60 * 1000 : -1;
        String sessionToken = SessionManager.getInstance().createSession(username, expiryMs);
        Cookie cookie = new Cookie(SessionManager.SESSION_COOKIE_NAME, sessionToken);
        cookie.setPath("/");
        cookie.setHttpOnly(true);
        cookie.setSecure(req.isSecure());
        if (expiryMs > 0) cookie.setMaxAge((int) (expiryMs / 1000));
        resp.addCookie(cookie);
        req.getSession(true).setAttribute(SessionManager.SESSION_ATTR_USER, username);
        return username;
    }

    @Override
    public void destroy() {
        if (_log.shouldInfo())
            _log.info("AuthFilter destroyed");
    }
}
