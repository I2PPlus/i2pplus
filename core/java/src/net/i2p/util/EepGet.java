package net.i2p.util;

import gnu.getopt.Getopt;
import java.io.BufferedInputStream;
import java.io.BufferedReader;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.io.InterruptedIOException;
import java.io.OutputStream;
import java.io.PipedInputStream;
import java.io.PipedOutputStream;
import java.net.ConnectException;
import java.net.InetSocketAddress;
import java.net.MalformedURLException;
import java.net.Socket;
import java.net.SocketException;
import java.net.SocketTimeoutException;
import java.net.URI;
import java.net.URISyntaxException;
import java.net.UnknownHostException;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.Formatter;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import net.i2p.I2PAppContext;
import net.i2p.data.Base32;
import net.i2p.data.Base64;
import net.i2p.data.DataHelper;

/**
 * <p>EepGet [-p 127.0.0.1:4444]
 * [-n #retries]
 * [-o outputFile]
 * [-m markSize lineLen]
 * url.
 */
@SuppressWarnings("PMD.CloseResource")
public class EepGet {
    /** <p>I2P application context for configuration, logging, and random number generation. */
    protected final I2PAppContext _context;
    /** <p>Logger for this instance. */
    protected final Log _log;
    /** <p>Fixed retry delay in ms, -1 selects the jittered default @since 0.9.71+. */
    protected final long _retryDelayMs;
    /** <p>Whether to route requests through an HTTP proxy. */
    protected final boolean _shouldProxy;
    /** <p>Proxy hostname or IP address. */
    protected final String _proxyHost;
    /** <p>Proxy port number. */
    protected final int _proxyPort;
    /** <p>Maximum number of retry attempts per fetch. */
    protected final int _numRetries;
    /**
     * <p>Minimum acceptable response size in bytes, -1 signifies unlimited,
     * applied both against whole responses and chunks.
     */
    private final long _minSize;
    /**
     * <p>Maximum acceptable response size in bytes, -1 signifies unlimited,
     * applied both against whole responses and chunks.
     */
    private final long _maxSize;
    /** <p>Path to the output file for saving the fetched content. */
    protected final String _outputFile;
    /** <p>Output stream destination, overrides outputFile when non-null. */
    protected final OutputStream _outputStream;
    /** <p>The URL we were asked to fetch. */
    protected final String _url;
    /** <p>The URL we actually fetch from (may differ from _url in case of redirect). */
    protected String _actualURL;
    /** <p>POST data as a string body (for application/x-www-form-urlencoded). */
    private String _postData;
    /** <p>POST data as raw binary bytes. */
    private byte[] _postBinaryData;
    /** <p>POST data read from a file. */
    private File _postDataFile;
    /** <p>Whether to allow caching of the fetched response. */
    private boolean _allowCaching;
    /** <p>Registered status listeners for progress callbacks. */
    protected final List<StatusListener> _listeners;
    /** <p>Additional HTTP headers to include in the request. */
    protected List<String> _extraHeaders;

    /** <p>Whether to continue fetching; set false to abort. */
    protected volatile boolean _keepFetching;
    /**
     * <p>The socket connection to the proxy or the target server (if not proxied).
     * Warning - null when extended by I2PSocketEepGet.
     */
    protected Socket _proxy;
    /** <p>Output stream to the proxy/server socket. */
    protected OutputStream _proxyOut;
    /** <p>Input stream from the proxy/server socket. */
    protected InputStream _proxyIn;
    /** <p>Output stream for writing fetched data (file or pipe). */
    protected OutputStream _out;
    /** <p>Total bytes transferred across all attempts, including resumed content. */
    protected long _alreadyTransferred;
    /** <p>Body bytes transferred in the current {@link #fetch()}, summed across attempts. */
    protected long _bytesTransferred;
    /** <p>Remaining bytes on the current attempt, -1 if unknown (chunked or no Content-Length). */
    protected long _bytesRemaining;
    /**
     * <p>Zero-based attempt counter for the current fetch; read by the watchdog
     * command.
     * <p>One writer: {@code fetch()} resets and increments it on the fetching
     * thread, one fetch at a time per instance, so the increment cannot race
     * itself. The {@code volatile} is for the timeout command that compares it on
     * a timer thread.
     */
    protected volatile int _currentAttempt;
    /**
     * <p>Attempts since the last one that moved body bytes - the retry budget the
     * fetch loop actually checks.
     * <p>{@link #_currentAttempt} counts every attempt, so an outage longer than
     * {@code numRetries} abandons a fetch that is still resuming: measured on a
     * 185 MB file, 12 attempts moved it from 58.9 MB to 89.9 MB and the transfer
     * was abandoned with 104 MB left, three of those attempts having transferred
     * 58.9 MB, 26.8 MB and 30 KB. An attempt that advanced the file is not a step
     * toward giving up, so this counter, not the attempt count, decides when the
     * fetch has stopped making progress.
     */
    private int _unproductiveAttempts;
    /** <p>HTTP response status code, -1 if no response received. */
    protected volatile int _responseCode = -1;
    /** <p>HTTP response status text (e.g. "OK", "Not Found"). */
    protected String _responseText;
    /** <p>Whether to write error response bodies to the output. */
    protected volatile boolean _shouldWriteErrorToOutput;
    /** <p>ETag received from the server (for conditional requests). */
    protected String _etag;
    /** <p>Last-Modified header received from the server. */
    protected String _lastModified;
    /** <p>Original ETag passed in constructor, preserved across redirects. */
    protected final String _etagOrig;
    /** <p>Original Last-Modified passed in constructor, preserved across redirects. */
    protected final String _lastModifiedOrig;
    /** <p>Whether the response is using chunked transfer encoding. */
    protected volatile boolean _encodingChunked;
    /** <p>Whether the server returned 304 Not Modified. */
    protected volatile boolean _notModified;
    /** <p>Content-Type header value from the response. */
    protected String _contentType;
    /** <p>Server header value from the response. */
    protected String _server;
    /** <p>Status header value from the response. */
    protected String _status;
    /** <p>Transfer-Encoding header value from the response. */
    protected String _transferEncoding;
    /** <p>Content-Encoding header value from the response. */
    protected String _contentEncoding;
    /** <p>Content-Language header value from the response. */
    protected String _contentLanguage;
    /** <p>Cache-Control header value from the response. */
    protected String _cacheControl;
    /** <p>Accept-Ranges header value from the response. */
    protected String _acceptRanges;
    /**
     * <p>Bytes to ask for per request when fetching in chunks, 0 to ask for the
     * whole remainder. Set from -R on the command line.
     *
     * @since 0.9.72+
     */
    protected long _chunkBytes;

    /**
     * <p>The whole length of the file being fetched, as the last response stated it -
     * from Content-Range on a 206 or Content-Length on a 200. Negative until a
     * response gives one, which is also the case for a chunked body with no total.
     *
     * @since 0.9.72+
     */
    protected long _totalBytesKnown = -1;
    /** <p>Vary header value from the response. */
    protected String _vary;
    /** <p>Expires header value from the response. */
    protected String _expiryDate;
    /** <p>Set-Cookie header value from the response. */
    protected String _cookie;
    /** <p>Referrer-Policy header value from the response. */
    protected String _referrerPolicy;
    /** <p>X-Frame-Options header value from the response. */
    protected String _xframeOptions;
    /** <p>Content-Security-Policy header value from the response. */
    protected String _csp;
    /** <p>X-XSS-Protection header value from the response. */
    protected String _xssProtection;
    /** <p>X-Content-Type-Options header value from the response. */
    protected String _xContentTypeOptions;
    /** <p>X-Powered-By header value from the response. */
    protected String _xPoweredBy;
    /** <p>Content-Range header value from the response, for validating 206/416 resumes. */
    protected String _contentRange;
    /** <p>Whether the current transfer attempt failed (non-2xx response code). */
    protected volatile boolean _transferFailed;
    /** <p>Whether the fetch was aborted due to timeout or user request. */
    protected volatile boolean _aborted;
    /** <p>Timeout in ms for receiving the HTTP response headers. */
    protected volatile int _fetchHeaderTimeout;
    /** <p>Total timeout in ms for the entire fetch operation. */
    protected volatile int _fetchTotalTimeout;
    /** <p>Inactivity timeout in ms between data packets. */
    protected volatile int _fetchInactivityTimeout;
    /**
     * <p>Generation of the current fetch() call, incremented at each entry so a
     * watchdog command from a previous fetch can never abort a reused instance.
     * <p>One writer: {@code fetch()} runs on the caller's thread and one call is
     * in flight per instance, so the increment needs no atomic type. The
     * {@code volatile} is for the readers - the timeout commands that run on a
     * timer thread and compare this against the generation they were armed with.
     *
     * @since 0.9.71+
     */
    private volatile int _fetchGeneration;
    /**
     * <p>Absolute deadline ({@link java.lang.System#currentTimeMillis}) for the whole fetch
     * operation, or 0 for none. Set once at fetch() entry.
     * @since 0.9.71+
     */
    private volatile long _fetchDeadlineMs;
    /** <p>Maximum number of complete (zero-byte) failures before giving up. */
    protected volatile int _maxCompleteFails;
    /** <p>Counter tracking the number of HTTP redirects followed. */
    protected AtomicInteger _redirects;
    /** <p>Location header value from redirect or 407 proxy auth response. */
    protected String _redirectLocation;
    /** <p>Whether the response body is gzip-compressed. */
    protected boolean _isGzippedResponse;
    /** <p>IOException from the background decompressor thread, if any. */
    protected IOException _decompressException;

    /** <p>Authentication state for proxy digest/basic auth; created via {@link #addAuthorization}. */
    protected AuthState _authState;

    /**
     * <p>Default User-Agent header value.
     * This will be replaced by the HTTP Proxy if we are using it.
     */
    protected static final String USER_AGENT = "Wget/1.11.4";
    /** <p>Property name for connect timeout configuration. */
    static final String PROP_CONNECT_TIMEOUT = "eepget.connectTimeout";
    /** <p>Property name for inactivity timeout configuration. */
    static final String PROP_INACTIVITY_TIMEOUT = "eepget.inactivityTimeout";
    /** <p>Property name for max complete fails configuration. */
    static final String PROP_MAX_COMPLETE_FAILS = "eepget.maxCompleteFails";
    /** <p>Property name for default retries configuration. */
    static final String PROP_DEFAULT_RETRIES = "eepget.defaultRetries";
    /**
     * <p>Property name for the fixed retry delay in milliseconds.
     * A value of -1 (the default) selects the jittered delay; 0 retries immediately
     * (test suites) and any positive value sets an exact delay.
     * @since 0.9.71+
     */
    static final String PROP_RETRY_DELAY = "eepget.retryDelayMs";
    /** <p>Default connect timeout in milliseconds (90 seconds). */
    protected static final int DEFAULT_CONNECT_TIMEOUT = 90*1000;
    /** <p>Default inactivity timeout in milliseconds (5 minutes). */
    protected static final int DEFAULT_INACTIVITY_TIMEOUT = 5*60*1000;
    /** <p>Maximum times to try without getting any data at all, even if numRetries is higher @since 0.7.14. */
    protected static final int DEFAULT_MAX_COMPLETE_FAILS = 20;
    /**
     * <p>How many full retry budgets a fetch may spend, now that an attempt which
     * moved body bytes stops counting against the budget, see
     * {@link #unproductiveAttempts(int, boolean)}.
     * <p>The budget alone would not bound the loop - a download that resumes on
     * every attempt has no unproductive attempts to count - so this ceiling keeps
     * the retry loop finite while still letting a transfer outlast several
     * outages. Measured on a 185 MB fetch, 11 attempts moved it from 58.9 MB to
     * 89.9 MB and then the attempt-count budget ended it with 104 MB left.
     *
     * @since 0.9.72+
     */
    static final int MAX_PRODUCTIVE_ROUNDS = 4;
    /** <p>Default number of retry attempts. */
    protected static final int DEFAULT_NUM_RETRIES = 10;
    /** <p>Base retry delay in milliseconds when the jittered default is used @since 0.9.71+. */
    protected static final int DEFAULT_RETRY_DELAY = 5*1000;
    /** <p>Maximum additional jitter in milliseconds added to the base retry delay @since 0.9.71+. */
    protected static final int DEFAULT_RETRY_JITTER = 10*1000;
    /**
     * <p>Largest base retry delay, in milliseconds - the backoff doubles from
     * {@link #DEFAULT_RETRY_DELAY} to here and stays.
     * <p>A flat delay spends the retry budget inside the outage instead of riding
     * it out: measured on a 185 MB fetch, 12 attempts waited a flat 5-15 s each,
     * about 2.5 min of waiting in all, and every one of them landed inside the
     * same window in which the proxy was answering 504 - the transfer was
     * abandoned at 90 MB with 104 MB still to go. Doubling the base covers that
     * window in the same number of attempts.
     *
     * @since 0.9.72+
     */
    protected static final int DEFAULT_RETRY_BACKOFF_CAP = 30*1000;
    /** <p>Data-phase stall abort message, thrown when the SocketTimeout watchdog fires mid-body @since 0.9.71+. */
    private static final String MSG_DATA_TIMEOUT = "Timed out reading the HTTP data";
    /**
     * <p>Suffix of the sidecar marker file recording that the output file holds
     * transparently-decompressed (gunzipped) bytes rather than raw response
     * bytes, so its length must not be used as a Range resume offset.
     * @since 0.9.71+
     */
    static final String GZIP_PARTIAL_MARKER_SUFFIX = ".i2pgz";

    /**
     * <p>Response and request headers whose value is a credential
     * (a session cookie, a bearer token, a proxy challenge), so the debug log
     * reports the length of the value, never the value. Lower-case, as the log
     * decision is made on the lower-cased header name.
     *
     * @since 0.9.72+
     */
    private static final Set<String> SENSITIVE_HEADERS = new HashSet<>(8);
    static {
        SENSITIVE_HEADERS.add("cookie");
        SENSITIVE_HEADERS.add("set-cookie");
        SENSITIVE_HEADERS.add("authorization");
        SENSITIVE_HEADERS.add("proxy-authorization");
        SENSITIVE_HEADERS.add("www-authenticate");
        SENSITIVE_HEADERS.add("proxy-authenticate");
    }

    /**
     * <p>A header value longer than this is reported by length only, to keep an
     * emitted debug line inside the house width.
     *
     * @since 0.9.72+
     */
    private static final int MAX_LOG_HEADER_VALUE = 64;

    /**
     * <p>A failure reason longer than this is cut. The reason is the payload of a
     * fetch-failed line, and a runaway redirect chain puts its whole URL chain
     * in the exception message, which would make one log line 300 characters of
     * URLs nobody followed.
     *
     * @since 0.9.72+
     */
    private static final int MAX_REASON_LEN = 120;

    /**
     * <p>How many inflated bytes the decompressor moves at a time. The same size the
     * plain copy helper uses, so bounding the stream costs no more memory than the
     * copy it replaces.
     *
     * @since 0.9.72+
     */
    private static final int GUNZIP_BUFFER_SIZE = 8192;

    /**
     * <p>Most bytes a chunk-size line may be. RFC 9112 gives the size at most 19
     * hex digits plus a chunk extension, so anything past a few dozen bytes is a
     * misframed stream, and the server decides how long the line is: read one
     * byte at a time into a buffer that grows until two line endings show up, an
     * unbounded line costs heap for as long as the connection stays warm, and
     * none of it counts against the body-size ceiling it sits between.
     *
     * @since 0.9.72+
     */
    static final int MAX_CHUNK_LINE = 4096;

    /**
     * <p>Creates a new EepGet instance with proxy support, defaulting to allow caching.
     *
     * @param ctx I2P app context
     * @param proxyHost hostname of the HTTP proxy, reached over an
     *                  {@link InternalSocket}; null or empty disables proxying
     * @param proxyPort the proxy's listening port; must be positive for proxying
     *                  to be enabled
     * @param numRetries number of retries
     * @param outputFile output file path
     * @param url URL to fetch
     */
    public EepGet(I2PAppContext ctx, String proxyHost, int proxyPort, int numRetries, String outputFile, String url) {
        this(ctx, true, proxyHost, proxyPort, numRetries, outputFile, url);
    }

    /**
     * <p>Creates a new EepGet instance with proxy support and configurable caching.
     *
     * @param ctx I2P app context
     * @param proxyHost hostname of the HTTP proxy, reached over an
     *                  {@link InternalSocket}; null or empty disables proxying
     * @param proxyPort the proxy's listening port; must be positive for proxying
     *                  to be enabled
     * @param numRetries number of retries
     * @param outputFile output file path
     * @param url URL to fetch
     * @param allowCaching whether to allow caching
     */
    public EepGet(I2PAppContext ctx, String proxyHost, int proxyPort, int numRetries, String outputFile, String url, boolean allowCaching) {
        this(ctx, true, proxyHost, proxyPort, numRetries, outputFile, url, allowCaching, null);
    }

    /**
     * <p>Creates a new EepGet instance without a proxy, defaulting to allow caching.
     *
     * @param ctx I2P app context
     * @param numRetries number of retries
     * @param outputFile output file path
     * @param url URL to fetch
     */
    public EepGet(I2PAppContext ctx, int numRetries, String outputFile, String url) {
        this(ctx, false, null, -1, numRetries, outputFile, url);
    }

    /**
     * <p>Creates a new EepGet instance without a proxy, with configurable caching.
     *
     * @param ctx I2P app context
     * @param numRetries number of retries
     * @param outputFile output file path
     * @param url URL to fetch
     * @param allowCaching whether to allow caching
     */
    public EepGet(I2PAppContext ctx, int numRetries, String outputFile, String url, boolean allowCaching) {
        this(ctx, false, null, -1, numRetries, outputFile, url, allowCaching, null);
    }

    /**
     * <p>Creates a new EepGet instance with explicit proxy control, defaulting to allow caching.
     *
     * @param ctx I2P app context
     * @param shouldProxy whether to use a proxy
     * @param proxyHost hostname of the HTTP proxy, reached over an
     *                  {@link InternalSocket}; null or empty disables proxying
     * @param proxyPort the proxy's listening port; must be positive for proxying
     *                  to be enabled
     * @param numRetries number of retries
     * @param outputFile output file path
     * @param url URL to fetch
     */
    public EepGet(I2PAppContext ctx, boolean shouldProxy, String proxyHost, int proxyPort,
                  int numRetries, String outputFile, String url) {
        this(ctx, shouldProxy, proxyHost, proxyPort, numRetries, outputFile, url, true, null);
    }

    /**
     * <p>Creates a new EepGet instance with POST data support.
     *
     * @param ctx I2P app context
     * @param shouldProxy whether to use a proxy
     * @param proxyHost hostname of the HTTP proxy, reached over an
     *                  {@link InternalSocket}; null or empty disables proxying
     * @param proxyPort the proxy's listening port; must be positive for proxying
     *                  to be enabled
     * @param numRetries number of retries
     * @param outputFile output file path
     * @param url URL to fetch
     * @param postData POST data string
     */
    public EepGet(I2PAppContext ctx, boolean shouldProxy, String proxyHost, int proxyPort,
                  int numRetries, String outputFile, String url, String postData) {
        this(ctx, shouldProxy, proxyHost, proxyPort, numRetries, -1, -1, outputFile, null, url, true, null, postData);
    }

    /**
     * <p>Creates a new EepGet instance with conditional fetch via ETag.
     *
     * @param ctx I2P app context
     * @param shouldProxy whether to use a proxy
     * @param proxyHost hostname of the HTTP proxy, reached over an
     *                  {@link InternalSocket}; null or empty disables proxying
     * @param proxyPort the proxy's listening port; must be positive for proxying
     *                  to be enabled
     * @param numRetries number of retries
     * @param outputFile output file path
     * @param url URL to fetch
     * @param allowCaching whether to allow caching
     * @param etag ETag for conditional fetch
     */
    public EepGet(I2PAppContext ctx, boolean shouldProxy, String proxyHost, int proxyPort,
                  int numRetries, String outputFile, String url, boolean allowCaching, String etag) {
        this(ctx, shouldProxy, proxyHost, proxyPort, numRetries, -1, -1, outputFile, null, url, allowCaching, etag, null);
    }

    /**
     * <p>Creates a new EepGet instance with conditional fetch via ETag and Last-Modified.
     *
     * @param ctx I2P app context
     * @param shouldProxy whether to use a proxy
     * @param proxyHost hostname of the HTTP proxy, reached over an
     *                  {@link InternalSocket}; null or empty disables proxying
     * @param proxyPort the proxy's listening port; must be positive for proxying
     *                  to be enabled
     * @param numRetries number of retries
     * @param outputFile output file path
     * @param url URL to fetch
     * @param allowCaching whether to allow caching
     * @param etag ETag for conditional fetch
     * @param lastModified last-modified for conditional fetch
     */
    public EepGet(I2PAppContext ctx, boolean shouldProxy, String proxyHost, int proxyPort,
                  int numRetries, String outputFile, String url, boolean allowCaching, String etag, String lastModified) {
        this(ctx, shouldProxy, proxyHost, proxyPort, numRetries, -1, -1, outputFile, null, url, allowCaching, etag, lastModified, null);
    }

    /**
     * <p>Creates a new EepGet instance with size limits, output stream, and POST data.
     *
     * @param ctx I2P app context
     * @param shouldProxy whether to use a proxy
     * @param proxyHost hostname of the HTTP proxy, reached over an
     *                  {@link InternalSocket}; null or empty disables proxying
     * @param proxyPort the proxy's listening port; must be positive for proxying
     *                  to be enabled
     * @param numRetries number of retries
     * @param minSize minimum acceptable response size, -1 for unlimited
     * @param maxSize maximum acceptable response size, -1 for unlimited
     * @param outputFile not used if outputStream is non-null
     * @param outputStream takes precedence over outputFile
     * @param url URL to fetch
     * @param allowCaching whether to allow caching
     * @param etag ETag for conditional fetch
     * @param postData POST data string
     */
    public EepGet(I2PAppContext ctx, boolean shouldProxy, String proxyHost, int proxyPort,
                  int numRetries, long minSize, long maxSize, String outputFile, OutputStream outputStream,
                  String url, boolean allowCaching, String etag, String postData) {
        this(ctx, shouldProxy, proxyHost, proxyPort, numRetries, minSize, maxSize, outputFile, outputStream, url, allowCaching, etag, null, postData);
    }

    /**
     * <p>Full constructor for EepGet with all parameters.
     *
     * @param ctx I2P app context
     * @param shouldProxy whether to use a proxy
     * @param proxyHost hostname of the HTTP proxy, reached over an
     *                  {@link InternalSocket}; null or empty disables proxying
     * @param proxyPort the proxy's listening port; must be positive for proxying
     *                  to be enabled
     * @param numRetries number of retries
     * @param minSize minimum acceptable response size, -1 for unlimited
     * @param maxSize maximum acceptable response size, -1 for unlimited
     * @param outputFile not used if outputStream is non-null
     * @param outputStream takes precedence over outputFile
     * @param url URL to fetch
     * @param allowCaching whether to allow caching
     * @param etag ETag for conditional fetch
     * @param lastModified last-modified for conditional fetch
     * @param postData POST data string
     */
    public EepGet(I2PAppContext ctx, boolean shouldProxy, String proxyHost, int proxyPort,
                  int numRetries, long minSize, long maxSize,
                  String outputFile, OutputStream outputStream, String url, boolean allowCaching,
                  String etag, String lastModified, String postData) {
        _context = ctx;
        _log = ctx.logManager().getLog(getClass());
        _retryDelayMs = ctx.getProperty(PROP_RETRY_DELAY, -1L);
        _shouldProxy = (proxyHost != null) && (!proxyHost.isEmpty()) && (proxyPort > 0) && shouldProxy;
        _proxyHost = proxyHost;
        _proxyPort = proxyPort;
        _numRetries = numRetries;
        _minSize = minSize;
        _maxSize = maxSize;
        _outputFile = outputFile;     // if outputFile is set, outputStream must be null
        _outputStream = outputStream; // if both are set, outputStream overrides outputFile
        _url = url;
        _actualURL = url;
        _postData = postData;
        _bytesRemaining = -1;
        _fetchHeaderTimeout = DEFAULT_CONNECT_TIMEOUT;
        _listeners = new ArrayList<>(1);
        _allowCaching = allowCaching;
        _etag = etag;
        _lastModified = lastModified;
        _etagOrig = etag;
        _lastModifiedOrig = lastModified;
        _redirects = new AtomicInteger();
    }

