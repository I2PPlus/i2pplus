package net.i2p.servlet.filters;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import java.lang.reflect.Proxy;
import java.net.URLDecoder;

import javax.servlet.FilterConfig;

import org.junit.Test;

/**
 * <p>Which webapp the console login filter guards, and what it does in the others.
 * The snark, addressbook, webmail and graph-image webapps are served on the same
 * port as the console, and the session cookie is already path-wide, so a console
 * session is presented to them whether or not they ask for one. These cases pin the
 * scoping: the console's own public paths must not leak into a webapp that merely
 * has a path of the same name, and a webapp must send an unauthenticated browser to
 * the login page that exists, the console's.
 *
 * @since 0.9.72+
 */
public class AuthFilterWebappScopeTest {

    /** <p>Runs the cases; the filter under test holds no router state. */
    public AuthFilterWebappScopeTest() {}

    /**
     * <p>A filter declaration naming the given public paths, the way a webapp's
     * {@code web.xml} does it.
     *
     * @param publicPaths the comma-separated init param, or null for none
     * @return a config the container would hand to {@code init()}
     */
    private static FilterConfig declared(String publicPaths) {
        return (FilterConfig) Proxy.newProxyInstance(AuthFilterWebappScopeTest.class.getClassLoader(),
                                                     new Class<?>[] {FilterConfig.class},
                                                     (proxy, method, args) -> {
            if ("getInitParameter".equals(method.getName())) {
                return args != null && args.length == 1 && "publicPaths".equals(args[0]) ? publicPaths : null;
            }
            if ("getFilterName".equals(method.getName())) {
                return "AuthFilter";
            }
            return null;
        });
    }

    /**
     * <p>A filter as one webapp's descriptor declares it.
     *
     * @param publicPaths the comma-separated public prefixes for that webapp
     * @return the initialized filter
     * @throws Exception if the container's init call fails
     */
    private static AuthFilter filterFor(String publicPaths) throws Exception {
        AuthFilter filter = new AuthFilter();
        filter.init(declared(publicPaths));
        return filter;
    }

    /** <p>The console is the root context, and the root context is not secondary.</p> */
    @Test
    public void testConsoleIsNotSecondary() {
        assertFalse("the root context is the console", AuthFilter.isSecondaryContext(""));
        assertFalse(AuthFilter.isSecondaryContext("/"));
        assertFalse(AuthFilter.isSecondaryContext(null));
    }

    /** <p>Every named context on the console port is a webapp of its own.</p> */
    @Test
    public void testOtherContextsAreSecondary() {
        assertTrue(AuthFilter.isSecondaryContext("/i2psnark"));
        assertTrue(AuthFilter.isSecondaryContext("/susidns"));
        assertTrue(AuthFilter.isSecondaryContext("/susimail"));
        assertTrue(AuthFilter.isSecondaryContext("/imagegen"));
        assertTrue("a plugin's webapp is guarded the same way",
                   AuthFilter.isSecondaryContext("/zirc"));
    }

    /**
     * <p>A webapp has no login page of its own, so it points at the console's and
     * carries the full request URI - context path included - as the redirect.
     */
    @Test
    public void testLoginUrlIsTheConsolePage() {
        assertEquals("/login?redirect=%2Fi2psnark%2F", AuthFilter.loginUrl("/i2psnark/"));
        assertEquals("/login?redirect=%2Fsusidns%2Fsubscriptions",
                     AuthFilter.loginUrl("/susidns/subscriptions"));
        // the console's own, unchanged: its context path is empty
        assertEquals("/login?redirect=%2Fconfigclients", AuthFilter.loginUrl("/configclients"));
        assertEquals("/login", AuthFilter.loginUrl("/"));
        assertEquals("/login", AuthFilter.loginUrl(""));
        assertEquals("/login", AuthFilter.loginUrl(null));
    }

    /**
     * <p>The redirect is a query parameter, so the path is percent-encoded on the way
     * in. Written raw, an {@code &amp;} in a path would end the parameter and drop
     * the rest of the URI, a {@code +} would come back from the container as a space,
     * and a {@code %} would start an escape the container never asked for and read as
     * a malformed parameter. What the login page reads back with
     * {@code getParameter()} - and what {@code LoginServlet} then validates before
     * sending the browser on - is the path the browser asked for.
     *
     * @throws Exception if the parameter could not be decoded
     */
    @Test
    public void testRedirectCarriesThePathItWasGiven() throws Exception {
        String[] paths = {"/i2psnark/", "/netdb", "/search/a&b", "/a+b", "/a%20b",
                          "/a b", "/susidns/ключ"};
        for (String path : paths) {
            String url = AuthFilter.loginUrl(path);
            assertTrue(path + " lost its redirect", url.startsWith("/login?redirect="));
            String param = url.substring("/login?redirect=".length());
            assertFalse(path + " left a second parameter in the URL", param.contains("&"));
            assertEquals("the redirect came back changed for " + path,
                         path, URLDecoder.decode(param, "UTF-8"));
        }
    }

    /**
     * <p>The paths a webapp declares are public in that webapp, and the snark
     * resources are the case that matters - a page that needs a login still loads
     * its stylesheet and icons.
     *
     * @throws Exception if the filter could not be initialized
     */
    @Test
    public void testDeclaredPathsStayPublic() throws Exception {
        AuthFilter filter = filterFor("/.res/, /js/");
        assertTrue(filter.isPublicPath("/.res/expand.css", true));
        assertTrue(filter.isPublicPath("/.res/icons/app.svg", true));
        assertTrue(filter.isPublicPath("/js/refreshStatus.js", true));
    }

    /**
     * <p>The console's exemptions do not travel. A webapp with a {@code /prefs} or
     * an {@code /index.jsp} of its own does not inherit the console's reason for
     * making those public, and neither does a path that merely starts the same way.
     *
     * @throws Exception if the filter could not be initialized
     */
    @Test
    public void testConsoleExemptionsDoNotLeak() throws Exception {
        AuthFilter filter = filterFor("/.res/");
        assertFalse("a webapp's /prefs is not the console's",
                    filter.isPublicPath("/prefs", true));
        assertFalse(filter.isPublicPath("/index.jsp", true));
        assertFalse(filter.isPublicPath("/flags.jsp", true));
        assertFalse("a webapp path under a console public prefix stays protected",
                    filter.isPublicPath("/session/anything", true));
    }

    /**
     * <p>The console keeps its own list whatever a declaration adds, so adding the
     * filter to the other webapps cannot take a public console page away.
     *
     * @throws Exception if the filter could not be initialized
     */
    @Test
    public void testConsoleKeepsItsOwnList() throws Exception {
        AuthFilter filter = filterFor("/.res/");
        assertTrue(filter.isPublicPath("/prefs", false));
        assertTrue(filter.isPublicPath("/login", false));
        assertTrue(filter.isPublicPath("/js/refresh.js", false));
        assertTrue("a declared path is public in the console too",
                   filter.isPublicPath("/.res/expand.css", false));
    }

    /**
     * <p>A filter the container has not initialized declares nothing public, so a
     * webapp that omits the init param guards every path of its own.
     */
    @Test
    public void testUninitializedFilterDeclaresNothing() {
        AuthFilter filter = new AuthFilter();
        assertFalse(filter.isPublicPath("/.res/expand.css", true));
        assertFalse(filter.isPublicPath("/imagegen.js", true));
    }
}
