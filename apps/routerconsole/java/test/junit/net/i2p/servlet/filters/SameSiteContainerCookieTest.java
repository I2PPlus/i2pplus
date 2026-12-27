package net.i2p.servlet.filters;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import java.util.ArrayList;
import java.util.List;
import javax.servlet.http.HttpServletRequest;
import javax.servlet.http.HttpServletRequestWrapper;
import org.eclipse.jetty.http.HttpField;
import org.eclipse.jetty.http.HttpFields;
import org.eclipse.jetty.server.Request;
import org.eclipse.jetty.server.Response;
import org.junit.Test;

/**
 * <p>Unit tests for {@code SameSiteCookieFilter.hardenContainerCookies}, the
 * SameSite attribute the filter puts on the cookies the container queues.
 * <p>The session cookie is the one at issue. The container's session handler
 * writes it into the container's own response object, never through the servlet
 * response, so the filter's response wrapper cannot see it, and the Jetty shipped
 * here has no SameSite support to ask of it. The crawl of the console counted 119
 * responses whose session cookie carried no SameSite at all.
 */
public class SameSiteContainerCookieTest {

    /**
     * <p>The class holds no state - each case builds its own request - so a bare
     * instance is ready for the runner to call the cases on.
     */
    public SameSiteContainerCookieTest() {}

    /**
     * <p>A container request whose response holds the given cookies.
     *
     * @param cookies the {@code Set-Cookie} values as the container wrote them
     * @return the request to hand to the filter
     */
    private static Request requestWithCookies(String... cookies) {
        HttpFields fields = new HttpFields();
        for (String cookie : cookies) {
            fields.add("Set-Cookie", cookie);
        }
        Response response = mock(Response.class);
        when(response.getHttpFields()).thenReturn(fields);
        when(response.isCommitted()).thenReturn(false);
        Request request = mock(Request.class);
        when(request.getResponse()).thenReturn(response);
        return request;
    }

    /**
     * <p>The {@code Set-Cookie} values a header set now holds, in order.
     *
     * @param request the request whose response headers to read
     * @return one entry per cookie
     */
    private static List<String> cookiesOf(Request request) {
        List<String> rv = new ArrayList<>(4);
        for (HttpField field : request.getResponse().getHttpFields()) {
            if ("Set-Cookie".equalsIgnoreCase(field.getName())) {
                rv.add(field.getValue());
            }
        }
        return rv;
    }

    /**
     * <p>The session cookie the container mints - the case no response wrapper
     * reaches - gets the attribute, and its existing attributes are untouched.
     */
    @Test
    public void theSessionCookieIsStamped() {
        Request request = requestWithCookies("I2PSESSIONID=1abc2def;Path=/;HttpOnly");
        SameSiteCookieFilter.hardenContainerCookies(request);
        List<String> cookies = cookiesOf(request);
        assertEquals(1, cookies.size());
        assertEquals("I2PSESSIONID=1abc2def;Path=/;HttpOnly; SameSite=Lax", cookies.get(0));
    }

    /**
     * <p>A cookie that already names a SameSite of its own keeps it. The login
     * cookie writes its own, and a second attribute would replace it with this
     * filter's weaker one.
     */
    @Test
    public void anExistingAttributeIsLeftAlone() {
        Request request = requestWithCookies("I2PSESSIONID=1abc;Path=/; SameSite=Strict",
                                             "OTHER=2;Path=/;samesite=None");
        SameSiteCookieFilter.hardenContainerCookies(request);
        List<String> cookies = cookiesOf(request);
        assertEquals(2, cookies.size());
        assertFalse(cookies.get(0).contains("Lax"));
        assertFalse(cookies.get(1).contains("Lax"));
    }

    /**
     * <p>Every cookie on the response is stamped and none is lost. The rewrite
     * removes the header and re-adds the whole list, so a one-at-a-time pass would
     * drop the cookies queued before the one being rewritten.
     */
    @Test
    public void allQueuedCookiesSurviveTheRewrite() {
        Request request = requestWithCookies("A=1;Path=/", "B=2;Path=/", "C=3;Path=/");
        SameSiteCookieFilter.hardenContainerCookies(request);
        List<String> cookies = cookiesOf(request);
        assertEquals(3, cookies.size());
        for (String cookie : cookies) {
            assertTrue(cookie + " has no attribute", cookie.endsWith("; SameSite=Lax"));
        }
        assertEquals("A=1;Path=/; SameSite=Lax", cookies.get(0));
        assertEquals("C=3;Path=/; SameSite=Lax", cookies.get(2));
    }

