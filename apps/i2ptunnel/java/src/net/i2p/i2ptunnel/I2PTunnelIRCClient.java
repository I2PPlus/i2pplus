package net.i2p.i2ptunnel;

import java.io.IOException;
import java.io.InterruptedIOException;
import java.net.ConnectException;
import java.net.Socket;
import java.net.UnknownHostException;
import java.util.ArrayList;
import java.util.List;
import java.util.Properties;
import java.util.StringTokenizer;
import net.i2p.I2PException;
import net.i2p.client.I2PClient;
import net.i2p.client.streaming.I2PSocket;
import net.i2p.client.streaming.I2PSocketAddress;
import net.i2p.client.streaming.I2PSocketOptions;
import net.i2p.data.DataHelper;
import net.i2p.data.Destination;
import net.i2p.i2ptunnel.irc.DCCClientManager;
import net.i2p.i2ptunnel.irc.DCCHelper;
import net.i2p.i2ptunnel.irc.I2PTunnelDCCServer;
import net.i2p.i2ptunnel.irc.IrcInboundFilter;
import net.i2p.i2ptunnel.irc.IrcOutboundFilter;
import net.i2p.i2ptunnel.irc.IrcSession;
import net.i2p.util.EventDispatcher;
import net.i2p.util.I2PAppThread;
import net.i2p.util.PortMapper;
import net.i2p.util.ThreadNames;

// TODO: Consider extending I2PTunnelClient to reduce code duplication.
/**
 * <p>IRC client tunnel with DCC support and filtering.
*/
public class I2PTunnelIRCClient extends I2PTunnelClientBase {

    /** <p>List of Destination objects that we point at. */
    private final List<I2PSocketAddress> _addrs;
    /**
     * <p>Read timeout in milliseconds applied to each client socket, adjustable with
     * setReadTimeout() after the tunnel is built. Resolved by
     * {@link #readTimeoutMs(Properties)}: the operator's value if the tunnel
     * configures one, otherwise the IRC latency tolerance.
     */
    protected long readTimeout;
    /** <p>Whether DCC connections are supported. */
    private final boolean _dccEnabled;
    /** <p>Serves inbound DCC connections, if any. Volatile: created on the filter thread, closed under the outer monitor. */
    private volatile I2PTunnelDCCServer _DCCServer;
    /** <p>Opens outbound DCC connections, if any. Volatile as above. */
    private volatile DCCClientManager _DCCClientManager;
    /** <p>True once close() has run, so the lazy DCC factories do not resurrect a closed pair. */
    private volatile boolean _dccClosed;

    /**
     * <p>Client option key enabling the DCC file transfer manager.
     *
     * @since 0.8.9
     */
    public static final String PROP_DCC = "i2ptunnel.ircclient.enableDCC";

