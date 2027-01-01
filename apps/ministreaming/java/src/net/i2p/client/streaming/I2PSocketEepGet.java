package net.i2p.client.streaming;

import java.io.File;
import java.io.IOException;
import java.io.OutputStream;
import java.net.MalformedURLException;
import java.net.URI;
import java.net.URISyntaxException;
import java.net.UnknownHostException;
import java.util.Locale;
import java.util.Properties;
import net.i2p.I2PAppContext;
import net.i2p.I2PException;
import net.i2p.client.I2PSession;
import net.i2p.client.I2PSessionException;
import net.i2p.client.LookupResult;
import net.i2p.data.Base32;
import net.i2p.data.DataFormatException;
import net.i2p.data.DataHelper;
import net.i2p.data.Destination;
import net.i2p.data.Hash;
import net.i2p.data.i2cp.HostReplyMessage;
import net.i2p.util.EepGet;
import net.i2p.util.SocketTimeout;

/**
 * <p>Fetch a URL using a socket from the supplied I2PSocketManager.
 * Hostname must resolve to an i2p destination - no routing to an outproxy.
 * Does not support response gzip decompression (unlike I2PTunnelHTTPProxy) (yet),
 * but of course there is still gzip at the I2CP layer.
 *
 * This is designed for Java apps such as bittorrent clients that wish to
 * do HTTP fetches and use other protocols on a single set of tunnels.
 * This may provide anonymity benefits over using the shared clients HTTP proxy,
 * preventing inadvertent outproxy usage, reduce resource usage by eliminating
 * a second set of tunnels, and eliminate the requirement to
 * to separately configure the proxy host and port.
 *
 * For additional documentation see the superclass.
 *
 * Supports http://example.i2p/blah
 * Supports http://B32KEY.b32.i2p/blah
 * Supports http://i2p/B64KEY/blah for compatibility with the eepproxy
 * Supports http://B64KEY/blah
 * Warning - does not support /eepproxy/blah, address helpers, http://B64KEY.i2p/blah,
 * or other odd things that may be found in the HTTP proxy.
 *
 */
public class I2PSocketEepGet extends EepGet {
    /** <p>The manager used to open the connection. */
    private final I2PSocketManager _socketManager;
    /** <p>This replaces _proxy in the superclass. Sadly, I2PSocket does not extend Socket. */
    private I2PSocket _socket;

    /** <p>From ConnectionOptions. */
    private static final String PROP_CONNECT_DELAY = "i2p.streaming.connectDelay";
    /** <p>Default milliseconds to wait before connecting */
    private static final String CONNECT_DELAY = "500";

    /**
     * <p>Creates an I2PSocketEepGet with default size limits.
     *
     * @param ctx the I2P app context
     * @param mgr the socket manager
     * @param numRetries number of retries on failure
     * @param outputFile file to write output to
     * @param url the URL to fetch
     */
    public I2PSocketEepGet(I2PAppContext ctx, I2PSocketManager mgr, int numRetries, String outputFile, String url) {
        this(ctx, mgr, numRetries, -1, -1, outputFile, null, url);
    }

    /**
     * <p>Creates an I2PSocketEepGet with full configuration.
     *
     * @param ctx the I2P app context
     * @param mgr the socket manager
     * @param numRetries number of retries on failure
     * @param minSize minimum acceptable size
     * @param maxSize maximum acceptable size
     * @param outputFile file to write output to
     * @param outputStream stream to write output to
     * @param url the URL to fetch
     */
    public I2PSocketEepGet(I2PAppContext ctx, I2PSocketManager mgr, int numRetries, long minSize, long maxSize,
                           String outputFile, OutputStream outputStream, String url) {
        super(ctx, false, null, -1, numRetries, minSize, maxSize, outputFile, outputStream, url, true, null, null);
        _socketManager = mgr;
    }

    /**
     * <p>
     * We have to override this to close _socket, since we can't use _proxy in super as the I2PSocket.
     */
    @Override
    public boolean fetch(long fetchHeaderTimeout, long totalTimeout, long inactivityTimeout) {
        boolean rv = super.fetch(fetchHeaderTimeout, totalTimeout, inactivityTimeout);
        if (_socket != null) {
            try {
                _socket.close();
                _socket = null;
            } catch (IOException ioe) { /* ignored */ }
        }
        return rv;
    }

    /**
     * <p>Overridden to disable inline gunzipping.
     * @since 0.8.10
     */
    @Override
    protected void readHeaders() throws IOException {
        try {
            super.readHeaders();
        } finally {
            _isGzippedResponse = false;
        }
    }