    /**
     * <p>Command-line entry point for EepGet.
     * <p>
     * Usage: eepget [-p 127.0.0.1:4444 | -c] [-n #retries] [-e etag] [-o outputFile]
     * [-t inactivityTimeout] [-u username] [-x password]
     * [-h name=value] [-m markSize] [-l lineLen] url
     * <p>
     * All timeouts are in seconds. The header timeout is not settable from the
     * command line; it comes from the eepget.connectTimeout property, and the
     * -t option sets the inactivity timeout instead (eepget.inactivityTimeout).
     * <p>
     * As of 0.9.45, supports https and redirect to https.
     *
     * @param args command-line arguments, parsed by this method against the
     * usage above
     */
    public static void main(String[] args) {
        String proxyHost = "127.0.0.1";
        int proxyPort = 4444;
        int numRetries =  I2PAppContext.getGlobalContext().getProperty(PROP_DEFAULT_RETRIES, DEFAULT_NUM_RETRIES);
        int markSize = 1024;
        int lineLen = 10;
        long inactivityTimeout =  I2PAppContext.getGlobalContext().getProperty(PROP_INACTIVITY_TIMEOUT, DEFAULT_INACTIVITY_TIMEOUT);
        String etag = null;
        String saveAs = null;
        List<String> extra = null;
        String username = null;
        String password = null;
        long chunkSize = 0;
        boolean error = false;
        //
        // note: if you add options, please update installer/resources/man/eepget.1
        //
        Getopt g = new Getopt("eepget", args, "p:cn:t:e:o:m:l:h:u:x:R:");
        try {
            int c;
            while ((c = g.getopt()) != -1) {
                switch (c) {
                    case 'p':
                        String s = g.getOptarg();
                        int colon = s.indexOf(':');
                        if (colon >= 0) {
                        // Todo IPv6 [a:b:c]:4444
                            if (colon > 0)
                                proxyHost = s.substring(0, colon);
                            String port = s.substring(colon + 1);
                            proxyPort = Integer.parseInt(port);
                        } else {
                            proxyHost = s;
                        // proxyPort remains default
                        }
                        break;

                    case 'c':
                    // no proxy, same as -p :0
                        proxyHost = "";
                        proxyPort = 0;
                        break;

                    case 'n':
                        numRetries = Integer.parseInt(g.getOptarg());
                        break;

                    case 't':
                        inactivityTimeout = 1000L * Integer.parseInt(g.getOptarg());
                        break;

                    case 'e':
                        etag = new StringBuilder("\"").append(g.getOptarg()).append("\"").toString(); // NOPMD - AvoidUnnecessaryStringBuilderCreation
                        break;

                    case 'o':
                        saveAs = g.getOptarg();
                        break;

                    case 'm':
                        markSize = Integer.parseInt(g.getOptarg());
                        break;

                    case 'l':
                        lineLen = Integer.parseInt(g.getOptarg());
                        break;

                    case 'h':
                        String a = g.getOptarg();
                        int eq = a.indexOf('=');
                        if (eq > 0) {
                            if (extra == null)
                                extra = new ArrayList<>(2);
                            String key = a.substring(0, eq);
                            String val = a.substring(eq + 1);
                            extra.add(key);
                            extra.add(val);
                        } else {
                            error = true;
                        }
                        break;

                    case 'u':
                        username = g.getOptarg();
                        break;

                    case 'x':
                        password = g.getOptarg();
                        break;

                    case 'R':
                        chunkSize = parseChunkSize(g.getOptarg());
                        if (chunkSize <= 0) {
                            System.err.println("Invalid chunk size: " + g.getOptarg());
                            error = true;
                        }
                        break;

                    case '?':
                    case ':':
                    default:
                        error = true;
                        break;
                }  // switch
            } // while
        } catch (RuntimeException e) {
            e.printStackTrace();
            error = true;
        }

        if (error || args.length - g.getOptind() != 1) {
            usage();
            System.exit(1);
        }
        String url = args[g.getOptind()];

        if (saveAs == null)
            saveAs = suggestName(url);

        EepGet get;
        if (url.startsWith("https://")) {
            if (etag != null) {
                System.err.println("Etag option unsupported with https");
                System.exit(1);
            }
            boolean shouldProxy = proxyHost != null && !proxyHost.isEmpty() && proxyPort > 0;
            if (shouldProxy)
                get = new SSLEepGet(I2PAppContext.getGlobalContext(), SSLEepGet.ProxyType.HTTP, proxyHost, proxyPort, saveAs, url);
            else
                get = new SSLEepGet(I2PAppContext.getGlobalContext(), saveAs, url);
        } else {
            get = new EepGet(I2PAppContext.getGlobalContext(), true, proxyHost, proxyPort, numRetries, saveAs, url, true, etag);
        }
        get._chunkBytes = chunkSize;
        if (extra != null) {
            for (int i = 0; i < extra.size(); i += 2) {
                get.addHeader(extra.get(i), extra.get(i + 1));
            }
        }
        if (username != null) {
            if (password == null) {
                try {
                    BufferedReader r = new BufferedReader(new InputStreamReader(System.in, StandardCharsets.UTF_8));
                    do {
                        System.err.print("Proxy password: ");
                        password = r.readLine();
                        if (password == null)
                            throw new IOException();
                        password = password.trim();
                    } while (password.length() <= 0);
                } catch (IOException ioe) {
                    System.exit(1);
                }
            }
            get.addAuthorization(username, password);
        }
        get.addStatusListener(get.new CLIStatusListener(markSize, lineLen));
        if (!get.fetch( I2PAppContext.getGlobalContext().getProperty(PROP_CONNECT_TIMEOUT, DEFAULT_CONNECT_TIMEOUT), -1, inactivityTimeout)) {
            System.exit(1);
        } else {
            System.exit(0);
        }
    }

    /**
     * <p>Parse URL for a viable filename.
     *
     * @param   url  a URL giving the location of an online resource
     * @return       a filename to save the resource as on local filesystem
     */
    public static String suggestName(String url) {
        URI nameURL = null;
        String name; // suggested name

        try {
            nameURL = new URI(url);
        } catch (URISyntaxException e) {
            String msg = e.getLocalizedMessage();
            if (msg != null)
                System.err.println(msg);
            System.err.println("Please enter a properly formed URL.");
            System.exit(1);
        }

        String path = nameURL.getRawPath();  // discard any URI queries

        // if no file specified, eepget scrapes webpage - use domain as name
        Matcher matcher = MULTI_SLASHES.matcher(path);
        // if empty path or just /'s - nameURL lets multiple /'s through
        if (path.isEmpty() || matcher.matches()) {
            name = sanitize(nameURL.getAuthority());
        // if path specified
        } else {
            int last = path.lastIndexOf('/');
            // if last / not at end of string, use following string as filename
            if (last != path.length() - 1) {
                name = sanitize(path.substring(last + 1));
            // if there's a trailing / group look for previous / as trim point
            } else {
                int i = 1;
                int slash;
                while (true) {
                    slash = path.lastIndexOf('/', last - i);
                    if (slash != last - i) {
                        break;
                    }
                    i += 1;
                }
                name = sanitize(path.substring(slash + 1, path.length() - i));
            }
        }
        return name;
    }

    /** <p>Pattern matching paths consisting only of slashes. */
    private static final Pattern MULTI_SLASHES = Pattern.compile("/+");
    /** <p>Characters forbidden in filenames, including control characters (borrowed from snark). */
    private static final char[] ILLEGAL = new char[] {
        '<', '>', ':', '"', '/', '\\', '|', '?', '*',
        0, 1, 2, 3, 4, 5, 6, 7, 8, 9, 10, 11, 12, 13, 14, 15,
        16, 17, 18, 19, 20, 21, 22, 23, 24, 25, 26, 27, 28, 29, 30, 31,
        0x7f };

    /**
     * <p>Removes characters unsafe for filenames, replacing them with underscores.
     * References: http://msdn.microsoft.com/en-us/library/aa365247%28VS.85%29.aspx
     *
     * @param name the raw name to sanitize
     * @return a sanitized name safe for use as a filename
     */
    private static String sanitize(String name) {
        if (name.equals(".") || name.equals(" "))
            return "_";
        String rv = name;
        if (rv.startsWith("."))
            rv = '_' + rv.substring(1);
        if (rv.endsWith(".") || rv.endsWith(" "))
            rv = rv.substring(0, rv.length() - 1) + '_';
        for (int i = 0; i < ILLEGAL.length; i++) {
            if (rv.indexOf(ILLEGAL[i]) >= 0)
                rv = rv.replace(ILLEGAL[i], '_');
        }
        return rv;
    }

    /**
     * <p>The command-line help text, listing every option accepted by {@link #main}.
     * The defaults shown must match the constants and properties read in
     * main().
     *
     * @return the usage help text
     * @since 0.9.71+
     */
    static String usageText() {
        return
            "Usage:\n" +
            "  eepget [opts] <url>  retrieve webpage or file from remote server\n\n" +
            "Options:\n" +
            "  -c                   do not use proxy\n" +
            "  -e <etag>            send If-None-Match, do not download if unchanged\n" +
            "  -h <name=value>      add a request header\n" +
            "  -l <value>           status line length (default 10)\n" +
            "  -m <value>           status mark size in bytes (default 1024)\n" +
            "  -n <value>           number of retries (default " + DEFAULT_NUM_RETRIES + ")\n" +
            "  -o <filename>        use specified output filename\n" +
            "  -p <host:port>       use alternative proxy (default is 127.0.0.1:4444)\n" +
            "  -t <value>           inactivity timeout in seconds (default "
                               + (DEFAULT_INACTIVITY_TIMEOUT / 1000) + ")\n" +
            "  -u <value>           proxy username\n" +
            "  -x <value>           proxy password\n" +
            "  -R <bytes>           fetch in chunks of this size, e.g. 16m, so a\n" +
            "                       stalled attempt costs one chunk, not the file\n";
    }

    /**
     * <p>Print the command-line help to stdout.
     *
     * @see #usageText()
     */
    private static void usage() { System.out.println(usageText()); }

    /**
     * <p>Callback interface for monitoring EepGet transfer progress.
     */
    public static interface StatusListener {
        /**
         * <p>
         * Total length should be == alreadyTransferred + currentWrite + bytesRemaining for all calls.
         *
         * @param alreadyTransferred total of all attempts, not including currentWrite
         *                           If nonzero on the first call, a partial file of that length was found,
         *                           _and_ the server supports resume.
         *                           If zero on a subsequent call after some bytes are transferred
         *                           (and presumably after an attemptFailed), the server does _not_
         *                           support resume and we had to start over.
         *                           To track _actual_ transfer if the output file could already exist,
         *                           the listener should keep its own counter,
         *                           or subtract the initial alreadyTransferred value.
         *                           And watch out for alreadyTransferred resetting if a resume failed...
         *
         * @param currentWrite since last call to the listener
         * @param bytesTransferred includes headers, retries, redirects, discarded partial downloads, ...
         * @param bytesRemaining on this attempt only, currentWrite already subtracted -
         *                       or -1 if chunked encoding or server does not return a length
         * @param url the URL being fetched
         */
        public void bytesTransferred(long alreadyTransferred, int currentWrite, long bytesTransferred, long bytesRemaining, String url);
        /**
         * <p>Transfer complete notification.
         *
         * @see #bytesTransferred
         * @param alreadyTransferred total bytes transferred
         * @param bytesTransferred total incl headers
         * @param bytesRemaining bytes still owed by the server, or -1 if chunked
         *                       encoding or no Content-Length was returned
         * @param url the address the transfer was reading
         * @param outputFile null if unknown (output stream constructor)
         * @param notModified whether 304
         */
        public void transferComplete(long alreadyTransferred, long bytesTransferred, long bytesRemaining, String url, String outputFile, boolean notModified);
        /**
         * <p>Attempt failed notification.
         *
         * @see #bytesTransferred
         * @param url the address whose fetch attempt failed
         * @param bytesTransferred bytes received so far, counted across every
         *                         attempt and including response headers
         * @param bytesRemaining bytes still owed, or -1 if unknown
         * @param currentAttempt zero-based index of the attempt that failed
         * @param numRetries total attempts this fetch is allowed
         * @param cause the exception that ended the attempt
         */
        public void attemptFailed(String url, long bytesTransferred, long bytesRemaining, int currentAttempt, int numRetries, Exception cause);
        /**
         * <p>Transfer failed notification.
         *
         * @see #bytesTransferred
         * @param url the address whose transfer failed
         * @param bytesTransferred bytes received so far, counted across every
         *                         attempt and including response headers
         * @param bytesRemaining bytes still owed, or -1 if unknown
         * @param currentAttempt zero-based index of the attempt that failed
         */
        public void transferFailed(String url, long bytesTransferred, long bytesRemaining, int currentAttempt);

        /**
         * <p>
         * Note: Headers are not processed, and this is not called, for most error response codes,
         * unless {@link #setWriteErrorToOutput()} is called before fetch().
         * To be changed?
         *
         * @param url the address the header arrived on
         * @param currentAttempt zero-based index of the attempt the header arrived on
         * @param key header key
         * @param val header value
         */
        public void headerReceived(String url, int currentAttempt, String key, String val);

        /**
         * <p>Called when a new attempt to fetch the URL is starting.
         * @param url the URL being attempted
         */
        public void attempting(String url);
    }

    /**
     * <p>Pure decision: how long to wait before the {@code round} retry without
     * progress, with the base delay doubling up to a cap.
     * <p>The outage this is meant to survive is longer than the wait: a proxy-side
     * 504 or an unestablished tunnel clears in tens of seconds to minutes, so a
     * flat delay makes every attempt land inside the same window. Doubling the
     * base widens the span covered without adding attempts, and the cap keeps a
     * long retry budget from turning into minutes of silence between lines.
     *
     * @param round how many attempts in a row have transferred nothing, 1 for the
     *              first retry after a failure
     * @param baseMs the delay before the first retry
     * @param capMs the largest base delay, {@code baseMs} or more
     * @param jitterMaxMs extra random delay added on top so concurrent fetches do
     *                    not retry in step, 0 for none
     * @param rand the source for the jitter, ignored when {@code jitterMaxMs} is 0
     * @return the delay in ms, never negative
     * @since 0.9.72+
     */
    static long retryDelayMs(int round, long baseMs, long capMs, long jitterMaxMs, RandomSource rand) {
        long base = Math.max(0, baseMs);
        long cap = Math.max(base, capMs);
        for (int i = 1; i < round && base < cap; i++) {
            // Doubled, not shifted by the round number: the cap bounds the loop
            // and a shift would overflow on a large round count.
            base = Math.min(cap, base * 2);
        }
        return base + (jitterMaxMs > 0 ? rand.nextInt((int) Math.min(jitterMaxMs, Integer.MAX_VALUE)) : 0);
    }

    /**
     * <p>The shortest wait after an attempt the proxy gave up on reaching the
     * destination for. Streaming's connect cooldown plus one handshake window is
     * what the proxy spends before it answers 504, so a shorter wait walks
     * straight back into the same refusal.
     *
     * @since 0.9.72+
     */
    static final long GATEWAY_TIMEOUT_COOLDOWN_MS = 30 * 1000L;

    /**
     * <p>Pure decision: the wait before retrying an attempt the proxy refused.
     * <p>A 504 says the proxy stopped trying to reach the destination, not that a
     * live transfer stalled: the destination is sitting in streaming's connect
     * cooldown, and a retry that starts inside that cooldown pays the refusal
     * again. Measured on a live router fetching a 185 MB file: five attempts in a
     * row returned 504 having written zero bytes each, then the next one moved
     * 110 MB - the waits between the refusals were shorter than the cooldown they
     * were retrying through.
     * <p>An attempt that wrote bytes is a working path, so it keeps the ordinary
     * backoff; so does any other failure, which the backoff already prices.
     *
     * @param delayMs the wait the ordinary backoff settled on
     * @param responseCode the status this attempt got, -1 when it got no response
     * @param bytesThisAttempt body bytes this attempt wrote
     * @return the wait to use before the next attempt, never less than
     *         {@code delayMs}
     * @since 0.9.72+
     */
    static long gatewayTimeoutDelayMs(long delayMs, int responseCode, long bytesThisAttempt) {
        return responseCode == 504 && bytesThisAttempt <= 0
               ? Math.max(Math.max(0, delayMs), GATEWAY_TIMEOUT_COOLDOWN_MS)
               : Math.max(0, delayMs);
    }

    /**
     * <p>Pure decision: the retry budget counter after one attempt.
     * <p>An attempt that moved body bytes resets the count, because the fetch is
     * still resuming and the outage is not evidence that the transfer is dead; an
     * attempt that moved nothing is one step toward giving up. Counting every
     * attempt instead abandons a download that is making progress as soon as the
     * attempt total crosses {@code numRetries}.
     *
     * @param previous the count as of the previous attempt
     * @param advanced true if this attempt transferred body bytes
     * @return the count for this attempt
     * @since 0.9.72+
     */
    static int unproductiveAttempts(int previous, boolean advanced) {
        return advanced ? 0 : previous + 1;
    }

    /**
     * <p>Pure decision: whether the retry loop has run out of reasons to try again.
     * <p>Three separate limits, because they answer three different questions.
     * {@code unproductiveAttempts} answers "is this transfer still recovering" -
     * an attempt that moved bytes resets it, so a download that keeps resuming is
     * not giving up. {@code attempts} answers "have we been at this long" and is
     * capped at {@link #MAX_PRODUCTIVE_ROUNDS} budgets so the loop stays finite
     * when every attempt is productive. The third answers "did the server ever
     * answer at all": with nothing on disk, {@link #DEFAULT_MAX_COMPLETE_FAILS}
     * applies even when numRetries is higher.
     *
     * @param unproductiveAttempts attempts in a row that transferred no body bytes
     * @param attempts every attempt made so far for this fetch
     * @param numRetries the configured retry budget
     * @param alreadyTransferred bytes on disk when this fetch's attempts began, 0
     *                           when nothing was resumed
     * @return true if the fetch should stop retrying
     * @since 0.9.72+
     */
    static boolean retryBudgetExhausted(int unproductiveAttempts, int attempts, int numRetries,
                                        long alreadyTransferred) {
        return unproductiveAttempts > numRetries ||
               attempts > (long) numRetries * MAX_PRODUCTIVE_ROUNDS ||
               (alreadyTransferred == 0 && attempts > DEFAULT_MAX_COMPLETE_FAILS);
    }

    /**
     * <p>Bytes to show on a progress line: what this attempt has written plus what
     * a resume started with.
     * <p>A resumed fetch has to report where the file is, not where the attempt
     * began - otherwise a 350 MB file already a twelfth down shows 0K and 0.0%
     * until the new attempt has written that much back.
     *
     * @param written bytes written by the current attempt
     * @param resumedBefore bytes already on disk when a resume began, 0 when the
     *                      fetch started over or the server refused the range
     * @return the byte figure to display
     * @since 0.9.72+
     */
    static long progressReceivedBytes(long written, long resumedBefore) {
        return resumedBefore > 0 ? written + resumedBefore : written;
    }

    /**
     * <p>The tail of the row for one failed attempt: why it failed, what that attempt
     * wrote, and how much of the file is durable on disk.
     * <p>The cumulative byte counter is the wrong figure to print per attempt - a
     * run of attempts that each died before the body started repeats the same
     * number and reads as a slow transfer, when in fact nothing moved. The file
     * length is the fact worth showing, because it is what the next attempt
     * resumes from.
     * <p>A segment is left off when it would repeat one already on the line: an
     * attempt that wrote nothing has no "this attempt" figure to report, and a
     * file that is only what this attempt wrote has no resumed head to account
     * for. Measured over one run of six attempts, the three lines per attempt this
     * used to print said the same size three times.
     *
     * @param writtenThisAttempt bytes this attempt wrote, 0 if it never got a body
     * @param onDisk bytes on disk when the attempt began, a resumed head included
     * @param reason why the attempt failed, from {@link #failureReason}
     * @return the tail, beginning with the reason in parentheses, with no trailing
     *         newline and no leading space
     * @since 0.9.72+
     */
    static String attemptFailureRow(long writtenThisAttempt, long onDisk, String reason) {
        StringBuilder buf = new StringBuilder(96);
        buf.append('(').append(reason).append(')');
        if (writtenThisAttempt > 0)
            buf.append(" * This attempt: ").append(formatSize(writtenThisAttempt));
        if (onDisk > 0 && onDisk != writtenThisAttempt)
            buf.append(" * On disk: ").append(formatSize(onDisk));
        return buf.toString();
    }

    /**
     * <p>The tail of the row for a transfer that gave up: the file's durable size and,
     * when the server stated a total, what is still missing from it.
     *
     * @param onDisk bytes on disk, so a partial file is reported as the progress it is
     * @param bytesRemaining bytes still missing, or a negative figure when the
     *                       transfer never got a response with a length
     * @return the tail, with no trailing newline and no leading space
     * @since 0.9.72+
     */
    static String transferFailureRow(long onDisk, long bytesRemaining) {
        return bytesRemaining >= 0 ? "On disk: " + formatSize(onDisk) +
                                     " * Missing: " + formatSize(bytesRemaining)
                                   : "On disk: " + formatSize(onDisk);
    }

    /**
     * <p>The terminal control sequence that rewrites the row the progress bar last
     * occupied, so a line printed after the bar takes the bar's place instead of
     * scrolling under it.
     * <p>The bar is drawn once per mark by climbing to its row, clearing it and
     * writing again, so the row above the cursor is the bar's for as long as the
     * bar is the last thing printed. A failed attempt has to claim that row too:
     * leaving it behind stacks a stale bar over every later line, and a fetch that
     * retries six times spends seven rows on one transfer.
     * <p>Empty when there is no bar row to claim - the first line of an attempt, or
     * a Windows console, where every line gets a row of its own and the bar scrolls.
     *
     * @param barOnScreen whether the row above the cursor still holds the bar
     * @param windows whether the console is a Windows console, which gets no escapes
     * @param rows how many rows to climb, 1 for the bar's own row, or 2 when a blank
     *             row was printed below the bar first
     * @return the escape sequence, or "" to print on a fresh row
     * @since 0.9.72+
     */
    static String overwriteBarSequence(boolean barOnScreen, boolean windows, int rows) {
        if (!barOnScreen || windows || rows < 1)
            return "";
        StringBuilder buf = new StringBuilder(4 * rows + 4);
        for (int i = 0; i < rows; i++)
            buf.append("\033[1A");
        return buf.append("\033[K\r").toString();
    }