    /**
     * <p>Create an IRC client on the given local port.
     * <p>
     * Since 0.9.20 this is fast, and does NOT connect the manager to the router,
     * or open the local socket. You MUST call {@link #startRunning()} for that.
     *
     * @param localPort if 0, use any port, get actual port selected with getLocalPort()
     * @param destinations peers we target, comma- or space-separated. Since 0.9.9, each dest may be appended with :port
     * @param l the logging instance
     * @param ownDest whether to use an owned destination
     * @param notifyThis the event dispatcher for notifications
     * @param tunnel the I2PTunnel instance
     * @param pkf path to the private key file, or null to generate a transient key
     * @throws IllegalArgumentException if the I2PTunnel does not contain
     *                                  valid config to contact the router
     */
    public I2PTunnelIRCClient(
                              int localPort,
                              String destinations,
                              Logging l,
                              boolean ownDest,
                              EventDispatcher notifyThis,
                              I2PTunnel tunnel, String pkf) throws IllegalArgumentException {
        super(localPort, ownDest, l, notifyThis,
              "IRC Client on " + tunnel.listenHost + ':' + localPort, tunnel, pkf);
        // force connect delay and bulk profile
        Properties opts = tunnel.getClientOptions();
        if (opts.getProperty("i2p.streaming.connectDelay") == null)
            opts.setProperty("i2p.streaming.connectDelay", "150");
        opts.remove("i2p.streaming.maxWindowSize");
        if (opts.getProperty(I2PSocketOptions.PROP_CONNECT_TIMEOUT) == null)
            opts.setProperty(I2PSocketOptions.PROP_CONNECT_TIMEOUT, "180000");
        if (opts.getProperty(I2PSocketOptions.PROP_MAX_CONNECT_TIMEOUT) == null)
            opts.setProperty(I2PSocketOptions.PROP_MAX_CONNECT_TIMEOUT, "300000");
        setLatencyTolerantOptions(opts);
        readTimeout = readTimeoutMs(opts);
        if (opts.getProperty("i2cp.leaseSetEncType") == null)
            opts.setProperty("i2cp.leaseSetEncType", "4,0");

        _addrs = new ArrayList<>(4);
        buildAddresses(destinations);

        if (_addrs.isEmpty()) {
            l.log("[IRC Client] No target destinations found");
            notifyEvent("openClientResult", "error");
            // Nothing is listening for the above event, so it's useless
            // Maybe figure out where to put a waitEventValue("openClientResult") ??
            // In the meantime, let's do this the easy way

            // Don't close() here, because it does a removeSession() and then
            // TunnelController can't acquire() it to release() it.
            // Unfortunately, super() built the whole tunnel before we get here.
            throw new IllegalArgumentException("No valid target destinations found");
        }

        setName("IRCProxy");

        _dccEnabled = Boolean.parseBoolean(tunnel.getClientOptions().getProperty(PROP_DCC));
        String to = tunnel.getClientOptions().getProperty(I2PClient.PROP_TUNNEL_BUILD_TIMEOUT);
        if (to == null) tunnel.getClientOptions().setProperty(I2PClient.PROP_TUNNEL_BUILD_TIMEOUT, "60");

        notifyEvent("openIRCClientResult", "ok");
    }

    /**
     * <p>Parse the destination list from config.
     *
     * @param destinations comma-separated destination list, null for none
     * @since 0.9.9 moved from constructor
     */
    private void buildAddresses(String destinations) {
        if (destinations == null)
            return;
        StringTokenizer tok = new StringTokenizer(destinations, ", ");
        synchronized(_addrs) {
            _addrs.clear();
            while (tok.hasMoreTokens()) {
                String destination = tok.nextToken();
                try {
                    // Try to resolve here but only log if it doesn't.
                    // Note that b32 _addrs will often not be resolvable at instantiation time.
                    // We will try again to resolve in clientConnectionRun()
                    I2PSocketAddress addr = new I2PSocketAddress(destination);
                    _addrs.add(addr);
                    if (addr.isUnresolved()) {
                        String name = addr.getHostName();
                        if (name.length() == 60 && name.endsWith(".b32.i2p"))
                            l.log("[IRC Client] Warning - Could not resolve " + name +
                                  ", perhaps it is not up, will retry when connecting.");
                        else
                            l.log("[IRC Client] Warning - Could not resolve " + name +
                                  ", you must add it to your addressbook for it to work.");
                    }
                } catch (IllegalArgumentException iae) {
                     l.log("✖ [IRC Client] Bad destination " + destination + " - " + iae);
                }
            }
        }
    }

