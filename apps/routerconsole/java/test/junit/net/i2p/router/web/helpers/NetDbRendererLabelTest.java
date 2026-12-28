package net.i2p.router.web.helpers;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import net.i2p.data.Hash;

import org.junit.Test;

/**
 * <p>How the network-database page labels a destination. A tunnel nickname is typed
 * by the operator into a {@code nofilter_name} field on the tunnel edit page, which
 * the XSS request wrapper deliberately leaves alone, and a registered host name is
 * the addressbook entry the naming service answers with - both are stored as written
 * and read back here years later. The tunnel page already escaped the nickname; this
 * page handed both straight to the table, so markup typed once was executed on every
 * visit to the netdb page.
 *
 * @since 0.9.72+
 */
public class NetDbRendererLabelTest {

    /** <p>Runs the cases; the two render helpers take plain strings. */
    public NetDbRendererLabelTest() {}

    /**
     * <p>A destination hash whose first byte is {@code n}.
     *
     * @param n the distinguishing byte
     * @return a 32-byte hash
     */
    private static Hash hash(int n) {
        byte[] data = new byte[Hash.HASH_LENGTH];
        data[0] = (byte) n;
        return Hash.create(data);
    }

    /**
     * <p>A nickname carrying markup is rendered as text, not as a tag - the payload
     * an operator can paste into the tunnel name field and then trigger by opening
     * the netdb page.
     */
    @Test
    public void testNicknameMarkupIsRenderedAsText() {
        String out = NetDbRenderer.localClientLabel(hash(1), "tunnel<img src=x onerror=alert(1)>", null);
        assertFalse("an img tag survived into the table: " + out, out.contains("<img"));
        assertTrue("the escaped form is missing: " + out, out.contains("&lt;img"));
        assertEquals("tunnel&lt;img src=x onerror=alert(1)&gt;", out);
    }

    /** <p>An ampersand in a name is escaped, so it cannot start an entity.</p> */
    @Test
    public void testAmpersandIsEscaped() {
        assertEquals("cats &amp; dogs", NetDbRenderer.localClientLabel(hash(2), null, "cats & dogs"));
    }

    /** <p>The inbound pool names the destination when it has a nickname.</p> */
    @Test
    public void testInboundNicknameWins() {
        assertEquals("in", NetDbRenderer.localClientLabel(hash(3), "in", "out"));
    }

    /**
     * <p>With no nickname on either pool the label is the short base64 hash, the
     * form the page has always used, and it needs no escaping.
     */
    @Test
    public void testNoNicknameFallsBackToTheHash() {
        Hash key = hash(4);
        assertEquals(key.toShortBase64(), NetDbRenderer.localClientLabel(key, null, null));
    }

    /**
     * <p>A registered name goes into the netdb page twice, as the address and as the
     * link text, and both copies have to be escaped - escaping one and not the other
     * is how the address carried the payload.
     */
    @Test
    public void testDestLinkEscapesBothCopies() {
        String link = NetDbRenderer.destLink("foo<i>.b32.i2p");
        assertFalse("a raw tag survived: " + link, link.contains("<i>"));
        assertEquals("both copies must be escaped: " + link, 2, link.split("&lt;i&gt;", -1).length - 1);
        assertEquals("<a class=destlink target=_blank rel=noreferrer href=\"http://foo&lt;i&gt;.b32.i2p/\">foo&lt;i&gt;.b32.i2p</a>",
                     link);
    }

    /**
     * <p>A name with a double quote cannot close the href attribute it is sitting
     * in.
     */
    @Test
    public void testQuoteCannotCloseTheAttribute() {
        String link = NetDbRenderer.destLink("a\"onmouseover=alert(1) x.b32.i2p");
        assertTrue("the quote is not escaped: " + link, link.contains("&quot;"));
        assertEquals("http://a&quot;onmouseover=alert(1) x.b32.i2p",
                     link.substring(link.indexOf("href=\"http://") + 6, link.indexOf("/\">")));
    }
}