    /**
     * <p>The Range header value for one fetch: from the bytes already on disk, and
     * at most one chunk long when chunking is on.
     * <p>A large transfer over I2P fails in the middle, not at the start - the
     * measured case lost a 185 MB file at 30 MB in, then again at 130 MB. Asking
     * for one chunk at a time bounds what one stalled attempt costs, and every
     * chunk is on disk before the next is asked for, so the transfer cannot lose
     * ground it has already paid for.
     *
     * @param offset bytes already on disk, 0 for a fresh fetch
     * @param chunkBytes bytes per request, or 0 to ask for everything left
     * @return the header value, e.g. {@code bytes=93424950-110202165} or
     *         {@code bytes=93424950-}
     * @since 0.9.72+
     */
    static String rangeHeaderValue(long offset, long chunkBytes) {
        StringBuilder buf = new StringBuilder(32);
        buf.append("bytes=").append(offset);
        if (chunkBytes > 0) {
            buf.append('-').append(chunkEnd(offset, chunkBytes));
        } else {
            buf.append('-');
        }
        return buf.toString();
    }

    /**
     * <p>The last byte of a chunk, capped at {@link Long#MAX_VALUE} so a chunk size
     * near the ceiling cannot wrap the end below the start.
     *
     * @param offset bytes already on disk
     * @param chunkBytes bytes in this chunk, &gt; 0
     * @return the inclusive end offset of the range
     * @since 0.9.72+
     */
    static long chunkEnd(long offset, long chunkBytes) {
        if (chunkBytes <= 0) {return -1;}
        return offset > Long.MAX_VALUE - chunkBytes ? Long.MAX_VALUE : offset + chunkBytes - 1;
    }

    /**
     * <p>Whether a finished body is only one chunk of the file, so the fetch should
     * ask for the next one instead of declaring the transfer done.
     * <p>A chunk boundary is not a failed attempt: it must not consume the retry
     * budget or arm the backoff, or a 185 MB file fetched in 16 MB pieces would
     * give up on its tenth piece for want of retries.
     *
     * @param chunkBytes the chunk size in effect, 0 when chunking is off
     * @param failed whether this attempt ended in failure
     * @param totalBytes the file's whole length as the server stated it, negative
     *                   when no response gave one - then no further chunk is asked for
     * @param onDisk bytes on disk when this body ended
     * @param wroteBytes whether this attempt wrote any bytes at all, false when a
     *                   chunk asked for data and got none, which is a stall, not a boundary
     * @return true to fetch another chunk immediately, with no retry counted
     * @since 0.9.72+
     */
    static boolean chunkContinues(long chunkBytes, boolean failed, long totalBytes, long onDisk,
                                  boolean wroteBytes) {
        return chunkBytes > 0 && !failed && wroteBytes && totalBytes >= 0 && onDisk < totalBytes;
    }

    /**
     * <p>Parse a chunk size from the command line: a byte count, optionally suffixed
     * with k or m (1024 / 1024*1024).
     *
     * @param text the option argument, e.g. {@code 16m} or {@code 4194304}
     * @return the size in bytes, or -1 if the text is not a usable size
     * @since 0.9.72+
     */
    static long parseChunkSize(String text) {
        if (text == null) {return -1;}
        String s = text.trim().toLowerCase(Locale.US);
        if (s.isEmpty()) {return -1;}
        long mult = 1;
        char last = s.charAt(s.length() - 1);
        if (last == 'k') {
            mult = 1024L;
            s = s.substring(0, s.length() - 1);
        } else if (last == 'm') {
            mult = 1024L * 1024L;
            s = s.substring(0, s.length() - 1);
        }
        try {
            long val = Long.parseLong(s.trim());
            return val > 0 ? val * mult : -1;
        } catch (NumberFormatException e) {
            return -1;
        }
    }

    /** <p>Marker glyph that leads the progress line. */
    private static final String PROGRESS_MARKER = "◼ ";
    /** <p>The marker for a console that cannot render the block glyph. */
    private static final String ASCII_MARKER = "* ";
    /**
     * <p>Cells in the progress bar's track. The bar is drawn at 1/8-cell resolution
     * so it advances smoothly; the cell count only fixes the column width.
     */
    static final int PROGRESS_BAR_CELLS = 18;
    /**
     * <p>Width of the whole progress line, marker included: 2 marker + 18 bar + 1 +
     * 7 percent + 2 + 9 size + 3 separator + 9 total + 2 + 11 rate + 6 eta label
     * + 8 eta. Short enough that an 80-column terminal never wraps it, and fixed,
     * so no field slides when another one's digits change.
     */
    static final int PROGRESS_LINE_WIDTH = 78;
    /** <p>Cell drawn completely filled. */
    private static final char PROGRESS_FILL = '█';
    /** <p>Cell drawn empty, the rest of the track. */
    private static final char PROGRESS_TRACK = '░';
    /** <p>Partial cell at each of seven eighths, so the bar advances smoothly. */
    private static final char[] PROGRESS_HEAD = {'▏', '▎', '▍', '▌', '▋', '▊', '▉'};
    /** <p>Stand-ins for a console that cannot render the block glyphs. */
    private static final char ASCII_FILL = '#';
    /** <p>Empty track for a console that cannot render the block glyphs. */
    private static final char ASCII_TRACK = '-';
    /** <p>Partial-cell stand-in, one glyph rather than seven eighths. */
    private static final char ASCII_HEAD = '>';
    /** <p>Placeholder for a figure the fetch cannot know - a chunked body, no rate yet. */
    private static final String PROGRESS_UNKNOWN = "----";
    /**
     * <p>How much of the transfer the displayed rate is measured over. Long enough to
     * average a streaming window's burst and the wait that follows it, short enough
     * that a real change of speed shows up in a few seconds.
     */
    private static final long PROGRESS_RATE_WINDOW_MS = 15_000;

    /**
     * <p>Whether the console can render the block glyphs the bar is drawn with.
     * <p>Decided once per fetch, not per line: a legacy Windows codepage console
     * or a {@code LANG=C} shell gets the ASCII track instead, in the same column
     * widths, so the line stays fixed either way.
     *
     * @param encoding the console's charset name, possibly null
     * @return true to draw the bar with block glyphs
     * @since 0.9.72+
     */
    static boolean unicodeBarWanted(String encoding) {
        if (encoding == null) {
            return false;
        }
        String e = encoding.replace("_", "").replace("-", "").toUpperCase(Locale.ROOT);
        return e.startsWith("UTF8") || e.startsWith("UTF16") || e.equals("CP65001");
    }

    /**
     * <p>Pure decision: the transfer rate of one progress line, in bytes per second.
     * <p>The elapsed time is measured in ms, so the conversion is part of the
     * figure - dividing bytes by ms and calling the result bytes per second reads
     * a 2.6 MB/s transfer as 2.6 KB/s and inflates the eta a thousand-fold.
     *
     * @param lineBytes bytes transferred since the last progress line
     * @param elapsedMs ms since the last progress line, 0 or less for no interval
     * @return the rate in bytes per second, 0 when there is no interval to measure
     * @since 0.9.72+
     */
    static double rateBytesPerSecond(double lineBytes, long elapsedMs) {
        return elapsedMs > 0 ? lineBytes * 1000d / elapsedMs : 0d;
    }

    /**
     * <p>The rate shown on a progress line: the bytes delivered in a trailing window of
     * time, sampled on the clock rather than once per line.
     * <p>Averaging each line's rate is the wrong estimator for a transfer that
     * arrives in bursts. The lines are a fixed number of bytes apart, so the true rate
     * over any span is the chunk size divided by the <em>mean</em> interval, while an
     * average of chunk-over-interval is dominated by the shortest interval in the
     * span. Measured live on a fetch moving 111 KB/s, that readout showed 1.5 MB/s and
     * an eta thirteen times too short, because streaming delivers a window's worth of
     * data in a 30 ms burst and then waits; the same code on a run with one 21s gap
     * showed 1 KB/s. Sampling the cumulative byte count against the clock and dividing
     * the difference charges the burst and the wait to one average, which is what the
     * eta beside it is then computed from.
     *
     * @since 0.9.72+
     */
    static final class RateWindow {

        /** <p>Samples kept. At one per {@link #SAMPLE_INTERVAL_MS} that is 32 s of span. */
        private static final int MAX_SAMPLES = 128;

        /**
         * <p>Minimum ms between two samples. Progress lines are a fixed number of bytes
         * apart, so a fast path prints hundreds of them a second and a window of time
         * would need thousands of samples to cover it; the byte deltas between samples
         * carry the same information, so the window is sampled on the clock instead.
         */
        private static final long SAMPLE_INTERVAL_MS = 250;

        /** <p>When each sample was taken, in ms since epoch, oldest first. */
        private final long[] _at = new long[MAX_SAMPLES];
        /** <p>Cumulative bytes delivered as of each sample. */
        private final long[] _delivered = new long[MAX_SAMPLES];
        /** <p>Samples held, up to {@link #MAX_SAMPLES}. */
        private int _count;
        /** <p>Where the next sample goes, wrapping at the ring's end. */
        private int _next;

        /**
         * <p>A window holding no samples yet. The first progress line adds the first,
         * and until there are two there is nothing to measure a rate across.
         */
        RateWindow() {
        }

        /**
         * <p>Records one progress line's worth of transfer.
         *
         * @param now when the line was drawn, in ms since epoch
         * @param delivered cumulative bytes delivered, a resume's head start included
         */
        void add(long now, long delivered) {
            if (_count > 0) {
                int last = prev(_next);
                if (delivered < _delivered[last]) {
                    // The counter went backwards - the server refused the range and the
                    // resume's bytes were discarded. Nothing measured before that is
                    // comparable with what comes after.
                    _count = 0;
                    _next = 0;
                } else if (now - _at[last] < SAMPLE_INTERVAL_MS) {
                    return;
                }
            }
            _at[_next] = now;
            _delivered[_next] = delivered;
            _next = wrap(_next + 1);
            if (_count < MAX_SAMPLES) {
                _count++;
            }
        }

        /**
         * <p>The rate over the trailing window.
         * <p>The window is a target, not a cap: it is shortened by the samples there
         * are - at the start of a fetch it is the whole transfer so far, and after an
         * interval longer than the window it is that one interval, so a 21s stall
         * reports 2 KB/s instead of reporting nothing.
         *
         * @param windowMs how far back to look
         * @return the rate in bytes per second, or -1 when there is nothing to measure
         */
        double bytesPerSecond(long windowMs) {
            if (_count < 2) {
                return -1d;
            }
            int newest = prev(_next);
            int oldest = wrap(_next - _count);
            long newestAt = _at[newest];
            // the oldest sample still inside the window
            int ref = oldest;
            while (ref != newest && newestAt - _at[ref] > windowMs) {
                ref = wrap(ref + 1);
            }
            if (ref == newest) {
                // every interval is longer than the window - use the last one
                ref = prev(newest);
            }
            long span = newestAt - _at[ref];
            if (span <= 0) {
                return -1d;
            }
            return (_delivered[newest] - _delivered[ref]) * 1000d / span;
        }

        /**
         * <p>Index one before the given one, wrapping at the ring's end.
         *
         * @param i the index to step back from
         * @return the previous index
         */
        private static int prev(int i) {
            return wrap(i - 1);
        }

        /**
         * <p>Folds an index into the ring, in either direction.
         *
         * @param i the index to fold
         * @return the equivalent index inside the ring
         */
        private static int wrap(int i) {
            int m = i % MAX_SAMPLES;
            return m < 0 ? m + MAX_SAMPLES : m;
        }
    }

    /**
     * <p>Pure decision: the moment the first progress interval of an attempt starts.
     * <p>The status listener is built before the socket connects, so anchoring the
     * first interval at its construction charges the connect - and on a retry, the
     * whole failover walk before it - to the first rate sample. One line's bytes
     * divided by a 16s connect reads as 2.5 KB/s on a path moving 40 KB/s, and the
     * eta printed beside it is that many times too long.
     *
     * @param constructedOn when the listener was built, in ms since epoch
     * @param firstByteOn when the first byte of this attempt arrived, in ms since
     *                    epoch
     * @return the anchor for the first interval, never before the construction
     * @since 0.9.72+
     */
    static long firstProgressIntervalStart(long constructedOn, long firstByteOn) {
        return firstByteOn > constructedOn ? firstByteOn : constructedOn;
    }

    /**
     * <p>Pure decision: how long the remaining bytes will take at the smoothed rate.
     *
     * @param remainingBytes bytes left to transfer, -1 when unknown
     * @param rateBps the smoothed rate, 0 or less before the first sample
     * @return the estimate in ms, or -1 when it cannot be estimated
     * @since 0.9.72+
     */
    static long estimateEtaMs(long remainingBytes, double rateBps) {
        if (remainingBytes <= 0 || rateBps <= 0) {
            return -1;
        }
        double ms = remainingBytes * 1000d / rateBps;
        return ms > Long.MAX_VALUE / 2d ? -1 : (long) ms;
    }

    /**
     * <p>The whole progress line, in fixed columns: marker, bar, percent, size,
     * rate, eta. Always {@link #PROGRESS_LINE_WIDTH} wide.
     * <p>Each figure is right-aligned in its own column and its unit lives in a
     * column of its own, so switching KB to MB moves the unit, not the line.
     *
     * @param received bytes transferred so far, including a resume's head start
     * @param total total bytes of the body, -1 when the server did not say
     * @param rateBps the smoothed transfer rate
     * @param etaMs time remaining, -1 when it cannot be estimated
     * @param unicode true to draw the bar with block glyphs
     * @return the line, never null
     * @since 0.9.72+
     */
    static String formatProgressColumns(long received, long total, double rateBps, long etaMs, boolean unicode) {
        double fraction = total > 0 ? Math.min(1d, Math.max(0d, (double) received / total)) : 0d;
        double pct = total > 0 ? 100d * received / total : -1;
        StringBuilder buf = new StringBuilder(PROGRESS_LINE_WIDTH + 8);
        buf.append(unicode ? PROGRESS_MARKER : ASCII_MARKER);
        buf.append(formatProgressBar(fraction, unicode));
        buf.append(' ');
        buf.append(formatProgressPercent(pct));
        buf.append("  ");
        buf.append(formatProgressSize(received));
        buf.append(" / ");
        buf.append(formatProgressSizeTotal(total));
        buf.append("  ");
        buf.append(formatProgressRate(rateBps));
        buf.append("  ETA ");
        buf.append(formatProgressEta(etaMs));
        return buf.toString();
    }

    /**
     * <p>The bar: filled cells, one fractional head cell, then the unfilled track.
     * Always {@link #PROGRESS_BAR_CELLS} wide.
     *
     * @param fraction of the body transferred, clamped to 0-1
     * @param unicode true to draw with block glyphs, false for {@code #} and {@code -}
     * @return the bar, never null
     * @since 0.9.72+
     */
    static String formatProgressBar(double fraction, boolean unicode) {
        char fill = unicode ? PROGRESS_FILL : ASCII_FILL;
        char track = unicode ? PROGRESS_TRACK : ASCII_TRACK;
        char[] head = unicode ? PROGRESS_HEAD : null;
        // Count the fill in eighths of a cell and round there: rounding the cell
        // count separately can leave a whole cell unfilled when the fraction
        // rounds up to it, so the bar visibly shrinks as the transfer grows.
        int eighths = (int) Math.round(Math.min(1d, Math.max(0d, fraction)) * PROGRESS_BAR_CELLS * 8);
        int full = Math.min(PROGRESS_BAR_CELLS, eighths / 8);
        int rem = eighths % 8;
        StringBuilder buf = new StringBuilder(PROGRESS_BAR_CELLS);
        for (int i = 0; i < full; i++) {
            buf.append(fill);
        }
        if (buf.length() < PROGRESS_BAR_CELLS) {
            if (rem > 0) {
                buf.append(head != null ? head[rem - 1] : ASCII_HEAD);
            } else {
                buf.append(track);
            }
            while (buf.length() < PROGRESS_BAR_CELLS) {
                buf.append(track);
            }
        }
        return buf.toString();
    }

    /**
     * <p>A percentage in a fixed 7-column field, right-aligned, or dashes when the
     * total is unknown.
     *
     * @param pct percent transferred, negative when unknown
     * @return the field, never null
     * @since 0.9.72+
     */
    static String formatProgressPercent(double pct) {
        if (pct < 0) {
            return String.format("%6s%%", PROGRESS_UNKNOWN);
        }
        return String.format("%6.1f%%", Double.valueOf(Math.min(pct, 100d)));
    }

    /**
     * <p>Unit suffixes for {@link #formatSize(long)}, one per 1,024-byte step.
     */
    private static final String[] SIZE_UNITS = {"B", "KB", "MB", "GB", "TB", "PB", "EB"};

    /**
     * <p>Decimal places per unit for {@link #formatSize(long)}: none for a bare
     * byte count, one for KB and MB, two for GB, three for TB and above. Each
     * step up trades a unit for a digit, so the figure keeps roughly the same
     * precision however large it gets.
     */
    private static final int[] SIZE_PLACES = {0, 1, 1, 2, 3, 3, 3};

    /**
     * <p>A byte count in the largest unit that shows at least one of it, with the
     * unit written tight against the number and no space between them: 512B,
     * 50KB, 47.9MB, 1.23GB, 1.234TB.
     * <p>Not {@link DataHelper#formatSize2(long)}: that writes the binary units
     * without the B, and its precision ladder drops the decimals at the KB step,
     * so a 30 KB attempt and a 47.9 MB one land on one line as 30 and 47.9 with
     * only one of them carrying a unit anyone can compare.
     *
     * @param bytes the count; negative means unknown
     * @return the figure with its unit, never null
     * @since 0.9.72+
     */
    static String formatSize(long bytes) {
        if (bytes < 0) {
            return PROGRESS_UNKNOWN;
        }
        if (bytes < 1024) {
            return bytes + SIZE_UNITS[0];
        }
        double val = bytes / 1024d;
        int scale = 1;
        while (scale < SIZE_UNITS.length - 1 && val >= 1024d) {
            val /= 1024d;
            scale++;
        }
        String num = formatSizeNumber(val, SIZE_PLACES[scale]);
        // Rounding at the unit's own precision can reach 1,024 of that unit:
        // 1,048,575 bytes is 1,023.999 KB, and 1024.0KB is not a figure anyone
        // reads, so it is carried up one step instead.
        if (scale < SIZE_UNITS.length - 1 && Double.parseDouble(num) >= 1024d) {
            scale++;
            num = formatSizeNumber(val / 1024d, SIZE_PLACES[scale]);
        }
        return num + SIZE_UNITS[scale];
    }

    /**
     * <p>The number part of {@link #formatSize(long)} at one unit's precision, in a
     * locale-independent form so the console and the tests see the same text.
     *
     * @param val the value already scaled to its unit
     * @param places decimal places for that unit
     * @return the number, never null
     */
    private static String formatSizeNumber(double val, int places) {
        return String.format(Locale.ROOT, "%." + places + 'f', Double.valueOf(val));
    }

    /**
     * <p>A byte figure right-aligned in a fixed 9-column field, the unit tight
     * against the number, so the unit's right edge and the line width both hold
     * across the KB to MB to GB ladder.
     *
     * @param bytes the figure, negative for unknown
     * @return the field, never null
     * @since 0.9.72+
     */
    static String formatProgressSize(long bytes) {
        return String.format(Locale.ROOT, "%9s", formatSize(bytes));
    }

    /**
     * <p>The total byte figure left-aligned in the same fixed 9-column field.
     * <p>The transferred figure is right-aligned because it changes on every line
     * and its unit edge must not slide. The total changes never during a transfer,
     * and right-aligning it bought nothing and cost the slash its adjacency -
     * {@code 27.4MB /   185.0MB} puts a gap where the separator should be, and the
     * gap grows to three spaces at a KB figure. Left alignment keeps the field the
     * same width, so the rate and eta columns cannot shift.
     *
     * @param bytes the figure, negative for unknown
     * @return the field, never null
     * @since 0.9.72+
     */
    static String formatProgressSizeTotal(long bytes) {
        return String.format(Locale.ROOT, "%-9s", formatSize(bytes));
    }

    /**
     * <p>A transfer rate right-aligned in a fixed 11-column field, the unit tight
     * against the number, so a KB/s to MB/s switch cannot shift the eta.
     *
     * @param bps bytes per second, negative for unknown
     * @return the field, never null
     * @since 0.9.72+
     */
    static String formatProgressRate(double bps) {
        if (bps < 0) {
            return String.format(Locale.ROOT, "%11s", PROGRESS_UNKNOWN + "/s");
        }
        return String.format(Locale.ROOT, "%11s", formatSize((long) bps) + "/s");
    }

    /**
     * <p>Time remaining in a fixed 8-column {@code H:MM:SS} field - not
     * {@code DataHelper.formatDuration}, which renders {@code 500ms}, {@code 2h}
     * and {@code 1d 2h} at different widths and would move the line.
     *
     * @param etaMs time remaining, negative for unknown; capped at 99 hours
     * @return the field, never null
     * @since 0.9.72+
     */
    static String formatProgressEta(long etaMs) {
        if (etaMs < 0) {
            return "--:--:--";
        }
        long hours = etaMs / 3_600_000L;
        if (hours > 99) {
            return "99:59:59";
        }
        long minutes = (etaMs / 60_000L) % 60;
        long seconds = (etaMs / 1000L) % 60;
        // The hours field is zero-padded too: an unpadded %d renders 0:02:11 and
        // 10:02:11 at different widths, which slides the end of the line.
        return String.format("%02d:%02d:%02d", Long.valueOf(hours), Long.valueOf(minutes), Long.valueOf(seconds));
    }

    /**
     * <p>Reports fetch progress to the command line, one mark per markSize bytes
     * and a summary line every lineSize marks.
     */
    protected class CLIStatusListener implements StatusListener {
        /** <p>Size of the mark buffer, in bytes. */
        private final int _markSize;
        /** <p>Size of the line buffer, in bytes. */
        private final int _lineSize;
        /** <p>When the read started. */
        private final long _startedOn;
        /** <p>Bytes written to the output so far. */
        private long _written;
        /** <p>Bytes written at the last progress check. */
        private long _previousWritten;
        /** <p>Bytes discarded from the output. */
        private long _discarded;
        /** <p>When the last complete line was read. */
        private long _lastComplete;
        /** <p>True until the first line is read. */
        private boolean _firstTime;
        /**
         * <p>Whether the row above the cursor still holds the progress bar. The bar
         * rewrites that row, so anything else printed has to claim it first or it
         * lands underneath and leaves a stale bar on screen.
         */
        private boolean _barOnScreen;
        /**
         * <p>Default constructor, 1024-byte marks and 40 marks per line.
         */
        public CLIStatusListener() {this(1024, 40);}
        /** <p>The rate shown on the line, measured over a trailing window of time. */
        private final RateWindow _rateWindow = new RateWindow();
        /**
         * <p>Whether to draw the progress bar with block glyphs, decided once from
         * the console's charset rather than per line.
         */
        private final boolean _unicodeBar;

        /**
         * <p>Constructor with custom mark and line size.
         * @param markSize bytes between progress marks
         * @param lineSize marks per summary line
         */
        public CLIStatusListener(int markSize, int lineSize) {
            _markSize = markSize;
            _lineSize = lineSize;
            _lastComplete = _context.clock().now();
            _startedOn = _lastComplete;
            _firstTime = true;
            _unicodeBar = unicodeBarWanted(System.getProperty("sun.stdout.encoding",
                                                              System.getProperty("file.encoding")));
        }