    /**
     * <p>Relays a new local connection to a configured IRC destination, retrying failures.
     */
    @Override
    protected void clientConnectionRun(Socket s) {
        if (_log.shouldInfo())
            _log.info("[IRC Client] New connection -> Client: " + s.getInetAddress() +
                      " * Local port: " + s.getLocalPort());
        I2PSocket i2ps = null;
        int failures = 0;
        int destBase;
        synchronized(_addrs) {
            destBase = _addrs.isEmpty() ? 0 : _context.random().nextInt(_addrs.size());
        }
        I2PSocketAddress addr = pickDestination(destBase, 0);
        try {
            if (addr == null)
                throw new UnknownHostException("No valid destination configured");
            int port = addr.getPort();
            // Retry on transient connection failures (tunnel build failure,
            // temporary no-routes). NoRouteToHostException is thrown when the
            // destination is unreachable or tunnels fail to build, which on a
            // slow or hidden service is often transient. Give the pool time to
            // recover between attempts with exponential backoff, and fail fast
            // when the client outbound pool provably has no tunnels and none
            // are being built - further retries cannot succeed.
            // When more than one destination is configured, rotate round-robin
            // through them (from a random start) so an unreachable target does
            // not consume every attempt - the other destinations each get a try.
            while (true) {
                try {
                    // Re-resolve on each attempt so a b32 destination that could
                    // not be resolved earlier is picked up once its LeaseSet
                    // becomes available.
                    Destination clientDest = addr.getAddress();
                    if (clientDest == null)
                        throw new UnknownHostException("Could not resolve " + addr.getHostName());
                    i2ps = createI2PSocket(clientDest, port);
                    break;
                } catch (IOException ioe) {
                    failures++;
                    if (!shouldRetry(failures, ioe))
                        throw ioe;
                    if (!retryDelay(failures)) // interrupted by tunnel shutdown
                        throw ioe;
                    addr = pickDestination(destBase, failures);
                    if (addr == null) // targets removed mid-connection
                        throw ioe;
                    port = addr.getPort();
                    if (_log.shouldInfo())
                        _log.info("[IRC Client] Connect attempt " + (failures + 1) + '/' + IRC_CONNECT_MAX_ATTEMPTS +
                                  " failed (" + DataHelper.messageOf(ioe) + ") -> Retrying the connect");
                } catch (I2PException ie) {
                    failures++;
                    if (!shouldRetry(failures, ie))
                        throw ie;
                    if (!retryDelay(failures)) // interrupted by tunnel shutdown
                        throw ie;
                    addr = pickDestination(destBase, failures);
                    if (addr == null) // targets removed mid-connection
                        throw ie;
                    port = addr.getPort();
                    if (_log.shouldInfo())
                        _log.info("[IRC Client] Connect attempt " + (failures + 1) + '/' + IRC_CONNECT_MAX_ATTEMPTS +
                                  " failed (" + DataHelper.messageOf(ie) + ") -> Retrying the connect");
                }
            }
            i2ps.setReadTimeout(readTimeout);
            // One record shared by both filters: whichever ends the session
            // writes the one row naming the reason, and that row names the peer
            // so a reader can find the streaming rows for the same connection.
            Destination ircPeer = addr != null ? addr.getAddress() : null;
            String peerTag = ircPeer != null ? ircPeer.calculateHash().toShortBase32() : null;
            IrcSession session = new IrcSession(_log, peerTag);
            if (_log.shouldInfo()) {
                _log.info("[IRC Client] Session open" +
                          (peerTag != null ? " with [" + peerTag + ']' : ""));
            }
            StringBuffer expectedPong = new StringBuffer();
            DCCHelper dcc = _dccEnabled ? new DCC(s.getLocalAddress().getAddress()) : null;
            Thread in = new I2PAppThread(new IrcInboundFilter(s, i2ps, expectedPong, _log, dcc, session),
                                         "IRCCln" + ThreadNames.seq(_clientId), true);
            in.start();
            Runnable out = new IrcOutboundFilter(s, i2ps, expectedPong, _log, dcc, session);
            // we are called from an unlimited thread pool, so run inline
            out.run();
        } catch (IOException | I2PException ex) {
            // generally NoRouteToHostException or a connect timeout
            String reason = ex.getMessage();
            if (_log.shouldWarn())
                _log.warn("[IRC Client] Connect failed after " + failures + " attempts -> " +
                          (reason != null ? reason : ex.getClass().getSimpleName()));
            try {
                // Send a response so the user doesn't just see a disconnect
                // and blame his router or the network.
                String name = addr != null ? addr.getHostName() : "undefined";
                String msg = ":" + name + " 499 you :" + ex + "\r\n";
                s.getOutputStream().write(DataHelper.getUTF8(msg));
            } catch (IOException ioe) { /* ignored */ }
        } finally {
            // only because we are running it inline
            closeSocket(s);
            if (i2ps != null) {
                try { i2ps.close(); } catch (IOException ioe) { /* ignored */ }
                synchronized (sockLock) {
                    mySockets.remove(i2ps);
                }
            }
        }

    }

