package net.i2p.router.networkdb.reseed;

import java.io.BufferedOutputStream;
import java.io.File;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.URI;
import java.net.URISyntaxException;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.Iterator;
import java.util.List;
import java.util.Locale;
import java.util.regex.*;
import net.i2p.crypto.SU3File;
import net.i2p.data.DataHelper;
import net.i2p.data.Hash;
import net.i2p.data.router.RouterInfo;
import net.i2p.router.RouterClock;
import net.i2p.router.RouterContext;
import net.i2p.router.util.EventLog;
import net.i2p.util.EepGet;
import net.i2p.util.FileUtil;
import net.i2p.util.I2PAppThread;
import net.i2p.util.Log;
import net.i2p.util.PortMapper;
import net.i2p.util.RFC822Date;
import net.i2p.util.SSLEepGet;
import net.i2p.util.SecureDirectory;
import net.i2p.util.SecureFileOutputStream;
import net.i2p.util.SystemVersion;
import net.i2p.util.Translate;

/**
 * <p>Reseed handler that fetches router infos from configured seed URLs.
 * Uses the built-in URL list unless "{@code i2p.reseedURL}" is overridden.
 * Writes results to ./netDb/. Logs to console, router log, and wrapper log.
 * <p>
 * Moved from ReseedHandler in routerconsole; see {@link ReseedChecker} for additional validation.
 */
public class Reseeder {
    /** <p>The router context. */
    private final RouterContext _context;
    /** <p>Logger for reseeding. */
    private final Log _log;
    /** <p>Checker watching for reseed updates. */
    private final ReseedChecker _checker;

    /**
     * <p>Largest SU3 download accepted, in bytes. Package-visible so the reseed
     * tests can pin that the HTTPS path is capped with the same ceiling as HTTP.
     *
     * @since 0.9.72+
     */
    static final long MAX_SU3_RESPONSE_SIZE = 1024 * 1024L;

    /**
     * <p>How long one reseed URL gets for its response status line and headers, in
     * ms. Shorter than EepGet's own 90 s connect timeout because a reseed tries
     * several hosts in sequence and a silent one must not hold the whole attempt.
     * Package-visible so the reseed tests can pin the budget ordering.
     *
     * @since 0.9.72+
     */
    static final int RESEED_HEADER_TIMEOUT = 45 * 1000;

    /**
     * <p>How long one reseed URL gets in total, headers and body, in ms. A 1 MB SU3
     * over a slow tunnel fits well inside this; a host that stalls past it is
     * dropped and the next URL is tried.
     * Package-visible so the reseed tests can pin the budget ordering.
     *
     * @since 0.9.72+
     */
    static final int RESEED_TOTAL_TIMEOUT = 5 * 60 * 1000;

    /**
     * <p>How long a reseed host may go without sending any byte, in ms.
     * Package-visible so the reseed tests can pin the budget ordering.
     *
     * @since 0.9.72+
     */
    static final int RESEED_INACTIVITY_TIMEOUT = 30 * 1000;
    /** <p>Limit per host to avoid getting stuck on one that is seriously overloaded. */
    private static final long MAX_FILE_AGE = 3*24*60*60*1000L;
    /** <p>Don't disable this! */
    private static final boolean ENABLE_SU3 = true;
    /** <p>If false, use SU3 only; disable fallback to directory index and individual dat files. */
    private static final int MIN_RI_WANTED = 800;
    /** <p>Reseed URLs required before downloading. */
    private static final int MIN_RESEED_SERVERS = 12;
    /** <p>URL parameter carrying the network id. */
    private static final String NETID_PARAM = "?netid=";

    /**
     * <p>NOTE - URLs that are in both the standard and SSL groups must use the same hostname,
     * so the reseed process will not download from both.
     * Ports are supported as of 0.9.14.
     * <p>
     * NOTE - Each seedURL must be a directory, it must end with a '/',
     * it can't end with 'index.html', for example. Both because of how individual file
     * URLs are constructed, and because SSLEepGet doesn't follow redirects.
     */
    public static final String DEFAULT_SEED_URL = ""; // Disable due to misconfiguation (ticket #1466)

    /**
     * <p>The I2P reseed servers are managed by backup (backup@mail.i2p).
     * Please contact him for support, change requests, or issues.
     * See also the reseed forum http://zzz.i2p/forums/18
     * and the reseed setup and testing guide
     * https://i2p.net/en/docs/guides/reseed-server/
     * <p>
     * All supported reseed hosts need a corresponding reseed (SU3)
     * signing certificate installed in the router.
     * <p>
     * All supported reseed hosts with selfsigned SSL certificates
     * need the corresponding SSL certificate installed in the router.
     * <p>
     * While this implementation supports SNI, others may not, so
     * SNI requirements are noted.
     *
     * @since 0.8.2
     */
    public static final String DEFAULT_SSL_SEED_URL =
        //
        // https url:port, ending with "/"                    certificates/reseed/                 certificates/ssl/                 notes
        // ----------------------------------                 ---------------------------------    ------------------------------    --------------------------
        "https://cubicchaos.net:8443/"              + ',' +   // unixeno_at_cubicchaos.net.crt     cubicchaos.net.crt
        "https://i2p.diyarciftci.xyz/"              + ',' +   // diyarciftci_at_protonmail.com.crt CA                                Java 8+
        "https://i2p.novg.net/"                     + ',' +   // igor_at_novg.net.crt              CA                                Java 8+
        "https://i2pseed.creativecowpat.net:8443/"  + ',' +   // creativecowpat_at_mail.i2p.crt    i2pseed.creativecowpat.net.crt    Java 7+
        "https://reseed-fr.i2pd.xyz/"               + ',' +   // r4sas-reseed_at_mail.i2p.crt      CA
        "https://reseed.i2pgit.org/"                + ',' +   // hankhill19580_at_gmail.com.crt    CA                                Java 8+
        "https://reseed-pl.i2pd.xyz/"               + ',' +   // r4sas-reseed_at_mail.i2p.crt      CA
        "https://reseed.sahil.world/"               + ',' +   // sahil_at_mail.i2p.crt             CA
        "https://reseed.stormycloud.org/"           + ',' +   // admin_at_stormycloud.org.crt      CA
        "https://reseed2.i2p.net/"                  + ',' +   // echelon3_at_mail.i2p.crt          CA
        "https://spiral.likogan.dev/"               + ',' +   // admin_at_likogan.dev.crt          CA
        "https://www2.mk16.de/";                              // i2p-reseed_at_mk16.de.crt         CA

    /** <p>Name of the downloaded reseed file. */
    private static final String SU3_FILENAME = "i2pseeds.su3";

