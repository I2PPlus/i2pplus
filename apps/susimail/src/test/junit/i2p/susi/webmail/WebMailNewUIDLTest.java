package i2p.susi.webmail;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotEquals;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertTrue;

import net.i2p.I2PAppContext;
import net.i2p.data.Base64;

import org.junit.Test;

/**
 * <p>Tests the draft id written into the compose form's hidden field.
 *
 * <p>The defect: the {@code newmsg} parameter was echoed into the page as it arrived,
 * inside a quoted attribute and unescaped, so a value carrying a quote ended the
 * attribute and put an event handler of the sender's choosing on the compose form.
 * It also reached the draft lookup, where an undecodable value means no draft at all.
 * Anything that decodes as base64 is limited to the base64 alphabet, which is why
 * decoding is the test used to accept a value.
 *
 * @since 0.9.72+
 */
public class WebMailNewUIDLTest {

    /** <p>Context for the random part of a generated id. */
    private static final I2PAppContext CONTEXT = I2PAppContext.getGlobalContext();

    /**
     * <p>Holds no state; the value under test is produced per case.
     */
    public WebMailNewUIDLTest() {}

    /**
     * <p>An id the form was given comes back unchanged - the compose round-trip has to
     * keep editing the same draft.
     */
    @Test
    public void anIdTheFormWasGivenIsKept() {
        String given = Base64.encode("1234567890drft");
        assertEquals(given, WebMail.newUIDL(given, CONTEXT));
    }

    /**
     * <p>The attack: a parameter that is not base64 is replaced, so nothing but the
     * base64 alphabet can reach the attribute it is written into.
     */
    @Test
    public void aParameterBreakingOutOfTheAttributeIsReplaced() {
        String[] hostile = {"a\" onmouseover=x", "<img src=x onerror=alert(1)>", "a'b", "a&b", "====", "ab_cd"};
        for (String s : hostile) {
            String out = WebMail.newUIDL(s, CONTEXT);
            assertNotNull(out);
            assertTrue("not base64: " + out, Base64.decode(out) != null);
            assertFalse("quote survives: " + out, out.contains("\"") || out.contains("<") ||
                        out.contains(">") || out.contains("&") || out.contains("'"));
        }
    }

    /**
     * <p>No parameter, and an empty one, both produce a fresh id ending in the draft
     * marker the mail cache recognises.
     */
    @Test
    public void aMissingParameterProducesAFreshDraftId() {
        String out = WebMail.newUIDL(null, CONTEXT);
        assertTrue(Base64.decodeToString(out).endsWith("drft"));
        String empty = WebMail.newUIDL("", CONTEXT);
        assertTrue(Base64.decodeToString(empty).endsWith("drft"));
    }

    /**
     * <p>Two fresh ids differ, so two compose forms opened at once do not both write
     * the same draft.
     */
    @Test
    public void twoFreshIdsDiffer() {
        assertNotEquals(WebMail.newUIDL(null, CONTEXT), WebMail.newUIDL(null, CONTEXT));
    }
}
