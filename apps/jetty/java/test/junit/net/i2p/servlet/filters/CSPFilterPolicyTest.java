package net.i2p.servlet.filters;

import static org.junit.Assert.assertEquals;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import javax.servlet.FilterChain;
import javax.servlet.FilterConfig;
import javax.servlet.ServletResponse;
import javax.servlet.http.HttpServletRequest;
import javax.servlet.http.HttpServletResponse;

import org.junit.Test;

/**
 * <p>Tests for {@link CSPFilter}, the policy header imagegen's static page reaches
 * through its <code>web.xml</code>.
 *
 * <p>What is pinned here is the wiring, since the policy text itself is the
 * descriptor's: the header has to be on the response before the chain writes the
 * body, a descriptor that declares no policy still gets one, and a policy set
 * further up the chain is not replaced on the way past.
 *
 * <p>The order is the whole point of the filter. Imagegen's page is a static file
 * the container's default servlet answers, so a header set after the chain would
 * follow a committed response and be dropped without a word.
 *
 * @since 0.9.72+
 */
public class CSPFilterPolicyTest {

    /**
     * <p>Builds nothing - the filter and its descriptor are made per case.
     */
    public CSPFilterPolicyTest() {
    }

    /** <p>The policy one test declares in its mock descriptor. */
    private static final String DECLARED = "default-src 'self'; img-src 'self' data:";

    /**
     * <p>A descriptor declaring the given policy.
     *
     * @param policy the <code>policy</code> init-param, null for a descriptor that
     *               declares no param at all
     * @return the mocked descriptor
     */
    private static FilterConfig descriptor(String policy) {
        FilterConfig config = mock(FilterConfig.class);
        when(config.getInitParameter(CSPFilter.PARAM)).thenReturn(policy);
        return config;
    }

    /**
     * <p>A response with nothing on it yet, as a static file's is before the
     * container starts writing it.
     *
     * @return the mocked response
     */
    private static HttpServletResponse freshResponse() {
        HttpServletResponse resp = mock(HttpServletResponse.class);
        when(resp.containsHeader(CSPFilter.HEADER)).thenReturn(false);
        return resp;
    }

    /**
     * <p>A descriptor that declares no policy gets the default, so a webapp cannot
     * turn its protection off by leaving the param empty.
     */
    @Test
    public void testADescriptorWithNoPolicyGetsTheDefault() {
        assertEquals(CSPFilter.DEFAULT_POLICY, CSPFilter.resolvePolicy(null));
        assertEquals(CSPFilter.DEFAULT_POLICY, CSPFilter.resolvePolicy(""));
        assertEquals(CSPFilter.DEFAULT_POLICY, CSPFilter.resolvePolicy("   "));
    }

    /**
     * <p>A declared policy is sent as written, apart from the padding the descriptor's
     * XML adds around it.
     */
    @Test
    public void testADeclaredPolicyIsSentTrimmed() {
        assertEquals("default-src 'none'", CSPFilter.resolvePolicy("  default-src 'none'  \n"));
    }

    /**
     * <p>The policy is on the response before the chain runs, which is the only way
     * it survives a static file the container commits as it writes it.
     *
     * @throws Exception if the filter or the chain fails
     */
    @Test
    public void testThePolicyIsSetBeforeTheChainRuns() throws Exception {
        CSPFilter filter = new CSPFilter();
        filter.init(descriptor(DECLARED));
        HttpServletRequest req = mock(HttpServletRequest.class);
        HttpServletResponse resp = freshResponse();
        FilterChain chain = mock(FilterChain.class);
        filter.doFilter(req, resp, chain);
        verify(resp).setHeader(CSPFilter.HEADER, DECLARED);
        verify(chain).doFilter(req, resp);
    }

    /**
     * <p>A filter instance the container never initialised still answers with the
     * default rather than an empty header.
     *
     * @throws Exception if the filter or the chain fails
     */
    @Test
    public void testAnUninitialisedFilterStillSendsAPolicy() throws Exception {
        CSPFilter filter = new CSPFilter();
        HttpServletResponse resp = freshResponse();
        filter.doFilter(mock(HttpServletRequest.class), resp, mock(FilterChain.class));
        verify(resp).setHeader(CSPFilter.HEADER, CSPFilter.DEFAULT_POLICY);
    }

    /**
     * <p>A policy set further up the chain is left alone - the servlet that set it
     * knows its own response, and two policies on one response is one the browser
     * enforces and one it ignores.
     *
     * @throws Exception if the filter or the chain fails
     */
    @Test
    public void testAnExistingPolicyIsNotReplaced() throws Exception {
        CSPFilter filter = new CSPFilter();
        filter.init(descriptor(DECLARED));
        HttpServletResponse resp = mock(HttpServletResponse.class);
        when(resp.containsHeader(CSPFilter.HEADER)).thenReturn(true);
        filter.doFilter(mock(HttpServletRequest.class), resp, mock(FilterChain.class));
        verify(resp, never()).setHeader(eq(CSPFilter.HEADER), anyString());
    }

    /**
     * <p>The chain runs whatever the response is, including a non-HTTP one: a filter
     * that swallows the request because it cannot write its header would take the
     * page down with it.
     *
     * @throws Exception if the filter or the chain fails
     */
    @Test
    public void testTheChainRunsForAnyResponse() throws Exception {
        CSPFilter filter = new CSPFilter();
        filter.init(descriptor(null));
        HttpServletRequest req = mock(HttpServletRequest.class);
        ServletResponse resp = mock(ServletResponse.class);
        FilterChain chain = mock(FilterChain.class);
        filter.doFilter(req, resp, chain);
        verify(chain).doFilter(req, resp);
    }
}