    /**
     * <p>How long an IRC connection may stay quiet - no forward progress, no packet
     * from the peer - before it is dropped, in ms (600s).
     * <p>The IRC keepalive cycle sets the floor, not a guess about the network:
     * an I2P IRC server times an idle client out at 300s and the client's own
     * PING cycle is set past that at 320s, so a session both ends are content
     * with carries no line in either direction for up to about 320s. Any
     * transport bound under that cycle closes sessions that were working, and
     * the router-wide streaming bounds are: 21 remote-silence disconnects in 24
     * minutes, every one of them a few seconds past the router's 300s window -
     * the transport gave up on the path at the moment the server's keepalive
     * would have proved it alive.
     * <p>Two full keepalive cycles is the margin, because a PONG crossing a slow
     * multi-hop path is precisely the case this window exists for, and latency
     * on a path to an IRC server is often poor. A peer that is really gone is
     * still dropped inside 10 minutes, well inside the tunnel's own 15-minute
     * idle close, so the teardown names a reason instead of going silent. One
     * figure for all three IRC bounds also keeps the application-level read from
     * ending a session the transport was still willing to carry.
     *
     * @since 0.9.72+
     */
    static final long IRC_LATENCY_TOLERANCE_MS = 600 * 1000L;

    /**
     * <p>How many times one packet of an established IRC stream may be resent before
     * streaming drops the stream (2,400 sends).
     * <p>This is not a liveness bound, and measured over 15.5 hours it never saved
     * a session either: 49 IRC sessions were closed by "Established retransmit
     * budget exhausted, closing * Sends: 122 * Cap: 120", and after the ceiling
     * was raised the same sessions were closed by the socket read timeout at the
     * same rate. The cap only binds a stream that has already acknowledged data,
     * so what it ends is a working session with one hole in it.
     * <p>A head-of-line packet is resent about once a second once the RTO has
     * backed off, so one send per second of tolerance lands the cap in the same
     * 600s as the read timeout, and whichever fires first is what names the
     * teardown. Four times that keeps the counter clear of every liveness bound,
     * so what ends a session is the peer going silent, not a send count.
     *
     * @since 0.9.72+
     */
    static final int IRC_ESTABLISHED_MAX_RESENDS =
            (int) (4 * IRC_LATENCY_TOLERANCE_MS / 1000L);

    /**
     * <p>Client option key for the wall-clock bound an established stream may hold an
     * unacked packet with no forward progress. Mirrors the streaming module's
     * {@code ConnectionOptions.PROP_STALL_GIVEUP_MS}: the two modules meet only
     * through these option properties, so the key is written out here.
     *
     * @since 0.9.72+
     */
    static final String PROP_STALL_GIVEUP_MS = "i2p.streaming.stallGiveupMs";

    /**
     * <p>Client option key for how long the peer may stay silent before streaming
     * drops the connection. Mirrors the streaming module's
     * {@code ConnectionOptions.PROP_INACTIVITY_TIMEOUT}.
     *
     * @since 0.9.72+
     */
    static final String PROP_INACTIVITY_TIMEOUT = "i2p.streaming.inactivityTimeout";

