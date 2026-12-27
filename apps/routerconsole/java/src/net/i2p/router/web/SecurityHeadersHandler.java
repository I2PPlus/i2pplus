package net.i2p.router.web;

import java.io.IOException;
import javax.servlet.ServletException;
import javax.servlet.http.HttpServletRequest;
import javax.servlet.http.HttpServletResponse;

import org.eclipse.jetty.server.Request;
import org.eclipse.jetty.server.handler.HandlerWrapper;

import net.i2p.I2PAppContext;

/**
 * <p>Adds the console's response headers to every response the console server
 * sends, not only to the JSPs that include {@code headers.jsi}.
 * <p>The headers were written per page, so the responses that do not go through a
 * page template had none of them: a {@code .js} or {@code .css} file from the
 * console carried no {@code X-Content-Type-Options}, no {@code Referrer-Policy}
 * and no {@code X-Frame-Options}, and an error page carried none either. The
 * crawl of the console counted those gaps as 219 missing nosniff, 226 missing
 * referrer policy and 52 pages that could be framed by another origin.
 * <p>A header already set by the page is left alone, so a page that names its own
 * policy - the log pages set their own CSP, the icon servlet sets its own
 * nosniff - keeps what it asked for.
 * <p>No Content-Security-Policy is added here. A policy strict enough to be worth
 * having blocks the inline handlers of the plugin pages the console serves
 * unmodified, and those pages are not ours to rewrite.
 * <p>Cookies are hardened further in, by {@link net.i2p.servlet.filters.SameSiteCookieFilter},
 * at the point the container queues them - by the time a response comes back up
 * through this handler its headers have been written, and editing them changes
 * nothing.
 *
 * @since 0.9.72+
 */
public class SecurityHeadersHandler extends HandlerWrapper {

    /**
     * <p>Property turning the frame restriction off - true to stop sending
     * {@code X-Frame-Options}, the switch {@link CSSHelper#shouldSendXFrame()}
     * reads on the page templates.
     */
    public static final String PROP_DISABLE_XFRAME = "routerconsole.disableXFrame";

    /** <p>Reads the console's config switches, like the page templates do. */
    private final I2PAppContext _context;

    /**
     * <p>Wraps the handlers whose responses it stamps.
     *
     * @param context the context to read {@link #PROP_DISABLE_XFRAME} from on
     *                every request, so a config change takes effect without a
     *                restart, as it does for the page templates
     */
    public SecurityHeadersHandler(I2PAppContext context) {
        super();
        _context = context;
    }

    /**
     * <p>Stamp the response and pass it on.
     *
     * @param target the URI being served
     * @param request the request being answered
     * @param response the response to stamp, before anything is written to it
     * @throws IOException if the handler below it fails writing
     * @throws ServletException if the handler below it fails
     */
    @Override
    public void handle(String target, Request baseRequest, HttpServletRequest request,
                       HttpServletResponse response) throws IOException, ServletException {
        applyHeaders(response, !_context.getBooleanProperty(PROP_DISABLE_XFRAME));
        super.handle(target, baseRequest, request, response);
    }

    /**
     * <p>Set each header the response does not already carry.
     * <p>Each is set only when absent: {@code setHeader} would replace a page's
     * own choice, and a page that names a policy knows something this handler
     * cannot see.
     *
     * @param response the response to stamp
     * @param sendXFrame false to leave the frame restriction off
     */
    static void applyHeaders(HttpServletResponse response, boolean sendXFrame) {
        if (!response.containsHeader("X-Content-Type-Options")) {
            response.setHeader("X-Content-Type-Options", "nosniff");
        }
        if (!response.containsHeader("Referrer-Policy")) {
            response.setHeader("Referrer-Policy", "same-origin");
        }
        if (sendXFrame && !response.containsHeader("X-Frame-Options")) {
            response.setHeader("X-Frame-Options", "SAMEORIGIN");
        }
    }
}
