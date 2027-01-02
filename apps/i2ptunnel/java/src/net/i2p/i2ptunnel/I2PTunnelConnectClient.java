/* I2PTunnel is GPL'ed (with the exception mentioned in I2PTunnel.java)
 * (c) 2003 - 2004 mihi
 */
package net.i2p.i2ptunnel;

import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.Socket;
import java.util.Locale;
import java.util.Properties;
import java.util.StringTokenizer;
import net.i2p.I2PException;
import net.i2p.app.ClientApp;
import net.i2p.app.ClientAppManager;
import net.i2p.app.Outproxy;
import net.i2p.client.streaming.I2PSocket;
import net.i2p.client.streaming.I2PSocketOptions;
import net.i2p.data.Base64;
import net.i2p.data.DataHelper;
import net.i2p.data.Destination;
import net.i2p.util.EventDispatcher;
import net.i2p.util.Log;
import net.i2p.util.PortMapper;

import java.nio.charset.StandardCharsets;
/**
 * <p>SSL tunnel through HTTP proxy using CONNECT method.
 * <p>
 * Supports various host formats (example.i2p, .b32.i2p, base64, external domains)
 * and CONNECT syntax variations. Protocol ignored for I2P destinations.
 * <p>
 * Additional lines after CONNECT are stripped. CONNECT line removed for .i2p
 * accesses, passed through for outproxy accesses.
 * <p>
 * Reference: RFC draft-luotonen-ssl-tunneling-03.txt (1997)
 * "Tunneling SSL Through a WWW Proxy".
 */
public class I2PTunnelConnectClient extends I2PTunnelHTTPClientBase implements Runnable {

    /** <p>HTTP authentication realm for SSL CONNECT proxy. */
    public static final String AUTH_REALM = "I2P SSL Proxy";

    /** <p>SOCKS reply refusing an unsupported version. */
    private final static String ERR_BAD_PROTOCOL =
         "HTTP/1.1 405 Bad Method\r\n"+
         "Content-Type: text/html; charset=iso-8859-1\r\n"+
         "Cache-Control: no-cache\r\n"+
         "Connection: close\r\n"+
         "\r\n"+
         "<html lang=en><head><meta name=viewport content=\"width=device-width, initial-scale=1\">" +
         "</head><body><H1>I2P ERROR: METHOD NOT ALLOWED</H1>"+
         "The request uses a bad protocol. "+
         "The Connect Proxy supports CONNECT requests ONLY. Other methods such as GET are not allowed - Maybe you wanted the HTTP Proxy?.<BR>";

    /** <p>SOCKS reply refusing a connection to localhost. */
    private final static String ERR_LOCALHOST =
         "HTTP/1.1 403 Access Denied\r\n"+
         "Content-Type: text/html; charset=iso-8859-1\r\n"+
         "Cache-Control: no-cache\r\n"+
         "Connection: close\r\n"+
         "\r\n"+
         "<html lang=en><head><meta name=viewport content=\"width=device-width, initial-scale=1\">" +
         "</head><body><H1>I2P ERROR: REQUEST DENIED</H1>"+
         "Your browser is misconfigured. Do not use the proxy to access the router console or other localhost destinations.<BR>";

    /**
     * <p>Create an HTTPS proxy tunnel for connecting out to arbitrary destinations,
     * with optional outproxy chaining.
     * As of 0.9.20 this is fast, and does NOT connect the manager to the router,
     * or open the local socket. You MUST call {@link #startRunning()} for that.
     *
     * @param localPort the local port to bind to
     * @param l the Logging instance this tunnel's status messages are sent to
     * @param ownDest whether to use our own destination
     * @param wwwProxy the outproxy destinations, separated by commas or spaces, or null for none
     * @param notifyThis event dispatcher for notifications
     * @param tunnel the parent I2PTunnel instance, supplying the listening host and client options
     * @throws IllegalArgumentException if the I2PTunnel does not contain
     *                                  valid config to contact the router
     */
    public I2PTunnelConnectClient(int localPort, Logging l, boolean ownDest,
                               String wwwProxy, EventDispatcher notifyThis,
                               I2PTunnel tunnel) throws IllegalArgumentException {
        super(localPort, ownDest, l, notifyThis, "HTTPS Proxy on " + tunnel.listenHost + ':' + localPort, tunnel);

        if (wwwProxy != null) {
            StringTokenizer tok = new StringTokenizer(wwwProxy, ", ");
            while (tok.hasMoreTokens())
                _proxyList.add(tok.nextToken().trim());
        }

        setName("HTTPSProxy");
    }

