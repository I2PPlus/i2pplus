package org.klomp.snark.web;

import static org.junit.Assert.assertArrayEquals;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import java.util.Arrays;

import javax.servlet.http.HttpServletRequest;

import org.junit.Test;

import net.i2p.data.Base64;

/**
 * <p>What the torrent list carries from one link to the next: the peer display,
 * the sort, the page, the page size, the status filter and the search text.
 * <p>
 * The links used to accept only exact integers, so a search phrase and a
 * per-torrent peer view - a base64 info hash in {@code p} - were dropped from
 * every generated URL. Paging lost the filter and the search, a post/redirect
 * round trip lost both, and the peer display was undone by the next click. The
 * peer toggle went further and rewrote the filter separator by hand, emitting
 * {@code /i2psnark/??filter=all} and {@code /i2psnark/?p=1&&filter=all}.
 *
 * @since 0.9.72+
 */
public class TorrentListQueryTest {

    /** <p>A request answering nothing; individual tests stub what they need. */
    private static HttpServletRequest req() {
        return mock(HttpServletRequest.class);
    }

    /**
     * <p>A request carrying one parameter.
     *
     * @param name the parameter name
     * @param value the value it answers with
     * @return a request mock for the query builders
     */
    private static HttpServletRequest req(String name, String value) {
        HttpServletRequest req = req();
        when(req.getParameter(name)).thenReturn(value);
        return req;
    }

    /**
     * <p>A 32-byte digest filled with one byte, so a test can hold a real info hash
     * rather than a string that only looks like base64.
     *
     * @param fill the byte every element is set to
     * @return a 32-byte digest
     */
    private static byte[] digest(byte fill) {
        byte[] data = new byte[32];
        Arrays.fill(data, fill);
        return data;
    }

    // ---- the view state survives a link ----

    /**
     * <p>The filter and the page size are part of the view, so a sort or page link
     * has to carry them. They were not emitted at all, which is why clicking a
     * page control dropped an active filter.
     */
    @Test
    public void filterAndPageSizeAreCarried() {
        HttpServletRequest req = req();
        when(req.getParameter("filter")).thenReturn("seeding");
        when(req.getParameter("ps")).thenReturn("25");
        assertEquals("?ps=25&filter=seeding",
                     I2PSnarkServlet.getQueryString(req, null, null, null, null));
    }

    /**
     * <p>A search phrase is free text, and the old integer-only gate threw it away.
     * It comes back percent-encoded, so a space or an ampersand cannot break the
     * link or start a second parameter.
     */
    @Test
    public void searchTextSurvivesAndIsEncoded() {
        HttpServletRequest req = req("search", "two words&more");
        assertEquals("?search=two+words%26more",
                     I2PSnarkServlet.getQueryString(req, null, null, null, null));
    }

    /** <p>A quote in a search phrase cannot close the href attribute it is written into. */
    @Test
    public void quoteInSearchCannotBreakTheHref() {
        HttpServletRequest req = req("search", "a\"b'c");
        String qs = I2PSnarkServlet.getQueryString(req, null, null, null, null);
        assertFalse("raw double quote in " + qs, qs.contains("\""));
        assertEquals("?search=a%22b%27c", qs);
    }

    /**
     * <p>A per-torrent peer view names the torrent as a base64 info hash in p. It
     * is not an integer, so every link dropped it - the peer display did not
     * persist past the next click.
     *
     * @throws Exception if the link's value cannot be percent-decoded
     */
    @Test
    public void peerViewOfOneTorrentIsCarried() throws Exception {
        byte[] digest = digest((byte) 7);
        HttpServletRequest req = req("p", Base64.encode(digest));
        String qs = I2PSnarkServlet.getQueryString(req, null, null, null, null);
        assertTrue(qs, qs.startsWith("?p="));
        assertArrayEquals("link lost the peer view", digest, Base64.decode(decodeValue(qs)));
    }