    /** <p>Host for the HTTP proxy used during reseed. */
    public static final String PROP_PROXY_HOST = "router.reseedProxyHost";
    /** <p>Port for the HTTP proxy used during reseed. */
    public static final String PROP_PROXY_PORT = "router.reseedProxyPort";
    /** <p>If true, route reseed fetches through the HTTP proxy. */
    public static final String PROP_PROXY_ENABLE = "router.reseedProxyEnable";
    /** <p>If true, do not attempt SSL when fetching a reseed URL. */
    public static final String PROP_SSL_DISABLE = "router.reseedSSLDisable";
    /** <p>If true, only fetch reseed URLs over SSL. */
    public static final String PROP_SSL_REQUIRED = "router.reseedSSLRequired";
    /** <p>Comma-separated list of reseed URLs to try in order. */
    public static final String PROP_RESEED_URL = "i2p.reseedURL";
    /** <p>Username for HTTP proxy authentication. */
    public static final String PROP_PROXY_USERNAME = "router.reseedProxy.username";
    /** <p>Password for HTTP proxy authentication. */
    public static final String PROP_PROXY_PASSWORD = "router.reseedProxy.password";
    /** <p>If true, enable HTTP proxy authentication. */
    public static final String PROP_PROXY_AUTH_ENABLE = "router.reseedProxy.authEnable";
    /** <p>Host for the SSL proxy used during reseed. */
    public static final String PROP_SPROXY_HOST = "router.reseedSSLProxyHost";
    /** <p>Port for the SSL proxy used during reseed. */
    public static final String PROP_SPROXY_PORT = "router.reseedSSLProxyPort";
    /** <p>If true, enable SSL proxy for reseed. */
    public static final String PROP_SPROXY_ENABLE = "router.reseedSSLProxyEnable";
    /** <p>Username for SSL proxy authentication. */
    public static final String PROP_SPROXY_USERNAME = "router.reseedSSLProxy.username";
    /** <p>Password for SSL proxy authentication. */
    public static final String PROP_SPROXY_PASSWORD = "router.reseedSSLProxy.password";
    /** <p>If true, enable SSL proxy authentication. */
    public static final String PROP_SPROXY_AUTH_ENABLE = "router.reseedSSLProxy.authEnable";
    /** <p>Type of SSL proxy to use, e.g. HTTP or SOCKS. */
    public static final String PROP_SPROXY_TYPE = "router.reseedSSLProxyType";
    /** <p>If true, skip reseeding entirely. */
    public static final String PROP_DISABLE = "router.reseedDisable";

    /** <p>Filename prefix of router infos. */
    private static final String ROUTERINFO_PREFIX = "routerInfo-";
    /** <p>Filename suffix of router infos. */
    private static final String ROUTERINFO_SUFFIX = ".dat";
    /** <p>Matches a parenthesised comment in a reseed URL list. */
    private static final Pattern PAREN_PATTERN = Pattern.compile("\\([^)]*\\)");
    /** <p>Matches a signature verification failure line. */
    private static final Pattern VERIFY_FAIL_PATTERN = Pattern.compile("verification failed for .*");
    /** <p>Splits the reseed URL list entries. */
    private static final Pattern URL_SPLIT_PATTERN = Pattern.compile("[ ,]+");

    /** <p>The proxy types a reseed fetch can be configured to use. */
    private static final String RESEED_PROXY_TYPES = "HTTP, SOCKS4, SOCKS5, INTERNAL, NONE";

    /**
     * <p>Resolves the configured reseed proxy type to one the fetch can actually use.
     * <p>
     * {@code SSLEepGet.ProxyType} has seven values and a reseed can use five of them.
     * HTTPS and TRANSPARENT are the other two, and neither is a choice a reseed can
     * make: {@link SSLEepGet} throws "Unsupported proxy type" for both from its
     * connect switch, so every reseed URL fails with that one line and no reseed
     * happens. A name that is not one of the seven is worse: {@link Enum#valueOf}
     * throws out of the reseed request itself, and the operator sees "Reseed failed
     * to start" over a stack trace naming neither the property nor the value. Both
     * come from a hand-typed router.config line - the reseed config page has no
     * control for this property - so both are resolved here to HTTP, the default and
     * the type the same host and port work with.
     *
     * @param configured the raw {@link #PROP_SPROXY_TYPE} value, null or empty for the
     *                   default
     * @return the type to fetch with, never null, never HTTPS or TRANSPARENT
     * @since 0.9.72+
     */
    static SSLEepGet.ProxyType reseedProxyType(String configured) {
        if (configured == null || configured.trim().isEmpty())
            return SSLEepGet.ProxyType.HTTP;
        SSLEepGet.ProxyType type;
        try {
            type = SSLEepGet.ProxyType.valueOf(configured.trim().toUpperCase(Locale.US));
        } catch (IllegalArgumentException e) {
            return SSLEepGet.ProxyType.HTTP;
        }
        switch (type) {
            case HTTPS:
            case TRANSPARENT:
                return SSLEepGet.ProxyType.HTTP;
            default:
                return type;
        }
    }

    /**
     * <p>Whether {@link #reseedProxyType(String)} had to replace what was configured,
     * i.e. whether the substitution is worth a log line.
     * <p>
     * An unset property is the documented HTTP default, not a bad value, and this
     * runs on every reseed - reporting it would put a warning in the log of every
     * router that has SSL proxying enabled and never typed the property.
     *
     * @param configured the raw {@link #PROP_SPROXY_TYPE} value, may be null
     * @param resolved the type that will be used, never null
     * @return true to say that the configured value was not used
     * @since 0.9.72+
     */
    static boolean proxyTypeWasReplaced(String configured, SSLEepGet.ProxyType resolved) {
        return configured != null && !configured.trim().isEmpty() &&
               !resolved.name().equals(configured.trim().toUpperCase(Locale.US));
    }

    /**
     * <p>Holds context and checker references for reseed operations.
     *
     * @param ctx the router context
     * @param rc  status and error reporting
     */
    Reseeder(RouterContext ctx, ReseedChecker rc) {
        _context = ctx;
        _log = ctx.logManager().getLog(Reseeder.class);
        _checker = rc;
    }

    /**
     * <p>Start a reseed using the default reseed URLs.
     * Supports su3 and directories.
     * Threaded, nonblocking.
     */
    void requestReseed() {
        ReseedRunner reseedRunner = new ReseedRunner();
        // Set to daemon so it doesn't hang a shutdown
        Thread reseed = new I2PAppThread(reseedRunner, "Reseed", true);
        reseed.start();
    }