    /**
     * <p>Create the default options (using the default timeout, etc).
     * Warning, this does not make a copy of I2PTunnel's client options,
     * it modifies them directly.
     * @return the default options
     */
    @Override
    protected I2PSocketOptions getDefaultOptions() {
        Properties defaultOpts = getTunnel().getClientOptions();
        if (!defaultOpts.contains(I2PSocketOptions.PROP_READ_TIMEOUT))
            defaultOpts.setProperty(I2PSocketOptions.PROP_READ_TIMEOUT, ""+DEFAULT_READ_TIMEOUT);
        if (!defaultOpts.contains("i2p.streaming.inactivityTimeout"))
            defaultOpts.setProperty("i2p.streaming.inactivityTimeout", ""+DEFAULT_READ_TIMEOUT);
        // delayed start
        verifySocketManager();
        I2PSocketOptions opts = sockMgr.buildOptions(defaultOpts);
        if (!defaultOpts.containsKey(I2PSocketOptions.PROP_CONNECT_TIMEOUT))
            opts.setConnectTimeout(DEFAULT_CONNECT_TIMEOUT);
        return opts;
    }

    /**
     * <p>Execute a runnable task on the thread pool, freeing the accept thread
     * to handle the next connection.
     * <p>Both {@link I2PTunnelRunner} and {@link I2PTunnelOutproxyRunner}
     * manage their own socket cleanup in their finally blocks, so the
     * caller no longer needs to close sockets after this returns.
     *
     * @param task Runnable task to execute
     * @since 0.9.70+
     */
    private void executeTask(Runnable task) {
        if (_executor != null) {
            _executor.execute(task);
        } else {
            // Fallback: run inline if executor not yet initialized
            task.run();
        }
    }

    /**
     * <p>Starts the CONNECT proxy and registers with port mapper.
     */
    @Override
    public void startRunning() {
        super.startRunning();
        if (open)
            _context.portMapper().register(PortMapper.SVC_HTTPS_PROXY, getTunnel().listenHost, getLocalPort());
    }

    /**
     * <p>Closes the CONNECT proxy and unregisters from port mapper.
     */
    @Override
    public boolean close(boolean forced) {
        int reg = _context.portMapper().getPort(PortMapper.SVC_HTTPS_PROXY);
        if (reg == getLocalPort())
            _context.portMapper().unregister(PortMapper.SVC_HTTPS_PROXY);
        return super.close(forced);
    }

    /**
     * <p>Authentication realm for the HTTP proxy.
     *
     * @return {@link #AUTH_REALM}, the realm this client sends in its Digest
     * authentication challenge to the proxy
     * @since 0.9.4
     */
    protected String getRealm() {
        return AUTH_REALM;
    }