    /**
     * <p>Client option key for the per-packet resend ceiling of an established
     * stream. Mirrors the streaming module's
     * {@code ConnectionOptions.PROP_ESTABLISHED_MAX_RESENDS}; 0 there means
     * "derive it from the connect-phase budget", which is the four-times-30 the
     * IRC tunnels outgrow.
     *
     * @since 0.9.72+
     */
    static final String PROP_ESTABLISHED_MAX_RESENDS = "i2p.streaming.establishedMaxResends";

    /**
     * <p>Raises the three streaming teardown bounds an IRC session trips: the two
     * time bounds to {@link #IRC_LATENCY_TOLERANCE_MS}, and the per-packet resend
     * ceiling to {@link #IRC_ESTABLISHED_MAX_RESENDS} sends - four times that
     * window counted in resends, so the counter never becomes the bound that ends
     * the session. A value the operator set in i2ptunnel.config wins outright and
     * is left alone. Package-visible, and it touches nothing but its argument, so
     * the keys and the non-overriding rule are testable without a tunnel.
     *
     * @param opts the tunnel's client options, modified in place, non-null
     * @since 0.9.72+
     */
    static void setLatencyTolerantOptions(Properties opts) {
        String tolerance = Long.toString(IRC_LATENCY_TOLERANCE_MS);
        if (opts.getProperty(PROP_STALL_GIVEUP_MS) == null)
            opts.setProperty(PROP_STALL_GIVEUP_MS, tolerance);
        if (opts.getProperty(PROP_INACTIVITY_TIMEOUT) == null)
            opts.setProperty(PROP_INACTIVITY_TIMEOUT, tolerance);
        if (opts.getProperty(PROP_ESTABLISHED_MAX_RESENDS) == null)
            opts.setProperty(PROP_ESTABLISHED_MAX_RESENDS,
                             Integer.toString(IRC_ESTABLISHED_MAX_RESENDS));
    }

    /**
     * <p>Read timeout (ms) to put on an IRC client socket: the tunnel's own
     * i2p.streaming.readTimeout if it configures a positive one, otherwise
     * {@link #IRC_LATENCY_TOLERANCE_MS}. The socket is opened with the tunnel's
     * options and then given this value outright, so without the lookup an
     * operator-set read timeout would be quietly replaced by ours. Package-visible
     * and it reads nothing but its argument, so the precedence is testable
     * without a tunnel.
     *
     * @param opts the tunnel's client options, may be null
     * @return the read timeout in ms, always positive
     * @since 0.9.72+
     */
    static long readTimeoutMs(Properties opts) {
        String configured = opts == null ?
                            null : opts.getProperty(I2PSocketOptions.PROP_READ_TIMEOUT);
        if (configured != null) {
            try {
                long ms = Long.parseLong(configured.trim());
                if (ms > 0)
                    return ms;
            } catch (NumberFormatException e) {
                // not a number - use the tolerance
            }
        }
        return IRC_LATENCY_TOLERANCE_MS;
    }

    /**
     * <p>Maximum number of I2P connect attempts per client connection: the initial
     * try plus three exponential-backoff retries. Once the budget is exhausted
     * the tunnel gives up and sends the 499 error reply.
     *
     * @since 0.9.71+
     */
    static final int IRC_CONNECT_MAX_ATTEMPTS = 4;

    /**
     * <p>Backoff floor (ms) for I2P connect retries, doubling per attempt.
     *
     * @since 0.9.71+
     */
    static final long IRC_CONNECT_RETRY_BASE_DELAY = 1000;