    /**
     * <p>Start a reseed from a single zip or su3 URL only.
     * Threaded, nonblocking.
     *
     * @param url the zip or su3 resource to fetch; must end with .zip or .su3
     * @throws IllegalArgumentException if it doesn't end with zip or su3
     * @since 0.9.19
     */
    void requestReseed(URI url) throws IllegalArgumentException {
        ReseedRunner reseedRunner = new ReseedRunner(url);
        // Set to daemon so it doesn't hang a shutdown
        Thread reseed = new I2PAppThread(reseedRunner, "Reseed", true);
        reseed.start();
    }

    /**
     * <p>Start a reseed from a zip or su3 input stream.
     * Blocking, inline. Should be fast.
     * This will close the stream.
     *
     * @param in the stream to read the zip or su3 data from; it is closed by this call
     * @return number of valid routerinfos imported
     * @throws IOException on most errors
     * @since 0.9.19
     */
    int requestReseed(InputStream in) throws IOException {
        _checker.setError("");
        _checker.setStatus(_t("Reseeding from file") + "&hellip;");
        byte[] su3Magic = DataHelper.getASCII(SU3File.MAGIC);
        byte[] zipMagic = new byte[] { 0x50, 0x4b, 0x03, 0x04 };
        int len = Math.max(su3Magic.length, zipMagic.length);
        byte[] magic = new byte[len];
        File tmp =  null;
        try {
            DataHelper.read(in, magic);
            boolean isSU3;
            if (DataHelper.eq(magic, 0, su3Magic, 0, su3Magic.length)) {isSU3 = true;}
            else if (DataHelper.eq(magic, 0, zipMagic, 0, zipMagic.length)) {isSU3 = false;}
            else {throw new IOException("Not a zip or su3 file");}
            tmp =  new File(_context.getTempDir(), "manualreseeds-" + _context.random().nextInt() + (isSU3 ? ".su3" : ".zip"));
            try (OutputStream out = new BufferedOutputStream(new SecureFileOutputStream(tmp))) {
                out.write(magic);
                DataHelper.copy(in, out);
            }
            int[] stats;
            ReseedRunner reseedRunner = new ReseedRunner();
            // Inline extraction (no new thread)
            if (isSU3) {stats = reseedRunner.extractSU3(tmp);}
            else {stats = reseedRunner.extractZip(tmp);}
            int fetched = stats[0];
            int errors = stats[1];
            if (fetched <= 0) {throw new IOException("No seeds extracted");}
            if (errors <= 0) {_checker.setStatus(_t("Imported {0} router infos.", fetched));}
            else {_checker.setStatus(_t("Imported {0} router infos ({1} errors).", fetched, errors));}
            if (_log.shouldWarn())
                _log.warn("Reseed acquired " + fetched + " RouterInfos from file with " + errors + " errors");
            if (fetched > 0) {_context.router().eventLog().addEvent(EventLog.RESEED, "imported " + fetched + " RouterInfos from file");}
            return fetched;
        } finally {
            try {in.close();}
            catch (IOException ioe) { /* ignored */ }
            if (tmp != null && !tmp.delete() && _log.shouldWarn())
                _log.warn("Failed to delete temp file " + tmp.getName());
        }
    }

    /**
     * <p>Whether the current JVM supports Server Name Indication (SNI).
     * True for Java 7+ and Android 2.3+ (API 9).
     * Not guaranteed on all platforms, e.g. FreeBSD:
     * https://bugs.freebsd.org/bugzilla/show_bug.cgi?id=201446
     *
     * @return true if SNI is supported
     * @since 0.9.20
     */
    private static boolean isSNISupported() {return SystemVersion.isJava7() || SystemVersion.isAndroid();}

    /**
     * <p>Whether the configured https reseed proxy can carry proxy credentials at
     * all.
     * <p>
     * SOCKS 4 has no credential exchange: SSLEepGet refuses to connect through a
     * SOCKS 4 proxy when a user name and password are set, so turning on proxy
     * authentication with that proxy type stops reseeding without an answer from
     * any host. The reseed page offers the proxy type and the authentication
     * checkbox beside each other, so the combination is reported when it is
     * saved instead of failing at fetch time, an hour later and in the logs.
     *
     * @param proxyType the value of {@link #PROP_SPROXY_TYPE}, may be null
     * @param authEnabled whether proxy authentication was requested
     * @return true if authentication was asked of a proxy type that cannot use it
     * @since 0.9.72+
     */
    public static boolean proxyAuthUnsupported(String proxyType, boolean authEnabled) {
        return authEnabled && "SOCKS4".equalsIgnoreCase(proxyType);
    }

    /** <p>Runs one reseed download attempt. */
    private class ReseedRunner implements Runnable, EepGet.StatusListener {
        /** <p>True while this attempt is running. */
        private boolean _isRunning;
        /** <p>Proxy host for HTTP fetches. */
        private final String _proxyHost;
        /** <p>Proxy host for HTTPS fetches. */
        private final String _sproxyHost;
        /** <p>Proxy port for HTTP fetches. */
        private final int _proxyPort;
        /** <p>Proxy port for HTTPS fetches. */
        private final int _sproxyPort;
        /** <p>True to route HTTP fetches through the proxy. */
        private final boolean _shouldProxyHTTP;
        /** <p>True to route HTTPS fetches through the proxy. */
        private final boolean _shouldProxySSL;
        /** <p>Proxy type used for HTTPS fetches. */
        private final SSLEepGet.ProxyType _sproxyType;
        /** <p>SSL result of the fetch, for the stats. */
        private SSLEepGet.SSLState _sslState;
        /** <p>Nonzero once a reseed date was seen. */
        private int _gotDate;
        /** <p>When the current attempt started. */
        private long _attemptStarted;
        /** <p>Bytes per second for each SU3 download. */
        private final List<Long> _bandwidths;
        /** <p>Distinct reseed dates accepted per attempt. */
        private static final int MAX_DATE_SETS = 4;
        /** <p>The reseed URL being fetched. */
        private final URI _url;

        /**
         * <p>Start a reseed from the default URL list.
         */
        public ReseedRunner() {this(null);}