    /**
     * <p>Look up the address, get a socket from the I2PSocketManager supplied in the constructor,
     * and send the request.
     *
     * @param timeout connect and inactivity timeout, used to detect hung connections
     */
    @Override
    protected void sendRequest(SocketTimeout timeout) throws IOException {
        if (_outputStream == null) {
            File outFile = new File(_outputFile);
            if (outFile.exists())
                _alreadyTransferred = outFile.length();
        }

        if (_proxyIn != null) try { _proxyIn.close(); } catch (IOException ioe) { /* ignored */ }
        if (_proxyOut != null) try { _proxyOut.close(); } catch (IOException ioe) { /* ignored */ }
        if (_socket != null) try { _socket.close(); } catch (IOException ioe) { /* ignored */ }

        try {
            URI url = new URI(_actualURL);
            if ("http".equals(url.getScheme())) {
                Destination dest = null;
                String host = url.getHost();
                if (host == null) {
                    String ann = _actualURL;
                    // URI can't handle b64dest.i2p if it contains '~'
                    // but it doesn't throw an exception, just returns a null host
                    if (ann.startsWith("http://") && ann.length() >= 7 + 516 && ann.contains("~")) {
                        ann = ann.substring(7);
                        int slash = ann.indexOf('/');
                        if (slash >= 516) {
                            ann = ann.substring(0, slash);
                            if (ann.endsWith(".i2p"))
                                ann = ann.substring(0, ann.length() - 4);
                            try {
                                dest = new Destination(ann);
                            } catch (DataFormatException dfe) { /* ignored */ }
                        }
                    }
                    if (dest == null)
                        throw new MalformedURLException("no hostname: " + _actualURL);
                    // won't pick up the port either, but the path will be OK
                }
                int port = url.getPort();
                if (port <= 0 || port > 65535)
                    port = 80;

                // HTTP Proxy compatibility http://i2p/B64KEY/blah
                // Rewrite the url to strip out the /i2p/,
                // as the naming service accepts B64KEY (but not B64KEY.i2p atm)
                if ("i2p".equals(host)) {
                    String file = url.getRawPath();
                    try {
                        int slash = 1 + file.substring(1).indexOf('/');
                        host = file.substring(1, slash);
                        _actualURL = "http://" + host + file.substring(slash);
                        String query = url.getRawQuery();
                        if (query != null)
                            _actualURL = _actualURL + '?' + query;
                    } catch (IndexOutOfBoundsException ioobe) {
                        throw new MalformedURLException("Bad /i2p/ format: " + _actualURL);
                    }
                }

                if (dest == null) {
                    // Use existing I2PSession for lookups.
                    // This is much more efficient than using the naming service
                    I2PSession sess = _socketManager.getSession();
                    // Why the lookup failed, not just that it did: the message used
                    // to name the hostname for every failure, including the ones
                    // where the hostname is in the router's addressbook and the
                    // lookup never ran at all.
                    int code = LookupResult.RESULT_FAILURE;
                    if (sess != null && !sess.isClosed()) {
                        try {
                            if (host.length() == 60 && host.endsWith(".b32.i2p")) {
                                byte[] b = Base32.decode(host.substring(0, 52));
                                if (b != null) {
                                    Hash h = Hash.create(b);
                                    dest = sess.lookupDest(h, (long) 30*1000);
                                    if (dest == null)
                                        code = NO_DESTINATION;
                                } else {
                                    code = NOT_BASE32;
                                }
                            } else {
                                // lookupDest2() rather than lookupDest(): the plain
                                // call returns null for a closed session, a router
                                // that will not answer, an encrypted addressbook
                                // entry and a hostname the router has never heard
                                // of, and the caller cannot tell them apart.
                                LookupResult lr = sess.lookupDest2(host, (long) 30*1000);
                                dest = lr.getDestination();
                                code = lr.getResultCode();
                            }
                        } catch (I2PSessionException ise) {
                            code = SESSION_ERROR;
                        }
                    } else {
                        dest = _context.namingService().lookup(host);
                        if (dest == null)
                            code = NO_SESSION;
                    }
                    if (dest == null)
                        throw new UnknownHostException(lookupFailureReason(host, code));
                }

                // Set the timeouts, using the other existing options in the socket manager
                // This currently duplicates what SocketTimeout is doing in EepGet,
                // but when that's ripped out of EepGet to use setsotimeout, we'll need this.
                Properties props = new Properties();
                props.setProperty(I2PSocketOptions.PROP_CONNECT_TIMEOUT, Integer.toString(DEFAULT_CONNECT_TIMEOUT));
                props.setProperty(I2PSocketOptions.PROP_READ_TIMEOUT, Integer.toString(DEFAULT_INACTIVITY_TIMEOUT));
                // This is important - even if the underlying socket doesn't have a connect delay,
                // we want to set it for this connection, so the request headers will go out
                // in the SYN packet, saving one RTT.
                props.setProperty(PROP_CONNECT_DELAY, CONNECT_DELAY);
                I2PSocketOptions opts = _socketManager.buildOptions(props);
                opts.setPort(port);
                _socket = _socketManager.connect(dest, opts);
            } else {
                throw new MalformedURLException("Unsupported protocol: " + _actualURL);
            }
        } catch (URISyntaxException use) {
            IOException ioe = new MalformedURLException("Bad URL");
            ioe.initCause(use);
            throw ioe;
        } catch (I2PException ie) {
            throw new IOException("I2P error", ie);
        }

        _proxyIn = _socket.getInputStream();
        _proxyOut = _socket.getOutputStream();


        String req = getRequest();
        _proxyOut.write(DataHelper.getUTF8(req));
        _proxyOut.flush();
    }

