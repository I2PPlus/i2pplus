package net.i2p.router.web.helpers;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import org.junit.Test;

/**
 * <p>What the console tells a browser to cache.
 *
 * <p>Two defects, both read off the live console. Every admin page answered with
 * {@code Cache-Control: private, no-cache, max-age=2628000} - a no-cache response is
 * never served fresh, so the thirty-day max-age was dead weight on the header line a
 * reader or a proxy consults, and no dynamic page carries an ETag or Last-Modified,
 * so the revalidation the header demands cannot end in a 304 either. And the branch
 * for cacheable resources tested {@code uri.contains("js")}, which every {@code .jsp}
 * path satisfies: {@code /config.jsp} and {@code /xhrcontrol.jsp} were declared
 * immutable for thirty days.
 *
 * @since 0.9.72+
 */
public class CacheHeaderDecisionTest {

    /** <p>Runs the header decisions; it holds no state. */
    public CacheHeaderDecisionTest() {}

    /**
     * <p>An admin page is never served stale, and its header says exactly that - one
     * directive, not a pair that cancels itself.
     */
    @Test
    public void adminPagesAreNotCachedFresh() {
        String[] pages = {"/config", "/config.jsp", "/configadvanced", "/xhrcontrol.jsp",
                          "/stats", "/logs", "/tunnels", "/peers", "/home", "/"};
        for (String page : pages) {
            assertEquals(page, CacheHeaderHelper.NO_CACHE, CacheHeaderHelper.forUri(page));
        }
    }

    /**
     * <p>The old substring test for cacheable content matched every .jsp path, so a
     * page requested with its extension was immutable for a month. A suffix test is
     * what names a script or a stylesheet.
     */
    @Test
    public void aJspIsNotAStaticResource() {
        assertFalse(CacheHeaderHelper.forUri("/config.jsp").contains("immutable"));
        assertFalse(CacheHeaderHelper.forUri("/xhrcontrol.jsp").contains("immutable"));
    }

    /**
     * <p>Theme files, scripts and the flag images change only when the router is
     * upgraded, and the theme URLs carry the version, so thirty days is safe.
     */
    @Test
    public void staticResourcesAreImmutable() {
        String[] resources = {"/themes/console/dark/console.css?version=2.14.1",
                              "/themes/console/dark/images/i2plogo.png",
                              "/js/vdomParser.js", "/js/tunnels.js", "/flags.jsp?c=gb"};
        for (String resource : resources) {
            assertEquals(resource, CacheHeaderHelper.IMMUTABLE,
                         CacheHeaderHelper.forUri(resource));
        }
    }

    /**
     * <p>The one theme file an operator edits in place has to be revalidated, even
     * though it sits under /themes/ where everything else is immutable.
     */
    @Test
    public void theOperatorEditedStylesheetIsRevalidated() {
        assertEquals(CacheHeaderHelper.NO_CACHE,
                     CacheHeaderHelper.forUri("/themes/console/dark/override.css"));
    }

    /**
     * <p>The defect class, pinned directly: no value the console sends may carry both
     * a no-cache directive and a freshness lifetime, because the first cancels the
     * second and the reader is left guessing which one was meant.
     */
    @Test
    public void noValueContradictsItself() {
        String[] uris = {"/config", "/config.jsp", "/themes/console/dark/console.css",
                         "/themes/console/dark/override.css", "/xhr1.jsp", "/flags.jsp",
                         "/js/x.js", null};
        for (String uri : uris) {
            String value = CacheHeaderHelper.forUri(uri);
            assertTrue(uri, value != null && !value.isEmpty());
            assertFalse(uri, value.contains("no-cache") && value.contains("max-age="));
        }
    }
}