        /**
         * <p>
         * Start a reseed from this URL only, or null for trying one or more from the default list.
         *
         * @param url if non-null, must be a zip or su3 URL, NOT a directory
         * @throws IllegalArgumentException if it doesn't end with zip or su3
         * @since 0.9.19
         */
        public ReseedRunner(URI url) throws IllegalArgumentException {
            validateUrl(url);
            _url = url;
            _bandwidths = new ArrayList<>(4);

            boolean proxyEnabled = _context.getBooleanProperty(PROP_PROXY_ENABLE);
            _proxyHost = proxyEnabled ? _context.getProperty(PROP_PROXY_HOST) : null;
            _proxyPort = proxyEnabled ? _context.getProperty(PROP_PROXY_PORT, -1) : -1;
            _shouldProxyHTTP = isValidHostPort(_proxyHost, _proxyPort);

            boolean shouldProxySSL = _context.getBooleanProperty(PROP_SPROXY_ENABLE);
            if (shouldProxySSL) {
                SSLEepGet.ProxyType sproxyType = getProxyType();
                if (sproxyType == SSLEepGet.ProxyType.INTERNAL) {
                    _sproxyHost = "localhost";
                    _sproxyPort = _context.portMapper().getPort(PortMapper.SVC_HTTP_PROXY, 4444);
                } else {
                    _sproxyHost = _context.getProperty(PROP_SPROXY_HOST);
                    _sproxyPort = _context.getProperty(PROP_SPROXY_PORT, -1);
                }
                _shouldProxySSL = isValidHostPort(_sproxyHost, _sproxyPort);
                _sproxyType = _shouldProxySSL ? sproxyType : SSLEepGet.ProxyType.NONE;
            } else {
                _sproxyHost = null;
                _sproxyPort = -1;
                _shouldProxySSL = false;
                _sproxyType = SSLEepGet.ProxyType.NONE;
            }
        }

        /**
         * <p>Rejects a reseed URL that is not HTTPS.
         *
         * @param url the URL to validate
         */
        private void validateUrl(URI url) {
            if (url == null) return;
            String path = url.getPath();
            if (path == null || !(path.toLowerCase(Locale.US).endsWith(".zip") || path.toLowerCase(Locale.US).endsWith(".su3"))) {
                throw new IllegalArgumentException("Reseed URL must end with .zip or .su3");
            }
        }

        /**
         * <p>Checks the URL host and port are acceptable.
         *
         * @param host the URL host
         * @param port the URL port
         * @return true if the URL may be fetched
         */
        private boolean isValidHostPort(String host, int port) {
            return host != null && !host.isEmpty() && port > 0;
        }

        /** <p>Run the reseed sequence. */
        public void run() {
            try {run2();}
            finally {
                _checker.done();
                processBandwidths();
            }
        }

        /** <p>Runs one reseed download and apply attempt. */
        private void run2() {
            _isRunning = true;
            _checker.setError("");
            _checker.setStatus(_t("Initiating Reseed") + "&hellip;");
            if (_log.shouldInfo())
                _log.info("Starting Reseed process");
            int total;
            if (_url != null) {
                String lc = _url.getPath().toLowerCase(Locale.US);
                if (lc.endsWith(".su3")) {
                    URI uri;
                    try {uri = new URI(_url.toString() + NETID_PARAM + _context.router().getNetworkID());}
                    catch (URISyntaxException use) {throw new IllegalArgumentException("Bad URL " + _url, use);}
                    total = reseedSU3(uri, false);
                } else if (lc.endsWith(".zip")) {total = reseedZip(_url, false);}
                else {throw new IllegalArgumentException("Must end with .zip or .su3");}
            } else {                total = reseed(false);
            }
            if (total >= 20) {
                String s = ngettext("Acquired {0} router info from reseed hosts",
                                    "Acquired {0} router infos from reseed hosts", total);
                if (_log.shouldInfo())
                    _log.info(s + " " + getDisplayString(_url));
                _checker.setStatus(s);
                _checker.setError("");
            } else if (total > 0) {
                String s = ngettext("Acquired only 1 router info from reseed hosts",
                                    "Acquired only {0} router infos from reseed hosts", total);
                if (_log.shouldWarn())
                    _log.warn(s + " " + getDisplayString(_url));
                _checker.setError(s);
                _checker.setStatus("");
            } else {
                if (total == 0 && !_context.router().gracefulShutdownInProgress()) {
                    if (_log.shouldWarn())
                        _log.warn("Reseed failed -> Check the network connection" +
                                          " " + getDisplayString(_url));
                    if (_log.shouldWarn())
                        _log.warn("Ensure that nothing blocks outbound HTTP or HTTPS, and check the logs" +
                                          "\n* If nothing helps, read the FAQ about reseeding manually");
                    if (_url == null || "https".equals(_url.getScheme())) {
                        if (_sproxyHost != null && _sproxyPort > 0)
                            if (_log.shouldWarn()) {
                                _log.warn("Check the current proxy setting" +
                                                  " -> Type: " + getDisplayString(_sproxyType) +
                                                   " * Host: " + _sproxyHost + " * Port: " + _sproxyPort);
                            }
                        else
                            if (_log.shouldWarn()) {
                                _log.warn("Consider enabling a proxy for https on the reseed configuration page");
                            }
                    } else {
                        if (_proxyHost != null && _proxyPort > 0)
                            if (_log.shouldWarn()) {
                                _log.warn("Check the HTTP proxy setting" +
                                                  " -> Host: " + _proxyHost + " * Port: " + _proxyPort);
                            }
                        else
                            if (_log.shouldWarn()) {
                                _log.warn("Consider enabling an HTTP proxy on the reseed configuration page");
                            }
                    }
                } // else < 0, no valid URLs
                String old = _checker.getError();
                String notify = PAREN_PATTERN.matcher(old).replaceAll("").replace(" \\.", ""); // remove dupe error msgs
                _checker.setError(_t("{0}Reseed{1} failed:", "<a href=\"/configreseed\">", "</a>") + ' '  + notify + " <br>" +
                                  _t("For assistance, see the {0}",
                                    "<a target=_top href=\"/help/reseed\">" + _t("reseed help") + "</a>"));
                _checker.setStatus("");
            }
            _isRunning = false;
            // ReseedChecker will set timer to clean up
            if (total > 0) {
                _context.router().eventLog().addEvent(EventLog.RESEED, Integer.toString(total) + " router infos acquired");
            }
        }

        /** <p>Record and log download bandwidth samples. @since 0.9.18. */
        private void processBandwidths() {
            if (_bandwidths.isEmpty()) {return;}
            long tot = 0;
            for (Long sample : _bandwidths) {tot += sample.longValue();}
            long avg = tot / _bandwidths.size();
            if (_log.shouldInfo()) {
                _log.info("Bandwidth average: " + avg + " KB/s from " + _bandwidths.size() + " samples");
            }
        // TODO _context.bandwidthLimiter().....
        }