    /** <p>Lookup sentinel: the session was closed, so no lookup was ever sent. */
    static final int NO_SESSION = -100;

    /** <p>Lookup sentinel: a {@code .b32.i2p} hostname whose address cannot be decoded. */
    static final int NOT_BASE32 = -101;

    /** <p>Lookup sentinel: the router holds no destination for a decoded b32 hash. */
    static final int NO_DESTINATION = -102;

    /** <p>Lookup sentinel: the session threw while the lookup was being made. */
    static final int SESSION_ERROR = -103;

    /**
     * <p>The words for a lookup that produced no destination.
     * <p>The one message used for every failure named the hostname as the thing at
     * fault - "Unknown or non-i2p host: opentracker.skank.i2p" - for a hostname
     * that is in the router's own addressbook and was never looked up because the
     * session was closing. Measured: 191 such rows across the two shutdowns of one
     * run, every one of them inside a second of the router entering final shutdown,
     * and every hostname in the addressbook.
     * <p>The hostname is kept in the words only for the failures that are about the
     * hostname; the rest are about the session, the router, or the entry's
     * encryption, and the fetch row that prints this already names the host.
     *
     * @param host the hostname that was looked up, non-null
     * @param code a {@link LookupResult} or {@link HostReplyMessage} result code, or
     *             one of the sentinels above for the cases the session never
     *             reported a code for
     * @return the words for the failure, never null and never empty
     * @since 0.9.72+
     */
    static String lookupFailureReason(String host, int code) {
        switch (code) {
            case LookupResult.RESULT_SECRET_REQUIRED:
                return "Hostname requires a lookup password";
            case LookupResult.RESULT_KEY_REQUIRED:
                return "Hostname requires a private key";
            case LookupResult.RESULT_SECRET_AND_KEY_REQUIRED:
                return "Hostname requires a lookup password and a private key";
            case LookupResult.RESULT_DECRYPTION_FAILURE:
                return "Could not decrypt the router's answer about that hostname";
            case HostReplyMessage.RESULT_LEASESET_LOOKUP_FAILURE:
                return "Hostname resolved, but no LeaseSet for it";
            case HostReplyMessage.RESULT_LOOKUP_TYPE_UNSUPPORTED:
                return "Router does not support that kind of hostname lookup";
            case LookupResult.RESULT_DEFERRED:
                return "Router did not answer the hostname lookup in time";
            case NO_SESSION:
                return "I2P session closed, cannot look up the hostname";
            case NOT_BASE32:
                return "Not a valid base32 hostname: " + host;
            case NO_DESTINATION:
                return "Router has no destination for that address";
            case SESSION_ERROR:
                return "I2P session failed during the hostname lookup";
            case LookupResult.RESULT_FAILURE:
            default:
                return "Unknown or non-i2p host: " + host;
        }
    }

    /**
     * <p>Guess we have to override this since
     * super doesn't strip the http://host from the GET line
     * which hoses some servers (opentracker)
     * HTTP proxy was kind enough to do this for us.
     * @return the HTTP request line and headers, with the scheme and host stripped from the GET line
     */
    @Override
    protected String getRequest() throws IOException {
        StringBuilder buf = new StringBuilder(2048);
        URI url;
        try {
            url = new URI(_actualURL);
        } catch (URISyntaxException use) {
            IOException ioe = new MalformedURLException("Bad URL");
            ioe.initCause(use);
            throw ioe;
        }
        String path = url.getRawPath();
        String query = url.getRawQuery();
        if (query != null)
            path = path + '?' + query;
        if (!path.startsWith("/"))
	     path = '/' + path;
        buf.append("GET ").append(path).append(" HTTP/1.1\r\n" +
                   "Host: ").append(url.getHost()).append("\r\n");
        if (_alreadyTransferred > 0) {
            buf.append("Range: bytes=");
            buf.append(_alreadyTransferred);
            buf.append("-\r\n");
        }
        buf.append("Accept-Encoding: \r\n" +
                   "Cache-Control: no-cache\r\n" +
                   "Pragma: no-cache\r\n" +
                   "Connection: close\r\n");
        boolean uaOverridden = false;
        if (_extraHeaders != null) {
            for (String hdr : _extraHeaders) {
                if (hdr.toLowerCase(Locale.US).startsWith("user-agent: "))
                    uaOverridden = true;
                buf.append(hdr).append("\r\n");
            }
        }
        if(!uaOverridden)
            buf.append("User-Agent: ").append(USER_AGENT).append("\r\n");
        buf.append("\r\n");
        if (_log.shouldDebug())
            _log.debug("Request: " + buf);
        return buf.toString();
    }

}
