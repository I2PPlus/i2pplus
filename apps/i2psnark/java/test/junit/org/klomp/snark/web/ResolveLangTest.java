package org.klomp.snark.web;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNotEquals;

import org.junit.Test;

/**
 * <p>Unit tests for I2PSnarkServlet.resolveLang, which decides the language a
 * page is written in: the validated {@code lang} request parameter when one is
 * present, the configured language otherwise.
 *
 * <p>The pair is pinned because the value is emitted twice on every page, as the
 * {@code lang} attribute of the document and as a {@code lang_} CSS class. An
 * unresolved value rendered as the word "null" in the attribute and matched no
 * selector in the class, so a plain visit to the main page announced a language
 * that does not exist.
 *
 * @since 0.9.72+
 */
public class ResolveLangTest {

    /**
     * <p>Builds nothing - the language is resolved per case.
     */
    public ResolveLangTest() {
    }

    /**
     * <p>A page with no {@code lang} parameter is written in the configured
     * language - the case of every ordinary visit to the main page.
     */
    @Test
    public void testNoParameterUsesTheConfiguredLanguage() {
        assertEquals("en", I2PSnarkServlet.resolveLang(null, "en"));
        assertEquals("de", I2PSnarkServlet.resolveLang(null, "de"));
        assertEquals("sr_RS", I2PSnarkServlet.resolveLang(null, "sr_RS"));
    }

    /**
     * <p>The word "null" is not a language. This is the defect: an absent
     * parameter used to reach the document as the sanitized null, and string
     * concatenation turned it into the text of the attribute.
     */
    @Test
    public void testAnAbsentParameterNeverResolvesToTheWordNull() {
        assertNotEquals("null", I2PSnarkServlet.resolveLang(null, "en"));
        assertNotEquals("null", I2PSnarkServlet.resolveLang("", "en"));
    }

    /**
     * <p>A well-formed parameter overrides the configured language, which is how
     * the language selector and the {@code ?lang=} links keep working.
     */
    @Test
    public void testAWellFormedParameterOverridesTheConfiguredLanguage() {
        assertEquals("de", I2PSnarkServlet.resolveLang("de", "en"));
        assertEquals("pt_BR", I2PSnarkServlet.resolveLang("pt_BR", "en"));
        assertEquals("zh", I2PSnarkServlet.resolveLang("zh", "en"));
    }

    /**
     * <p>A malformed parameter is dropped, not carried through: the value goes
     * out unescaped in an attribute and a class name, so anything outside the
     * code shape falls back to the configured language.
     */
    @Test
    public void testAMalformedParameterFallsBackToTheConfiguredLanguage() {
        assertEquals("en", I2PSnarkServlet.resolveLang("EN", "en"));
        assertEquals("en", I2PSnarkServlet.resolveLang("engg", "en"));
        assertEquals("en", I2PSnarkServlet.resolveLang("en\"><script>", "en"));
        assertEquals("de", I2PSnarkServlet.resolveLang(" lang", "de"));
    }

    /**
     * <p>With nothing to go on - no parameter, and a configured language the
     * locale left empty - the console's own default is used, so the attribute is
     * never written empty.
     */
    @Test
    public void testAnEmptyConfiguredLanguageUsesTheDefault() {
        assertEquals("en", I2PSnarkServlet.resolveLang(null, null));
        assertEquals("en", I2PSnarkServlet.resolveLang(null, ""));
        // a well-formed parameter still wins, even with nothing configured behind it
        assertEquals("zz", I2PSnarkServlet.resolveLang("zz", ""));
    }
}