        /**
         * <p>Log and report a failed reseed attempt.
         * readURL() runs an EepGet with 0 retries, so errors arrive here
         * with the failure cause (unlike {@link #transferFailed}).
         * @param url the full URL that failed
         * @param bytesTransferred bytes transferred before failure
         * @param bytesRemaining bytes remaining when failed
         * @param currentAttempt attempt number, as EepGet counts it
         * @param numRetries retries remaining, always 0 because readURL() runs EepGet with none
         * @param cause the exception that caused the failure
         */
        public void attemptFailed(String url, long bytesTransferred, long bytesRemaining, int currentAttempt, int numRetries, Exception cause) {
            String truncatedURL = url.replace("https://", "");
            int slashIndex = truncatedURL.indexOf('/');
            String hostname = slashIndex > 0 ? truncatedURL.substring(0, slashIndex) : truncatedURL;
            String reason = cause != null && cause.getMessage() != null ?
                            cause.getMessage().replaceAll(VERIFY_FAIL_PATTERN.pattern(), "verification failed") : "Unknown error";
            String msg = "Reseeding failed [" + hostname + "] -> " + reason;
            if (_log.shouldWarn()) {_log.warn(msg);}
            else {_log.logAlways(Log.WARN, msg);}
            if (cause != null && cause.getMessage() != null) {
                _checker.setError(DataHelper.escapeHTML(cause.getMessage()));
            }
        }

        /** <p>Progress not tracked here. @see #attemptFailed. */
        @Override
        public void bytesTransferred(long alreadyTransferred, int currentWrite, long bytesTransferred, long bytesRemaining, String url) {}
        /** <p>Completion handled in caller. */
        public void transferComplete(long alreadyTransferred, long bytesTransferred, long bytesRemaining, String url, String outputFile, boolean notModified) {}
        /** <p>Failure handled in {@link #attemptFailed}. */
        public void transferFailed(String url, long bytesTransferred, long bytesRemaining, int currentAttempt) {}

        /**
         * <p>Use the Date header as a backup time source.
         * May be called multiple times; the first call has lower stratum
         * than subsequent refinements.
         */
        public void headerReceived(String url, int attemptNum, String key, String val) {
            /*
             * We do this more than once, because the first SSL handshake may take a while,
             * and it may take the server a while to render the index page.
             */
            if (_gotDate < MAX_DATE_SETS && "date".equals(key.toLowerCase(Locale.US)) && _attemptStarted > 0) {
                long timeRcvd = System.currentTimeMillis();
                long serverTime = RFC822Date.parse822Date(val);
                if (serverTime > 0) {
                    // Add 500ms since it's 1-sec resolution, and add half the RTT
                    long now = serverTime + 500 + ((timeRcvd - _attemptStarted) / 2);
                    long offset = now - _context.clock().now();
                    if (_context.clock().getUpdatedSuccessfully()) {
                        // 2nd time better than the first
                        if (_gotDate > 0)
                            _context.clock().setNow(now, RouterClock.DEFAULT_STRATUM - 2);
                        else
                            _context.clock().setNow(now, RouterClock.DEFAULT_STRATUM - 1);
                        if (_log.shouldWarn())
                            _log.warn("Reseed adjusting clock by " +
                                      DataHelper.formatDuration(Math.abs(offset)));
                    } else {
                        // No peers or NTP yet, this is probably better than the peer average will be for a while
                        // Default stratum - 1, so the peer average is a worse stratum
                        _context.clock().setNow(now, RouterClock.DEFAULT_STRATUM - 1);
                        _log.logAlways(Log.WARN, "NTP failure, Reseed adjusting clock by " +
                                                 DataHelper.formatDuration(Math.abs(offset)));
                    }
                    _gotDate++;
                }
            }
        }

        /** <p>Record the attempt start time for RTT-based clock adjustment. */
        @Override
        public void attempting(String url) {
            if (_gotDate < MAX_DATE_SETS)
                _attemptStarted = System.currentTimeMillis();
        }


        /**
         * <p>Performs reseed operation using configured URLs or defaults.
         * <p>
         * &lt;p&gt;Builds a list of URIs to use for reseeding based on current
         * configuration and SSL settings, then delegates to the reseed method
         * that accepts a URI list.
         *
         * @param echoStatus Whether to echo status messages (typically false)
         * @return count of routerinfos successfully fetched, or -1 if no valid URLs
         */
        private int reseed(boolean echoStatus) {
            List<URI> urlList = buildUrlList();
            if (urlList.isEmpty()) {
                if (_log.shouldWarn())
                    _log.warn("No valid reseed URLs");
                _checker.setError("No valid reseed URLs");
                return -1;
            }
            return reseed(urlList, echoStatus);
        }

        /**
         * <p>Builds the list of URIs to use for reseed based on configured properties and defaults.
         * <p>
         * &lt;p&gt;Handles default URLs, SSL enablement/disablement, shuffling,
         * and filtering based on SNI support.
         *
         * @return list of URIs to attempt reseed from
         */
        private List<URI> buildUrlList() {
            String urls = _context.getProperty(PROP_RESEED_URL);
            boolean defaulted = urls == null;
            boolean sslDisable = _context.getBooleanProperty(PROP_SSL_DISABLE);
            boolean sslRequired = _context.getBooleanPropertyDefaultTrue(PROP_SSL_REQUIRED);

            List<URI> urlList;

            if (defaulted) {
                urls = sslDisable ? DEFAULT_SEED_URL : DEFAULT_SSL_SEED_URL;
                urlList = parseUrlsWithTrailingSlash(urls);
                Collections.shuffle(urlList, _context.random());

                if (!sslDisable && !sslRequired) {
                    List<URI> fallbackList = parseUrlsWithTrailingSlash(DEFAULT_SEED_URL);
                    Collections.shuffle(fallbackList, _context.random());
                    urlList.addAll(fallbackList);
                }
            } else {
                List<URI> sslList = new ArrayList<>();
                List<URI> nonSslList = new ArrayList<>();

                for (String u : URL_SPLIT_PATTERN.split(urls)) {
                    u = u.trim();
                    if (!u.endsWith("/")) u = u + '/';
                    URI uri = safeUri(u);
                    if (uri == null) continue;
                    if (u.startsWith("https")) sslList.add(uri);
                    else nonSslList.add(uri);
                }

                urlList = new ArrayList<>();
                if (!sslDisable) {
                    Collections.shuffle(sslList, _context.random());
                    urlList.addAll(sslList);
                }
                if (sslDisable || !sslRequired) {
                    Collections.shuffle(nonSslList, _context.random());
                    urlList.addAll(nonSslList);
                }
            }

            filterUrlsIfNoSNI(urlList);
            return urlList;
        }

