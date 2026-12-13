package net.i2p.i2ptunnel.localServer;

import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import java.io.ByteArrayOutputStream;
import java.io.IOException;

import org.junit.Test;

/**
 * <p>What the proxy's own reply pages do with a value that came from the query.
 * These pages are assembled by hand out of the host name and the URL the address
 * helper was handed, and they are served by the proxy's own server, which sent no
 * content security policy at all - so an unescaped value here was not a broken
 * layout but a script running on the proxy's origin with nothing to stop it.
 *
 * @since 0.9.72+
 */
public class LocalHTTPServerReplyTest {

    /**
     * <p>One instance per test method, as JUnit builds a fresh test object for each one.
     *
     * @since 0.9.72+
     */
    public LocalHTTPServerReplyTest() {}

    /**
     * <p>The add page, as the browser receives it.
     *
     * @param host the host name the helper asked to save
     * @param url the URL the page redirects to
     * @return the whole response, headers and body, decoded as UTF-8
     * @throws IOException if the page could not be written
     */
    private static String addPage(String host, String url) throws IOException {
        ByteArrayOutputStream out = new ByteArrayOutputStream(4096);
        LocalHTTPServer.writeRedirectPage(out, true, host, "privatehosts.txt", url);
        return out.toString("UTF-8");
    }

    /**
     * <p>A host name carrying markup is shown as text, in the title and in the body.
     *
     * @throws IOException if the reply page could not be written
     */
    @Test
    public void testHostMarkupIsShownAsText() throws IOException {
        String page = addPage("<img src=x onerror=alert(1)>", "http://example.i2p/");
        assertTrue("the escaped payload is missing: " + page,
                   page.contains("&lt;img src=x onerror=alert(1)&gt;"));
        assertFalse("the payload survived as a tag: " + page, page.contains("<img src=x"));
    }

    /**
     * <p>An ampersand in a name cannot start an entity in the page.
     *
     * @throws IOException if the reply page could not be written
     */
    @Test
    public void testHostAmpersandIsEscaped() throws IOException {
        String page = addPage("cats&dogs.i2p", "http://example.i2p/");
        assertTrue(page.contains("cats&amp;dogs.i2p"));
        assertFalse(page.contains("cats&dogs.i2p"));
    }

    /**
     * <p>The redirect target is escaped - it is the URL the helper was given, written
     * into a quoted meta refresh and into a link.
     *
     * @throws IOException if the reply page could not be written
     */
    @Test
    public void testRedirectUrlIsEscaped() throws IOException {
        String page = addPage("example.i2p", "http://example.i2p/?q=\" onmouseover=alert(1)");
        assertTrue("the quote is not escaped: " + page,
                   page.contains("http://example.i2p/?q=&quot; onmouseover=alert(1)"));
    }

    /**
     * <p>The page carries a policy allowing nothing but the proxy's own stylesheet and
     * logo, so a value this file forgets to escape renders instead of running.
     *
     * @throws IOException if the reply page could not be written
     */
    @Test
    public void testReplyCarriesContentSecurityPolicy() throws IOException {
        String page = addPage("example.i2p", "http://example.i2p/");
        assertTrue("no policy header: " + page.substring(0, 400),
                   page.contains("Content-Security-Policy: default-src 'none'"));
        assertTrue("the stylesheet origin must stay allowed",
                   page.contains("style-src http://proxy.i2p"));
    }

    /**
     * <p>The blinding page escapes its host and carries the same policy.
     *
     * @throws IOException if the reply page could not be written
     */
    @Test
    public void testBlindingPageEscapesAndCarriesPolicy() throws IOException {
        ByteArrayOutputStream out = new ByteArrayOutputStream(4096);
        LocalHTTPServer.writeB32RedirectPage(out, "<svg onload=x>", "http://example.i2p/");
        String page = out.toString("UTF-8");
        assertTrue("the escaped payload is missing: " + page, page.contains("&lt;svg onload=x&gt;"));
        assertFalse("the payload survived as a tag: " + page, page.contains("<svg onload=x>"));
        assertTrue("no policy header", page.contains("Content-Security-Policy: default-src 'none'"));
    }
}