    /**
     * <p>An I2P-alphabet base64 hash ends in '-' and '~' and carries '=' padding.
     * Written raw into a query string, the padding is a legal but meaningless
     * tail and '~' is left to the decoder's discretion, so the value has to
     * survive the round trip through the link intact.
     *
     * @throws Exception if the link's value cannot be percent-decoded
     */
    @Test
    public void base64PeerHashSurvivesTheRoundTrip() throws Exception {
        // the I2P base64 alphabet ends in '-' and '~'; 0xFE and 0xFF are the
        // three-byte groups that encode to each of them
        byte[] digest = digest((byte) 0xFF);
        digest[0] = digest[1] = digest[2] = (byte) 0xFE;
        String hash = Base64.encode(digest);
        assertTrue("fixture does not exercise '-': " + hash, hash.indexOf('-') >= 0);
        assertTrue("fixture does not exercise '~': " + hash, hash.indexOf('~') >= 0);

        HttpServletRequest req = req("p", hash);
        String qs = I2PSnarkServlet.getQueryString(req, null, null, null, null);
        assertFalse("raw '~' in " + qs, qs.indexOf('~') >= 0);
        assertArrayEquals("link lost the peer view", digest, Base64.decode(decodeValue(qs)));
    }

    /**
     * <p>The value of the first {@code p=} pair in a generated query string,
     * percent-decoded the way a browser hands it back to the servlet.
     *
     * @param qs the generated query string
     * @return the value as the next request sees it
     */
    private static String decodeValue(String qs) throws java.io.UnsupportedEncodingException {
        return java.net.URLDecoder.decode(qs.substring(qs.indexOf('=') + 1), "UTF-8");
    }

    /** <p>The sort key is normalized on the way in, as it always was. */
    @Test
    public void sortKeyIsNormalized() {
        HttpServletRequest req = req("sort", "status-desc");
        assertEquals("?sort=-2", I2PSnarkServlet.getQueryString(req, null, null, null, null));
    }

    /** <p>A sort key that is not a known column is not emitted. */
    @Test
    public void unknownSortKeyIsDropped() {
        HttpServletRequest req = req("sort", "banana");
        assertEquals("", I2PSnarkServlet.getQueryString(req, null, null, null, null));
    }

    /** <p>An empty override means "leave this one out", not "inherit it". */
    @Test
    public void emptyOverrideOmitsTheParameter() {
        HttpServletRequest req = req("p", "1");
        when(req.getParameter("filter")).thenReturn("active");
        assertEquals("?filter=active", I2PSnarkServlet.getQueryString(req, "", null, null, null));
        assertEquals("?p=1",
                     I2PSnarkServlet.getQueryString(req, null, null, null, null, "", null));
    }

    /** <p>A filter id outside the bar's own set is not a filter and is not carried. */
    @Test
    public void unknownFilterIdIsDropped() {
        HttpServletRequest req = req("filter", "<script>");
        assertEquals("", I2PSnarkServlet.getQueryString(req, null, null, null, null));
    }

    /** <p>Every id the filter bar offers is carried. */
    @Test
    public void everyOfferedFilterIdIsCarried() {
        String[] ids = {"all", "search", "active", "inactive", "connected",
                        "downloading", "seeding", "complete", "incomplete", "stopped"};
        for (String id : ids) {
            HttpServletRequest req = req("filter", id);
            assertEquals("dropped " + id, "?filter=" + id,
                         I2PSnarkServlet.getQueryString(req, null, null, null, null));
        }
    }