        /**
         * <p>Parses a comma/space separated list of URLs into a list of URIs,
         * ensuring each ends with a trailing slash.
         *
         * @param urls String containing the URLs to parse
         * @return list of URIs, excluding invalid ones
         */
        private List<URI> parseUrlsWithTrailingSlash(String urls) {
            List<URI> list = new ArrayList<>();
            for (String u : URL_SPLIT_PATTERN.split(urls)) {
                u = u.trim();
                if (!u.endsWith("/")) u = u + '/';
                URI uri = safeUri(u);
                if (uri != null) list.add(uri);
            }
            return list;
        }

        /**
         * <p>Safely converts a string to a URI, returning null if invalid.
         *
         * @param u URL string to convert
         * @return corresponding URI, or null if syntax invalid
         */
        private URI safeUri(String u) {
            try {
                return new URI(u);
            } catch (URISyntaxException e) {
                return null;
            }
        }

        /**
         * <p>Removes specific URLs from the list if Server Name Indication (SNI) is not supported.
         *
         * @param urlList list of URIs to filter
         */
        private void filterUrlsIfNoSNI(List<URI> urlList) {
            if (!isSNISupported()) {
                List<String> toRemove = Arrays.asList(
                    "https://netdb.i2p2.no/",
                    "https://reseed.i2p2.no/",
                    "https://reseed2.i2p2.no/",
                    "https://reseed.memcpy.io"
                );
                urlList.removeIf(uri -> uri != null && toRemove.contains(uri.toString()));
            }
        }

        /**
         * <p>Attempts to fetch router information files from the specified list of URIs.
         * <p>
         * &lt;p&gt;Tracks the number of routerinfos successfully fetched and stops
         * when minimum targets are met or when shutdown in progress.
         *
         * @param urlList the list of URIs to fetch reseed data from
         * @param echoStatus Whether to echo status messages (typically false)
         * @return count of routerinfos successfully fetched
         */
        private int reseed(List<URI> urlList, boolean echoStatus) {
            String query = NETID_PARAM + _context.router().getNetworkID();
            int total = 0;
            int fetchedReseedServers = 0;

            for (int i = 0; i < urlList.size() && _isRunning; i++) {
                if (_context.router().gracefulShutdownInProgress()) {
                    if (_log.shouldInfo())
                        _log.info("Reseed aborted, shutdown in progress");
                    return total;
                }
                URI url = urlList.get(i);
                int dl = 0;
                if (ENABLE_SU3) {
                    try {
                        dl = reseedSU3(new URI(url.toString() + SU3_FILENAME + query), echoStatus);
                    } catch (URISyntaxException ignored) { /* ignored */ }
                }
                if (dl > 0) {
                    total += dl;
                    fetchedReseedServers++;
                    if (total >= MIN_RI_WANTED && fetchedReseedServers >= MIN_RESEED_SERVERS) break;

                    for (int j = i + 1; j < urlList.size();) {
                        if (url.getHost().equals(urlList.get(j).getHost())) {
                            urlList.remove(j);
                        } else {
                            j++;
                        }
                    }
                }
            }
            return total;
        }

        /**
         * <p>Fetch an su3 file containing routerInfo files.
         * Updates status on the checker.
         *
         * @param seedURL the URL of the SU3 file
         * @param echoStatus if true, print debug dots per routerinfo
         * @return count of routerinfos successfully fetched
         * @since 0.9.14
         */
        public int reseedSU3(URI seedURL, boolean echoStatus) {
            return reseedSU3OrZip(seedURL, true, echoStatus);
        }

        /**
         * <p>Fetch a zip file containing routerInfo files.
         * Updates status on the checker.
         *
         * @param seedURL the URL of the zip file
         * @param echoStatus if true, print debug dots per routerinfo
         * @return count of routerinfos successfully fetched
         * @since 0.9.19
         */
        public int reseedZip(URI seedURL, boolean echoStatus) {
            return reseedSU3OrZip(seedURL, false, echoStatus);
        }

        /**
         * <p>Fetch an su3 or zip file containing routerInfo files.
         * Updates status on the checker.
         *
         * @param seedURL the URL of the SU3 or zip file
         * @param isSU3 true for SU3, false for zip
         * @param echoStatus if true, print debug dots per routerinfo
         * @return count of routerinfos successfully fetched
         * @since 0.9.19
         */
        private int reseedSU3OrZip(URI seedURL, boolean isSU3, boolean echoStatus) {
            int fetched = 0;
            int errors = 0;
            File contentRaw = null;
            String s = getDisplayString(seedURL);
            String trimmed = s.replace("http://","").replace("https://","").replace("netDb/","").replace("/i2pseeds.su3","")
                              .replace("from ","").replace("netid=2", "").replaceAll(PAREN_PATTERN.pattern(), "").replace("?", "");
            try {
                _checker.setStatus(_t("Contacting reseed host") + ":<br>" + DataHelper.escapeHTML(trimmed));
                if (_log.shouldInfo())
                    _log.info("Reseeding " + s);
                // Don't use context time, as we may be step-changing it
                // from the server header
                long startTime = System.currentTimeMillis();
                contentRaw = fetchURL(seedURL);
                long totalTime = System.currentTimeMillis() - startTime;
                if (contentRaw == null) {return 0;}
                if (totalTime > 0) {
                    long sz = contentRaw.length();
                    long bw = 1000 * sz / totalTime;
                    _bandwidths.add(Long.valueOf(bw));
                    if (_log.shouldDebug())
                        _log.debug("Received " + sz + " bytes in " + DataHelper.formatDuration(totalTime) +
                                   " -> Bandwidth: " + DataHelper.formatSize2Decimal(bw, false) + "B/s" +
                                   " " + getDisplayString(seedURL));
                }
                int[] stats;
                if (isSU3) {stats = extractSU3(contentRaw);}
                else {stats = extractZip(contentRaw);}
                fetched = stats[0];
                errors = stats[1];
            } catch (Exception t) {
                _log.error("Error reseeding " + trimmed + " -> " + t.getMessage());
                errors++;
            } finally {
                if (contentRaw != null && !contentRaw.delete() && _log.shouldWarn())
                    _log.warn("Failed to delete temp file " + contentRaw.getName());
            }
            if (errors <= 0) {
                _checker.setStatus(_t("Acquired {0} router infos from reseed hosts", fetched));
                if (_log.shouldInfo())
                    _log.info("Acquired " + fetched + " RouterInfos from " + trimmed);

            } else {
                _checker.setStatus(_t("Acquired {0} router infos from reseed hosts ({1} errors)", fetched, errors));
                if (_log.shouldWarn())
                    _log.warn("Acquired " + fetched + " RouterInfos from " + trimmed + "-> " + errors + (errors > 1 ? " errors" : " error"));
            }
            return fetched;
        }