    /**
     * <p>Handle an incoming CONNECT proxy connection.
     * Parses the CONNECT request, resolves the destination, and forwards data.
     *
     * @param s the local client socket connection
     */
    protected void clientConnectionRun(Socket s) {
        InputStream in = null;
        OutputStream out = null;
        String targetRequest = null;
        boolean usingWWWProxy = false;
        String currentProxy = null;
        // local outproxy plugin
        boolean usingInternalOutproxy = false;
        Outproxy outproxy = null;
        long requestId = __requestId.incrementAndGet();
        I2PSocket i2ps = null;
        // True once a runner (I2PTunnelRunner or the outproxy runner) owns the
        // sockets; every early return before that point must close the local
        // socket here, or a scanner hitting the port leaks one fd per request.
        boolean runnerStarted = false;
        try {
            s.setSoTimeout(INITIAL_SO_TIMEOUT);
            out = s.getOutputStream();
            in = s.getInputStream();
            String line;
            String method = null;
            String host = null;
            String destination = null;
            String restofline = null;
            StringBuilder newRequest = new StringBuilder();
            String authorization = null;
            int remotePort = 443;
            while (true) {
                // Use this rather than BufferedReader because we can't have readahead,
                // since we are passing the stream on to I2PTunnelRunner
                line = DataHelper.readLine(in);
                if(line == null) {
                    break;
                }
                line = line.trim();
                if (_log.shouldDebug())
                    _log.debug(getPrefix(requestId) + "Request header -> " +
                               HttpHeaderFormatter.shortValue(line));

                if (method == null) { // first line CONNECT blah.i2p:80 HTTP/1.1
                    int pos = line.indexOf(' ');
                    if (pos == -1) break;    // empty first line
                    method = line.substring(0, pos);
                    String request = line.substring(pos + 1);

                    // A bracketed IPv6 literal ([::1]:443) has colons inside the
                    // address; the port colon is the one after the closing bracket.
                    int rbracket = request.startsWith("[") ? request.indexOf(']') : -1;
                    if (rbracket > 0) {
                        int after = request.indexOf(':', rbracket);
                        pos = after > 0 ? after : rbracket + 1;
                    } else {
                        pos = request.indexOf(':');
                    }
                    if (pos == -1) {
                       pos = request.indexOf(' ');
                    } else {
                       int spos = request.indexOf(' ');
                       if (spos > 0) {
                           try {
                               remotePort = Integer.parseInt(request.substring(pos + 1, spos));
                           } catch (NumberFormatException nfe) {
                               break;
                           } catch (IndexOutOfBoundsException ioobe) {
                               break;
                           }
                       }
                    }
                    if (pos == -1) {
                        host = request;
                        restofline = "";
                    } else {
                        host = request.substring(0, pos);
                        restofline = request.substring(pos); // ":80 HTTP/1.1" or " HTTP/1.1"
                    }

                    String hostLowerCase = host.toLowerCase(Locale.US);
                    if (hostLowerCase.endsWith(".i2p")) {
                        // Destination gets the host name
                        destination = host;
                    } else if (isBlockedLocalAddress(host)) {
                        writeErrorMessage(ERR_LOCALHOST, out);
                        return;
                    } else if (host.contains(".") || host.startsWith("[")) {
                        if (Boolean.parseBoolean(getTunnel().getClientOptions().getProperty(PROP_USE_OUTPROXY_PLUGIN, "true"))) {
                            ClientAppManager mgr = _context.clientAppManager();
                            if (mgr != null) {
                                ClientApp op = mgr.getRegisteredApp(Outproxy.NAME);
                                if (op != null) {
                                    outproxy = (Outproxy) op;
                                    usingInternalOutproxy = true;
                                    if (host.startsWith("[")) {
                                        host = host.substring(1);
                                        if (host.endsWith("]"))
                                            host = host.substring(0, host.length() - 1);
                                    }
                                }
                            }
                        }
                        if (!usingInternalOutproxy) {
                            // The request must be forwarded to a outproxy
                            currentProxy = selectProxy(hostLowerCase);
                            if (currentProxy == null) {
                                if (_log.shouldWarn())
                                    _log.warn("No outproxy configured for connection to: " + hostLowerCase);
                                writeErrorMessage(ERR_NO_OUTPROXY, out);
                                return;
                            }
                            destination = currentProxy;
                            usingWWWProxy = true;
                            newRequest.append("CONNECT ").append(host).append(restofline).append("\r\n"); // HTTP spec
                         }
                    } else {  // full b64 address (hopefully)
                        destination = host;
                    }
                    targetRequest = host;

                    if (_log.shouldDebug()) {
                        _log.debug(Log.packRow(getPrefix(requestId) +
                                               "Parsed the proxy request -> " + method + ' ' + targetRequest,
                                               "Port: " + remotePort,
                                               "Destination: " + HttpHeaderFormatter.shortValue(destination),
                                               "WWW proxy: " + usingWWWProxy,
                                               "Internal outproxy: " + usingInternalOutproxy));
                    }
                } else if (line.toLowerCase(Locale.US).startsWith("proxy-authorization: ")) {
                    // strip Proxy-Authenticate from the response in HTTPResponseOutputStream
                    // save for auth check below
                    authorization = line.substring(21);  // "proxy-authorization: ".length()
                } else if (!line.isEmpty()) {
                    // Additional lines - shouldn't be too many. Firefox sends:
                    // User-Agent: blabla
                    // Proxy-Connection: keep-alive
                    // Host: blabla.i2p
                    //
                    // We could send these (filtered like in HTTPClient) on to the outproxy,
                    // but for now just chomp them all.
                } else {
                    // Add Proxy-Authentication header for next hop (outproxy)
                    if (usingWWWProxy && Boolean.parseBoolean(getTunnel().getClientOptions().getProperty(PROP_OUTPROXY_AUTH))) {
                        // specific for this proxy
                        String user = getTunnel().getClientOptions().getProperty(PROP_OUTPROXY_USER_PREFIX + currentProxy);
                        String pw = getTunnel().getClientOptions().getProperty(PROP_OUTPROXY_PW_PREFIX + currentProxy);
                        if (user == null || pw == null) {
                            // if not, look at default user and pw
                            user = getTunnel().getClientOptions().getProperty(PROP_OUTPROXY_USER);
                            pw = getTunnel().getClientOptions().getProperty(PROP_OUTPROXY_PW);
                        }
                        if (user != null && pw != null) {
                            String auth = user + ":" + pw;
                            newRequest.append("Proxy-Authorization: Basic ")
                                      .append(Base64.encode(DataHelper.getUTF8(auth), true))    // true = use standard alphabet
                                      .append("\r\n");
                        }
                    }
                    newRequest.append("\r\n"); // HTTP spec
                    s.setSoTimeout(BROWSER_READ_TIMEOUT);
                    // do it
                    break;
                }
            }

            if (method == null || !"CONNECT".equals(method.toUpperCase(Locale.US))) {
                writeErrorMessage(ERR_BAD_PROTOCOL, out);
                return;
            }

            // no destination, going to outproxy plugin
            if (usingInternalOutproxy) {
                Socket outSocket = outproxy.connect(host, remotePort);
                OnTimeout onTimeout = new OnTimeout(s, s.getOutputStream(), targetRequest, usingWWWProxy, currentProxy, requestId);
                byte[] response = SUCCESS_RESPONSE.getBytes(StandardCharsets.UTF_8);
                Thread t = new I2PTunnelOutproxyRunner(s, outSocket, sockLock, null, response, onTimeout);
                // Execute task (inline when called from unlimited thread pool)
                executeTask(t);
                // The runner owns both sockets from here; set only after
                // executeTask() so a pool rejection still falls through to the
                // finally cleanup below.
                runnerStarted = true;
                return;
            }

            if (destination == null) {
                writeErrorMessage(ERR_BAD_PROTOCOL, out);
                return;
            }

            // Authorization
            AuthResult result = authorize(s, requestId, method, authorization);
            if (result != AuthResult.AUTH_GOOD) {
                if (_log.shouldWarn()) {
                    if (authorization != null)
                        _log.warn(getPrefix(requestId) + "Auth failed, sending 407 again");
                    else
                        _log.warn(getPrefix(requestId) + "Auth required, sending 407");
                }
                out.write(DataHelper.getASCII(getAuthError(result == AuthResult.AUTH_STALE)));
                return;
            }

            Destination clientDest = _context.namingService().lookup(destination);
            if (clientDest == null) {
                String header;
                if (usingWWWProxy)
                    header = getErrorPage("dnfp", ERR_DESTINATION_UNKNOWN);
                else
                    header = getErrorPage("dnfh", ERR_DESTINATION_UNKNOWN);
                writeErrorMessage(header, out, targetRequest, usingWWWProxy, destination);
                return;
            }

            I2PSocketOptions sktOpts = getDefaultOptions();
            if (!usingWWWProxy && remotePort > 0)
                sktOpts.setPort(remotePort);
            i2ps = createI2PSocket(clientDest, sktOpts);
            byte[] data = null;
            byte[] response = null;
            if (usingWWWProxy)
                data = newRequest.toString().getBytes(StandardCharsets.ISO_8859_1);
            else
                response = SUCCESS_RESPONSE.getBytes(StandardCharsets.UTF_8);
            OnTimeout onTimeout = new OnTimeout(s, s.getOutputStream(), targetRequest, usingWWWProxy,
                                                currentProxy, requestId, targetRequest, false);
            I2PTunnelRunner t = new I2PTunnelRunner(s, i2ps, sockLock, data, response, mySockets, onTimeout);
            t.setExecutor(_executor);
            if (usingWWWProxy) {
                // isSSL must be false for ConnectClient
                t.setSuccessCallback(new OnProxySuccess(currentProxy, host, false));
            }
            // Execute task (inline when called from unlimited thread pool)
            executeTask(t);
            // The runner owns both sockets from here; set only after
            // executeTask() so a pool rejection still falls through to the
            // finally cleanup below.
            runnerStarted = true;
        } catch (IOException ex) {
            if (_log.shouldInfo())
                _log.info(getPrefix(requestId) + "Error trying to connect", ex);
            handleClientException(ex, out, targetRequest, usingWWWProxy, currentProxy, requestId);
        } catch (I2PException ex) {
            if (_log.shouldInfo())
                _log.info(getPrefix(requestId) + "Error trying to connect", ex);
            handleClientException(ex, out, targetRequest, usingWWWProxy, currentProxy, requestId);
        } catch (OutOfMemoryError oom) {
            IOException ex = new IOException("OOM");
            if (_log.shouldInfo())
                _log.info(getPrefix(requestId) + "Error trying to connect", ex);
            handleClientException(ex, out, targetRequest, usingWWWProxy, currentProxy, requestId);
        } finally {
            // Once a runner started, its own finally closes both the local
            // socket and the I2P socket. Every early return before that point
            // (bad protocol, no outproxy, auth refusal, unknown destination)
            // must close them here, or each refused request leaks an fd.
            if (!runnerStarted) {
                closeSocket(s);
                if (i2ps != null) {
                    try {i2ps.close();}
                    catch (IOException ioe) { /* ignored */ }
                }
            }
        }
    }

    /**
     * <p>Write an error message to the output stream and close it.
     *
     * @param errMessage the HTML error response to send
     * @param out the output stream to write to, may be null
     * @throws IOException if an I/O error occurs
     */
    private static void writeErrorMessage(String errMessage, OutputStream out) throws IOException {
        if (out == null)
            return;
        out.write(errMessage.getBytes(StandardCharsets.UTF_8));
        writeFooter(out);
    }
}
