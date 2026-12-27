package net.i2p.router.web;

import static org.junit.Assert.assertEquals;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import javax.servlet.http.HttpServletResponse;
import org.junit.Test;

/**
 * <p>Unit tests for {@link SecurityHeadersHandler#applyHeaders}, the headers the
 * console server puts on every response.
 * <p>The headers used to be written by {@code headers.jsi}, which only the page
 * templates include. Everything served without a template - a {@code .js} or
 * {@code .css} file, a raw {@code .txt} view, an error page - reached the browser
 * with none of them, and the crawl of the console counted 219 responses without
 * {@code X-Content-Type-Options}, 226 without a {@code Referrer-Policy} and 52
 * pages another origin could frame.
 */
public class SecurityHeadersHandlerTest {

    /**
     * <p>A response with nothing set on it yet.
     *
     * @return the mock to stamp
     */
    private static HttpServletResponse fresh() {
        HttpServletResponse response = mock(HttpServletResponse.class);
        when(response.containsHeader(org.mockito.ArgumentMatchers.anyString())).thenReturn(false);
        return response;
    }

    /**
     * <p>A plain response gets all three.
     */
    @Test
    public void plainResponseIsStamped() {
        HttpServletResponse response = fresh();
        SecurityHeadersHandler.applyHeaders(response, true);
        verify(response).setHeader("X-Content-Type-Options", "nosniff");
        verify(response).setHeader("Referrer-Policy", "same-origin");
        verify(response).setHeader("X-Frame-Options", "SAMEORIGIN");
    }

    /**
     * <p>A page that named its own referrer policy keeps it - the log pages and
     * the icon servlet set their own headers, and replacing them would undo a
     * choice made with more knowledge than this handler has.
     */
    @Test
    public void anExistingPolicyIsLeftAlone() {
        HttpServletResponse response = mock(HttpServletResponse.class);
        when(response.containsHeader(org.mockito.ArgumentMatchers.anyString())).thenReturn(false);
        when(response.containsHeader("Referrer-Policy")).thenReturn(true);
        when(response.containsHeader("X-Content-Type-Options")).thenReturn(true);
        SecurityHeadersHandler.applyHeaders(response, true);
        verify(response, never()).setHeader(org.mockito.ArgumentMatchers.eq("Referrer-Policy"),
                                           org.mockito.ArgumentMatchers.anyString());
        verify(response, never()).setHeader(org.mockito.ArgumentMatchers.eq("X-Content-Type-Options"),
                                            org.mockito.ArgumentMatchers.anyString());
        verify(response).setHeader("X-Frame-Options", "SAMEORIGIN");
    }

    /**
     * <p>{@code routerconsole.disableXFrame=true} turns the frame restriction off,
     * the same switch the page templates read.
     */
    @Test
    public void frameRestrictionCanBeTurnedOff() {
        HttpServletResponse response = fresh();
        SecurityHeadersHandler.applyHeaders(response, false);
        verify(response, never()).setHeader(org.mockito.ArgumentMatchers.eq("X-Frame-Options"),
                                            org.mockito.ArgumentMatchers.anyString());
        verify(response).setHeader("X-Content-Type-Options", "nosniff");
    }

    /**
     * <p>No Content-Security-Policy comes from here. The plugin pages the console
     * serves unmodified carry inline handlers, and a policy strict enough to be
     * worth having would switch them off.
     */
    @Test
    public void noContentSecurityPolicyIsAdded() {
        HttpServletResponse response = fresh();
        SecurityHeadersHandler.applyHeaders(response, true);
        verify(response, never()).setHeader(org.mockito.ArgumentMatchers.eq("Content-Security-Policy"),
                                            org.mockito.ArgumentMatchers.anyString());
    }

    /**
     * <p>The property name is the one the console's own config page writes, so the
     * switch cannot be spelled two ways.
     */
    @Test
    public void thePropertyIsTheOneCSSHelperReads() {
        assertEquals("routerconsole.disableXFrame", SecurityHeadersHandler.PROP_DISABLE_XFRAME);
    }
}
