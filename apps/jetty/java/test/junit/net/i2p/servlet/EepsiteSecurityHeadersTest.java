package net.i2p.servlet;

import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import javax.servlet.http.HttpServletResponse;

import org.junit.Test;

/**
 * <p>The two headers an eepsite's static content is served with.
 *
 * <p>Background: an eepsite serves whatever a user put in its docroot, with the type
 * taken from the file name. A browser told nothing about that type guesses, and a
 * text upload beginning with a tag runs as script in the eepsite's own origin - so
 * the response says do not guess. And a page on an eepsite that links out sends the
 * eepsite's address, base32 host included, to whatever it links to, so the response
 * says do not send it either.
 *
 * @since 0.9.72+
 */
public class EepsiteSecurityHeadersTest {

    /**
     * <p>Builds nothing - the headers are set on a response supplied per case.
     */
    public EepsiteSecurityHeadersTest() {
    }

    /**
     * <p>A plain eepsite response gets both headers, with the values that turn the
     * behaviour off.
     */
    @Test
    public void aPlainResponseGetsBothHeaders() {
        HttpServletResponse response = mock(HttpServletResponse.class);
        when(response.containsHeader("X-Content-Type-Options")).thenReturn(false);
        when(response.containsHeader("Referrer-Policy")).thenReturn(false);
        I2PDefaultServlet.setSecurityHeaders(response);
        verify(response).setHeader("X-Content-Type-Options", "nosniff");
        verify(response).setHeader("Referrer-Policy", "no-referrer");
    }

    /**
     * <p>A header the context or a filter already set is left alone - overwriting it
     * here would silently undo a policy chosen closer to the application, and an
     * eepsite whose owner set a stricter or looser one keeps theirs.
     */
    @Test
    public void anExistingHeaderIsNotOverwritten() {
        HttpServletResponse response = mock(HttpServletResponse.class);
        when(response.containsHeader("X-Content-Type-Options")).thenReturn(true);
        when(response.containsHeader("Referrer-Policy")).thenReturn(true);
        I2PDefaultServlet.setSecurityHeaders(response);
        verify(response, never()).setHeader("X-Content-Type-Options", "nosniff");
        verify(response, never()).setHeader("Referrer-Policy", "no-referrer");
    }

    /**
     * <p>The two headers are independent: an eepsite that set its own referrer policy
     * still gets nosniff, so one existing header cannot suppress the other.
     */
    @Test
    public void oneExistingHeaderDoesNotSuppressTheOther() {
        HttpServletResponse response = mock(HttpServletResponse.class);
        when(response.containsHeader("X-Content-Type-Options")).thenReturn(false);
        when(response.containsHeader("Referrer-Policy")).thenReturn(true);
        I2PDefaultServlet.setSecurityHeaders(response);
        verify(response).setHeader("X-Content-Type-Options", "nosniff");
        verify(response, never()).setHeader("Referrer-Policy", "no-referrer");
    }
}