        /**
         * <p>Called on each chunk of received data.
         */
        @Override
        public void bytesTransferred(long alreadyTransferred, int currentWrite, long bytesTransferred, long bytesRemaining, String url) {
            if (_firstTime) {
                if (alreadyTransferred > 0) {
                    _previousWritten = alreadyTransferred;
                    System.out.println(" • File found (" + formatSize(alreadyTransferred) + ") - attempting to resume…\n");
                }
                // Start the first rate interval at the first byte, not at the
                // listener's construction: the connect, and on a retry the whole
                // failover walk before it, belongs to the attempt's cost, not to
                // the transfer rate the line reports.
                _lastComplete = firstProgressIntervalStart(_lastComplete, _context.clock().now());
                _firstTime = false;
            }
            if (_written == 0 && alreadyTransferred == 0 && _previousWritten > 0) {
                // The server ignored the Range header. This line goes under the bar,
                // so the bar is no longer last and the next mark draws afresh.
                System.out.println(" • Server does not support resume - discarding " + formatSize(_previousWritten) + '\n');
                _barOnScreen = false;
                _discarded += _previousWritten;
                _previousWritten = 0;
            }
            for (int i = 0; i < currentWrite; i++) {
                _written++;
                if ((_markSize > 0) && (_written % _markSize == 0) &&
                    (_lineSize > 0) && (_written % ((long)_markSize*(long)_lineSize) == 0L)) {
                    formatProgressLine(bytesRemaining, alreadyTransferred, currentWrite);
                }
            }
        }

        /**
         * <p>Prints one progress line - bar, percent, size, rate and eta - throttled
         * to one line per mark x line size bytes, overwriting the previous line
         * with terminal control sequences.
         * <p>Every field sits in a column of its own and the line is always
         * {@link #PROGRESS_LINE_WIDTH} wide, so the readout does not reflow as the
         * digits change. It used to widen at the KB/MB boundary, the rate changed
         * width at 5.0 and on every new digit, and the percent at 100.0 - three
         * independent jumps per transfer.
         *
         * @param bytesRemaining total bytes remaining, or -1 if unknown
         * @param alreadyTransferred bytes already transferred
         * @param currentWrite current write count
         */
        private void formatProgressLine(long bytesRemaining, long alreadyTransferred, int currentWrite) {
            long now = _context.clock().now();
            long timeToSend = now - _lastComplete;
            if (timeToSend > 0) {
                // Include what a resume started with: a resumed fetch has to
                // show where the file is, not where this attempt began, or the
                // figure restarts at 0 on a 350 MB file already a twelfth down.
                long received = progressReceivedBytes(_written, _previousWritten);
                long total = bytesRemaining > 0 ? alreadyTransferred + currentWrite + bytesRemaining : -1;
                _rateWindow.add(now, received);
                double rate = _rateWindow.bytesPerSecond(PROGRESS_RATE_WINDOW_MS);
                if (rate < 0) {
                    // Nothing to measure a window across yet - the first line of the
                    // attempt, where one line's bytes over one interval is all there is.
                    rate = rateBytesPerSecond((double) _markSize * (double) _lineSize, timeToSend);
                }
                String line = formatProgressColumns(received, total, rate,
                                                    estimateEtaMs(bytesRemaining, rate),
                                                    _unicodeBar);
                System.out.println(overwriteBarSequence(_barOnScreen, SystemVersion.isWindows(), 1) +
                                   " " + line);
                _barOnScreen = true;
            }
            _lastComplete = now;
        }

        /**
         * <p>Called when the transfer finishes successfully.
         */
        @Override
        public void transferComplete(long alreadyTransferred, long bytesTransferred, long bytesRemaining, String url, String outputFile, boolean notModified) {
            long transferred;
            if (_firstTime)
                transferred = 0;
            else
                transferred = alreadyTransferred - _previousWritten;
            System.out.println();
            if (notModified) {
                System.out.println(" • Source not modified since last download");
            } else {
                String done;
                if (bytesRemaining > 0) {
                    done = " complete (" + formatSize(transferred) + " transferred, " +
                           formatSize(bytesRemaining - bytesTransferred) + " remaining" +
                           (_discarded > 0 ? (" and " + formatSize(_discarded) + " discarded") : ")");
                } else {
                    done = " complete (" + formatSize(transferred) + " transferred" +
                           (_discarded > 0 ? (", " + formatSize(_discarded) + " discarded") : ")");
                }
                // Two rows up: the blank line above took the row under the bar, so
                // the bar's own row is the second one.
                System.out.println(overwriteBarSequence(_barOnScreen, SystemVersion.isWindows(), 2) +
                                   " ✔ Transfer of " + url + done);
                _barOnScreen = false;
                long timeToSend = _context.clock().now() - _startedOn;
                StringBuilder buf = new StringBuilder(128);
                buf.append(" • Transfer time: ").append(DataHelper.formatDuration(timeToSend));
                if (transferred > 0 && outputFile != null) {
                    buf.append(" @ ");
                    if (timeToSend <= 0)
                        timeToSend = 1;
                    long kbps = (long) (1000.0d * transferred / timeToSend);
                    buf.append(DataHelper.formatSize2Decimal(kbps, false));
                    buf.append("B/s");
                    System.out.println(buf.toString());
                    long sz = (new File(outputFile)).length();
                    if (sz <= 0)
                        sz = alreadyTransferred;
                    System.out.println(" ✔ Saved to: " + outputFile + " (" + formatSize(sz) + ')');
                }
            }
            if (_lastModified != null)
                System.out.println(" • Last Modified: " + _lastModified);
            if (_etag != null)
                System.out.println(" • ETag: " + _etag);
        }

        /**
         * <p>Called when a single attempt fails.
         */
        @Override
        public void attemptFailed(String url, long bytesTransferred, long bytesRemaining, int currentAttempt, int numRetries, Exception cause) {
            // One line per attempt, printed over the bar's row: left alone, the bar
            // keeps a dead attempt's numbers on screen and the next attempt's bar
            // is drawn under it. Both byte fields are still the attempt's own:
            // the running total is folded into _previousWritten below. The reason
            // goes through the same mapping the log row uses, so the console and
            // the log name one failure the same way.
            System.out.println(overwriteBarSequence(_barOnScreen, SystemVersion.isWindows(), 1) +
                               " ✖ Attempt " + (currentAttempt + 1) + " to retrieve " + url +
                               " failed " +
                               attemptFailureRow(_written, _previousWritten + _written,
                                                 failureReason(cause, inactivityBudget())));
            _barOnScreen = false;
            _previousWritten += _written;
            _written = 0;
        }

        /**
         * <p>Called when all attempts have been exhausted.
         * <p>Counts attempts, not retries: {@code currentAttempt} is already the
         * number of attempts made, so the old "retries" figure was one too high
         * and named the wrong thing.
         */
        @Override
        public void transferFailed(String url, long bytesTransferred, long bytesRemaining, int currentAttempt) {
            // The file's length, not this run's byte count: a run that resumed a
            // partial file and then gave up has left the whole file behind, and
            // re-running picks it up from there. Printed over the bar's row, which
            // would otherwise keep the last attempt's numbers on screen.
            System.out.println(overwriteBarSequence(_barOnScreen, SystemVersion.isWindows(), 1) +
                               " ✖ Transfer of " + url + " failed after " + currentAttempt +
                               (currentAttempt == 1 ? " attempt" : " attempts") + " * " +
                               transferFailureRow(_previousWritten + _written, bytesRemaining));
            _barOnScreen = false;
            long timeToSend = _context.clock().now() - _startedOn;
            StringBuilder buf = new StringBuilder(128); // NOPMD - AvoidUnnecessaryStringBuilderCreation
            buf.append(" • Transfer time: ").append(DataHelper.formatDuration(timeToSend));
            if (timeToSend <= 0)
                timeToSend = 1;
            long kbps = (long) (1000.0d * bytesTransferred / timeToSend);
            buf.append(" @ ");
            buf.append(DataHelper.formatSize2Decimal(kbps, false));
            buf.append("B/s");
            System.out.println(buf.toString());
        }

        /**
         * <p>Called when a new attempt begins.
         */
        @Override
        public void attempting(String url) {
            // TODO
        }
        /**
         * <p>Called when a response header has been parsed.
         */
        @Override
        public void headerReceived(String url, int currentAttempt, String key, String val) {
            // TODO
        }
    }

    /**
     * <p>Add a status listener.
     * @param lsnr the listener to add
     */
    public void addStatusListener(StatusListener lsnr) {
        synchronized (_listeners) { _listeners.add(lsnr); }
    }

    /**
     * <p>Stop the fetch in progress.
     */
    public void stopFetching() { _keepFetching = false; }

    /**
     * <p>Blocking fetch, returning true if the URL was retrieved, false if all retries failed.
     * <p>
     * Uses the timeouts configured when this instance was created: the header
     * timeout defaults to {@link #DEFAULT_CONNECT_TIMEOUT} (90 seconds), the total
     * timeout to none, and the inactivity timeout to
     * {@link #DEFAULT_INACTIVITY_TIMEOUT} (5 minutes).
     *
     * @return whether the URL was retrieved; false if every attempt failed
     */
    public boolean fetch() { return fetch(_fetchHeaderTimeout); }

    /**
     * <p>Blocking fetch, timing out individual attempts if the HTTP response headers
     * don't come back in the time given.  If the timeout is zero or less, this will
     * wait indefinitely.
     * <p>
     * Total timeout default none, inactivity timeout default
     * {@link #DEFAULT_INACTIVITY_TIMEOUT} (5 minutes).
     *
     * @param fetchHeaderTimeout timeout in ms
     * @return whether the URL was retrieved; false if every attempt failed
     */
    public boolean fetch(long fetchHeaderTimeout) {
        return fetch(fetchHeaderTimeout, -1, -1);
    }

    /**
     * <p>Blocking fetch.
     * <p>
     * The three timeouts are independent: the header timeout covers the wait for
     * the response status line and headers of each attempt, the total timeout
     * covers the whole operation including retries and backoff, and the
     * inactivity timeout covers the wait between bytes once the body has started.
     *
     * @param fetchHeaderTimeout &lt;= 0 for none (proxy will timeout if none, none isn't recommended if no proxy)
     *                           forced to totalTimeout if totalTimeout is set and this is &lt;= 0
     * @param totalTimeout operation-wide deadline for the whole fetch, including retries and
     *                     backoff between attempts; &lt;= 0 for default none
     * @param inactivityTimeout &lt;= 0 for default {@link #DEFAULT_INACTIVITY_TIMEOUT} (5 minutes)
     * @return whether the URL was retrieved; false if every attempt failed
     */
    @SuppressWarnings("PMD.AvoidInstanceofChecksInCatchClause")
    public boolean fetch(long fetchHeaderTimeout, long totalTimeout, long inactivityTimeout) {
        // we need a SocketTimeout if we have a totalTimeout
        if (totalTimeout > 0 && fetchHeaderTimeout <= 0)
            fetchHeaderTimeout = totalTimeout;
        _fetchHeaderTimeout = (int) Math.min(fetchHeaderTimeout, Integer.MAX_VALUE);
        _fetchTotalTimeout = (int) Math.min(totalTimeout, Integer.MAX_VALUE);
        _fetchInactivityTimeout = (int) Math.min(inactivityTimeout, Integer.MAX_VALUE);
        _keepFetching = true;
        // Reused instances must start clean: a stale failure flag would report
        // failure after a good download, an old attempt count would exhaust the
        // retry budget immediately, and a stale watchdog from the previous fetch
        // must not abort this one.
        _transferFailed = false;
        _currentAttempt = 0;
        _unproductiveAttempts = 0;
        _bytesTransferred = 0;
        _notModified = false;
        // The status of the last attempt is what names a failure that ended on a
        // status line rather than an exception, so a reused instance must not
        // report the previous fetch's answer as this one's.
        _responseCode = -1;
        _responseText = null;
        _totalBytesKnown = -1;
        _redirects.set(0);
        final int fetchGeneration = ++_fetchGeneration;
        final long fetchStartMs = System.currentTimeMillis();
        _fetchDeadlineMs = _fetchTotalTimeout > 0 ? fetchStartMs + _fetchTotalTimeout : 0;

        if (_log.shouldDebug())
            _log.debug("[Eepget] Fetching (" + (_shouldProxy ? "proxied" : "direct") + ") from " +
                       hostLabel(_actualURL) + "\n* URL: " + pathLabel(_actualURL));
        boolean usedStallImmediateRetry = false;
        // Why the last attempt failed, in words. An attempt that ends on the
        // server's status line throws nothing, so there is no exception to name:
        // 552 of 2,754 fetch-failure rows on a live router reported "Unknown
        // reason" for a fetch that had asked once and been told "not found".
        String lastReason = null;
        // The status line of the last attempt, when that attempt ended on one, so
        // the number stays greppable beside the words the reason names.
        int lastStatusCode = -1;
        while (_keepFetching) {
            final long now = System.currentTimeMillis();
            if (_fetchDeadlineMs > 0 && now >= _fetchDeadlineMs)
                break;
            // Reset at loop top so a previous attempt's abort is never
            // misread while classifying this attempt's failure.
            _aborted = false;
            long attemptStartBodyBytes = _bytesTransferred;
            boolean stalledProgressing = false;
            SocketTimeout timeout = null;
            if (_fetchHeaderTimeout > 0) {
                // We create the SocketTimeout with an inactivity time of the header timeout.
                // After fetchHeaders(), we must call either resetTimer() or cancel()
                timeout = new SocketTimeout(_fetchHeaderTimeout);
                final Thread thread = Thread.currentThread();
                final int attempt = _currentAttempt;
                timeout.setTimeoutCommand(new Runnable() {
                    /**
                     * <p>Timeout reached, abort the transfer and interrupt the fetching thread.
                     */
                    @Override
                    public void run() {
                        // A timer from a previous attempt or a previous fetch()
                        // must never abort the current one; cancel() races its
                        // own command with this.
                        if (attempt != _currentAttempt || fetchGeneration != _fetchGeneration)
                            return;
                        if (_log.shouldDebug())
                            _log.debug("[Eepget] Timeout reached from " + hostLabel(_url) +
                                       " -> Aborting the fetch" +
                                       "\n* Idle limit: " + DataHelper.formatDuration(inactivityBudget()) +
                                       (_fetchTotalTimeout > 0 ? " * Total limit: " +
                                        DataHelper.formatDuration(_fetchTotalTimeout) : "") +
                                       " * URL: " + pathLabel(_url));
                        _aborted = true;
                        thread.interrupt();
                    }
                });
                if (_fetchTotalTimeout > 0)
                    timeout.setTotalTimeoutPeriod(Math.max(1, _fetchDeadlineMs - System.currentTimeMillis()));
            }
            try {
                for (int i = 0; i < _listeners.size(); i++)
                    _listeners.get(i).attempting(_url);
                long chunkStartBytes = _alreadyTransferred;
                sendRequest(timeout);
                if (timeout != null)
                    timeout.resetTimer();
                doFetch(timeout);
                if (chunkContinues(_chunkBytes, _transferFailed, _totalBytesKnown,
                                   _alreadyTransferred, _alreadyTransferred > chunkStartBytes)) {
                    // One piece landed; ask for the next from the new file offset.
                    // A chunk boundary is not a failed attempt, so it costs no
                    // retry and no backoff wait.
                    if (_log.shouldDebug()) {
                        _log.debug("[Eepget] Chunk complete from " + hostLabel(_url) +
                                   " -> Asking for the next" +
                                   "\n* URL: " + pathLabel(_url) +
                                   "\n* On disk: " + formatSize(_alreadyTransferred) +
                                   " * Total: " + formatSize(_totalBytesKnown));
                    }
                    continue;
                }
                if (!_transferFailed)
                    return true;
                // The attempt ended on the server's status line, not on an
                // exception, so it never reached the catch below that counts one
                // and names the failure. It is still an attempt, and the status is
                // the reason: without this the final row reads "Attempts: 0" and
                // "Unknown reason" for a fetch that asked once and was told 404.
                _currentAttempt++;
                lastReason = statusFailureReason(_responseCode, _responseText);
                lastStatusCode = _responseCode;
                break;
            } catch (IOException ioe) {
                // At catch time (pre-finally) only the watchdog can have
                // closed _proxy with progress > 0, so a closed socket here is
                // a watchdog abort even if its command has not yet set the flag.
                boolean watchdogAborted = _aborted || (_proxy != null && _proxy.isClosed());
                // A cancelled fetch (stopFetching()) is not a stall; the
                // break-check below exits without retrying either way.
                // The baseline is this attempt's body progress; header and
                // connect phases advance no body bytes, so a file length
                // loaded by sendRequest() is never mistaken for progress.
                lastReason = failureReason(ioe, inactivityBudget());
                // This attempt ended on an exception, not a status line, so the
                // status of an earlier attempt is no longer the last word.
                lastStatusCode = -1;
                stalledProgressing = _keepFetching
                        && !isTotalBudgetExhausted(_fetchTotalTimeout,
                                fetchStartMs, System.currentTimeMillis())
                        && isStalledButProgressing(ioe, watchdogAborted,
                                attemptStartBodyBytes, _bytesTransferred);
                for (int i = 0; i < _listeners.size(); i++)
                    _listeners.get(i).attemptFailed(_url, _bytesTransferred, _bytesRemaining, _currentAttempt, _numRetries, ioe);
                // INFO, not WARN: this is one attempt of several, and the retry
                // loop follows it up. The final "All retrieval attempts failed"
                // stays a WARN, so nothing is lost at WARN level. The attempt
                // number is 1-based over the attempt ceiling: the loop gives up
                // after numRetries + 1 attempts that moved no bytes, so printing
                // the retry count alone showed "Attempt 0/10" for the first
                // attempt and let a final "Attempt 10/10" read as one to go.
                if (_log.shouldInfo())
                    _log.info(Log.packRow("[Eepget] Attempt " + (_currentAttempt + 1) + '/' +
                                          (_numRetries + 1) + " from " + hostLabel(_url) +
                                          " failed -> " + lastReason,
                                          "URL: " + pathLabel(_url)));
                if (ioe instanceof MalformedURLException ||
                    ioe instanceof UnknownHostException ||
                    ioe instanceof ConnectException) // proxy or nonproxied host Connection Refused
                    _keepFetching = false;
            } finally {
                if (timeout != null)
                    timeout.cancel();
                if (_out != null) {
                    try {
                        _out.close();
                    } catch (IOException cioe) { /* ignored */ }
                    _out = null;
                }
                if (_proxy != null) {
                    try {
                        _proxy.close();
                        _proxy = null;
                    } catch (IOException ioe) { /* ignored */ }
                }
                // A leftover abort interrupt from this attempt's watchdog is
                // consumed here: the outcome above already classified it, and
                // no exit path (success, retry, or break) may return the flag
                // set and pollute the caller's next sleep or join. A fresh
                // interrupt arriving while waiting in the backoff sleep below
                // is an external stop request, so the sleep restores it and
                // ends the fetch.
                Thread.interrupted();
            }

            _currentAttempt++;
            // An attempt that wrote body bytes resumed successfully, so it is not
            // a step toward giving up; see retryBudgetExhausted().
            _unproductiveAttempts = unproductiveAttempts(_unproductiveAttempts,
                                                         _bytesTransferred > attemptStartBodyBytes);
            if (retryBudgetExhausted(_unproductiveAttempts, _currentAttempt, _numRetries,
                                     _alreadyTransferred) ||
                !_keepFetching)
                break;
            _redirects.set(0);
            long delay = _retryDelayMs;
            boolean usingDefaultDelay = delay < 0;
            if (usingDefaultDelay)
                // Keyed on the unproductive count, not the attempt count: an
                // attempt that resumed the file proves the path works, so the
                // next retry goes back to the short wait instead of inheriting a
                // long one.
                delay = retryDelayMs(_unproductiveAttempts, DEFAULT_RETRY_DELAY,
                                     DEFAULT_RETRY_BACKOFF_CAP, DEFAULT_RETRY_JITTER, _context.random());
            if (stalledProgressing && usingDefaultDelay && !usedStallImmediateRetry) {
                // A timeout that still advanced the transfer is a working path
                // briefly interrupted (tunnel rebuild, etc.): retry at once so
                // the Range-resume picks up where it left off. One immediate
                // retry per fetch() keeps this from becoming a tight loop; the
                // attempt still counts toward _numRetries.
                usedStallImmediateRetry = true;
                delay = 0;
                if (_log.shouldDebug())
                    _log.debug("[Eepget] Stalled after " + formatSize(_alreadyTransferred) +
                               " from " + hostLabel(_url) + " -> Retrying (attempt " +
                               _currentAttempt + '/' + _numRetries + ')' +
                               "\n* URL: " + pathLabel(_url));
            }
            // A 504 is the proxy giving up on the destination, not the transfer
            // stalling, so waiting less than the cooldown the proxy is sitting in
            // buys the same refusal again. Applied before the deadline check, so a
            // wait that cannot fit is not taken at all.
            delay = gatewayTimeoutDelayMs(delay, _responseCode,
                                          _bytesTransferred - attemptStartBodyBytes);
            if (_fetchDeadlineMs > 0 && System.currentTimeMillis() + delay >= _fetchDeadlineMs)
                break;
            try {
                Thread.sleep(delay);
            } catch (InterruptedException ie) {
                Thread.currentThread().interrupt();
                break;
            }
        }

        for (int i = 0; i < _listeners.size(); i++)
            _listeners.get(i).transferFailed(_url, _bytesTransferred, _bytesRemaining, _currentAttempt);
        if (_log.shouldWarn())
            _log.warn(failureRow(lastReason, _url, _currentAttempt,
                                   _unproductiveAttempts, lastStatusCode));
        return false;
    }

    /**
     * <p>The row for a fetch that ended without success - the host it failed against and
     * the reason for it, then the path, the attempt counts and the last HTTP status.
     * <p>The host is the fact an operator acts on - which site is unreachable - and the
     * reason is the other half of that, so both ride the head line: {@code Fetch failed
     * for sigmatracker.i2p -> No LeaseSet}. The host used to be a {@code Host:} segment
     * behind the reason, spending a label to point at the subject of its own row and
     * pushing the path and the counts down the page; the other rows in this class already
     * name the host on the head ({@code Attempt 3/11 from <host> failed}). A base32 host
     * and a long reason do not fit one line, and there the host goes back to being the
     * first segment rather than pushing the finding off the page.
     * <p>The path is what says what was being fetched, and a tracker announce's query is
     * 800 characters of destination - long enough to push the reason off the log page - so
     * it is shortened to what its line has left once the breakdown has taken its columns.
     * The attempt counts are a breakdown of the failure, so they ride the URL's line as
     * one segment that moves as a unit, and "without data" names the count that ended the
     * loop - the attempt total alone does not show it. The row is the finding and one
     * line of numbers.
     *
     * @param reason why the last attempt failed, from {@link #failureReason} or
     *               {@link #statusFailureReason}, null when no attempt completed
     * @param url the URL that was fetched, not null
     * @param attempts how many attempts the fetch made
     * @param unproductive attempts that transferred no data, the count that ended the loop
     * @param statusCode the last HTTP status received, 0 when none was
     * @return the packed row, every line inside {@link Log#LINE_LIMIT}
     * @since 0.9.72+
     */
    static String failureRow(String reason, String url, int attempts,
                             int unproductive, int statusCode) {
        String failed = "[Eepget] Fetch failed";
        String host = hostLabel(url);
        String words = reason != null ? reason : "No attempt completed";
        // The host leads the finding when the head can hold it. A 60-character base32 host
        // in front of a 60-character reason cannot, and there the head keeps the finding
        // whole and the host becomes the first segment instead.
        boolean leads = (failed + " for " + host + " -> " + words).length() <= Log.LINE_LIMIT;
        String counts = "Attempts: " + attempts + " * Without data: " + unproductive;
        String status = statusCode > 0 ? "Status: " + statusCode : "";
        // The URL is the one segment wide enough to give: it is cut to what its line has
        // left once the host, the counts and the status have taken their columns, so the
        // breakdown rides the URL's line instead of starting a third. The whole-line
        // budget pathLabel() uses fits a row that carries the URL alone.
        int urlMax = URL_LABEL_MAX - " * ".length() - counts.length() -
                     (status.isEmpty() ? 0 : " * ".length() + status.length()) -
                     (leads ? 0 : " * ".length() + "Host: ".length() + host.length());
        String s = stripScheme(redactedUrl(url));
        int slash = s.indexOf('/');
        String path = slash < 0 ? "/" : s.substring(slash);
        return Log.packRow(failed + (leads ? " for " + host : "") + " -> " + words,
                           leads ? "" : "Host: " + host,
                           URL_SEGMENT + shortenQuery(path, Math.max(urlMax, 12)),
                           counts, status);
    }