    /**
     * <p>Exponential backoff delay (ms) to sleep before the given connect retry.
     * The first retry waits {@link #IRC_CONNECT_RETRY_BASE_DELAY} (1s), doubling
     * per attempt up to a hard cap of 8s. During a tunnel-pool stall the cap
     * lets the pool recover instead of hammering it, and the loop still fails
     * fast once {@link #poolState} reports a provably dead pool.
     * Pure decision - no context access, safe for unit tests.
     *
     * @param attempt the 1-based connect failure count (how many failures so far)
     * @return delay in ms: 0 for attempt &lt;= 0, else 1000 &lt;&lt; (attempt-1) bounded to 8000
     * @since 0.9.71+
     */
    static long getConnectRetryDelayMs(int attempt) {
        if (attempt <= 0) {return 0;}
        return Math.min(8 * IRC_CONNECT_RETRY_BASE_DELAY,
                        IRC_CONNECT_RETRY_BASE_DELAY << Math.min(attempt - 1, 3));
    }

    /**
     * <p>Whether a connect attempt should be retried after {@code failures} failed
     * attempts. Three independent conditions must all hold:
     * <ul>
     * <li>the attempt budget is not exhausted ({@code failures < maxAttempts}),</li>
     * <li>the client outbound pool is not provably dead ({@code poolState != -1}; a
     * {@code -2} "unknown" result from standalone clients does NOT fail fast,
     * matching {@code shouldStopEmptyReconnect()}),</li>
     * <li>the failure is retryable per {@link #isRetryableConnectFailure(Throwable)}.</li>
     * </ul>
     * Pure decision - no context access, safe for unit tests.
     *
     * @param failures the 1-based number of failed attempts so far
     * @param maxAttempts the total attempt budget, 1-based
     * @param poolState the {@link #poolState} value from the last failed attempt
     * @param last the throwable from the last failed attempt
     * @return true if another attempt should be scheduled
     * @since 0.9.71+
     */
    static boolean shouldRetryConnect(int failures, int maxAttempts, int poolState, Throwable last) {
        if (failures >= maxAttempts) {return false;}
        if (poolState == -1) {return false;}
        return isRetryableConnectFailure(last);
    }

    /**
     * <p>Whether a connect failure is transient enough to warrant another attempt.
     * <ul>
     * <li>Not retryable: {@code ConnectException} (an explicit refusal is a hard
     * answer from the peer that a new attempt cannot change), an
     * {@code InterruptedIOException} (local cancellation - the tunnel is
     * closing), or {@code null}.</li>
     * <li>Retryable: everything else - {@code NoRouteToHostException} connect
     * timeouts, {@code UnknownHostException} for a b32 destination whose
     * LeaseSet may become available by the next attempt, {@code I2PException}
     * tunnel build failures (incl. {@code TooManyStreamsException}), and
     * generic I/O errors.</li>
     * </ul>
     * Pure decision - no context access, safe for unit tests.
     *
     * @param t the throwable from the failed connect
     * @return true if a retry is worthwhile
     * @since 0.9.71+
     */
    static boolean isRetryableConnectFailure(Throwable t) {
        if (t == null) {return false;}
        if (t instanceof ConnectException) {return false;}
        if (t instanceof InterruptedIOException) {return false;}
        return true;
    }

    /**
     * <p>Instance gate for the clientConnectionRun retry loop: applies the static
     * budget, dead-pool and failure-classification rules with the current pool
     * state ({@link #poolState}).
     *
     * @param failures the 1-based number of failed attempts so far
     * @param t the throwable from the last failed attempt
     * @return true if another connect attempt should be scheduled
     * @since 0.9.71+
     */
    private boolean shouldRetry(int failures, Throwable t) {
        return shouldRetryConnect(failures, IRC_CONNECT_MAX_ATTEMPTS, poolState(), t);
    }

    /**
     * <p>Sleep through the exponential backoff preceding a retry, failing fast when
     * the tunnel is being shut down mid-delay.
     *
     * @param failures the 1-based number of failed attempts so far
     * @return true if the delay elapsed, false if the thread was interrupted
     * @since 0.9.71+
     */
    private boolean retryDelay(int failures) {
        try {
            Thread.sleep(getConnectRetryDelayMs(failures));
            return true;
        } catch (InterruptedException ie) {
            Thread.currentThread().interrupt();
            return false;
        }
    }