        /**
         * <p>Verify and extract router infos from a downloaded SU3 bundle.
         *
         * @param contentRaw the downloaded file holding the SU3 bundle
         * @return 2 ints: number successful and number of errors
         * @throws IOException if the SU3 content type is not reseed, the file is
         *                     too old, or reading or verifying it fails
         * @since 0.9.19 pulled from reseedSU3
         */
        public int[] extractSU3(File contentRaw) throws IOException {
            int fetched = 0;
            int errors = 0;
            File zip = null;
            try {
                SU3File su3 = new SU3File(_context, contentRaw);
                zip = new File(_context.getTempDir(), "reseed-" + _context.random().nextInt() + ".zip");
                su3.verifyAndMigrate(zip);
                int type = su3.getContentType();
                if (type != SU3File.CONTENT_RESEED) {throw new IOException("Bad content type (" + type + ")");}
                String version = su3.getVersionString();
                try {
                    long ver = Long.parseLong(version.trim());
                    if (ver >= 1400000000L) {
                        // Preliminary code was using "3"
                        // New format is date +%s
                        ver *= 1000;
                        if (ver < _context.clock().now() - MAX_FILE_AGE) {
                            throw new IOException("su3 file is too old");
                        }
                    }
                } catch (NumberFormatException nfe) { /* ignored */ }

                int[] stats = extractZip(zip);
                fetched = stats[0];
                errors = stats[1];
            } catch (Exception t) {
                String msg = "Error with downloaded reseed bundle -> " + t.getMessage();
                _log.error(msg);
                errors++;
            } finally {
                if (!contentRaw.delete())
                    if (_log.shouldWarn()) {
                        _log.warn("Failed to delete temp file " + contentRaw.getName());
                    }
                if (zip != null && !zip.delete())
                    if (_log.shouldWarn()) {
                        _log.warn("Failed to delete temp zip file " + zip.getName());
                    }
            }

            int[] rv = new int[2];
            rv[0] = fetched;
            rv[1] = errors;
            return rv;
        }

        /**
         * <p>Extract and validate router info files from a zip bundle.
         *
         * @param zip the downloaded file holding the zip bundle
         * @return 2 ints: number successful and number of errors
         * @throws IOException if the zip cannot be read or unpacked
         * @since 0.9.19 pulled from reseedSU3
         */
        public int[] extractZip(File zip) throws IOException {
            int fetched = 0;
            int errors = 0;
            File tmpDir = null;
            try {
                tmpDir = new File(_context.getTempDir(), "reseeds-" + _context.random().nextInt());
                if (!FileUtil.extractZip(zip, tmpDir)) {throw new IOException("Bad zip file");}

                Hash ourHash = _context.routerHash();
                String ourB64 = ourHash != null ? ROUTERINFO_PREFIX + ourHash.toBase64() + ROUTERINFO_SUFFIX : "";

                File[] files = tmpDir.listFiles();
                if (files == null || files.length == 0) {throw new IOException("No files in zip");}
                List<File> fList = Arrays.asList(files);
                Collections.shuffle(fList, _context.random());
                long minTime = _context.clock().now() - MAX_FILE_AGE;
                File netDbDir = new SecureDirectory(_context.getRouterDir(), "netDb");
                if (!netDbDir.exists()) {netDbDir.mkdirs();}

                // 1000 max from one reseed file
                StringBuilder sb = new StringBuilder();
                for (Iterator<File> iter = fList.iterator(); iter.hasNext() && fetched < 1000; ) {
                    File f = iter.next();
                    String name = f.getName();
                    if (name.length() != ROUTERINFO_PREFIX.length() + 44 + ROUTERINFO_SUFFIX.length() ||
                        name.equals(ourB64) ||
                        f.length() > RouterInfo.MAX_UNCOMPRESSED_SIZE ||
                        f.lastModified() < minTime ||
                        !name.startsWith(ROUTERINFO_PREFIX) ||
                        !name.endsWith(ROUTERINFO_SUFFIX) ||
                        !f.isFile()) {
                        if (_log.shouldWarn()) {_log.warn(sb.append("Skipping ").append(f).toString()); sb.setLength(0);}
                        if (!f.delete())
                            if (_log.shouldWarn()) {
                                _log.warn(sb.append("Failed to delete unwanted RouterInfo ").append(f.getName()).toString());
                            }
                        sb.setLength(0);
                        errors++;
                        continue;
                    }
                    File to = new File(netDbDir, name);
                    if (FileUtil.rename(f, to)) {fetched++;}
                    else {
                        if (!f.delete())
                            if (_log.shouldWarn()) {
                                _log.warn(sb.append("Failed to delete RouterInfo ").append(f.getName()).toString());
                            }
                        sb.setLength(0);
                        errors++;
                    }
                    // Give up on this host after lots of errors
                    if (errors >= 5) {break;}
                }
            } finally {
                if (tmpDir != null) {FileUtil.rmdir(tmpDir, false);}
            }

            if (fetched > 0) {_context.netDb().rescan();}
            int[] rv = new int[2];
            rv[0] = fetched;
            rv[1] = errors;
            return rv;
        }