    /**
     * <p>The inactivity timeout in force for a fetch, the default when none was
     * configured. Matches what doFetch() installs as the socket soTimeout.
     *
     * @return the inactivity budget in milliseconds
     */
    private long inactivityBudget() {
        return _fetchInactivityTimeout > 0 ? _fetchInactivityTimeout : DEFAULT_INACTIVITY_TIMEOUT;
    }

    /**
     * <p>The failure reason for a transfer-failed log line. Socket exceptions
     * frequently carry no message at all, and "-&gt; null" tells the reader
     * nothing. A bare read timeout is named together with the inactivity
     * budget that expired, so the line says how long the peer stayed quiet;
     * any other message-less exception falls back to its class name - or its
     * full name, which an anonymous or local class leaves blank as a simple
     * name.
     *
     * @param t the failure, non-null
     * @param inactivityMs the inactivity timeout in force on the failed read
     * @return a non-empty reason for the log line
     * @since 0.9.72+
     */
    static String failureReason(Throwable t, long inactivityMs) {
        String msg = t.getMessage();
        if (msg != null && !msg.isEmpty()) {return cut(briefReason(msg));}
        // Message-less is the normal shape of the JDK's socket exceptions, so
        // the type carries the meaning - named in words, because a class name
        // in a log line is a fact the reader has to look up.
        if (t instanceof SocketTimeoutException) {return "Timed out with no data for " + seconds(inactivityMs);}
        if (t instanceof InterruptedIOException) {return "Interrupted";}
        if (t instanceof UnknownHostException) {return "Host not found";}
        if (t instanceof ConnectException) {return "Connect failed";}
        if (t instanceof SocketException) {return "Socket error";}
        String name = t.getClass().getSimpleName();
        return cut(!name.isEmpty() ? name : t.getClass().getName());
    }

    /**
     * <p>The words for an attempt that ended on the server's status line instead of
     * throwing. A 404 or a 503 is a complete answer, so no exception is involved and
     * the fetch loop has nothing to name: 552 of 2,754 fetch-failure rows on a live
     * router read "Unknown reason" for a fetch that had asked once and been told
     * "not found".
     * <p>The server's own reason phrase is used when it sent one - it is the
     * standard wording for the code and it carries detail no fixed table has. The
     * table below is for the status lines sent without one, and for the two cases
     * whose words are not the phrase at all: a success code sent to a Range request
     * we cannot splice, and a redirect we cannot follow.
     *
     * @param code the response code, or a non-positive figure when no status line
     *             was read at all
     * @param text the reason phrase from the status line, or null when there was none
     * @return the words for the failure, never null and never empty
     * @since 0.9.72+
     */
    static String statusFailureReason(int code, String text) {
        if (code <= 0)
            return "No response from the server";
        // Asked for the rest of a partial file, got a success code for the whole of
        // it, and the stream cannot be rewound to drop the head we already have.
        if (code < 300)
            return "Server sent the whole file, not the rest of it";
        if (text != null && !text.isEmpty())
            return cut(briefReason(text));
        // 3xx with no phrase: the redirect cases are handled in readHeaders(), so
        // one reaching here had a location we could not use.
        if (code < 400)
            return "Server redirected to an address we cannot follow";
        switch (code) {
            case 400: return "Bad request";
            case 401: return "Server wants credentials";
            case 403: return "Server refused the request";
            case 404: return "Not found";
            case 405: return "Method not allowed";
            case 406: return "Server refused our request headers";
            case 408: return "Server gave up waiting for the request";
            case 410: return "No longer available";
            case 411: return "Server wants a content length";
            case 413: return "Request too large";
            case 414: return "URL too long";
            case 416: return "Server could not resume from that offset";
            case 418:
            case 420: return "Server asked us to back off";
            case 421: return "Server is not the one for this name";
            case 423: return "Resource is locked";
            case 424: return "A dependency of the request failed";
            case 426: return "Server wants a different protocol";
            case 428: return "Server wants a precondition";
            case 429: return "Server is rate limiting us";
            case 431: return "Request headers too large";
            case 451: return "Blocked by a legal demand";
            case 500: return "Server error";
            case 501: return "Not implemented";
            case 502: return "Bad gateway";
            case 503: return "Server unavailable";
            case 504: return "Gateway timeout";
            case 505: return "HTTP version not supported";
            case 506: return "Variant negotiation loop";
            case 507: return "Insufficient storage";
            case 508: return "Loop detected by the server";
            case 510: return "Extension not implemented";
            case 511: return "Network access requires authentication";
            default: return "Server returned an error";
        }
    }

    /**
     * <p>The reason for a fetch that ended without success, reduced to what the row does
     * not already say.
     * <p>A streaming failure arrives as the message the streaming layer hands the
     * application, which is written to stand on its own: {@code "Connection failed: No
     * LeaseSet for destination"}. Here it follows an arrow that has already said the fetch
     * failed, and the host it failed against is named in front of that arrow, so 19
     * columns of the message restate the finding and 15 more point back at the host -
     * 59 of the 186 fetch-failure rows in one 78-minute window carried that prefix.
     * <p>A {@code ": SYN "} clause is cut for the same reason the prefix is: it names a
     * retransmit detail of the same failed connect, and the row that follows it carries
     * the retransmit counts. Only the row is shortened - the full message stays on the
     * exception, which the tunnel and SAM clients do branch on.
     * retransmit detail of the same failed connect, and the row that follows it carries
     * the retransmit counts.
     *
     * @param msg the exception message or the server's reason phrase, not null
     * @return the words for the row, empty only when the input was empty
     * @since 0.9.72+
     */
    static String briefReason(String msg) {
        int i = msg.indexOf(": SYN ");
        String rv = i > 0 ? msg.substring(0, i) : msg;
        if (rv.startsWith(FAILURE_PREFIX)) {rv = rv.substring(FAILURE_PREFIX.length());}
        if (rv.endsWith(DESTINATION_TAIL)) {rv = rv.substring(0, rv.length() - DESTINATION_TAIL.length());}
        // A message that was nothing but the dropped parts keeps them: an empty reason
        // would leave the row with an arrow pointing at nothing.
        return rv.isEmpty() ? msg : rv;
    }

    /** <p>The opening clause a streaming error constant carries, which the row's arrow says.</p> */
    private static final String FAILURE_PREFIX = "Connection failed: ";

    /** <p>The tail of a no-LeaseSet reason, naming the host the head of the row names.</p> */
    private static final String DESTINATION_TAIL = " for destination";

    /**
     * <p>Cut a reason to {@link #MAX_REASON_LEN}. A runaway redirect chain puts its
     * whole URL chain in the exception message, and one log line should not be
     * 300 characters of it.
     *
     * @param s the text to cut
     * @return the text, with a marker appended when it was longer than the limit
     */
    private static String cut(String s) {
        return s.length() <= MAX_REASON_LEN ? s : s.substring(0, MAX_REASON_LEN) + "...";
    }

    /**
     * <p>Render a millisecond duration in seconds for log output, keeping
     * milliseconds only for sub-second or non-whole-second values.
     *
     * @param ms the duration in milliseconds
     * @return the duration as "30s", or "1500ms" when it is not a whole number of seconds
     * @since 0.9.72+
     */
    static String seconds(long ms) {
        return ms >= 1000 && ms % 1000 == 0 ? (ms / 1000) + "s" : ms + "ms";
    }

    /** <p>Query parameter whose value is kept out of the logs. */
    private static final String INFO_HASH = "info_hash";

    /** <p>Query parameter a tracker announce uses to carry the announcing destination. */
    private static final String OUR_ADDRESS = "ip";

    /** <p>The suffix an i2p destination carries in a query value, and the only reason to
     * treat an {@code ip=} value as ours rather than somebody else's address. */
    private static final String I2P_SUFFIX = ".i2p";

    /** <p>What a redacted value is replaced with, in place. */
    private static final String HASH_STANDIN = "hidden";

    /**
     * <p>The request URL for log output. A value that identifies us or what we are
     * fetching is replaced where it stands, so the 40-odd characters of a %-escaped
     * hash never reach the logs while the host, the path and every other parameter
     * stay readable - they are what says what was being fetched. Cutting the URL at
     * the value instead left a row ending in a bare "?" and an ellipsis, and took the
     * readable parameters with it. URLs with nothing to redact pass through unchanged.
     * <p>Two values qualify. An {@code info_hash} names the torrent. An {@code ip}
     * holding an i2p destination is how an announce tells the tracker to reach us, so
     * it is our own destination - the same value on every fetch one of our clients
     * makes, and a permanent identifier of it: a live router wrote three of them, 55
     * rows in 30 minutes. An {@code ip} holding a dotted quad is somebody else's
     * address and stays readable.
     *
     * @param url the request URL, not null
     * @return the URL with every redacted value replaced
     * @since 0.9.71+
     */
    static String redactedUrl(String url) {
        int len = url.length();
        int q = url.indexOf('?');
        if (q < 0) { return url; }
        StringBuilder buf = new StringBuilder(len);
        buf.append(url, 0, q + 1);
        int i = q + 1;
        while (i < len) {
            int amp = url.indexOf('&', i);
            if (amp < 0) { amp = len; }
            int eq = url.indexOf('=', i);
            if (eq > i && eq < amp && isSecret(url.substring(i, eq), url.substring(eq + 1, amp))) {
                buf.append(url, i, eq + 1).append(HASH_STANDIN);
            } else {
                buf.append(url, i, amp);
            }
            if (amp < len) { buf.append('&'); }
            i = amp + 1;
        }
        return buf.toString();
    }

    /**
     * <p>Whether a query parameter's value is kept out of the logs. A parameter is
     * matched by its whole name, so {@code skip=} is not {@code ip=}.
     *
     * @param name the parameter name, exactly as it appears in the URL
     * @param value the parameter's raw value, never null
     * @return true when the value must not reach the logs
     * @since 0.9.72+
     */
    static boolean isSecret(String name, String value) {
        if (INFO_HASH.equals(name)) {return true;}
        return OUR_ADDRESS.equals(name) && value.endsWith(I2P_SUFFIX);
    }

    /**
     * <p>The request URL as a log-line label: {@link #redactedUrl}, without the
     * scheme, with the middle of a base32 host's hash left out, and with its query
     * shortened to {@link #URL_WHOLE_LABEL_MAX}. EepGet is HTTP-only, so the scheme is on
     * every entry and identifies nothing.
     * <p>Unbracketed: brackets are the one form the console log viewer parses, and
     * it reads them as a destination or router hash. A bracketed URL is dead text
     * in the log page, and roughly a thousand of these labels appear in one ring
     * window.
     *
     * @param url the request URL, not null
     * @return the URL as {@code host/path} for a log line, never null
     * @since 0.9.72+
     */
    static String urlLabel(String url) {
        String s = shortenB32(stripScheme(redactedUrl(url)));
        int path = s.indexOf('/');
        if (path < 0) {return s;}
        // This is the one label that prints the host and the query on the same line, so
        // the query gets what is left of the page after the host, not the whole budget:
        // a 16-character host in front of a 96-character query measured 106 characters on
        // a live router's announce, and the row it belongs to runs to the page edge.
        return s.substring(0, path) +
               shortenQuery(s.substring(path),
                            Math.max(URL_LABEL_MIN_QUERY, URL_WHOLE_LABEL_MAX - path));
    }

    /**
     * <p>The host a fetch is talking to, as the subject of a log row: the URL with
     * its scheme, userinfo and path removed. A row that leads with the whole URL
     * says what was fetched before it says who failed, and a tracker announce's path
     * is 800 characters of destination, so the reason never reaches the log page at
     * all. The host is the fact an operator acts on - which site is unreachable - so
     * it leads the row and the path follows under its own key.
     * <p>A {@code user:password@} prefix is dropped, not shortened: the log is
     * readable by anyone with console access, and a password is not part of a host.
     *
     * @param url the request URL, not null
     * @return the host, with its port when the URL names one and the middle of a
     *         base32 host's hash shown as "...", never empty
     * @since 0.9.72+
     */
    static String hostLabel(String url) {
        String s = stripScheme(url);
        int path = s.indexOf('/');
        String host = path >= 0 ? s.substring(0, path) : s;
        int at = host.lastIndexOf('@');
        if (at >= 0) { host = host.substring(at + 1); }
        return shortenB32(host);
    }

    /**
     * <p>The path and query of a URL, as the {@code URL:} segment of a log row - the
     * part that says what was being fetched, once the host has led the row. An
     * info_hash value is replaced where it stands and the query is shortened the way
     * {@link #shortenQuery(String)} shortens it.
     *
     * @param url the request URL, not null
     * @return the path and as much of its query as one log line holds, {@code "/"}
     *         when the URL names no path
     * @since 0.9.72+
     */
    static String pathLabel(String url) {
        String s = stripScheme(redactedUrl(url));
        int path = s.indexOf('/');
        return path < 0 ? "/" : shortenQuery(s.substring(path));
    }

    /**
     * <p>A path and its query, shortened to fit one log line. A Snark tracker
     * announce puts the peer's whole base64 destination in the {@code ip} parameter -
     * 656 characters of it, in the row measured on 2026-12-27, whose 811-character
     * URL put the reason for the failure off the end of the log page. A value over
     * {@value #URL_VALUE_MAX} characters keeps its ends, so every parameter name and
     * every short value stays readable, and parameters that will not fit are dropped
     * whole, marked by a trailing {@code &...} - never cut in the middle of a value.
     *
     * @param path the path and query, starting at the {@code /}, not null
     * @return the path and as many parameters as the log page holds
     * @since 0.9.72+
     */
    static String shortenQuery(String path) {
        return shortenQuery(path, URL_LABEL_MAX);
    }

    /**
     * <p>A path and its query, shortened to a budget the caller sets, for a label that
     * shares its line with something else - the host in front of it in
     * {@link #urlLabel(String)}.
     *
     * @param path the path and query, starting at the {@code /}, not null
     * @param max how many characters the path and query may take, the first parameter
     *            kept whole even when it alone is over budget
     * @return the path and as many parameters as the budget holds
     * @since 0.9.72+
     */
    static String shortenQuery(String path, int max) {
        int q = path.indexOf('?');
        if (q < 0) { return path; }
        StringBuilder buf = new StringBuilder(Math.min(path.length(), max + 8));
        buf.append(path, 0, q + 1);
        int from = q + 1;
        boolean dropped = false;
        // The "&..." that marks the dropped parameters is part of the budget, not an
        // addition to it: a label that fills max and then takes the marker lands 4 over
        // the column the budget was meant to keep it inside.
        while (from < path.length()) {
            int amp = path.indexOf('&', from);
            if (amp < 0) { amp = path.length(); }
            String param = shortenValue(path.substring(from, amp));
            if (buf.length() > q + 1) {
                if (buf.length() + 1 + param.length() + DROPPED_MARKER.length() > max) {
                    dropped = true;
                    break;
                }
                buf.append('&');
            }
            buf.append(param);
            from = amp + 1;
        }
        // The marker only goes on while there is room for it - the first parameter is
        // kept whole even when it alone is over budget, and four more characters on top
        // of a label that is already over is not information.
        if (dropped && buf.length() + DROPPED_MARKER.length() <= max) {
            buf.append(DROPPED_MARKER);
        }
        return buf.toString();
    }

    /**
     * <p>One query parameter, with an over-long value cut to its ends. A destination
     * or a session token in a query is the only thing that runs this long, and the
     * ends are enough to tell one from another.
     *
     * @param param the parameter as {@code key=value}, not null
     * @return the parameter unchanged when it is short enough, otherwise its key, the
     *         first and last {@value #URL_VALUE_TAIL} characters of the value, and
     *         "..." between them
     * @since 0.9.72+
     */
    private static String shortenValue(String param) {
        int eq = param.indexOf('=');
        if (eq < 0 || param.length() <= URL_VALUE_MAX) { return param; }
        return param.substring(0, eq + 1 + URL_VALUE_TAIL) + "..." +
               param.substring(param.length() - URL_VALUE_TAIL);
    }

    /**
     * <p>A URL with its scheme removed. EepGet is HTTP-only, so every URL it is
     * handed carries {@code http://} or {@code https://}, and the scheme identifies
     * nothing that the label does not already say.
     *
     * @param url the request URL, not null
     * @return the URL from the host on, or the URL itself when it carries no scheme
     * @since 0.9.72+
     */
    private static String stripScheme(String url) {
        int scheme = url.indexOf("://");
        return scheme >= 0 ? url.substring(scheme + 3) : url;
    }

    /** <p>A query parameter over this many characters is shortened in a URL label. */
    private static final int URL_VALUE_MAX = 24;

    /** <p>How much of a long query value a URL label keeps at each end. */
    private static final int URL_VALUE_TAIL = 8;

    /** <p>Marks that a URL label left whole query parameters out at the end. */
    private static final String DROPPED_MARKER = "&...";

    /** <p>The segment label the URL rides the row under. */
    private static final String URL_SEGMENT = "URL: ";

    /** <p>The segment label a whole request URL rides a row under. */
    private static final String REQUEST_SEGMENT = "Request: ";

    /**
     * <p>How much path and query a URL label holds before whole parameters are
     * dropped, leaving the row it is a segment of inside the log page.
     * <p>The budget is the column less the segment's own label, not a round number: the
     * label is what the packer measures, and a 96-character path under a 5-character
     * {@code URL: } lands at 101 - over by one, which is how 150 of the 1,047 over-long
     * rows in one 592-minute window got there, every one of them a tracker announce whose
     * path and parameters filled the budget exactly. The continuation prefix is the other
     * two characters of it: a segment too wide for the head's line starts a line of its
     * own under {@code * }, which the label's own budget never counted, so the same
     * announce rendered at 102 in a later window.
     */
    private static final int URL_LABEL_MAX = Log.segmentBudget(URL_SEGMENT);

    /**
     * <p>How much of a whole request URL - host, path and query together - a label holds.
     * It rides a {@code Request: } line, four characters wider than the {@code URL: } one,
     * so it gets a budget of its own rather than the path's.
     */
    private static final int URL_WHOLE_LABEL_MAX = Log.segmentBudget(REQUEST_SEGMENT);

    /**
     * <p>Least query the whole-label form keeps when the host in front of it leaves it no
     * room. A base32 host runs to 60-odd characters on its own, and a label that shows the
     * host and nothing else says which tracker failed without saying what was fetched.
     */
    private static final int URL_LABEL_MIN_QUERY = 24;

    /**
     * <p>Shorten a base32 host in a URL that has already lost its scheme. Fifty-two
     * characters of hash are most of a long label and none of it readable, and a
     * fetch that failed is then a line of noise around a destination nobody can
     * check. The end of the hash is what matches a destination in the console and
     * the path is what says what was being fetched, so both are kept whole and
     * the middle of the hash goes.
     *
     * @param s the scheme-free URL, not null
     * @return the URL, with the middle of a base32 host's hash shown as "..."
     */
    static String shortenB32(String s) {
        int b32 = s.indexOf(B32_SUFFIX);
        int path = s.indexOf('/');
        // A real destination's hash is 52 characters, so a short match before the
        // path is something else, and a match past it is in the path.
        if (b32 < HASH_HEAD + HASH_TAIL || (path >= 0 && b32 > path)) { return s; }
        return s.substring(0, HASH_HEAD) + "..." + s.substring(b32 - HASH_TAIL);
    }

    /** <p>What a base32 destination's name ends with. */
    private static final String B32_SUFFIX = ".b32.i2p";
    /** <p>How much of a base32 hash a label keeps at the front. */
    private static final int HASH_HEAD = 8;
    /** <p>How much of a base32 hash a label keeps at the back. */
    private static final int HASH_TAIL = 12;

    /**
     * <p>Whether a failed attempt was a data-phase stall on an otherwise working
     * path: the read timed out, or our SocketTimeout watchdog aborted the
     * transfer. The watchdog closes the socket first, surfacing as a raw
     * SocketException, so the explicit {@code aborted} signal, the flag, or a
     * socket closed by the watchdog identifies that path - not the shape of
     * the exception. The attempt still has to have appended bytes. Wrapped
     * timeout causes are walked so a single hop of context cannot hide a
     * socket timeout.
     * Header-phase timeouts make no progress within the attempt and
     * non-timeout failures return false, so callers only skip the default
     * backoff for one immediate Range-resume retry.
     *
     * @param ioe failure raised by the attempt
     * @param aborted whether our SocketTimeout watchdog aborted this attempt
     * @param attemptStartBytes body bytes transferred when the attempt started;
     * header and connect phases advance no body bytes
     * @param bytesTransferred body bytes transferred now, after the failure
     * @return true when the attempt timed out after making progress
     * @since 0.9.71+
     */
    static boolean isStalledButProgressing(IOException ioe, boolean aborted,
                                           long attemptStartBytes, long bytesTransferred) {
        if (bytesTransferred <= attemptStartBytes)
            return false;
        if (aborted)
            return true;
        return hasTimeoutCause(ioe);
    }

    /**
     * <p>Whether an attempt has already consumed its total-timeout budget.
     * The budget is operation-wide: SocketTimeout's total period and
     * fetch()'s deadline both start at fetch() entry, so a failure at or
     * past that deadline is the caller's overall timeout, not a transient
     * stall. It must take the default retry backoff instead of an immediate
     * Range-resume retry.
     *
     * @param totalTimeoutMs total timeout for the fetch, &lt;= 0 for none
     * @param attemptStartMs when fetch() started the operation
     * @param nowMs when the failure was classified
     * @return true if the total budget is exhausted
     * @since 0.9.71+
     */
    static boolean isTotalBudgetExhausted(long totalTimeoutMs, long attemptStartMs, long nowMs) {
        return totalTimeoutMs > 0 && nowMs - attemptStartMs >= totalTimeoutMs;
    }

    /**
     * <p>Whether the exception (or any cause within a bounded depth) is a read
     * timeout: SocketTimeoutException, or the canonical watchdog abort
     * message.  A bare InterruptedIOException is not classified; modern
     * socket reads do not throw it on interrupt, so it cannot be attributed
     * to our watchdog without the explicit abort signal.
     *
     * @param t exception or cause chain head, may be null
     * @return true when a timeout cause is found
     * @since 0.9.71+
     */
    private static boolean hasTimeoutCause(Throwable t) {
        for (int depth = 0; t != null && depth < 8; depth++, t = t.getCause()) {
            if (t instanceof SocketTimeoutException)
                return true;
            if (MSG_DATA_TIMEOUT.equals(t.getMessage()))
                return true;
        }
        return false;
    }