    /**
     * <p>One link is written per filter button, sort column and page control, so an
     * unbounded search phrase is paid for many times over on a single page.
     */
    @Test
    public void oversizedSearchIsNotCarried() {
        StringBuilder big = new StringBuilder(I2PSnarkServlet.MAX_SEARCH_LENGTH + 10);
        for (int i = 0; i < I2PSnarkServlet.MAX_SEARCH_LENGTH + 10; i++) {big.append('x');}
        HttpServletRequest req = req("search", big.toString());
        assertEquals("", I2PSnarkServlet.getQueryString(req, null, null, null, null));
        // and a phrase at the limit is carried
        HttpServletRequest at = req("search", big.substring(0, I2PSnarkServlet.MAX_SEARCH_LENGTH));
        String qs = I2PSnarkServlet.getQueryString(at, null, null, null, null);
        assertTrue(qs, qs.startsWith("?search="));
    }

    /** <p>Nothing in the request and nothing to override is an empty query string. */
    @Test
    public void nothingToCarryIsAnEmptyQuery() {
        assertEquals("", I2PSnarkServlet.getQueryString(req(), null, null, null, null));
    }

    /**
     * <p>Garbage in a numeric parameter is not echoed back through every link on
     * the page.
     */
    @Test
    public void garbageInNumericParametersIsDropped() {
        HttpServletRequest req = req();
        when(req.getParameter("st")).thenReturn("1;2");
        when(req.getParameter("ps")).thenReturn("99999999999999");
        when(req.getParameter("p")).thenReturn("<b>");
        assertEquals("", I2PSnarkServlet.getQueryString(req, null, null, null, null));
    }

    // ---- parameter-level validation ----

    /** <p>Only a 32-byte digest is an info hash; a 31-byte one is not. */
    @Test
    public void onlyAFullDigestIsAnInfoHash() {
        assertTrue(I2PSnarkServlet.isInfoHash(Base64.encode(digest((byte) 7))));
        assertFalse(I2PSnarkServlet.isInfoHash(Base64.encode(new byte[31])));
        assertFalse(I2PSnarkServlet.isInfoHash("not base64 at all !!"));
        assertFalse(I2PSnarkServlet.isInfoHash(""));
        // longer than any base64 for 32 bytes is not decoded at all
        StringBuilder tooLong = new StringBuilder();
        for (int i = 0; i < 60; i++) {tooLong.append('A');}
        assertFalse(I2PSnarkServlet.isInfoHash(tooLong.toString()));
    }

    /** <p>Integers are written as written; everything else is encoded. */
    @Test
    public void encodingLeavesIntegersAlone() {
        assertEquals("-42", I2PSnarkServlet.encodeQueryValue("-42"));
        assertEquals("0", I2PSnarkServlet.encodeQueryValue("0"));
        assertEquals("a+b", I2PSnarkServlet.encodeQueryValue("a b"));
        assertEquals("a%2Bb%2Fc", I2PSnarkServlet.encodeQueryValue("a+b/c"));
    }

    // ---- link paths ----

    /**
     * <p>A root-mounted standalone build hands the servlet "/" as its context path.
     * Appending another '/' makes "//", which the browser reads as
     * protocol-relative and sends to the host root instead of to this app.
     */
    @Test
    public void linkPathHasExactlyOneTrailingSlash() {
        assertEquals("/i2psnark/", I2PSnarkServlet.linkPath("/i2psnark"));
        assertEquals("/", I2PSnarkServlet.linkPath("/"));
        assertEquals("/i2psnark/", I2PSnarkServlet.linkPath("/i2psnark/"));
    }

    // ---- the filter bar ----

    /**
     * <p>The bar's base ends at {@code filter=} so the id appended to it becomes
     * the filter being asked for, and it carries the rest of the view.
     */
    @Test
    public void filterBarBaseCarriesTheViewAndStopsAtFilter() {
        HttpServletRequest req = req();
        when(req.getParameter("p")).thenReturn("1");
        when(req.getParameter("sort")).thenReturn("-2");
        when(req.getParameter("st")).thenReturn("40");
        when(req.getParameter("filter")).thenReturn("active");
        when(req.getParameter("search")).thenReturn("one two");
        String base = I2PSnarkServlet.filterBarBase(req, "/i2psnark");
        assertEquals("/i2psnark/?p=1&sort=-2&search=one+two&filter=", base);
    }