    /**
     * <p>Pick the destination to try for attempt {@code attempt}, rotating
     * round-robin through all configured targets from a per-connection
     * random start ({@code base}).  Reverses the historical behavior of
     * retrying the same randomly-chosen target repeatedly, which wasted the
     * whole retry budget on one dead destination while the alternate targets
     * went untried.
     *
     * @param base per-connection random start index, in [0, size)
     * @param attempt 0-based attempt number within this connection
     * @return the address to try, or null if no targets are configured
     */
    private I2PSocketAddress pickDestination(int base, int attempt) {
        synchronized(_addrs) {
            int size = _addrs.size();
            if (size <= 0) {
                if (_log.shouldError())
                    _log.error("[IRC Client] No destination configured -> Nothing to connect to");
                return null;
            }
            return _addrs.get(destinationIndexForAttempt(attempt, size, base));
        }
    }

    /**
     * <p>Destination-list index for connect attempt {@code attempt} when rotating
     * round-robin: {@code base + attempt mod size}.  Attempt 0 uses the
     * per-connection random start. Each later attempt advances one slot, so
     * consecutive attempts always hit different targets (for size &gt; 1).
     * Pure decision - no context access, safe for unit tests.
     *
     * @param attempt 0-based attempt number within this connection
     * @param size number of configured destinations
     * @param base per-connection random start index, in [0, size)
     * @return index into the destination list, in [0, size), or 0 for size &lt;= 1
     * @since 0.9.71+
     */
    static int destinationIndexForAttempt(int attempt, int size, int base) {
        if (size <= 1)
            return 0;
        return (base + attempt) % size;
    }

    /**
     * <p>Update the dests then call super.
     *
     * @since 0.9.9
     */
    @Override
    public void optionsUpdated(I2PTunnel tunnel) {
        if (getTunnel() != tunnel)
            return;
        Properties props = tunnel.getClientOptions();
        // see TunnelController.setSessionOptions()
        String targets = props.getProperty("targetDestination");
        buildAddresses(targets);
        super.optionsUpdated(tunnel);
    }

    /**
     * <p>Registers the IRC port with the port mapper when the tunnel is open.
     */
    @Override
    public void startRunning() {
        super.startRunning();
        if (open) {
            // A reopened tunnel may create fresh DCC helpers again
            _dccClosed = false;
            _context.portMapper().register(PortMapper.SVC_IRC, getTunnel().listenHost, getLocalPort());
        }
    }

    /**
     * <p>Unregisters the IRC port mapping, then closes the DCC server and client.
     */
    @Override
    public boolean close(boolean forced) {
        int reg = _context.portMapper().getPort(PortMapper.SVC_IRC);
        if (reg == getLocalPort())
            _context.portMapper().unregister(PortMapper.SVC_IRC);
        synchronized(this) {
            _dccClosed = true;
            if (_DCCServer != null) {
                _DCCServer.close(forced);
                _DCCServer = null;
            }
            if (_DCCClientManager != null) {
                _DCCClientManager.close(forced);
                _DCCClientManager = null;
            }
        }
        return super.close(forced);
    }

    //
    //  Start of the DCCHelper interface
    //

  /** <p>Rewrites DCC lines between the local client and I2P. */
  private class DCC implements DCCHelper {

    /** <p>Address advertised to the local IRC client. */
    private final byte[] _localAddr;

    /**
     * <p>Creates DCC state with the local address.
     *
     * @param local Our IP address, from the IRC client's perspective
     */
    public DCC(byte[] local) {
        if (local.length == 4)
            _localAddr = local;
        else
            _localAddr = new byte[] {127, 0, 0, 1};
    }

    /**
     * <p>Whether DCC handling is enabled.
     *
     * @return true if the DCC option was set on this client
     */
    @Override
    public boolean isEnabled() {
        return _dccEnabled;
    }

