package net.i2p.i2pcontrol;

import java.io.IOException;
import java.util.HashSet;
import java.util.Set;
import javax.servlet.ServletException;
import javax.servlet.http.HttpServletRequest;
import javax.servlet.http.HttpServletResponse;
import net.i2p.I2PAppContext;
import net.i2p.apache.http.conn.util.InetAddressUtils;
import net.i2p.data.DataHelper;
import net.i2p.util.Log;
import org.eclipse.jetty.server.Request;
import org.eclipse.jetty.server.handler.HandlerWrapper;

/**
 * <p>Block certain Host headers to prevent DNS rebinding attacks.
 *
 * This Handler wraps the ContextHandlerCollection, which handles
 * all the webapps (not just routerconsole).
 * Therefore, this protects all the webapps.
 *
 * This class is NOT used for the webapp or the bare ServerSocket implementation.
 */
public class HostCheckHandler extends HandlerWrapper {
    /** <p>Supplies the configuration and the log. */
    private final I2PAppContext _context;
    /** <p>Host names the service will answer for. */
    private final Set<String> _listenHosts;

    /**
     * <p>MUST call {@link #setListenHosts} afterwards.
     *
     * @param ctx application context, used to obtain the log for rejected Host headers
     */
    public HostCheckHandler(I2PAppContext ctx) {
        super();
        _context = ctx;
        _listenHosts = new HashSet<>(8);
    }

    /**
     * <p>Set the legal hosts.
     * Not synched. Call this BEFORE starting.
     * If empty, all are allowed.
     *
     * @param hosts contains hostnames or IPs. But we allow all IPs anyway.
     */
    public void setListenHosts(Set<String> hosts) {
        _listenHosts.clear();
        _listenHosts.addAll(hosts);
    }

    /**
     * <p>Block by Host header, pass everything else to the delegate.
     */
    @Override
    public void handle(String pathInContext,
                       Request baseRequest,
                       HttpServletRequest httpRequest,
                       HttpServletResponse httpResponse)
         throws IOException, ServletException
    {

        String host = httpRequest.getHeader("Host");
        if (!allowHost(host)) {
            Log log = _context.logManager().getLog(HostCheckHandler.class);
            String s = hostDenialMessage(host);
            log.warnThrottled("i2pcontrol-host-denied", s);
            httpResponse.sendError(403, s);
            return;
        }

        super.handle(pathInContext, baseRequest, httpRequest, httpResponse);
    }

    /**
     * <p>Should we allow a request with this Host header?
     *
     * ref: https://en.wikipedia.org/wiki/DNS_rebinding
     *
     * @param host the HTTP Host header, null ok
     * @return true if OK
     */
    private boolean allowHost(String host) {
        if (host == null)
            return true;
        // common cases
        if (host.equals("127.0.0.1:7650") ||
            host.equals("localhost:7650"))
            return true;
        // all allowed?
        if (_listenHosts.isEmpty())
            return true;
        host = getHost(host);
        if (_listenHosts.contains(host))
            return true;
        // allow all IP addresses
        if (InetAddressUtils.isIPv4Address(host) || InetAddressUtils.isIPv6Address(host))
            return true;
        return false;
    }

    /**
     * <p>Strip [] and port from a host header
     *
     * @param host the HTTP Host header non-null
     * @return the host with IPv6 brackets and any port removed
     */
    private static String getHost(String host) {
        if (host.startsWith("[")) {
            host = host.substring(1);
            int brack = host.indexOf(']');
            if (brack >= 0)
                host = host.substring(0, brack);
        } else {
            int colon = host.indexOf(':');
            if (colon >= 0)
                host = host.substring(0, colon);
        }
        return host;
    }

    /** <p>Columns one emitted line of the denial message may spend. */
    static final int DENIAL_LINE_BUDGET = 100;

    /** <p>What happened, with the header named once rather than twice. */
    private static final String DENIAL_HEAD =
            "I2PControl request denied -> The Host header is not in the allowed hosts";

    /** <p>What to do about it. */
    private static final String DENIAL_ADVICE =
            "\n* To allow it, add this line to I2PControl.conf and restart:";

    /** <p>The config line up to the host value. */
    private static final String DENIAL_CONFIG =
            "\n* " + I2PControlController.PROP_ALLOWED_HOSTS + '=';

    /**
     * <p>Characters of a client-supplied Host header the message carries - what
     * the line budget leaves once the config line's own key is paid for.
     */
    static final int HOST_MAX = DENIAL_LINE_BUDGET - DENIAL_CONFIG.length();

    /**
     * <p>The denial shown to the client as the 403 body and written to the log.
     *
     * <p>The Host header is text the client writes and Jetty caps only its size,
     * so the old message echoed it twice with no length limit: one request with a
     * four-kilobyte header wrote an eight-kilobyte row, and it did so at
     * {@code logAlways} with no throttle, so a probe loop paid for it every time.
     * The host is now named once, bounded to what the line budget leaves
     * ({@value #DENIAL_LINE_BUDGET} columns), and every emitted line fits it.
     *
     * @param host the Host header as sent, not null
     * @return the message, never null
     * @since 0.9.72+
     */
    static String hostDenialMessage(String host) {
        String h = DataHelper.stripHTML(getHost(host));
        if (h.length() > HOST_MAX)
            h = h.substring(0, HOST_MAX);
        return DENIAL_HEAD + DENIAL_ADVICE + DENIAL_CONFIG + h;
    }
}