    /**
     * <p>An {@code Expires} date, the one part of a cookie value holding a comma,
     * is rewritten intact. The value is taken from the field, never re-parsed as a
     * comma-separated list, so the date is not cut in half.
     */
    @Test
    public void anExpiresDateIsNotSplitAtItsComma() {
        String cookie = "I2PSESSIONID=1abc;Expires=Thu, 01 Jan 1970 00:00:00 GMT;Path=/";
        Request request = requestWithCookies(cookie);
        SameSiteCookieFilter.hardenContainerCookies(request);
        assertEquals(cookie + "; SameSite=Lax", cookiesOf(request).get(0));
    }

    /**
     * <p>A header written in another case is still recognised as a cookie - the
     * name is case-insensitive on the wire, and the container and a servlet need
     * not agree on the spelling.
     */
    @Test
    public void theHeaderIsMatchedWhateverItsCase() {
        HttpFields fields = new HttpFields();
        fields.add("set-cookie", "A=1;Path=/");
        Response response = mock(Response.class);
        when(response.getHttpFields()).thenReturn(fields);
        Request request = mock(Request.class);
        when(request.getResponse()).thenReturn(response);
        SameSiteCookieFilter.hardenContainerCookies(request);
        List<String> cookies = cookiesOf(request);
        assertEquals(1, cookies.size());
        assertTrue(cookies.get(0).endsWith("; SameSite=Lax"));
    }

    /**
     * <p>Nothing else on the response is touched, and a response carrying no cookie
     * at all is not rewritten - most console responses are of that kind, so the
     * pass costs them nothing.
     */
    @Test
    public void otherHeadersAreLeftAlone() {
        HttpFields fields = new HttpFields();
        fields.add("Content-Type", "text/html; charset=UTF-8");
        fields.add("X-Frame-Options", "SAMEORIGIN");
        Response response = mock(Response.class);
        when(response.getHttpFields()).thenReturn(fields);
        Request request = mock(Request.class);
        when(request.getResponse()).thenReturn(response);
        SameSiteCookieFilter.hardenContainerCookies(request);
        assertEquals("text/html; charset=UTF-8", fields.getStringField("Content-Type"));
        assertEquals("SAMEORIGIN", fields.getStringField("X-Frame-Options"));
        assertTrue(cookiesOf(request).isEmpty());
    }

    /**
     * <p>A response already committed has its headers on the wire, so rewriting
     * them would be a no-op at best - the fields are not even read.
     */
    @Test
    public void aCommittedResponseIsNotRewritten() {
        Response response = mock(Response.class);
        when(response.isCommitted()).thenReturn(true);
        Request request = mock(Request.class);
        when(request.getResponse()).thenReturn(response);
        SameSiteCookieFilter.hardenContainerCookies(request);
        verify(response, never()).getHttpFields();
    }

    /**
     * <p>A request another filter has wrapped is unwrapped and stamped all the
     * same - the chain reaches this filter with someone else's wrapper on it, and
     * the container's response is behind that.
     */
    @Test
    public void aWrappedRequestIsStillStamped() {
        Request request = requestWithCookies("I2PSESSIONID=1abc;Path=/");
        HttpServletRequest wrapped = new HttpServletRequestWrapper(request);
        SameSiteCookieFilter.hardenContainerCookies(wrapped);
        assertTrue(cookiesOf(request).get(0).endsWith("; SameSite=Lax"));
    }

    /**
     * <p>A request that is not the container's own - a mock in a test, a container
     * that is not Jetty - is left alone rather than failing.
     */
    @Test
    public void aForeignRequestIsIgnored() {
        HttpServletRequest request = mock(HttpServletRequest.class);
        SameSiteCookieFilter.hardenContainerCookies(request);
    }
}
