package i2p.susi.dns;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import java.util.Properties;

import org.junit.Test;

/**
 * <p>Tests that the source of an address entry is escaped before it is written into
 * the page as markup.
 *
 * <p>Background: the {@code s} property names the subscription, imported file or
 * address helper an entry came from, and a subscription's own host.txt may set it as
 * an entry property, so it is text from whoever published that subscription. Both
 * pages print the bean's source getters straight out - {@code details.jsp} with a
 * scriptlet expression, {@code addressbook.jsp} with an EL expression - so an angle
 * bracket or a quote in that value used to open markup of its own in the console.
 *
 * @since 0.9.72+
 */
public class AddressBeanSourceEscapeTest {

    /** <p>An entry needs a destination of at least this many bytes. */
    private static final byte[] DEST = new byte[387];

    /**
     * <p>Builds nothing - the bean under test is constructed per case.
     */
    public AddressBeanSourceEscapeTest() {
    }

    /**
     * <p>A source that is only a name is unchanged, so the escaping does not disturb
     * what every entry normally carries.
     */
    @Test
    public void aPlainSourceNameIsUnchanged() {
        assertEquals("reseed.i2p2.de", beanWithSource("reseed.i2p2.de").getSource());
    }

    /**
     * <p>A source carrying markup is escaped, and the anchor the getter adds around a
     * URL source still wraps it - escaping leaves the scheme alone, so the URL test
     * below the escape still sees http://.
     */
    @Test
    public void markupInASourceIsEscapedNotPassedThrough() {
        String out = beanWithSource("http://e.com/\"><script>x</script>").getSource();
        assertTrue(out.startsWith("<a href=\"http://e.com/&quot;&gt;&lt;script&gt;"));
        assertFalse(out.contains("<script>"));
        assertTrue(out.endsWith("</a>"));
    }

    /**
     * <p>The address-book page uses the hostname form, which puts the source in an href
     * and a title attribute as well as the link text, so it has to escape all three.
     */
    @Test
    public void markupInASourceIsEscapedInTheHostnameFormToo() {
        String out = beanWithSource("http://e.com/a\"b").getSourceHostname();
        assertTrue(out.startsWith("<a href=\"http://e.com/a&quot;b\""));
        // the host name is read out of the URL, so it is the clean part
        assertTrue(out.contains(">e.com</a>"));
    }

    /**
     * <p>A source that starts like a URL but does not parse falls back to using the
     * whole value as the title and the text - the fallback escapes as well, or the
     * escape would only cover the branch most entries take.
     */
    @Test
    public void anUnparseableUrlSourceIsEscapedByTheFallback() {
        String out = beanWithSource("http://[bad]<b>").getSourceHostname();
        assertFalse(out.contains("<b>"));
        assertTrue(out.contains("&lt;b&gt;"));
    }

    /**
     * <p>A helper source written by our own code carries an anchor in the property and
     * is rebuilt from it, not escaped wholesale - the rebuilt title is escaped, the
     * anchor extraction still works.
     */
    @Test
    public void aHelperSourceStillRebuildsItsAnchor() {
        String out = beanWithSource("Added via address helper from <a href=\"http://e.com/\">x</a>").getSourceHostname();
        assertTrue(out.startsWith("<a class=viaHelper title=\"Via helper from e.com\">"));
    }

    /**
     * <p>Builds a bean whose only interesting part is the source property.
     *
     * @param source value of the {@code s} property
     * @return the bean to check
     */
    private static AddressBean beanWithSource(String source) {
        AddressBean bean = new AddressBean("example.i2p", DEST);
        Properties props = new Properties();
        props.setProperty("s", source);
        bean.setProperties(props);
        return bean;
    }
}