    /**
     * <p>Read response body for a single fetch. Call after {@link #sendRequest}.
     *
     * @param timeout may be null
     * @throws IOException on IO error
     */
    protected void doFetch(SocketTimeout timeout) throws IOException {
        readHeaders();
        if (_aborted)
            throw new IOException("Timed out reading the HTTP headers\n* Request: " + urlLabel(_url));

        // _proxy is null when extended by I2PSocketEepGet
        if (_proxy != null) {
            if (timeout != null) {
                if (_fetchTotalTimeout > 0) {
                    timeout.resetTimer();
                } else {
                    // we don't need the timeout any more, we'll use soTimeout
                    timeout.cancel();
                    timeout = null;
                }
            }
            // we only set the soTimeout before the headers if not proxied
            if (_fetchInactivityTimeout > 0)
                _proxy.setSoTimeout(_fetchInactivityTimeout);
            else
                _proxy.setSoTimeout(DEFAULT_INACTIVITY_TIMEOUT);
        } else if (timeout != null) {
            timeout.resetTimer();
            if (_fetchInactivityTimeout > 0)
                timeout.setInactivityTimeout(_fetchInactivityTimeout);
            else
                timeout.setInactivityTimeout(DEFAULT_INACTIVITY_TIMEOUT);
        }

        if (_redirectLocation != null) {
            // we also are here after a 407
            followRedirect(timeout);
            return;
        }

        if (_log.shouldDebug())
            _log.debug("[Eepget] Headers read completely from " + hostLabel(_url) +
                       " -> Reading the body" +
                       "\n* URL: " + pathLabel(_url));

        // Chunking needs the file's whole length to know when to stop asking for
        // pieces; the 206's own Content-Length only covers the piece.
        if (_chunkBytes > 0) {
            ContentRange cr = parseContentRange(_contentRange);
            if (cr != null && cr.total >= 0) {
                _totalBytesKnown = cr.total;
            } else if (_responseCode == 200 && _bytesRemaining >= 0) {
                _totalBytesKnown = _alreadyTransferred + _bytesRemaining;
            }
        }

        boolean strictSize = (_bytesRemaining >= 0);

        // If minimum or maximum size defined, ensure they aren't exceeded
        if ((_minSize > 0) && (_bytesRemaining < _minSize))
            throw new IOException("HTTP response size " + _bytesRemaining + " violates minimum of " + _minSize + " bytes");
        if ((_maxSize > -1) && (_bytesRemaining > _maxSize))
            throw new IOException("HTTP response size " + _bytesRemaining + " violates maximum of " + _maxSize + " bytes");

        Thread pusher = null;
        _decompressException = null;
        OutputStream pipeSink = null;
        // no sink means no output was opened for this attempt's body (an
        // early-return status such as a deferred 416); a stale or
        // error-body gzip flag must not start a decompressor with
        // nowhere to write, or persist a marker for bytes never written
        boolean gunzipping = _isGzippedResponse && _out != null;
        if (gunzipping) {
            if (_log.shouldInfo())
                _log.info("[Eepget] Gzipped response from " + hostLabel(_url) +
                          " -> Starting the decompressor" +
                          "\n* URL: " + pathLabel(_url));
            if (_outputStream == null)
                markGzipPartial(new File(_outputFile));
            PipedInputStream pi = new PipedInputStream(64*1024);
            PipedOutputStream po = new PipedOutputStream(pi);
            pusher = new I2PAppThread(new Gunzipper(pi, _out), "EepGunzip");
            _out = po;
            pipeSink = po;
            pusher.start();
        }

        long remaining = _bytesRemaining;
        byte[] buf = new byte[16*1024];
        boolean sawEof = false;
        try {
            while (_keepFetching && ((remaining > 0) || !strictSize) && !_aborted) {
                int toRead = buf.length;
                if (strictSize && toRead > remaining)
                    toRead = (int) remaining;
                int read = _proxyIn.read(buf, 0, toRead);
                if (read == -1) {
                    sawEof = true;
                    break;
                }
                if (timeout != null)
                    timeout.resetTimer();
                _out.write(buf, 0, read);
                _bytesTransferred += read;
                checkSizeLimit(_maxSize, _alreadyTransferred, read);
                remaining -= read;
                if (remaining==0 && _encodingChunked) {
                    int char1 = _proxyIn.read();
                    if (char1 == '\r') {
                        int char2 = _proxyIn.read();
                        if (char2 == '\n') {
                            remaining = readChunkLength();
                        } else {
                            _out.write(char1);
                            _out.write(char2);
                            _bytesTransferred += 2;
                            remaining -= 2;
                            read += 2;
                        }
                    } else {
                        _out.write(char1);
                        _bytesTransferred++;
                        remaining--;
                        read++;
                    }
                }
                if (timeout != null)
                    timeout.resetTimer();
                if (_bytesRemaining >= read)
                    _bytesRemaining -= read;
                if (read > 0) {
                    for (int i = 0; i < _listeners.size(); i++)
                        _listeners.get(i).bytesTransferred(
                                _alreadyTransferred,
                                read,
                                _bytesTransferred,
                                _encodingChunked?-1:_bytesRemaining,
                                _url);
                    _alreadyTransferred += read;
                }
            }
        } catch (RuntimeException | IOException e) {
            if (pipeSink != null) {
                try { pipeSink.close(); } catch (IOException ioe) { /* sink already closed or the file is gone; the pusher is still joined below */ }
                // let the decompressor drain and finish before a retry reopens the file
                if (pusher != null) {
                    try { pusher.join(); } catch (InterruptedException ie) { Thread.currentThread().interrupt(); }
                }
            }
            // close the file we opened, but never a caller-supplied stream
            if (_outputStream == null && _out != null) {
                try { _out.close(); } catch (IOException ioe) { /* close not allowed or already done; the partial file is discarded and re-fetched anyway */ }
            }
            _out = null;
            throw e;
        }

        // The body loop has ended: retire the watchdog so it cannot fire
        // during flush/decompression, and consume its leftover interrupt —
        // the _aborted flag, classified below, is authoritative.
        if (timeout != null)
            timeout.cancel();
        Thread.interrupted();

        if (gunzipping) {
            IOException closeFailure = null;
            if (_out != null) {
                try {
                    _out.close();
                } catch (IOException ioe) {
                    closeFailure = ioe;
                }
            }
            _out = null;
            try {
                pusher.join();
            } catch (InterruptedException ie) { Thread.currentThread().interrupt(); /* ignored */ }
            if (_decompressException != null) {
                // we can't resume from here
                _keepFetching = false;
                throw _decompressException;
            }
            if (closeFailure != null)
                throw closeFailure;
        } else if (_out != null) {
            _out.close();
            _out = null;
        }

        if (fatalAbort(_aborted, strictSize, remaining, sawEof))
            throw new IOException(MSG_DATA_TIMEOUT);

        if (_log.shouldDebug())
            _log.debug("[Eepget] Done transferring " + formatSize(_bytesTransferred) +
                       " from " + hostLabel(_url) +
                       (_transferFailed ? " -> Transfer failed" : " -> Transfer complete") +
                       "\n* URL: " + pathLabel(_url));

        if (_transferFailed) {
            // 404, etc - transferFailed is called after all attempts fail, by fetch() above
            if (!_listeners.isEmpty()) {
                String s;
                if (_responseText != null)
                    s = "Attempt failed: " + _responseCode + ' ' + _responseText;
                else
                    s = "Attempt failed: " + _responseCode;
                Exception e = new IOException(s);
                for (int i = 0; i < _listeners.size(); i++)  {
                    _listeners.get(i).attemptFailed(_url, _bytesTransferred, _bytesRemaining, _currentAttempt,
                                                    _numRetries, e);
                }
            }
        } else if ((_minSize > 0) && (_alreadyTransferred < _minSize)) {
            throw new IOException("Bytes transferred " + _alreadyTransferred + " violates minimum of " + _minSize + " bytes");
        } else if ((_bytesRemaining == -1) || (remaining == 0)) {
            for (int i = 0; i < _listeners.size(); i++)
                _listeners.get(i).transferComplete(
                        _alreadyTransferred,
                        _bytesTransferred,
                        _encodingChunked?-1:_bytesRemaining,
                        _url,
                        _outputFile,
                        _notModified);
        } else {
            // The reason alone: the attempt number and the bytes it moved are on
            // the row the listeners print, and repeating them here put the same
            // size on one transfer three times.
            throw new IOException("Disconnected");
        }
    }

    /**
     * <p>Read and parse HTTP response headers.
     *
     * @throws IOException on IO error
     */
    protected void readHeaders() throws IOException {
        String key = null;
        StringBuilder buf = new StringBuilder(32);

        boolean read = DataHelper.readLine(_proxyIn, buf);
        if (!read) throw new IOException("Unable to read the first line");
        _responseCode = handleStatus(buf.toString());
        boolean redirect = false;

        if (_log.shouldDebug())
            _log.debug("[Eepget] Status header from " + hostLabel(_actualURL) + " -> " + _status +
                       "\n* URL: " + pathLabel(_actualURL));
        boolean rcOk = false;
        // https://en.wikipedia.org/wiki/List_of_HTTP_status_codes
        switch (_responseCode) {
            case 200: // full
            case 201: // various other success codes follow
            case 202:
            case 203:
            case 204: // no content, TODO separate case?
            case 205: // no content, TODO separate case?
            case 207:
            case 208:
            case 226:
                if (_outputStream != null) {
                    if (_alreadyTransferred > 0) {
                        // asked for partial but didn't get it,
                        // can't rewind the stream
                        rcOk = true;
                        _keepFetching = false;
                        _transferFailed = true;
                        break;
                    }
                    _out = _outputStream;
                } else {
                    _out = new FileOutputStream(_outputFile, false);
                    // the file is rewritten from scratch; any gunzip state
                    // for the old content is void. A gzip response below
                    // recreates it before decompressed bytes are written.
                    clearGzipMarker(new File(_outputFile));
                }
                _alreadyTransferred = 0;
                rcOk = true;
                break;
            case 206: // partial
                if (_outputStream != null)
                    _out = _outputStream;
                else
                    _out = new FileOutputStream(_outputFile, true);
                rcOk = true;
                break;
            case 301: // various redirections
            case 302:
            case 303:
            case 307:
            case 308:
                _alreadyTransferred = 0;  // NOPMD - AvoidDuplicateAssignmentsInCases
                rcOk = true;
                redirect = true;
                break;
            case 304: // not modified
                _bytesRemaining = 0;
                _keepFetching = false;
                _notModified = true;
                return;
            case 400: // bad req
            case 401: // server auth
            case 402: // payment required
            case 403: // bad req
            case 404: // not found
            case 405: // method
            case 406: // not acceptable
            case 408: // req timeout
            case 409: // bad addr helper
            case 410: // gone
            case 411: // length
            case 413: // payload
            case 414: // URI too long
            case 415: // unsupported
            case 418: // backoff
            case 420: // backoff
            case 421: // misdirected
            case 423: // locked
            case 424: // dependency
            case 426: // upgrade
            case 428: // precondition
            case 429: // too many requests
            case 431: // headers too long
            case 451: // legal
            case 500: // internal
            case 501: // not implemented
            case 502: // bad gateway
            case 503: // no outproxy
            case 505: // version
            case 506: // variant
            case 507: // insufficient
            case 508: // loop
            case 510: // not extended
            case 511: // network auth
                _transferFailed = true;
                if (_alreadyTransferred > 0 || !_shouldWriteErrorToOutput) {
                    _keepFetching = false;
                    return;
                }
                // output the error data to the stream
                rcOk = true;
                if (_out == null) {
                    if (_outputStream != null)
                        _out = _outputStream;
                    else
                        _out = new FileOutputStream(_outputFile, true);
                }
                break;
            case 407: // proxy auth
                // we will treat this is a redirect if we haven't sent auth yet
                //_redirectLocation will be set to _actualURL below
                _alreadyTransferred = 0;  // NOPMD - AvoidDuplicateAssignmentsInCases
                if (_authState != null)
                    rcOk = !_authState.authSent;
                else
                    rcOk = false;
                redirect = rcOk;
                _keepFetching = rcOk;
                break;
            case 416: // range not satisfiable: complete file or refused range,
                      // decided by validateResumeResponse() once Content-Range
                      // has been parsed with the rest of the headers below
                _bytesRemaining = 0;  // NOPMD - AvoidDuplicateAssignmentsInCases
                if (_alreadyTransferred > 0) {
                    // defer: Content-Range: bytes */total has not been parsed yet
                    rcOk = true;
                    break;
                }
                // no Range was ever sent, so nothing can be satisfied; fail
                // like other error codes instead of writing a success body
                _transferFailed = true;
                if (!_shouldWriteErrorToOutput) {
                    _keepFetching = false;
                    return;
                }
                // output the error data to the stream
                rcOk = true;
                if (_out == null) {
                    if (_outputStream != null)
                        _out = _outputStream;
                    else
                        _out = new FileOutputStream(_outputFile, true);
                }
                break;
            case 504: // the proxy could not get a stream to the destination
                if (_alreadyTransferred > 0 || (!_shouldWriteErrorToOutput) ||
                    _currentAttempt < _numRetries) {
                    // throw out of doFetch() to fetch() and try again
                    // Not "timeout": the proxy answers 504 for every connect
                    // failure it reports, and two of its four 504 pages say the
                    // destination has no lease set or cannot be named at all -
                    // 24 of 92 such rows on a live router had a cause that was
                    // not a timeout. The status stays in the message so the row
                    // is still greppable.
                    throw new IOException("Proxy could not reach the destination, status 504");
                }
                // output the error data to the stream
                rcOk = true;
                if (_out == null) {
                    if (_outputStream != null)
                        _out = _outputStream;
                    else
                        _out = new FileOutputStream(_outputFile, true);
                }
                _transferFailed = true;
                break;
            default:
                if (_alreadyTransferred > 0 || !_shouldWriteErrorToOutput) {
                    _keepFetching = false;
                } else {
                    // output the error data to the stream
                    rcOk = true;
                    if (_out == null) {
                        if (_outputStream != null)
                            _out = _outputStream;
                        else
                            _out = new FileOutputStream(_outputFile, true);
                    }
                }
                _transferFailed = true;
        }

        _isGzippedResponse = false;
        // clear out the arguments, as we use the same variables for return values
        _etag = null;
        _lastModified = null;
        _contentRange = null;

        buf.setLength(0);
        byte[] lookahead = new byte[3];
        // "prime" the lookahead buffer with a '\n',
        // so it works if there's no header lines at all, like a HTTPS proxy
        increment(lookahead, '\n');
        while (true) {
            int cur = _proxyIn.read();
            switch (cur) {
                case -1:
                    throw new IOException("EOF reading headers");
                case ':':
                    if (key == null) {
                        key = buf.toString();
                        buf.setLength(0);
                        increment(lookahead, cur);
                        break;
                    } else {
                        buf.append((char)cur);
                        increment(lookahead, cur);
                        break;
                    }
                case '\n':
                case '\r':
                    if (key != null)
                        handle(key, buf.toString());

                    buf.setLength(0);
                    key = null;
                    increment(lookahead, cur);
                    if (isEndOfHeaders(lookahead)) {
                        if (!rcOk)
                            throw new IOException("Invalid HTTP response: " + _responseCode + ' ' + _responseText);
                        // resume-sensitive responses are decided here, with all
                        // headers parsed; a body that must be skipped skips the
                        // chunk-length read too, which would block on a body
                        // we are never going to consume
                        boolean bodyDiscarded = validateResumeResponse();
                        if (_encodingChunked && !bodyDiscarded) {
                            _bytesRemaining = readChunkLength();
                        }
                        if (!redirect)
                            _redirectLocation = null;
                        else if (_responseCode == 407)
                            _redirectLocation = _actualURL;
                        return;
                    }
                    break;
                default:
                    buf.append((char)cur);
                    increment(lookahead, cur);
            }

            if (buf.length() > 32768)
                throw new IOException("Header line too long: " + buf.toString());
        }
    }

    /**
     * <p>Whether to read the response body.
     *
     * @return true always, overridden in {@link EepHead}
     * @since 0.9.50
     */
    protected boolean shouldReadBody() { return true; }

    /**
     * <p>Parse a chunk length from the HTTP response stream.
     * The chunk-size line is read whole, so any chunk extensions
     * (RFC 9112 sec. 7.1.1, "chunk-ext") come along with it and are
     * discarded rather than rejected. A trailer section after the
     * terminating zero-length chunk is not consumed.
     *
     * @return the chunk length
     * @throws IOException on IO error, if the chunk-size line is not hex, or if
     *                     it is longer than {@link #MAX_CHUNK_LINE} bytes without a line
     *                     ending
     */
    protected long readChunkLength() throws IOException {
        StringBuilder buf = new StringBuilder(8);
        int nl = 0;
        while (true) {
            if (buf.length() >= MAX_CHUNK_LINE) {
                // Checked before the append, so the line never gets past the
                // bound it is being bounded by. The message names no bytes:
                // echoing the line costs the heap all over again.
                throw new IOException("Chunk-size line too long");
            }
            int cur = _proxyIn.read();
            switch (cur) {
                case -1:
                    throw new IOException("Chunk ended too soon");
                case '\n':
                case '\r':
                    nl++;
                    // fall through

                default:
                    buf.append((char)cur);
            }

            if (nl >= 2)
                break;
        }

        return parseChunkLength(buf.toString());
    }

    /**
     * <p>Extract the chunk size from a chunk-size line, dropping any
     * chunk extensions. Only the hex digits before the first ';' are
     * significant, per RFC 9112 sec. 7.1, so a negative size, which is
     * outside that grammar, is rejected rather than silently ending the
     * transfer early.
     *
     * @param line the raw chunk-size line, without the trailing CRLF
     * @return the chunk length, never negative
     * @throws IOException if the chunk size is not a hex number
     * @since 0.9.71+
     */
    static long parseChunkLength(String line) throws IOException {
        String len = line.trim();
        int semi = len.indexOf(';');
        if (semi >= 0)
            len = len.substring(0, semi).trim();
        try {
            long rv = Long.parseLong(len, 16);
            if (rv < 0)
                throw new NumberFormatException("negative");
            return rv;
        } catch (NumberFormatException nfe) {
            throw new IOException("Invalid chunk length [" + len + "]");
        }
    }

    /**
     * <p>Decide whether a watchdog abort observed after the body loop must
     * fail the attempt.  A transfer whose declared body completed — fixed
     * length reached, chunked terminator read, or EOF on an
     * unknown-length body — carries all its bytes, so an abort landing
     * between the last read and finalization must not report failure;
     * anything less is a genuine abort.
     *
     * @param aborted the watchdog aborted this attempt
     * @param strictSize whether Content-Length framed the body
     * @param remaining declared bytes still unread after the loop
     * @param sawEof the body stream reached end of stream
     * @return true when the abort must fail the attempt
     * @since 0.9.71+
     */
    static boolean fatalAbort(boolean aborted, boolean strictSize, long remaining, boolean sawEof) {
        if (!aborted)
            return false;
        return remaining != 0 && !(!strictSize && sawEof);
    }

    /**
     * <p>Validate a resume-sensitive response once all headers are parsed.
     * A 206 must carry a Content-Range whose start matches the start we
     * requested — our resume offset or a caller-supplied Range — and
     * whose span matches the declared Content-Length, or appending its
     * body would corrupt the output.  A 416 to a partial fetch is only a
     * success when the server proves our offset equals the complete
     * length; anything else fails without a retry, since the same Range
     * would produce the same answer.  Other responses are untouched here.
     *
     * @return true when the response body must be skipped
     * @throws IOException when the response cannot safely be applied
     * @since 0.9.71+
     */
    boolean validateResumeResponse() throws IOException {
        if (_responseCode == 206) {
            if (gzipMarkerExists())
                throw new IOException("HTTP 206 received while the output file holds "
                        + "decompressed data; a full restart is required");
            if (_isGzippedResponse && _alreadyTransferred > 0)
                throw new IOException("HTTP 206 gzip response cannot append to "
                        + _alreadyTransferred + " existing bytes; a full restart is required");
            ContentRange cr = parseContentRange(_contentRange);
            if (cr == null || cr.start < 0)
                throw new IOException("HTTP 206 with missing or unusable Content-Range ["
                        + _contentRange + "]");
            long expected = requestedRangeStart(_alreadyTransferred, _extraHeaders);
            if (expected >= 0 && cr.start != expected)
                throw new IOException("HTTP 206 Content-Range start " + cr.start
                        + " does not match requested start " + expected);
            if (_bytesRemaining >= 0 && cr.end - cr.start + 1 != _bytesRemaining)
                throw new IOException("HTTP 206 Content-Range span "
                        + (cr.end - cr.start + 1) + " does not match Content-Length "
                        + _bytesRemaining);
            return false;
        }
        if (_responseCode == 416 && _alreadyTransferred > 0) {
            ContentRange cr = parseContentRange(_contentRange);
            boolean complete = cr != null && cr.total >= 0 && _alreadyTransferred == cr.total;
            _bytesRemaining = 0;
            _keepFetching = false;
            _transferFailed = !complete;
            return true;
        }
        return false;
    }

    /**
     * <p>Determine the start offset this fetch requested, so a 206's
     * Content-Range can be validated against what was actually asked for.
     * A resume Range generated by this class (alreadyTransferred &gt; 0) is
     * written before any caller-supplied headers and wins; otherwise a
     * caller-supplied "Range: bytes=N-..." header (webseed piece fetches)
     * provides the offset; with no Range at all a 206 must start at zero.
     * A present but unparseable Range yields -1, leaving the start check to
     * the caller's own contract.
     *
     * @param alreadyTransferred resume offset; greater than zero when this
     *                           class generated the Range header
     * @param extraHeaders caller headers as "Name: value", may be null
     * @return the expected Content-Range start, or -1 when unknown
     * @since 0.9.71+
     */
    static long requestedRangeStart(long alreadyTransferred, List<String> extraHeaders) {
        if (alreadyTransferred > 0)
            return alreadyTransferred;
        if (extraHeaders != null) {
            for (String hdr : extraHeaders) {
                if (hdr.length() > 6 && hdr.regionMatches(true, 0, "range:", 0, 6))
                    return parseRangeHeaderStart(hdr.substring(6).trim());
            }
        }
        return 0;
    }

    /**
     * <p>Parse the start of a Range header value.  Only a simple single range
     * ("bytes=start-end" or "bytes=start-") is usable here; multi-ranges
     * and suffix ranges yield -1.
     *
     * @param val Range header value without the field name, may be null
     * @return the requested start, or -1 if not a simple single range
     * @since 0.9.71+
     */
    private static long parseRangeHeaderStart(String val) {
        if (val == null || val.length() < 8 || !val.regionMatches(true, 0, "bytes=", 0, 6))
            return -1;
        String spec = val.substring(6);
        if (spec.indexOf(',') >= 0)
            return -1;
        int dash = spec.indexOf('-');
        if (dash <= 0)
            return -1;
        return parseDigits(spec.substring(0, dash));
    }

    /**
     * <p>Parsed Content-Range header value.
     *
     * @since 0.9.71+
     */
    static final class ContentRange {
        /** <p>First byte of the range, or -1 for the unsatisfied form sent with 416. */
        final long start;
        /** <p>Last byte of the range (inclusive), or -1 for the unsatisfied form sent with 416. */
        final long end;
        /** <p>Total length of the representation, or -1 when the server sent a star. */
        final long total;

        /**
         * <p>Build a range from the three numbers parsed out of a Content-Range header.
         *
         * @param start first byte, or -1 if unknown
         * @param end last byte, or -1 if unknown
         * @param total total length, or -1 if unknown
         */
        ContentRange(long start, long end, long total) {
            this.start = start;
            this.end = end;
            this.total = total;
        }
    }

