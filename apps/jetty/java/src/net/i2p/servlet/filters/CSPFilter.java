package net.i2p.servlet.filters;

import java.io.IOException;

import javax.servlet.Filter;
import javax.servlet.FilterChain;
import javax.servlet.FilterConfig;
import javax.servlet.ServletException;
import javax.servlet.ServletRequest;
import javax.servlet.ServletResponse;
import javax.servlet.http.HttpServletResponse;

/**
 * <p>Filter to answer every response of a webapp with a Content-Security-Policy.
 * <p>
 * Imagegen's page is a static file: the container's default servlet writes it, so
 * no page-level header code runs for it and it reaches the browser with no policy
 * at all, while the images its servlets produce are SVG, a format that carries
 * script once the browser is sent it as a document. A filter is the one place that
 * sees both the static file and the servlets, and it is the same hook the console
 * and the address book use for their headers.
 * <p>
 * What a page may load is the page's business, so the policy is the webapp's own:
 * set it in the <code>policy</code> init-param of the descriptor. A descriptor that
 * declares none gets {@link #DEFAULT_POLICY}.
 * <p>
 * Register it in the webapp's <code>web.xml</code> mapped to <code>/*</code>.
 *
 * @since 0.9.72+
 */
public class CSPFilter implements Filter {

    /**
     * <p>The policy for a descriptor that declares none. Same origin for everything:
     * the narrowest policy that cannot break a webapp's own files, and enough to
     * stop a document of attacker-supplied markup running script of its own.
     */
    static final String DEFAULT_POLICY = "default-src 'self'";

    /** <p>The header, spelled once so the filter and its test cannot disagree. */
    static final String HEADER = "Content-Security-Policy";

    /** <p>The name of the descriptor's init-param holding the policy. */
    static final String PARAM = "policy";

    /** <p>Policy this instance sends, taken from the descriptor in {@link #init}. */
    private String _policy;

    /**
     * <p>A filter instance is created before the descriptor is read, so it starts on
     * the default policy and {@link #init} replaces it with the webapp's own.
     */
    public CSPFilter() {
        _policy = DEFAULT_POLICY;
    }

    /**
     * <p>Reads the policy out of this webapp's descriptor.
     *
     * @param filterConfig the descriptor for this webapp
     * @throws ServletException never, the param is read, not validated
     */
    @Override
    public void init(FilterConfig filterConfig) throws ServletException {
        _policy = resolvePolicy(filterConfig.getInitParameter(PARAM));
    }

    @Override
    public void destroy() {
        // no-op
    }

    /**
     * <p>Resolves the policy one webapp sends. A blank param is treated as no param:
     * a descriptor that leaves the value empty means the default, not a policy of
     * nothing, which is what an empty header would ask the browser to enforce.
     *
     * @param fromDescriptor the <code>policy</code> init-param, null or blank when the
     *                       descriptor declares none
     * @return the policy to send, never null or blank
     */
    static String resolvePolicy(String fromDescriptor) {
        if (fromDescriptor == null) {
            return DEFAULT_POLICY;
        }
        String trimmed = fromDescriptor.trim();
        return trimmed.isEmpty() ? DEFAULT_POLICY : trimmed;
    }

    /**
     * <p>Sends the policy, then runs the rest of the chain, so the header is in place
     * before the static file or the image is written and the response can commit.
     * A policy already set further up the chain is left alone: the servlet that set
     * it knows its own response better than this filter does.
     *
     * @param request the request being filtered
     * @param response the response the policy is written to
     * @param chain the rest of the filter chain and the target servlet
     * @throws IOException if the chain fails
     * @throws ServletException if the chain fails
     */
    @Override
    public void doFilter(ServletRequest request, ServletResponse response, FilterChain chain)
        throws IOException, ServletException {
        if (response instanceof HttpServletResponse) {
            HttpServletResponse resp = (HttpServletResponse) response;
            if (!resp.containsHeader(HEADER)) {
                resp.setHeader(HEADER, _policy);
            }
        }
        chain.doFilter(request, response);
    }
}