    /**
     * <p>Base32 hostname advertised in DCC offers.
     *
     * @return the b32 hostname
     */
    public String getB32Hostname() {
        return sockMgr.getSession().getMyDestination().toBase32();
    }

    /**
     * <p>Local IP advertised in DCC offers.
     *
     * @return the local address
     */
    public byte[] getLocalAddress() {
        return _localAddr;
    }

    /**
     * <p>Starts the DCC server if needed and relays an outgoing request.
     */
    @Override
    public int newOutgoing(byte[] ip, int port, String type) {
        I2PTunnelDCCServer server;
        // Monitor on the outer tunnel, the same one close() holds — the inner
        // class's own monitor let a factory race resurrect a closed server.
        synchronized (I2PTunnelIRCClient.this) {
            if (_dccClosed) {
                // Tunnel closed mid-line: -1 makes the filter drop the DCC line
                return -1;
            }
            if (_DCCServer == null) {
                if (_log.shouldInfo())
                    _log.info("[IRC Client] Starting DCC Server");
                _DCCServer = new I2PTunnelDCCServer(sockMgr, l, I2PTunnelIRCClient.this, getTunnel());
                String to = getTunnel().getClientOptions().getProperty(I2PClient.PROP_TUNNEL_BUILD_TIMEOUT);
                if (to == null) getTunnel().getClientOptions().setProperty(I2PClient.PROP_TUNNEL_BUILD_TIMEOUT, "60");
                _DCCServer.startRunning();
            }
            server = _DCCServer;
        }
        int rv = server.newOutgoing(ip, port, type);
        if (_log.shouldInfo())
            _log.info("[IRC Client] New outgoing " + type + ' ' + port + " returns " + rv);
        return rv;
    }

    /**
     * <p>Starts the DCC client manager if needed and relays an incoming request.
     */
    @Override
    public int newIncoming(String b32, int port, String type) {
        DCCClientManager tracker;
        synchronized (I2PTunnelIRCClient.this) {
            if (_dccClosed) {
                return -1;
            }
            if (_DCCClientManager == null) {
                if (_log.shouldInfo())
                    _log.info("[IRC Client] Starting DCC Client");
                _DCCClientManager = new DCCClientManager(sockMgr, l, I2PTunnelIRCClient.this, getTunnel());
            }
            tracker = _DCCClientManager;
        }
        // The tracker starts our client
        int rv = tracker.newIncoming(b32, port, type);
        // The address is the 8-character head in brackets, the form the log
        // viewer links: the full 60 characters are dead text. The return is the
        // local tunnel port we started, or -1, so it is named in words and the
        // number kept beside it for grepping.
        if (_log.shouldInfo()) {
            _log.info("[IRC Client] Incoming DCC offer -> " +
                      (rv > 0 ? "Started a client tunnel" : "No client tunnel started (Result: " + rv + ')') +
                      "\n* Client: " + HttpHeaderFormatter.shortB32(b32) +
                      " * Type: " + type + " * Remote port: " + port +
                      (rv > 0 ? " * Local port: " + rv : ""));
        }
        return rv;
    }

    /**
     * <p>Forwards the resume request to the DCC client manager, or -1 if not started.
     */
    @Override
    public int resumeOutgoing(int port) {
        DCCClientManager tracker = _DCCClientManager;
        if (tracker != null)
            return tracker.resumeOutgoing(port);
        return -1;
    }

    public int resumeIncoming(int port) {
        I2PTunnelDCCServer server = _DCCServer;
        if (server != null)
            return server.resumeIncoming(port);
        return -1;
    }

    public int acceptOutgoing(int port) {
        I2PTunnelDCCServer server = _DCCServer;
        if (server != null)
            return server.acceptOutgoing(port);
        return -1;
    }

    public int acceptIncoming(int port) {
        DCCClientManager tracker = _DCCClientManager;
        if (tracker != null)
            return tracker.acceptIncoming(port);
        return -1;
    }
  }
}