    /**
     * <p>Parse a Content-Range header value.  Accepts the satisfiable form
     * ("bytes start-end/total") and the unsatisfied form sent with 416
     * ("bytes star&#47;total"), with the total optionally a star.
     *
     * @param val header value, may be null
     * @return the parsed range, or null if missing or invalid
     * @since 0.9.71+
     */
    static ContentRange parseContentRange(String val) {
        if (val == null)
            return null;
        String v = val.trim();
        if (!v.regionMatches(true, 0, "bytes ", 0, 6))
            return null;
        v = v.substring(6).trim();
        int slash = v.indexOf('/');
        if (slash < 0)
            return null;
        String rangePart = v.substring(0, slash).trim();
        String totalPart = v.substring(slash + 1).trim();
        long total;
        if ("*".equals(totalPart)) {
            total = -1;
        } else {
            total = parseDigits(totalPart);
            if (total < 0)
                return null;
        }
        if ("*".equals(rangePart))
            return new ContentRange(-1, -1, total);
        int dash = rangePart.indexOf('-');
        if (dash <= 0 || dash == rangePart.length() - 1)
            return null;
        long start = parseDigits(rangePart.substring(0, dash));
        long end = parseDigits(rangePart.substring(dash + 1));
        if (start < 0 || end < start)
            return null;
        if (total >= 0 && end >= total)
            return null;
        return new ContentRange(start, end, total);
    }