        /**
         * <p>Fetch a URL to a temporary file.
         *
         * @param url the URL to fetch
         * @return temp file with content, or null on error
         * @since 0.9.14
         */
        private File fetchURL(URI url) {
            File out = new File(_context.getTempDir(), "reseed-" + _context.random().nextInt() + ".tmp");
            EepGet get;
            boolean ssl = "https".equals(url.getScheme());
            if (ssl) {
                SSLEepGet sslget;
                // The size ceiling the HTTP path below already passes: the SU3
                // signature is only verified after the download, so an oversized
                // or gzip-bombed response has to be stopped while it arrives.
                if (_sslState == null) {
                    if (_shouldProxySSL) {
                        sslget = new SSLEepGet(_context, _sproxyType, _sproxyHost, _sproxyPort,
                                               out.getPath(), url.toString(), MAX_SU3_RESPONSE_SIZE, null);
                    } else {
                        sslget = new SSLEepGet(_context, out.getPath(), url.toString(), MAX_SU3_RESPONSE_SIZE, null);
                    }
                    _sslState = sslget.getSSLState(); // Save state for next time
                } else if (_shouldProxySSL) {
                    sslget = new SSLEepGet(_context, _sproxyType, _sproxyHost, _sproxyPort,
                                           out.getPath(), url.toString(), MAX_SU3_RESPONSE_SIZE, _sslState);
                } else {
                    sslget = new SSLEepGet(_context, out.getPath(), url.toString(), MAX_SU3_RESPONSE_SIZE, _sslState);
                }

                get = sslget;
                if (_shouldProxySSL && _context.getBooleanProperty(PROP_SPROXY_AUTH_ENABLE)) {
                    String user = _context.getProperty(PROP_SPROXY_USERNAME);
                    String pass = _context.getProperty(PROP_SPROXY_PASSWORD);
                    if (user != null && !user.isEmpty() &&
                        pass != null && !pass.isEmpty())
                        get.addAuthorization(user, pass);
                }
            } else {
                // Do a (probably) non-proxied eepget into file with 3 retries
                get = new EepGet(_context, _shouldProxyHTTP, _proxyHost, _proxyPort, 3, 0, MAX_SU3_RESPONSE_SIZE,
                                 out.getPath(), null, url.toString(), false, null, null);
                if (_shouldProxyHTTP && _context.getBooleanProperty(PROP_PROXY_AUTH_ENABLE)) {
                    String user = _context.getProperty(PROP_PROXY_USERNAME);
                    String pass = _context.getProperty(PROP_PROXY_PASSWORD);
                    if (user != null && !user.isEmpty() &&
                        pass != null && !pass.isEmpty()) {
                        get.addAuthorization(user, pass);
                    }
                }
            }
            if (!url.toString().endsWith("/")) {
                String minLastMod = RFC822Date.to822Date(_context.clock().now() - MAX_FILE_AGE);
                get.addHeader("If-Modified-Since", minLastMod);
            }
            get.addStatusListener(ReseedRunner.this);
            long started = _context.clock().now();
            // EepGet has no total timeout of its own, so one silent reseed host
            // used to hold up the whole attempt instead of moving to the next URL.
            boolean fetched = get.fetch(RESEED_HEADER_TIMEOUT, RESEED_TOTAL_TIMEOUT, RESEED_INACTIVITY_TIMEOUT);
            if (fetched && get.getStatusCode() == 200) {return out;}
            int status = get.getStatusCode();
            if (_log.shouldWarn())
                _log.warn("Reseed fetch failed -> Moving to the next URL" +
                          "\n* Host: " + url.getHost() + " * HTTP Status: " + status +
                          " * Elapsed: " + DataHelper.formatDuration(_context.clock().now() - started) +
                          " * Budget: " + DataHelper.formatDuration(RESEED_TOTAL_TIMEOUT));
            if (!out.delete())
                if (_log.shouldWarn()) {
                    _log.warn("Failed to delete temp file " + out.getName());
                }
            return null;
        }

        /**
         * <p>Resolve the SSL proxy type from configuration.
         *
         * @return non-null proxy type, never one {@link SSLEepGet} refuses to connect with
         * @since 0.9.33
         */
        private SSLEepGet.ProxyType getProxyType() {
            String configured = _context.getProperty(PROP_SPROXY_TYPE);
            SSLEepGet.ProxyType type = reseedProxyType(configured);
            if (proxyTypeWasReplaced(configured, type)) {
                if (_log.shouldWarn())
                    _log.warn("Reseed SSL proxy type unusable -> Fetching over HTTP instead" +
                              "\n* Configured: " + configured.trim() +
                              " * Property: " + PROP_SPROXY_TYPE +
                              " * Valid: " + RESEED_PROXY_TYPES);
            }
            return type;
        }

        /**
         * <p>Display string for what we're fetching.
         * Untranslated, for logs only.
         *
         * @param url if null, returns ""
         * @return the untranslated display string, or "" if url is null
         * @since 0.9.33
         */
        private String getDisplayString(URI url) {
            if (url == null) {return "";}
            return getDisplayString(url.toString());
        }

        /**
         * <p>Display string for what we're fetching.
         * Untranslated, for logs only.
         *
         * @param url if null, returns ""
         * @return the untranslated display string, or "" if url is null
         * @since 0.9.33
         */
        private String getDisplayString(String url) {
            if (url == null) {return "";}
            StringBuilder buf = new StringBuilder(64);
            buf.append("from ").append(url);
            boolean ssl = url.startsWith("https://");
            if (ssl && _shouldProxySSL) {
                buf.append(" (").append(getDisplayString(_sproxyType)).append(" proxy ");
                if (_sproxyHost.contains(":")) {buf.append('[').append(_sproxyHost).append(']');}
                else {buf.append(_sproxyHost);}
                buf.append(':').append(_sproxyPort).append(')');
            } else if (!ssl && _shouldProxyHTTP) {
                buf.append(" (HTTP proxy ");
                if (_proxyHost.contains(":")) {buf.append('[').append(_proxyHost).append(']');}
                else {buf.append(_proxyHost);}
                buf.append(':').append(_proxyPort).append(')');
            }
            return buf.toString();
        }

        /**
         * <p>Display string for what we're fetching.
         * Untranslated, for logs only.
         *
         * @param type the proxy type being fetched
         * @return the display string
         * @since 0.9.33
         */
        private String getDisplayString(SSLEepGet.ProxyType type) {
            switch(type) {
                case HTTP:
                    return "HTTPS";
                case SOCKS4:
                    return "SOCKS4/4a";
                case SOCKS5:
                    return "SOCKS5";
                case INTERNAL:
                    // Change reported string for outproxy so we don't see "I2P Outproxy proxy" in the logs
                    return "I2P HTTP";
                default:
                    return type.toString();
            }
        }
    }

    /** <p>Bundle holding the translated console strings. */
    private static final String BUNDLE_NAME = "net.i2p.router.web.messages";

    /**
     * <p>Look up a localized string from the router console bundle.
     *
     * @param key the message key in the bundle
     * @return the localized string for the key
     */
    private String _t(String key) {
        return Translate.getString(key, _context, BUNDLE_NAME);
    }

    /**
     * <p>Look up a localized string with one {0} substitution.
     *
     * @param s the message key, with {0} where the argument goes
     * @param o the argument substituted for {0}
     * @return the localized string with the substitution applied
     */
    private String _t(String s, Object o) {
        return Translate.getString(s, o, _context, BUNDLE_NAME);
    }

    /**
     * <p>Look up a localized string with {0} and {1} substitutions.
     *
     * @param s the message key, with {0} and {1} where the arguments go
     * @param o the argument substituted for {0}
     * @param o2 the argument substituted for {1}
     * @return the localized string with both substitutions applied
     */
    private String _t(String s, Object o, Object o2) {
        return Translate.getString(s, o, o2, _context, BUNDLE_NAME);
    }

    /**
     * <p>Look up a localized string with singular/plural forms.
     *
     * @param s the singular form, may contain {0} for the count
     * @param p the plural form, may contain {0} for the count
     * @param n the count, used to choose between s and p
     * @return the localized form matching the count
     */
    private String ngettext(String s, String p, int n) {
        return Translate.getString(n, s, p, _context, BUNDLE_NAME);
    }

}