    /** <p>With no view to carry, the base is still a single well-formed prefix. */
    @Test
    public void filterBarBaseWithNoView() {
        assertEquals("/i2psnark/?filter=", I2PSnarkServlet.filterBarBase(req(), "/i2psnark"));
    }

    /**
     * <p>Standalone I2PSnark is mounted at the root, where the old hardcoded
     * {@code /i2psnark/?} prefix pointed every filter button at a path this
     * install does not have.
     */
    @Test
    public void filterBarBaseWorksWhenMountedAtTheRoot() {
        assertEquals("/?filter=", I2PSnarkServlet.filterBarBase(req(), "/"));
    }

    /**
     * <p>The double separator the hand-rolled join produced: a '?' before the
     * filter when the link already had one, and a second '&amp;' when it did
     * not. Neither survives the shared joiner.
     */
    @Test
    public void noDoubleSeparators() {
        String hideQs = I2PSnarkServlet.getQueryString(req(), "", null, null, null);
        String hide = I2PSnarkServlet.buildLink("/i2psnark/", hideQs, "");
        assertEquals("/i2psnark/", hide);

        HttpServletRequest shown = req();
        when(shown.getParameter("p")).thenReturn("1");
        when(shown.getParameter("filter")).thenReturn("all");
        String showQs = I2PSnarkServlet.getQueryString(shown, "1", null, null, null);
        String show = I2PSnarkServlet.buildLink("/i2psnark/", showQs, "");
        assertEquals("/i2psnark/?p=1&filter=all", show);
        assertFalse(hide + show, show.contains("??") || show.contains("&&"));
    }

    // ---- the redirect query ----

    /** <p>The whole view state round-trips through a post/redirect/get. */
    @Test
    public void redirectAcceptsTheWholeViewState() {
        assertTrue(RedirectQuery.isSafeRedirectQuery(
                "?p=1&sort=-2&st=20&ps=25&filter=seeding&search=one+two"));
        assertTrue(RedirectQuery.isSafeRedirectQuery(
                "?p=AabBcCdDeEfFgGhHiIjJkKlLmMnNoOpPqQrRsStTuVwX"));
        assertTrue(RedirectQuery.isSafeRedirectQuery("?search=a%22b%26c"));
    }

    /** <p>A redirect target still cannot be an external URL or carry markup. */
    @Test
    public void redirectRejectsInjection() {
        assertFalse(RedirectQuery.isSafeRedirectQuery("?p=javascript:alert(1)"));
        assertFalse(RedirectQuery.isSafeRedirectQuery("?search=<b>x</b>"));
        assertFalse(RedirectQuery.isSafeRedirectQuery("?filter=<script>"));
        assertFalse(RedirectQuery.isSafeRedirectQuery("?search=a&search=b&x=1"));
        assertFalse(RedirectQuery.isSafeRedirectQuery("?//evil.example/x=1"));
        assertFalse(RedirectQuery.isSafeRedirectQuery("http://evil.example/?p=1"));
        assertFalse(RedirectQuery.isSafeRedirectQuery("?p=1&amp;sort=2"));
        assertFalse(RedirectQuery.isSafeRedirectQuery("?st=1;2"));
        assertFalse(RedirectQuery.isSafeRedirectQuery("?p"));
    }

    /** <p>The numeric parameters keep their old strictness. */
    @Test
    public void redirectKeepsNumericParametersStrict() {
        assertTrue(RedirectQuery.isSafeRedirectQuery("?st=0&ps=10&sort=-13"));
        assertFalse(RedirectQuery.isSafeRedirectQuery("?st=1s"));
        assertFalse(RedirectQuery.isSafeRedirectQuery("?ps=10%20"));
        assertFalse(RedirectQuery.isSafeRedirectQuery("?sort=name"));
    }
}
