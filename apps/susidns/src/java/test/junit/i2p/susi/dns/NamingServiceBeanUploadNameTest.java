package i2p.susi.dns;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

import java.nio.charset.StandardCharsets;

import org.junit.Test;

/**
 * <p>What the addressbook stores as an entry's source when hosts are imported from
 * an uploaded file. The name is the multipart part's submitted filename, and the XSS
 * request wrapper inspects parameter values only, never a part name, so the name used
 * to reach the entry untouched and the details page then rendered it as markup: a
 * hosts file downloaded as {@code <img src=x onerror=alert(1)>.txt} put a live tag in
 * every entry the import created, for as long as the addressbook holds them. The
 * addressbook file also caps a property value at 4096 bytes, so an over-long name
 * failed the write of the whole import.
 *
 * @since 0.9.72+
 */
public class NamingServiceBeanUploadNameTest {

    /** <p>One instance per test method, as JUnit builds a fresh test object for each one. */
    public NamingServiceBeanUploadNameTest() {}

    /**
     * <p>The payload this exists for: a file name carrying markup is stored as text,
     * so the details page cannot run it back at the user.
     */
    @Test
    public void testMarkupIsStoredAsText() {
        String out = NamingServiceBean.sanitizeUploadName("<img src=x onerror=alert(1)>.txt");
        assertFalse("a raw tag survived: " + out, out.contains("<img"));
        assertEquals("&lt;img src=x onerror=alert(1)&gt;.txt", out);
    }

    /** <p>An ampersand cannot start an entity in the stored name.</p> */
    @Test
    public void testAmpersandIsEscaped() {
        assertEquals("cats &amp; dogs.txt", NamingServiceBean.sanitizeUploadName("cats & dogs.txt"));
    }

    /**
     * <p>A browser may send the whole path of the file it picked, and older ones sent
     * it with backslashes; only the last element is a name.
     */
    @Test
    public void testOnlyTheLastElementIsKept() {
        assertEquals("hosts.txt", NamingServiceBean.sanitizeUploadName("/home/example/Downloads/hosts.txt"));
        assertEquals("hosts.txt", NamingServiceBean.sanitizeUploadName("C:\\Users\\example\\hosts.txt"));
        assertEquals("hosts.txt", NamingServiceBean.sanitizeUploadName("hosts.txt"));
    }

    /**
     * <p>The name is written into the addressbook file and read back out of it, so a
     * control character from the browser is dropped rather than stored.
     */
    @Test
    public void testControlCharactersAreDropped() {
        assertEquals("host.txt", NamingServiceBean.sanitizeUploadName("hos\tt.txt"));
        assertEquals("hosts.txt", NamingServiceBean.sanitizeUploadName("hosts\n.txt"));
        assertEquals("hosts.txt", NamingServiceBean.sanitizeUploadName("hosts\u0001.txt"));
        assertEquals("hoststxt", NamingServiceBean.sanitizeUploadName("hosts\u007ftxt"));
        assertEquals("hosts.txt", NamingServiceBean.sanitizeUploadName("  hosts.txt  "));
    }

    /**
     * <p>An internationalised file name is a real name, and it is stored as it
     * arrived - only the metacharacters HTML cares about are encoded.
     */
    @Test
    public void testNonAsciiNamesAreKept() {
        assertEquals("café-hosts.txt", NamingServiceBean.sanitizeUploadName("café-hosts.txt"));
    }

    /**
     * <p>The addressbook file allows 4096 bytes for a property value, and escaping
     * can triple a character, so the stored name has to stay well inside that.
     */
    @Test
    public void testLongNameIsCappedAndStillFits() {
        StringBuilder nasty = new StringBuilder();
        for (int i = 0; i < 400; i++) {
            nasty.append('&');
        }
        nasty.append(".txt");
        String out = NamingServiceBean.sanitizeUploadName(nasty.toString());
        assertEquals("255 characters are kept and each ampersand becomes five once escaped", 255 * 5, out.length());
        assertTrue("escaped name must stay under the 4096 byte property limit: " +
                   out.getBytes(StandardCharsets.UTF_8).length,
                   out.getBytes(StandardCharsets.UTF_8).length < 4096);
    }

    /** <p>Nothing storable stays nothing storable - the caller then uses the nameless message.</p> */
    @Test
    public void testEmptyAndNullNames() {
        assertNull(NamingServiceBean.sanitizeUploadName(null));
        assertEquals("", NamingServiceBean.sanitizeUploadName(""));
        assertEquals("", NamingServiceBean.sanitizeUploadName("   "));
        assertEquals("", NamingServiceBean.sanitizeUploadName("/"));
        assertEquals("", NamingServiceBean.sanitizeUploadName("///"));
    }
}