    /**
     * <p>Parse an unsigned decimal byte count.
     *
     * @param s digits, non-null
     * @return the value, or -1 if empty, non-digit, or too large
     * @since 0.9.71+
     */
    private static long parseDigits(String s) {
        if (s.isEmpty() || s.length() > 18)
            return -1;
        long rv = 0;
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            if (c < '0' || c > '9')
                return -1;
            rv = rv * 10 + (c - '0');
        }
        return rv;
    }

    /**
     * <p>Parse the first status line and extract the response code.
     * Side effect: stores status text in _responseText.
     *
     * @param line the first line of the HTTP response
     * @return HTTP response code (200, 206, other)
     */
    private int handleStatus(String line) {
        line = line.trim();
        if (_log.shouldDebug())
            _log.debug("[Eepget] Status line from " + hostLabel(_url) + " -> " + cut(line));
        String[] toks = DataHelper.split(line, " ", 3);
        if (toks.length < 2) {
            if (_log.shouldWarn())
                _log.warn("[Eepget] Status line from " + hostLabel(_url) + " -> Not a status line" +
                          "\n* Response: " + cut(line) + " * URL: " + pathLabel(_url));
            return -1;
        }
        String rc = toks[1];
        try {
            if (toks.length >= 3)
                _responseText = toks[2].trim();
            else
                _responseText = null;
            return Integer.parseInt(rc);
        } catch (NumberFormatException nfe) {
            if (_log.shouldWarn())
                _log.warn("[Eepget] Status line from " + hostLabel(_url) +
                          " -> The response code is not a number" +
                          "\n* Response: " + cut(line) + " * URL: " + pathLabel(_url) +
                          Log.errorWords(nfe));
            return -1;
        }
    }

    /**
     * <p>Handles one header from the response.
     *
     * @param key the header name
     * @param val the header value
     */
    private void handle(String key, String val) {
        key = key.trim();
        val = val.trim();
        for (int i = 0; i < _listeners.size(); i++)
            _listeners.get(i).headerReceived(_url, _currentAttempt, key, val);

        key = key.toLowerCase(Locale.US);
        if (_log.shouldDebug()) {
            // A cookie or an authorization value is a credential, and a long
            // value would run the line past the house width, so both are
            // reported by length.
            if (SENSITIVE_HEADERS.contains(key) || val.length() > MAX_LOG_HEADER_VALUE)
                _log.debug("Header line -> " + key + ": " + val.length() + " characters");
            else
                _log.debug("Header line -> " + key + ": " + val);
        }
        if (key.equals("content-length")) {
            try {
                _bytesRemaining = Long.parseLong(val);
            } catch (NumberFormatException nfe) {
                _log.error("[Eepget] Content-Length header from " + hostLabel(_url) + " -> Not a number" +
                           "\n* Value: " + cut(val) + " * URL: " + pathLabel(_url), nfe);
            }
        } else if (key.equals("content-range")) {
            _contentRange = val;
        } else if (key.equals("etag")) {
            _etag = val;
        } else if (key.equals("server")) {
            _server = val;
        } else if (key.equals("status")) {
            _status = val;
        } else if (key.equals("last-modified")) {
            _lastModified = val;
        } else if (key.equals("cache-control")) {
            _cacheControl = val;
        } else if (key.equals("accept-ranges")) {
            _acceptRanges = val;
        } else if (key.equals("vary")) {
            _vary = val;
        } else if (key.equals("expires")) {
            _expiryDate = val;
        } else if (key.equals("content-language")) {
            _contentLanguage = val;
        } else if (key.equals("transfer-encoding")) {
            // don't read chunk header in readHeaders() for EepHead
            _encodingChunked = shouldReadBody() && val.toLowerCase(Locale.US).contains("chunked");
        } else if (key.equals("content-encoding")) {
            _contentEncoding = val;
            // This is kindof a hack, but if we are downloading a gzip file
            // we don't want to transparently gunzip it and save it as a .gz file.
            // A query string will also mess this up
            if ((!_actualURL.endsWith(".gz")) && (!_actualURL.endsWith(".tgz")))
                _isGzippedResponse = val.toLowerCase(Locale.US).contains("gzip");
        } else if (key.equals("content-type")) {
            _contentType = val;
        } else if (key.equals("location")) {
            _redirectLocation = val;
        } else if (key.equals("set-cookie")) {
            _cookie = val;
        } else if (key.equals("referrer-policy")) {
            _referrerPolicy = val;
        } else if (key.equals("x-frame-options")) {
            _xframeOptions = val;
        } else if (key.equals("x-content-type-options")) {
            _xContentTypeOptions = val;
        } else if (key.equals("content-security-policy")) {
            _csp = val;
        } else if (key.equals("x-xss-protection")) {
            _xssProtection = val;
        } else if (key.equals("x-powered-by")) {
            _xPoweredBy = val;
        } else if (key.equals("proxy-authenticate") && _responseCode == 407 && _authState != null && _shouldProxy) {
            _authState.setAuthChallenge(val);
        } else {
            // ignore the rest
        }
    }

    /**
     * <p>Adds one to the counter in the lookahead buffer.
     *
     * @param lookahead the buffer holding the counter
     * @param cur the position of the counter
     */
    private static void increment(byte[] lookahead, int cur) {
        lookahead[0] = lookahead[1];
        lookahead[1] = lookahead[2];
        lookahead[2] = (byte)cur;
    }

    /**
     * <p>Checks whether the headers have ended.
     *
     * @param lookahead the buffer to check
     * @return true if the blank line was seen
     */
    private static boolean isEndOfHeaders(byte[] lookahead) {
        return lookahead[2] == NL &&
               (lookahead[0] == NL || lookahead[1] == NL);    // \n\n or \n\r\n
    }

    /** <p>The line terminator byte. */
    private static final byte NL = '\n';

    /**
     * <p>Handles a redirect or proxy-auth response, either transferring control to a new
     * (possibly https) fetch or fixing up the URL and retrying.
     * <p>
     * Also reached after a 407 proxy-auth response, to retry through the proxy.
     *
     * @param timeout the fetch timeout, may be null
     * @throws IOException on invalid redirect or auth failure
     */
    private void followRedirect(SocketTimeout timeout) throws IOException {
        try {
            if (_redirectLocation.startsWith("http://")) {
                _actualURL = _redirectLocation;
            } else if (_redirectLocation.startsWith("https://")) {
                // _proxy is the socket. It is null when extended by I2PSocketEepGet
                if (_proxy == null)
                    throw new IOException("Redirect to https unsupported");
                if (_postData != null)
                    throw new IOException("Redirect to https unsupported");
                try {
                    _proxy.close();
                    _proxy = null;
                } catch (IOException ioe) { /* ignored */ }
                if (timeout != null)
                    timeout.cancel();
                EepGet get;
                if (_shouldProxy) {
                    if (_authState != null)
                        throw new IOException("Redirect to https with proxy auth unsupported");
                    if (_outputStream != null)
                        get = new SSLEepGet(_context, SSLEepGet.ProxyType.HTTP, _proxyHost, _proxyPort, _outputStream, _redirectLocation);
                    else
                        get = new SSLEepGet(_context, SSLEepGet.ProxyType.HTTP, _proxyHost, _proxyPort, _outputFile, _redirectLocation);
                } else {
                    if (_outputStream != null)
                        get = new SSLEepGet(_context, _outputStream, _redirectLocation);
                    else
                        get = new SSLEepGet(_context, _outputFile, _redirectLocation);
                }
                if (_shouldWriteErrorToOutput)
                    get.setWriteErrorToOutput();
                if (_extraHeaders != null) {
                    for (String s : _extraHeaders) {
                        String[] kv = DataHelper.split(s, ":", 2);
                        if (kv.length == 2)
                            get.addHeader(kv[0].trim(), kv[1].trim());
                    }
                }
                synchronized (_listeners) {
                    for (StatusListener sl : _listeners) {
                        get.addStatusListener(sl);
                    }
                }
                _actualURL = _redirectLocation;
                // reset some important variables, we don't want to save the values from the redirect
                _bytesRemaining = -1;
                _redirectLocation = null;
                _etag = _etagOrig;
                _lastModified = _lastModifiedOrig;
                _contentRange = null;
                _contentType = null;
                _contentLanguage = null;
                _server = null;
                _status = null;
                _encodingChunked = false;
                _contentEncoding = null;
                _transferEncoding = null;
                _cacheControl = null;
                _acceptRanges = null;
                _vary = null;
                _expiryDate = null;
                _cookie = null;
                _referrerPolicy = null;
                _xframeOptions = null;
                _csp = null;
                _xssProtection = null;
                _xContentTypeOptions = null;
                _xPoweredBy = null;
                // TODO auth?
                // minSize/maxSize/maxRetries discarded
                long innerTotal = -1;
                if (_fetchDeadlineMs > 0)
                    innerTotal = Math.max(1, _fetchDeadlineMs - System.currentTimeMillis());
                _transferFailed = !get.fetch(_fetchHeaderTimeout, innerTotal, _fetchInactivityTimeout);
                _keepFetching = false;
                // fixup the getters
                _responseCode = get.getStatusCode();
                _responseText = get.getStatusText();
                _contentType = get.getContentType();
                _server = get.getServer();
                _status = get.getStatus();
                _transferEncoding = get.getTransferEncoding();
                _contentEncoding = get.getContentEncoding();
                _contentLanguage = get.getContentLanguage();
                _cacheControl = get.getCacheControl();
                _acceptRanges = get.getAcceptRanges();
                _vary = get.getVary();
                _expiryDate = get.getExpiryDate();
                _etag = get.getEtag();
                _lastModified = get.getLastModified();
                _notModified = get.getNotModified();
                _cookie = get.getCookie();
                _referrerPolicy = get.getReferrerPolicy();
                _xframeOptions = get.getXframeOptions();
                _csp = get.getCSP();
                _xssProtection = get.getXSSProtection();
                _xContentTypeOptions = get.getXContentTypeOptions();
                _xPoweredBy = get.getXPoweredBy();
                return;
            } else {
                // the Location: field has been required to be an absolute URI at least since
                // RFC 1945 (HTTP/1.0 1996), so it isn't clear what the point of this is.
                // This oddly adds a ":" even if no port, but that seems to work.
                URI url = new URI(_actualURL);
                String host = url.getHost();
                if (host == null)
                    throw new MalformedURLException("Redirected to invalid URL");
                int port = url.getPort();
                if (port < 0)
                    port = 80;
                if (_redirectLocation.startsWith("/"))
                    _actualURL = "http://" + host + ":" + port + _redirectLocation;
                else
                    // this blows up completely on a redirect to https://, for example
                    _actualURL = "http://" + host+ ":" + port + "/" + _redirectLocation;
            }
        } catch (URISyntaxException use) {
            IOException ioe = new MalformedURLException("Redirected to invalid URL");
            ioe.initCause(use);
            throw ioe;
        }

        AuthState as = _authState;
        if (_responseCode == 407) {
            if (!_shouldProxy)
                throw new IOException("Proxy auth response from non-proxy");
            if (as == null)
                throw new IOException("Proxy requires authentication");
            if (as.authSent)
                throw new IOException("Proxy authentication failed");  // ignore stale
            if (_log.shouldInfo())
                _log.info("[Eepget] Proxy asked for authentication -> Sending the credentials" +
                          "\n* URL: " + pathLabel(_url));
            // actually happens in getRequest()
        } else {
            _redirects.incrementAndGet();
            if (_redirects.get() > 5) {
                throw new IOException("Too many redirects to " + urlLabel(_redirectLocation));
            }
            if (_log.shouldInfo())
                _log.info("[Eepget] Redirecting from " + hostLabel(_url) + " -> To " +
                          hostLabel(_redirectLocation) +
                          "\n* URL: " + pathLabel(_redirectLocation) +
                          " * Request: " + pathLabel(_url));
            if (as != null)
                as.authSent = false;
        }

        // reset some important variables, we don't want to save the values from the redirect
        _bytesRemaining = -1;
        _redirectLocation = null;
        _etag = _etagOrig;
        _lastModified = _lastModifiedOrig;
        _contentType = null;
        _encodingChunked = false;
        sendRequest(timeout);
        doFetch(timeout);
    }

    /**
     * <p>Opens the connection to the proxy or the destination host.
     *
     * @throws IOException on connect failure
     */
    private void openConnection() throws IOException {
        if (_proxyIn != null) try { _proxyIn.close(); } catch (IOException ioe) { /* ignored */ }
        if (_proxyOut != null) try { _proxyOut.close(); } catch (IOException ioe) { /* ignored */ }
        if (_proxy != null) try { _proxy.close(); } catch (IOException ioe) { /* ignored */ }

        if (_shouldProxy) {
            _proxy = InternalSocket.getSocket(_proxyHost, _proxyPort);
        } else {
            try {
                URI url = new URI(_actualURL);
                if ("http".equals(url.getScheme())) {
                    String host = url.getHost();
                    if (host == null)
                        throw new MalformedURLException("URL is not supported: " + _actualURL);
                    String hostlc = host.toLowerCase(Locale.US);
                    if (hostlc.endsWith(".i2p"))
                        throw new UnknownHostException("I2P addresses must be proxied.");
                    if (hostlc.endsWith(".onion"))
                        throw new UnknownHostException("Tor addresses must be proxied.");
                    int port = url.getPort();
                    if (port == -1)
                        port = 80;
                    Socket tempSocket = null;
                    try {
                        if (_fetchHeaderTimeout > 0) {
                            tempSocket = new Socket();
                            tempSocket.setSoTimeout(_fetchHeaderTimeout);
                            tempSocket.connect(new InetSocketAddress(host, port), _fetchHeaderTimeout);
                        } else {
                            tempSocket = new Socket(host, port);
                        }
                        _proxy = tempSocket;
                        tempSocket = null; // Successfully assigned, don't close
                    } finally {
                        // Clean up socket if creation failed or exception occurred
                        if (tempSocket != null && tempSocket != _proxy) { // NOPMD - CompareObjectsWithEquals (identity check)
                            try {
                                tempSocket.close();
                            } catch (IOException ioe) { /* ignored */ }
                        }
                    }
                } else {
                    throw new MalformedURLException("URL is not supported: " + _actualURL);
                }
            } catch (URISyntaxException use) {
                IOException ioe = new MalformedURLException("Request URL is invalid");
                ioe.initCause(use);
                throw ioe;
            }
        }
    }

    /**
     * <p>The sidecar marker file recording gunzipped state for outFile.
     *
     * @param outFile output file, non-null
     * @return the marker file
     * @since 0.9.71+
     */
    private static File gzipMarkerFor(File outFile) {
        return new File(outFile.getPath() + GZIP_PARTIAL_MARKER_SUFFIX);
    }

    /**
     * <p>Whether this fetch's output file was written by the transparent
     * gunzipper, so its length is a decompressed size that must not be used
     * as a Range resume offset.
     *
     * @return true when a gzip marker exists for the output file
     * @since 0.9.71+
     */
    boolean gzipMarkerExists() {
        if (_outputFile == null || _outputStream != null)
            return false;
        return gzipMarkerFor(new File(_outputFile)).exists();
    }

    /**
     * <p>Record that the output file now holds decompressed bytes.  Called
     * before the first decompressed byte is written, so an interrupted
     * fetch cannot leave decompressed content without its marker.
     *
     * @param outFile output file being written by the gunzipper, non-null
     * @throws IOException if the marker cannot be persisted
     * @since 0.9.71+
     */
    void markGzipPartial(File outFile) throws IOException {
        File marker = gzipMarkerFor(outFile);
        if (marker.exists())
            return;
        if (!marker.createNewFile())
            throw new IOException("Unable to create gzip resume marker " + marker);
    }

    /**
     * <p>Drop the gunzip marker; called when the output file is rewritten
     * from scratch.
     *
     * @param outFile output file, non-null
     * @since 0.9.71+
     */
    private static void clearGzipMarker(File outFile) {
        gzipMarkerFor(outFile).delete();
    }

    /**
     * <p>Byte offset to resume from for a file-based fetch, accounting for the
     * persisted gunzip state: a marker means the file holds decompressed
     * bytes, whose length is not a valid offset into the compressed
     * representation, so the fetch restarts instead of resuming.
     *
     * @param outFile output file, may be absent
     * @return resume offset; 0 when the file is absent or must be restarted
     * @since 0.9.71+
     */
    protected long getResumeOffset(File outFile) {
        File marker = gzipMarkerFor(outFile);
        if (marker.exists()) {
            if (!outFile.exists()) {
                // stale marker for a file that is gone; nothing left to protect
                clearGzipMarker(outFile);
            }
            return 0;
        }
        return outFile.exists() ? outFile.length() : 0;
    }

    /**
     * <p>Open connection and send HTTP request.
     *
     * @param timeout may be null
     * @throws IOException on IO error
     */
    protected void sendRequest(SocketTimeout timeout) throws IOException {
        if (_outputStream != null) {
            // We are reading into a stream supplied by a caller,
            // for which we cannot easily determine how much we've written.
            // Assume that _alreadyTransferred holds the right value
            // (we should never be restarted to work on an old stream).
        } else {
            _alreadyTransferred = getResumeOffset(new File(_outputFile));
        }

        String req = getRequest();

        openConnection();
        _proxyIn = _proxy.getInputStream();
        if (!(_proxy instanceof InternalSocket))
              _proxyIn = new BufferedInputStream(_proxyIn);
        _proxyOut = _proxy.getOutputStream();

        if (timeout != null)
            timeout.setSocket(_proxy);

        _proxyOut.write(DataHelper.getUTF8(req));
        if (_postBinaryData != null) {
            _proxyOut.write(_postBinaryData);
        } else if (_postDataFile != null) {
            try (InputStream in = new FileInputStream(_postDataFile)) {
                DataHelper.copy(in, _proxyOut);
            }
        }
        _proxyOut.flush();

        if (_log.shouldDebug())
            _log.debug("Request flushed");
    }

    /**
     * <p>Build the HTTP request string for the current URL and state.
     *
     * @return the HTTP request string
     * @throws IOException on bad URL
     */
    protected String getRequest() throws IOException {
        StringBuilder buf = new StringBuilder(2048);
        boolean post = false;
        if ((_postData != null && !_postData.isEmpty()) ||
            (_postBinaryData != null && _postBinaryData.length > 0) ||
            (_postDataFile != null && _postDataFile.length() > 0))
            post = true;
        URI url;
        try {
            url = new URI(_actualURL);
        } catch (URISyntaxException use) {
            IOException ioe = new MalformedURLException("Bad URL: " + _actualURL);
            ioe.initCause(use);
            throw ioe;
        }
        String host = url.getHost();
        if (host == null || host.length() <= 0)
            throw new MalformedURLException("Bad URL, no host: " + url);
        int port = url.getPort();
        String path = url.getRawPath();
        String query = url.getRawQuery();
        if (_log.shouldDebug())
            _log.debug("[Eepget] Sending the request to " + hostLabel(_actualURL) +
                       "\n* URL: " + pathLabel(_actualURL));
        // RFC 2616 sec 5.1.2 - full URL if proxied, absolute path only if not proxied
        String urlToSend;
        if (_shouldProxy) {
            urlToSend = _actualURL;
            if ((path == null || path.length()<= 0) &&
                (query == null || query.length()<= 0))
                urlToSend += "/";
        } else {
            urlToSend = path;
            if (urlToSend == null || urlToSend.length()<= 0)
                urlToSend = "/";
            if (query != null)
                urlToSend += '?' + query;
        }
        if (post) {
            buf.append("POST ");
        } else {
            buf.append("GET ");
        }
        buf.append(urlToSend).append(" HTTP/1.1\r\n");
        // RFC 2616 sec 5.1.2 - host + port (NOT authority, which includes userinfo)
        buf.append("Host: ").append(host);
        if (port >= 0)
            buf.append(':').append(port);
        buf.append("\r\n");
        // Don't resume after a transparently-gunzipped response: the stored bytes are
        // decompressed, so appending at a compressed byte offset would corrupt the file.
        // (A .gz/.tgz download is stored raw, so resume stays valid there.)
        if ((_alreadyTransferred > 0 || _chunkBytes > 0) && !_isGzippedResponse) {
            // Chunking asks for a piece even at offset 0, so a stalled attempt
            // costs one piece rather than the whole remainder.
            buf.append("Range: ").append(rangeHeaderValue(_alreadyTransferred, _chunkBytes))
               .append("\r\n");
        }
        if (!_allowCaching) {
            buf.append("Cache-Control: no-cache\r\n" +
                       "Pragma: no-cache\r\n");
        }
        boolean uaOverridden = false;
        boolean etagOverridden = false;
        boolean lastmodOverridden = false;
        if (_extraHeaders != null) {
            for (String hdr : _extraHeaders) {
                String hlc = hdr.toLowerCase(Locale.US);
                if (hlc.startsWith("user-agent: "))
                    uaOverridden = true;
                else if (hlc.startsWith("if-none-match: "))
                    etagOverridden = true;
                else if (hlc.startsWith("if-modified-since: "))
                    lastmodOverridden = true;
                buf.append(hdr).append("\r\n");
            }
        }
        if (_server != null) {
            buf.append("Server: ");
            buf.append(_server);
            buf.append("\r\n");
        }
        if (_status != null) {
            buf.append("Status: ");
            buf.append(_status);
            buf.append("\r\n");
        }
        if (_cacheControl != null) {
            buf.append("Cache-Control: ");
            buf.append(_cacheControl);
            buf.append("\r\n");
        }
        if (_acceptRanges != null) {
            buf.append("Accept-Ranges: ");
            buf.append(_acceptRanges);
            buf.append("\r\n");
        }
        if (_vary != null) {
            buf.append("Vary: ");
            buf.append(_vary);
            buf.append("\r\n");
        }
        if (_expiryDate != null) {
            buf.append("Expires: ");
            buf.append(_expiryDate);
            buf.append("\r\n");
        }
        if (_transferEncoding != null) {
            buf.append("Transfer-Encoding: ");
            buf.append(_transferEncoding);
            buf.append("\r\n");
        }
        if (_contentEncoding != null) {
            buf.append("Content-Encoding: ");
            buf.append(_contentEncoding);
            buf.append("\r\n");
        }
        if (_cookie != null) {
            buf.append("Set-Cookie: ");
            buf.append(_cookie);
            buf.append("\r\n");
        }
        if (_referrerPolicy != null) {
            buf.append("Referrer-Policy: ");
            buf.append(_referrerPolicy);
            buf.append("\r\n");
        }
        if ((_etag != null) && (_alreadyTransferred <= 0) && !etagOverridden) {
            buf.append("If-None-Match: ");
            buf.append(_etag);
            buf.append("\r\n");
        }
        if ((_lastModified != null) && (_alreadyTransferred <= 0) && !lastmodOverridden) {
            buf.append("If-Modified-Since: ");
            buf.append(_lastModified);
            buf.append("\r\n");
        }
        if (post) {
            buf.append("Content-length: ");
            // Bytes, not characters: the body is appended below into this same
            // buffer and the whole request goes out as UTF-8, so a non-ASCII body
            // is longer on the wire than the String is in Java.
            if (_postData != null) {buf.append(DataHelper.getUTF8(_postData).length);}
            else if (_postBinaryData != null) {buf.append(_postBinaryData.length);}
            else if (_postDataFile != null) {buf.append(_postDataFile.length());}
            buf.append("\r\n");
        }
        // This will be replaced if we are going through I2PTunnelHTTPClient
        buf.append("Accept-Encoding: ");
        // as of 0.9.23, the proxy passes the Accept-Encoding header through
        if (  /* (!_shouldProxy) && */
            // This is kindof a hack, but if we are downloading a gzip file
            // we don't want to transparently gunzip it and save it as a .gz file.
            path == null ||
                (!path.endsWith(".gz") && !path.endsWith(".tgz")))
            buf.append("gzip");
        buf.append("\r\n");
        if (!uaOverridden)
            buf.append("User-Agent: " + USER_AGENT + "\r\n");
        if (_authState != null && _shouldProxy && _authState.authMode != AUTH_MODE.NONE) {
            buf.append("Proxy-Authorization: ");
            String method = post ? "POST" : "GET";
            buf.append(_authState.getAuthHeader(method, urlToSend));
            buf.append("\r\n");
        }
        buf.append("Connection: close\r\n\r\n");
        if (_postData != null)
            buf.append(_postData);
        // _postBinaryData will be appended by caller
        if (_log.shouldDebug())
            _log.debug("Request:\n" + buf.toString().trim());
        return buf.toString();
    }

    /**
     * <p>After fetch, the received value from the server, or null if none.
     * Before fetch, and after some errors, may be the value passed in the constructor.
     *
     * @return the ETag from the server's response, or null if none was sent
     */
    public String getEtag() {
        return _etag;
    }

    /**
     * <p>After fetch, the received value from the server, or null if none.
     * Before fetch, and after some errors, may be the value passed in the constructor.
     *
     * @return the last modified date
     */
    public String getLastModified() {
        return _lastModified;
    }

    /**
     * <p>Whether the server returned 304.
     * @return true if the server returned 304
     */
    public boolean getNotModified() {
        return _notModified;
    }

    /**
     * <p>After fetch, the received value from the server, or null if none.
     *
     * @return the content type
     */
    public String getContentType() {
        return _contentType;
    }

    /**
     * <p>Show the Server field.
     *
     * @return the Server header from the response, or null if none was sent
     * @since 0.9.47
     */
    public String getServer() {
        return _server;
    }

    /**
     * <p>Show the Content-Language field.
     *
     * @return the content language
     * @since 0.9.47
     */
    public String getContentLanguage() {
        if (_contentLanguage != null && _contentLanguage.equals("und"))
            return "";
        else
            return _contentLanguage;
    }

    /**
     * <p>Show the Transfer-Encoding field.
     *
     * @return the transfer encoding
     * @since 0.9.47
     */
    public String getTransferEncoding() {
        return _transferEncoding;
    }

    /**
     * <p>Show the Content-Encoding field.
     *
     * @return the content encoding
     * @since 0.9.47
     */
    public String getContentEncoding() {
        return _contentEncoding;
    }

    /**
     * <p>Show the Cache-Control field.
     *
     * @return the cache control
     * @since 0.9.47
     */
    public String getCacheControl() {
        return _cacheControl;
    }

    /**
     * <p>Show the Accept-Ranges field.
     *
     * @return the accept ranges
     * @since 0.9.47
     */
    public String getAcceptRanges() {
        return _acceptRanges;
    }

    /**
     * <p>Show the Expires field.
     *
     * @return the expiry date
     * @since 0.9.47
     */
    public String getExpiryDate() {
        return _expiryDate;
    }

    /**
     * <p>Show the Set-Cookie field.
     *
     * @return the Set-Cookie header from the response, or null if none was sent
     * @since 0.9.47
     */
    public String getCookie() {
        return _cookie;
    }

    /**
     * <p>Referrer-Policy header.
     * @return the referrer policy, or null
     */
    public String getReferrerPolicy() {
        return _referrerPolicy;
    }

    /**
     * <p>Vary header.
     * @return the vary value, or null
     */
    public String getVary() {
        return _vary;
    }

    /**
     * <p>X-Frame-Options header.
     * @return the frame options, or null
     */
    public String getXframeOptions() {
        return _xframeOptions;
    }

    /**
     * <p>Content-Security-Policy header.
     * @return the CSP value, or null
     */
    public String getCSP() {
        return _csp;
    }

    /**
     * <p>X-XSS-Protection header.
     * @return the XSS protection value, or null
     */
    public String getXSSProtection() {
        return _xssProtection;
    }

    /**
     * <p>X-Content-Type-Options header.
     * @return the content type options, or null
     */
    public String getXContentTypeOptions() {
        return _xContentTypeOptions;
    }

    /**
     * <p>X-Powered-By header.
     * @return the powered-by value, or null
     */
    public String getXPoweredBy() {
        return _xPoweredBy;
    }

    /**
     * <p>The response size limit this fetch was created with. Subclasses that run
     * their own read loop have to enforce it themselves.
     *
     * @return the limit in bytes, -1 for unlimited
     * @since 0.9.72+
     */
    protected final long getMaxSize() {
        return _maxSize;
    }

    /**
     * <p>Checks one freshly-read chunk of the response against the size ceiling this
     * fetch was created with. Enforced as the body arrives, so an oversized or
     * gzip-bombed response is stopped before it is written out or fills the disk.
     * The count handed in is whatever this fetch is bounding, the bytes off the
     * socket or the bytes a decompressor expanded, which is why the ceiling has to
     * be checked on both.
     *
     * @param maxSize the ceiling in bytes, -1 for unlimited
     * @param transferred bytes already written before this chunk
     * @param read bytes in this chunk
     * @throws IOException if this chunk takes the total past the ceiling
     * @since 0.9.72+
     */
    protected static void checkSizeLimit(long maxSize, long transferred, int read) throws IOException {
        if (maxSize > -1 && transferred + read > maxSize)
            throw new IOException("Bytes transferred " + (transferred + read) +
                                  " violates maximum of " + maxSize + " bytes");
    }

    /**
     * <p>Copy a stream as far as the response size ceiling allows. Used for the
     * inflated side of a gzipped response, where the bytes that arrived say nothing
     * about the bytes that come out, so the ceiling has to be counted here too.
     *
     * @param in the stream to read, already inflated
     * @param out where the bytes are written
     * @param maxSize the ceiling in bytes, -1 for unlimited
     * @return how many bytes were written
     * @throws IOException if a chunk takes the total past the ceiling, or either
     *                     stream reports one
     * @since 0.9.72+
     */
    static long copyBounded(InputStream in, OutputStream out, long maxSize) throws IOException {
        byte[] buf = new byte[GUNZIP_BUFFER_SIZE];
        long written = 0;
        int read;
        while ((read = in.read(buf)) != -1) {
            checkSizeLimit(maxSize, written, read);
            out.write(buf, 0, read);
            written += read;
        }
        return written;
    }

    /**
     * <p>The server response (200, etc).
     *
     * @return -1 if invalid, or if the proxy never responded,
     *         or if no proxy was used and the server never responded.
     *         If a non-proxied request partially succeeded - a redirect
     *         followed by a fail, or a partial fetch followed by a fail -
     *         this will be the last status code received.
     *         Note that fetch() may return false even if this returns 200.
     *
     * @since 0.8.8
     */
    public int getStatusCode() {
        return _responseCode;
    }

    /**
     * <p>The server text ("OK", "Not Found",  etc).
     * Note that the text may contain % encoding.
     *
     * @return null if invalid, or if the proxy never responded,
     *         or if no proxy was used and the server never responded.
     *         If a non-proxied request partially succeeded - a redirect
     *         followed by a fail, or a partial fetch followed by a fail -
     *         this will be the last status text received.
     *         Note that fetch() may return false even if this returns "OK".
     *
     * @since 0.9.9
     */
    public String getStatusText() {
        return _responseText;
    }

    /**
     * <p>Combined server status message e.g. "200 OK".
     * @return the status string
     */
    public String getStatus() {
        StringBuilder buf = new StringBuilder(64);
        buf.append(_responseCode);
        if (_responseText != null) {
            buf.append(' ');
            buf.append(_responseText);
        }
        return buf.toString();
    }

    /**
     * <p>If called (before calling fetch()),
     * data from the server or proxy will be written to the
     * output file or stream even on an error response code (4xx, 5xx, etc).
     * The error data will only be written if no previous data was written
     * on an earlier try.
     * Caller must of course check {@link #getStatusCode()} or the
     * fetch() return value.
     *
     * @since 0.8.8
     */
    public void setWriteErrorToOutput() {
        _shouldWriteErrorToOutput = true;
    }

    /**
     * <p>Add an extra header to the request.
     * Must be called before fetch().
     * Not supported by EepHead.
     * As of 0.9.10, If name is User-Agent, this will replace the default User-Agent header.
     * As of 0.9.14, If name is If-None-Match or If-Modified-Since,
     * this will replace the etag or last-modified value given in the constructor.
     * Note that headers may be subsequently modified or removed in the I2PTunnel HTTP Client proxy.
     * <p>
     * In proxied SSLEepGet, these headers are sent to the remote server, NOT the proxy.
     *
     * @param name header name
     * @param value header value
     */
    public void addHeader(String name, String value) {
        if (_extraHeaders == null)
            _extraHeaders = new ArrayList<>();
        _extraHeaders.add(name + ": " + value);
    }

    /**
     * <p>Add basic authorization header for the proxy.
     * Only added if the request is going through a proxy.
     * Must be called before fetch().
     *
     * @param userName username offered in the proxy's Basic or Digest challenge
     * @param password the matching password, or null if the challenge offers none
     */
    public void addAuthorization(String userName, String password) {
        if (_shouldProxy) {
            // Could only do this for Basic
            // Now we always wait for the 407, in the hope we can use Digest
            //addHeader("Proxy-Authorization",
            //          "Basic " + Base64.encode(DataHelper.getUTF8(userName + ':' + password), true));  // true = use standard alphabet
            if (_authState != null)
                throw new IllegalStateException();
            _authState = new AuthState(userName, password);
        }
    }

    /**
     * <p>Set post data (string body).
     * Must be called before fetch().
     *
     * @param contentType Content-Type header value
     * @param data the request body, sent verbatim after the headers
     * @throws IllegalStateException if already set
     */
    protected void setPostData(String contentType, String data) {
        if (_postData != null || _postBinaryData != null || _postDataFile != null)
            throw new IllegalStateException();
        addHeader("Content-Type", contentType);
        _postData = data;
    }

    /**
     * <p>Set post data (file body).
     * Must be called before fetch().
     *
     * @param contentType Content-Type header value
     * @param data file containing POST body
     * @throws IllegalStateException if already set
     */
    protected void setPostData(String contentType, File data) {
        if (_postData != null || _postBinaryData != null || _postDataFile != null)
            throw new IllegalStateException();
        addHeader("Content-Type", contentType);
        _postDataFile = data;
    }

    /**
     * <p>Set post data (binary body).
     * Must be called before fetch().
     *
     * @param contentType Content-Type header value
     * @param data POST body bytes
     * @throws IllegalStateException if already set
     */
    protected void setPostData(String contentType, byte[] data) {
        if (_postData != null || _postBinaryData != null || _postDataFile != null)
            throw new IllegalStateException();
        addHeader("Content-Type", contentType);
        _postBinaryData = data;
    }

    /**
     * <p>Parse the args in an authentication header.
     * <p>
     * Modified from LoadClientAppsJob.
     * All keys are mapped to lower case.
     * Double quotes around values are stripped.
     * Ref: RFC 2617
     * <p>
     * Public for I2PTunnelHTTPClientBase; use outside of tree at own risk, subject to change or removal.
     *
     * @param args non-null, starting after "Digest " or "Basic "
     * @return parsed key-value pairs
     */
    public static Map<String, String> parseAuthArgs(String args) {
        Map<String, String> rv = new HashMap<>(8);
        char[] data = args.toCharArray();
        StringBuilder buf = new StringBuilder(32);
        boolean isQuoted = false;
        String key = null;
        for (int i = 0; i < data.length; i++) {
            switch (data[i]) {
                case '"':
                    if (isQuoted) {
                        // keys never quoted
                        if (key != null) {
                            rv.put(key, buf.toString().trim());
                            key = null;
                        }
                        buf.setLength(0);
                    }
                    isQuoted = !isQuoted;
                    break;

                case ' ':
                case '\r':
                case '\n':
                case '\t':
                case ',':
                    // whitespace - if we're in a quoted section, keep this as part of the quote,
                    // otherwise use it as a delim
                    if (isQuoted) {
                        buf.append(data[i]);
                    } else {
                        if (key != null) {
                            rv.put(key, buf.toString().trim());
                            key = null;
                        }
                        buf.setLength(0);
                    }
                    break;

                case '=':
                    if (isQuoted) {
                        buf.append(data[i]);
                    } else {
                        key = buf.toString().trim().toLowerCase(Locale.US);
                        buf.setLength(0);
                    }
                    break;

                default:
                    buf.append(data[i]);
                    break;
            }
        }
        if (key != null)
            rv.put(key, buf.toString().trim());
        return rv;
    }

    /**
     * <p>Authentication mode enumeration.
     */
    protected enum AUTH_MODE {
        /** <p>No authentication. */
        NONE,
        /** <p>Basic authentication. */
        BASIC,
        /** <p>Digest authentication. */
        DIGEST,
        /** <p>Unknown authentication scheme. */
        UNKNOWN
    }

    /**
     * <p>Manage the authentication parameters
     * Ref: RFC 2617
     * Supports both Basic and Digest, however i2ptunnel HTTP proxy
     * has migrated all previous Basic support to Digest.
     *
     * @since 0.9.12
     */
    protected class AuthState {
        /** <p>The proxy user name. */
        private final String username;
        /** <p>The proxy password. */
        private final String password;
        /**
         * <p>Auth mode as received in the 407 response.
         */
        public AUTH_MODE authMode = AUTH_MODE.NONE;
        /**
         * <p>The authentication challenge received in the 407 response,
         * after the mode string.
         */
        private String authChallenge;
        /**
         * <p>Whether the auth header has been sent.
         */
        public boolean authSent;
        /** <p>Nonce count sent in the digest response. */
        private int nonceCount;
        /** <p>Client nonce sent in the digest response. */
        private String cnonce;
        /** <p>Parameters parsed from the auth challenge. */
        private Map<String, String> args;

        /**
         * <p>Create the auth state with the given credentials.
         *
         * @param user the username from the proxy's 407 challenge
         * @param pw the matching password from that challenge
         */
        public AuthState(String user, String pw) {
            username = user;
            password = pw;
        }

        /**
         * <p>May be called multiple times, save the best one.
         * @param auth challenge string from 407 response
         */
        public void setAuthChallenge(String auth) {
            String authLC = auth.toLowerCase(Locale.US);
            if (authLC.startsWith("basic ")) {
                // better than anything but DIGEST
                if (authMode != AUTH_MODE.DIGEST) {
                    // use standard alphabet
                    authMode = AUTH_MODE.BASIC;
                    authChallenge = auth.substring(6);
                    args = parseAuthArgs(authChallenge);
                }
            } else if (authLC.startsWith("digest ")) {
                // RFC 7616 take the first one that we support
                if (authMode != AUTH_MODE.DIGEST) {
                    String ac = auth.substring(7);
                    Map<String, String> aargs = parseAuthArgs(ac);
                    String algo = aargs.get("algorithm");
                    if (algo != null) {
                        algo = algo.toLowerCase(Locale.US);
                        if (!algo.equals("sha-256") && !algo.equals("md5")) {
                            if (_log.shouldWarn())
                                _log.warn("Unsupported auth algorithm " + algo);
                            return;
                        }
                    }
                    authMode = AUTH_MODE.DIGEST;
                    authChallenge = ac;
                    args = aargs;
                } else {
                    if (_log.shouldDebug())
                        _log.debug("Ignoring auth algorithm " + auth);
                }
            } else {
                // better than NONE only
                if (authMode == AUTH_MODE.NONE) {
                    authMode = AUTH_MODE.UNKNOWN;
                    authChallenge = null;
                    args = null;
                }
            }
            nonceCount = 0;
        }

        /**
         * <p>Build the Authorization header for the given request.
         *
         * @param method the HTTP method of the request being authorized
         * @param uri the request target, needed for the digest A2 hash
         * @return the auth header
         * @throws IOException if the digest challenge is missing or unusable, or if the proxy
         *                     asked for an authentication mode this client does not implement
         */
        public String getAuthHeader(String method, String uri) throws IOException {
            switch (authMode) {
                case BASIC:
                    authSent = true;
                    // use standard alphabet
                    return "Basic " +
                           Base64.encode(DataHelper.getUTF8(username + ':' + password), true);

                case DIGEST:
                    if (authChallenge == null)
                        throw new IOException("Bad proxy auth response");
                    Map<String, String> outArgs = generateAuthArgs(method, uri);
                    if (outArgs == null)
                        throw new IOException("Bad proxy auth response");
                    StringBuilder buf = new StringBuilder(256);
                    buf.append("Digest");
                    for (Map.Entry<String, String> e : outArgs.entrySet()) {
                        buf.append(' ').append(e.getKey()).append('=').append(e.getValue());
                    }
                    authSent = true;
                    return buf.toString();

                default:
                    throw new IOException("Unknown proxy auth type " + authChallenge);
            }
        }

        /**
         * <p>Generate the digest authentication parameters
         * Ref: RFC 2617.
         *
         * @param method the HTTP method of the request being authorized
         * @param uri the request target, hashed into the A2 value
         * @return the digest parameter names mapped to their already-quoted values
         * @throws IOException if the challenge carried no realm or no nonce
         * @since 0.9.12 modified from {@link net.i2p.i2ptunnel.I2PTunnelHTTPClientBase#validateDigest}
         */
        public Map<String, String> generateAuthArgs(String method, String uri) throws IOException {
            Map<String, String> rv = new HashMap<>(12);
            String realm = args.get("realm");
            String nonce = args.get("nonce");
            String qop = args.get("qop");
            String opaque = args.get("opaque");
            // RFC 7616
            String algorithm = args.get("algorithm");
            boolean isSHA256 = false;
            if (algorithm == null)
                algorithm = "MD5";
            else
                isSHA256 = algorithm.toLowerCase(Locale.US).equals("sha-256");
            rv.put("algorithm", algorithm);
            //String stale = args.get("stale");
            if (realm == null || nonce == null) {
                if (_log.shouldInfo())
                    _log.info("Bad digest request: " + DataHelper.toString(args));
                throw new IOException("Bad auth response");
            }
            rv.put("username", '"' + username + '"');
            rv.put("realm", '"' + realm + '"');
            rv.put("nonce", '"' + nonce + '"');
            rv.put("uri", '"' + uri + '"');
            if (opaque != null)
                rv.put("opaque", '"' + opaque + '"');
            String kdMiddle;
            if ("auth".equals(qop)) {
                rv.put("qop", "\"auth\"");
                if (cnonce == null) {
                    byte[] rand = new byte[5];
                    _context.random().nextBytes(rand);
                    cnonce = Base32.encode(rand);
                }  // else reuse on redirect
                rv.put("cnonce", '"' + cnonce + '"');
                String nc = lc8hex(++nonceCount);
                rv.put("nc", nc);
                kdMiddle = ':' + nc + ':' + cnonce + ':' + qop;
            } else {
                kdMiddle = "";
            }

            // get H(A1)
            String a1 = username + ':' + realm + ':' + password;
            String ha1 = isSHA256 ? PasswordManager.sha256Hex(a1) : PasswordManager.md5Hex(a1);
            // get H(A2)
            String a2 = method + ':' + uri;
            String ha2 = isSHA256 ? PasswordManager.sha256Hex(a2) : PasswordManager.md5Hex(a2);
            // response
            String kd = ha1 + ':' + nonce + kdMiddle + ':' + ha2;
            rv.put("response", '"' + (isSHA256 ? PasswordManager.sha256Hex(kd) : PasswordManager.md5Hex(kd)) + '"');
            return rv;
        }

        /**
         * <p>Get the username these credentials were built with, as supplied to
         * {@link #AuthState(String, String)} or the -u command line option.
         *
         * @return the username the proxy credentials were parsed from
         * @since 0.9.33
         */
        public String getUsername() { return username; }

        /**
         * <p>Get the password these credentials were built with. It is retained in
         * clear here because the digest response has to be recomputed on every
         * 407 challenge, and is never written to the log.
         *
         * @return the password the proxy credentials were parsed from
         * @since 0.9.33
         */
        public String getPassword() { return password; }
    }

    /**
     * <p>Low 8 hex digits of the nonce.
     *
     * @param nc the nonce value to format
     * @return 8 hex chars, lower case, e.g. 00000001
     * @since 0.8.10
     */
    private static String lc8hex(int nc) {
        StringBuilder buf = new StringBuilder(8);
        for (int i = 28; i >= 0; i -= 4) {
            int v = (nc >> i) & 0xf;
            if (v < 10)
                buf.append((char) (v + '0'));
            else
                buf.append((char) (v + 'a' - 10));
        }
        return buf.toString();
    }

    /**
     * <p>Decompressor thread.
     * Copied / modified from i2ptunnel HTTPResponseOutputStream (GPL).
     *
     * @since 0.8.10
     */
    protected class Gunzipper implements Runnable {
        /** <p>Stream the raw data is read from. */
        private final InputStream _inRaw;
        /** <p>Stream the data is written to. */
        private final OutputStream _out;

        /**
         * <p>Wrap the raw compressed input and the decompressed output.
         *
         * @param in raw (compressed) input
         * @param out where the inflated bytes are written
         */
        public Gunzipper(InputStream in, OutputStream out) {
            _inRaw = in;
            _out = out;
        }

        /**
         * <p>Decompress the raw input stream to the output stream, stopping at the
         * response size ceiling. That ceiling has to be applied here as well as to
         * the bytes off the socket: a gzip member inside a small compressed body
         * expands to whatever its author chose, so the transport count says nothing
         * about how much lands in the file - a gigabyte of zeros fits in a few
         * kilobytes of gzip.
         */
        @Override
        public void run() {
            ReusableGZIPInputStream in = ReusableGZIPInputStream.acquire();
            try {
                // blocking
                in.initialize(_inRaw);
                copyBounded(in, _out, getMaxSize());
            } catch (IOException ioe) {
                _decompressException = ioe;
                if (_log.shouldWarn())
                    _log.warn("[Eepget] Decompressing the response from " + hostLabel(_url) +
                              " failed -> " + formatSize(in.getTotalRead()) +
                              " compressed * " + formatSize(in.getTotalExpanded()) + " expanded" +
                              "\n* URL: " + pathLabel(_url) + Log.errorWords(ioe));
            } catch (OutOfMemoryError oom) {
                _decompressException = new IOException("Out of memory decompressing the response");
                _log.error("[Eepget] Decompressing the response from " + hostLabel(_url) +
                           " ran out of memory -> Aborting the fetch" +
                           "\n* URL: " + pathLabel(_url), oom);
            } finally {
                if (_out != null) try {
                        _out.close();
                    } catch (IOException ioe) { /* ignored */ }
                ReusableGZIPInputStream.release(in);
            }
        }
    }
}
