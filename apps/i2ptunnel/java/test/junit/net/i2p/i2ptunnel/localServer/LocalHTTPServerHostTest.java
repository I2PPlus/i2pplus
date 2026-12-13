package net.i2p.i2ptunnel.localServer;

import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import org.junit.Test;

/**
 * <p>Which host names the proxy's address helper may write into an addressbook.
 * The helper hands {@code /add} a percent-decoded query, and the name in it went
 * straight to {@code NamingService.put()}, which only lowercases its key. Six
 * addressbook pages then render that stored name, so a name written as
 * {@code host=%3Cimg%20src=x%3E} came back as markup on every later visit. The two
 * paths that add entries from a form already require the shape enforced here - the
 * addressbook's own {@code HOST_PATTERN} and the addressbook webapp's byte-range
 * gate - and an internationalised name reaches the helper punycoded, so it fits.
 *
 * @since 0.9.72+
 */
public class LocalHTTPServerHostTest {

    /**
     * <p>One instance per test method, as JUnit builds a fresh test object for each one.
     *
     * @since 0.9.72+
     */
    public LocalHTTPServerHostTest() {}

    /** <p>The names the helper is meant to store, stored.</p> */
    @Test
    public void testOrdinaryNamesAreAccepted() {
        assertTrue(LocalHTTPServer.validHost("example.i2p"));
        assertTrue(LocalHTTPServer.validHost("my-tunnel.i2p"));
        assertTrue(LocalHTTPServer.validHost("abcdefghijklmnopqrstuvwxyz234567.b32.i2p"));
        assertTrue(LocalHTTPServer.validHost("a.i2p"));
        assertTrue(LocalHTTPServer.validHost("sub.domain.example.i2p"));
    }

    /** <p>An internationalised name arrives punycoded, and punycode is accepted.</p> */
    @Test
    public void testPunycodeIsAccepted() {
        assertTrue(LocalHTTPServer.validHost("xn--80ak6aa92e.xn--p1ai"));
        assertTrue(LocalHTTPServer.validHost("xn--fiqs8s.i2p"));
    }

    /**
     * <p>The bounds of the pattern: five characters at the short end, sixty-seven at
     * the long end, and one either side of each is refused.
     */
    @Test
    public void testLengthBounds() {
        assertTrue("four is too short", LocalHTTPServer.validHost("a.i2p"));
        assertFalse("three is too short", LocalHTTPServer.validHost(".i2p"));
        StringBuilder atLimit = new StringBuilder();
        for (int i = 0; i < 67; i++) {
            atLimit.append('a');
        }
        assertTrue("67 characters is the limit", LocalHTTPServer.validHost(atLimit.toString()));
        atLimit.append('a');
        assertFalse("68 characters is over it", LocalHTTPServer.validHost(atLimit.toString()));
    }

    /**
     * <p>The payload this exists for: markup that survives decoding and would
     * otherwise be written into the addressbook file and rendered from it.
     */
    @Test
    public void testMarkupIsRefused() {
        assertFalse(LocalHTTPServer.validHost("<img src=x>"));
        assertFalse(LocalHTTPServer.validHost("foo<i2p"));
        assertFalse(LocalHTTPServer.validHost("a\"onmouseover=x i2p"));
        assertFalse(LocalHTTPServer.validHost("foo&amp;i2p"));
    }

    /**
     * <p>Everything the addressbook file uses as structure - space, slash, colon,
     * underscore, the equals that separates a property, and any control character a
     * decoded escape can produce.
     */
    @Test
    public void testStructuralCharactersAreRefused() {
        assertFalse(LocalHTTPServer.validHost("foo bar.i2p"));
        assertFalse(LocalHTTPServer.validHost("foo/i2p"));
        assertFalse(LocalHTTPServer.validHost("foo:i2p"));
        assertFalse(LocalHTTPServer.validHost("foo_i2p"));
        assertFalse(LocalHTTPServer.validHost("foo=i2p"));
        assertFalse("a decoded newline would split the host file", LocalHTTPServer.validHost("foo\ni2p"));
        assertFalse("a decoded tab is not a name", LocalHTTPServer.validHost("foo\ti2p"));
    }

    /** <p>Nothing, and a name spelled with characters outside the alphabet.</p> */
    @Test
    public void testEmptyAndNonAsciiAreRefused() {
        assertFalse(LocalHTTPServer.validHost(null));
        assertFalse(LocalHTTPServer.validHost(""));
        assertFalse("the helper is handed punycode, not characters",
                    LocalHTTPServer.validHost("café.i2p"));
    }
}
