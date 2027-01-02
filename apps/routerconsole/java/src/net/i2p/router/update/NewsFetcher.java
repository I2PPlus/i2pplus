package net.i2p.router.update;

import static net.i2p.update.UpdateMethod.*;
import static net.i2p.update.UpdateType.*;

import java.io.BufferedWriter;
import java.io.ByteArrayInputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.io.OutputStreamWriter;
import java.io.Writer;
import java.net.URI;
import java.net.URISyntaxException;
import java.security.GeneralSecurityException;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Date;
import java.util.HashMap;
import java.util.Iterator;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.StringTokenizer;
import net.i2p.app.ClientAppManager;
import net.i2p.crypto.CertUtil;
import net.i2p.crypto.SU3File;
import net.i2p.crypto.TrustedUpdate;
import net.i2p.data.Base64;
import net.i2p.data.DataHelper;
import net.i2p.data.Hash;
import net.i2p.router.Banlist;
import net.i2p.router.BanLogger;
import net.i2p.router.Blocklist;
import net.i2p.router.RouterContext;
import net.i2p.router.RouterVersion;
import net.i2p.router.news.BlocklistEntries;
import net.i2p.router.news.CRLEntry;
import net.i2p.router.news.NewsEntry;
import net.i2p.router.news.NewsManager;
import net.i2p.router.news.NewsMetadata;
import net.i2p.router.news.NewsXMLParser;
import net.i2p.router.news.RFC3339Date;
import net.i2p.router.web.ConfigUpdateHandler;
import net.i2p.router.web.NewsHelper;
import net.i2p.update.*;
import net.i2p.util.Addresses;
import net.i2p.util.EepGet;
import net.i2p.util.FileUtil;
import net.i2p.util.Log;
import net.i2p.util.PortMapper;
import net.i2p.util.RFC822Date;
import net.i2p.util.ReusableGZIPInputStream;
import net.i2p.util.SSLEepGet;
import net.i2p.util.SecureDirectory;
import net.i2p.util.SecureFile;
import net.i2p.util.SecureFileOutputStream;
import net.i2p.util.SystemVersion;
import net.i2p.util.Translate;
import net.i2p.util.VersionComparator;
import org.cybergarage.xml.Node;

import java.nio.charset.StandardCharsets;
/**
 * <p>Task to fetch updates to the news.xml, and to keep
 * track of whether that has an announcement for a new version.
 *
 * @since 0.9.4 moved from NewsFetcher and make an Updater
 */
class NewsFetcher extends UpdateRunner {
    /** <p>Last-Modified header of the news file on disk. */
    private String _lastModified;
    /** <p>Last-Modified time of the fetched news. */
    private long _newLastModified;
    /** <p>The local news file. */
    private final File _newsFile;
    /** <p>Temp file for the news being fetched. */
    private final File _tempFile;
    /** <p>Time allowed for the fetch, in ms. */
    private final long _timeout;
    /** <p>True to log the fetch progress. */
    private final boolean _showStatus;
    /** <p>Message shown when the fetch fails. */
    private String _failMsg;
    /** <p>Is the news newer. */
    private boolean _isNewer;
    /** <p>True when the fetch succeeded. */
    private boolean _success;
    /** <p>Did we get a new news entry. */
    private boolean _gotNewEntry;

    /** <p>Name of the temp news file. */
    private static final String TEMP_NEWS_FILE = "news.xml.temp";
    /** <p>Property: current blocklist version. */
    static final String PROP_BLOCKLIST_TIME = "router.blocklistVersion";
    /**
     * <p>Name of the blocklist file, in the feed directory - the same file
     * {@code net.i2p.router.Blocklist} reads, so the fetched list and the enforced
     * list are one file.
     */
    private static final String BLOCKLIST_FILE = "blocklist.txt";
    /** <p>Default fetch timeout, in ms. */
    private static final long DEFAULT_TIMEOUT = (long) 60*1000;

    /**
     * <p>Fetches from the first source that succeeds, using the default timeout.
     *
     * @param ctx the router context, supplying the router and temp directories
     * @param mgr the manager notified of progress, failure and completion
     * @param uris the news source URIs, tried in turn until one succeeds
     */
    public NewsFetcher(RouterContext ctx, ConsoleUpdateManager mgr, List<URI> uris) {
        this(ctx, mgr, uris, DEFAULT_TIMEOUT);
    }

    /**
     * <p>And we will log status to the sidebar.
     *
     * @param ctx the router context, supplying the router and temp directories
     * @param mgr the manager notified of progress, failure and completion
     * @param uris the news source URIs, tried in turn until one succeeds
     * @param timeout if less than 60 seconds, we assume this was manually initiated,
     * @since 0.9.62
     */
    public NewsFetcher(RouterContext ctx, ConsoleUpdateManager mgr, List<URI> uris, long timeout) {
        super(ctx, mgr, NEWS, uris);
        _newsFile = NewsHelper.newsFile(ctx);
        _tempFile = new File(ctx.getTempDir(), "tmp-" + ctx.random().nextLong() + TEMP_NEWS_FILE);
        _timeout = timeout;
        _showStatus = timeout < DEFAULT_TIMEOUT;
        if (!langChanged()) {
            long lastMod = NewsHelper.lastUpdated(ctx);
            if (lastMod > 0) {_lastModified = RFC822Date.to822Date(lastMod);}
        }
    }

    /**
     * <p>Runs one fetch, reporting failure and completion to the manager.
     */
    @Override
    public void run() {
        _isRunning = true;
        try {fetchNews();}
        catch (Throwable t) {_mgr.notifyTaskFailed(this, "", t);}
        finally {
            _mgr.notifyCheckComplete(this, _isNewer, _success);
            _isRunning = false;
        }
    }

    /**
     * <p>Downloads the news feed, optionally through the HTTP proxy.
     */
    public void fetchNews() {
        boolean shouldProxy = _context.getProperty(ConfigUpdateHandler.PROP_SHOULD_PROXY_NEWS, ConfigUpdateHandler.DEFAULT_SHOULD_PROXY_NEWS);
        String proxyHost = _context.getProperty(ConfigUpdateHandler.PROP_PROXY_HOST, ConfigUpdateHandler.DEFAULT_PROXY_HOST);
        int proxyPort = ConfigUpdateHandler.proxyPort(_context);
        if (shouldProxy && proxyPort == ConfigUpdateHandler.DEFAULT_PROXY_PORT_INT &&
            proxyHost.equals(ConfigUpdateHandler.DEFAULT_PROXY_HOST) &&
            _context.portMapper().getPort(PortMapper.SVC_HTTP_PROXY) < 0) {
            if (_log.shouldWarn()) {_log.warn("News fetch failed -> HTTP proxy tunnel not running");}
            return;
        }
        if (shouldProxy && _context.commSystem().isDummy()) {
            if (_log.shouldWarn()) {_log.warn("Cannot fetch news -> VM Comm system is enabled");}
            return;
        }

        for (URI uri : _urls) {
            _currentURI = addLang(uri);
            String newsURL = _currentURI.toString();
            String newsHost = _currentURI.getHost().substring(0,6) + "...b32.i2p";

            if (_log.shouldDebug()) {
                _log.debug(Log.packRow("Fetching the news feed -> Reporting what is being asked for",
                        "Language: " + Translate.getLanguage(_context),
                        "Last modified: " + (_lastModified != null ? _lastModified : "never"),
                        "URL: " + newsURL));
            }

            if (_tempFile.exists()) {_tempFile.delete();}

            try {
                EepGet get;
                if (shouldProxy) {
                    get = new EepGet(_context, true, proxyHost, proxyPort, 0, _tempFile.getAbsolutePath(), newsURL, true, null, _lastModified);
                } else if ("https".equals(uri.getScheme())) {
                    get = new SSLEepGet(_context, _tempFile.getAbsolutePath(), newsURL); // no constructor w/ last mod check
                } else {
                    get = new EepGet(_context, false, null, 0, 0, _tempFile.getAbsolutePath(), newsURL, true, null, _lastModified);
                }
                get.addStatusListener(this);
                long start = _context.clock().now();
                _newLastModified = start; // will be adjusted in headerReceived() below
                if (get.fetch(_timeout)) {
                    int status = get.getStatusCode();
                    if (status == 200 || status == 304) {
                        Map<String, String> opts = new HashMap<>(3);
                        opts.put(NewsHelper.PROP_LAST_CHECKED, Long.toString(start));
                        if (status == 200 && _isNewer) {
                            String lastMod = Long.toString(_newLastModified);
                            opts.put(NewsHelper.PROP_LAST_UPDATED, lastMod);
                            String lang = Translate.getLanguage(_context);
                            opts.put(NewsHelper.PROP_LAST_LANG, lang);
                            if (_gotNewEntry) {opts.put(NewsHelper.PROP_LAST_NEW_ENTRY, lastMod);}
                        }
                        _context.router().saveConfig(opts, null);
                        if (_failMsg != null) {_mgr.notifyComplete(this, "<b class=fail>" + _failMsg + "</b>");} // from checkForUpdates()
                        else if (_showStatus) {
                            if (status == 200) {_mgr.notifyComplete(this, "News updated from " + newsHost);}
                            else {_mgr.notifyComplete(this, "No news updates from " + newsHost);}
                        }
                        return;
                    } else {_mgr.notifyComplete(this, "Could not connect to news host [" + status + "]");}
                } else {
                    int status = get.getStatusCode();
                    String msg;
                    if (status == 504 || status <= 0) {msg = "Unable to connect to news server " + newsHost;}
                    else if (status == 500) {msg = "News: " + _currentURI.getHost() + " not found in address book";}
                    else if (status == 403) {msg = "News: Connection Reset";}
                    else if (status == 404) {msg = "News: 404 from " + newsURL.replace("http://", "");}
                    else if (status == 429) {msg = "News: Too Many Requests";}
                    else {msg = status + " " + DataHelper.stripHTML(get.getStatusText());}
                    if (_showStatus) {updateStatus("<b class=fail>" + msg + "</b>");} // only display if manually initiated
                    if (_log.shouldWarn()) {_log.warn(msg);}
                }
            } catch (Throwable t) {_log.error("Error fetching the news", t);}
        }
    }

    /**
     * <p>Add a query param for the local language to get translated news.
     * Unchanged if disabled by property, if language is english,
     * or if URI already contains a language parameter.
     *
     * @param uri the news feed URI to modify
     * @return the same URI if unchanged, otherwise a copy with a lang query param
     * @since 0.9.21
     */
    private URI addLang(URI uri) {
        if (!_context.getBooleanPropertyDefaultTrue(NewsHelper.PROP_TRANSLATE)) {return uri;}
        String lang = Translate.getLanguage(_context);
        if (lang.equals("en")) {return uri;}
        String query = uri.getRawQuery();
        if (query != null && (query.startsWith("lang=") || query.contains("&lang="))) {return uri;}
        String url = uri.toString();
        StringBuilder buf = new StringBuilder();
        buf.append(url);
        if (query != null) {buf.append("&lang=");}
        else {buf.append("?lang=");}
        buf.append(lang);
        String co = Translate.getCountry(_context);
        if (!co.isEmpty()) {buf.append('_').append(co);}
        try {return new URI(buf.toString());}
        catch (URISyntaxException use) {return uri;}
    }

    /**
     * <p>Whether the UI language changed since the last fetch.
     *
     * @return true if the language has changed
     * @since 0.9.62
     */
    private boolean langChanged() {
        String old = _context.getProperty(NewsHelper.PROP_LAST_LANG);
        if (old == null) {return false;}
        String lang = Translate.getLanguage(_context);
        return !lang.equals(old);
    }

    /** <p>Start of the release element in the feed. */
    private static final String VERSION_PREFIX = "<i2p.release ";
    /** <p>Feed key of the latest version. */
    private static final String VERSION_KEY = "version";
    /** <p>Feed key of the minimum version required. */
    private static final String MIN_VERSION_KEY = "minversion";
    /** <p>Feed key of the minimum Java version. */
    private static final String MIN_JAVA_VERSION_KEY = "minjavaversion";
    /** <p>Feed key of the SU3 torrent source. */
    private static final String SU3_KEY = "su3torrent";
    /** <p>Feed key of the clearnet HTTP SU3 source. */
    private static final String CLEARNET_HTTP_SU3_KEY = "su3clearnet";
    /** <p>Feed key of the clearnet HTTPS SU3 source. */
    private static final String CLEARNET_HTTPS_SU3_KEY = "su3ssl";

    /** <p>Config key enabling torrent updates. */
    private static final String PROP_ENABLE_TORRENT_UPDATES = "router.enableTorrentUpdates";
    /** <p>Default setting for torrent updates. */
    private static final boolean DEFAULT_ENABLE_TORRENT_UPDATES = false;

    /** <p>Config key enabling vanilla updates. */
    private static final String PROP_ENABLE_VANILLA_UPDATES = "router.enableVanillaUpdates";
    /** <p>Default setting for vanilla updates. */
    private static final boolean DEFAULT_ENABLE_VANILLA_UPDATES = false;

    /** <p>SU3 key for I2P @since 0.9.52. */
    private static final String I2P_SU3_KEY = "su3i2p";

    /**
     * <p>Parse the installed (not the temp) news file for the latest version.
     * Only the first &lt;{@code i2p.release} entry is examined, and only with the
     * line-oriented fake XML parser described above, so an entry that is
     * spread over several lines is not recognized.
     */
    void checkForUpdates() {
        FileInputStream in = null;
        try {
            in = new FileInputStream(_newsFile);
            StringBuilder buf = new StringBuilder(128);
            while (DataHelper.readLine(in, buf)) {
                int index = buf.indexOf(VERSION_PREFIX);
                if (index >= 0) {
                    Map<String, String> args = parseArgs(buf.substring(index+VERSION_PREFIX.length()));
                    String ver = args.get(VERSION_KEY);
                    if (ver != null) {
                        if (_log.shouldDebug()) {_log.debug("Router is running version: " + ver);}
                        if (TrustedUpdate.needsUpdate(RouterVersion.VERSION, ver)) {
                            if (NewsHelper.isUpdateDisabled(_context)) {
                                String msg = _mgr._t("In-network updates disabled. Check package manager.");
                                _log.logAlways(Log.WARN, "Cannot update to version " + ver + ": " + msg);
                                _mgr.notifyVersionConstraint(this, _currentURI, ROUTER_SIGNED, "", ver, msg);
                                return;
                            }

                            if (NewsHelper.isBaseReadonly(_context)) {
                                String msg = _mgr._t("No write permission for I2P install directory.");
                                _log.logAlways(Log.WARN, "Cannot update to version " + ver + ": " + msg);
                                _mgr.notifyVersionConstraint(this, _currentURI, ROUTER_SIGNED, "", ver, msg);
                                return;
                            }

                            if (NewsHelper.dontInstall(_context)) {
                                // a package-managed install that has not opted in to
                                // console updates - the package manager is the one to ask
                                String msg = _mgr._t("In-network updates disabled. Check package manager.");
                                _log.logAlways(Log.WARN, "Cannot update to version " + ver + ": " + msg);
                                _mgr.notifyVersionConstraint(this, _currentURI, ROUTER_SIGNED, "", ver, msg);
                                return;
                            }
                            if (!ConfigUpdateHandler.USE_SU3_UPDATE) {
                                String msg = _mgr._t("No update certificates installed.");
                                _log.logAlways(Log.WARN, "Cannot update to version " + ver + ": " + msg);
                                _mgr.notifyVersionConstraint(this, _currentURI, ROUTER_SIGNED, "", ver, msg);
                                return;
                            }

                            String minRouter = args.get(MIN_VERSION_KEY);
                            if (minRouter != null && VersionComparator.comp(RouterVersion.VERSION, minRouter) < 0) {
                                    String msg = _mgr._t("You must first update to version {0}", minRouter);
                                    _log.logAlways(Log.WARN, "Cannot update to version " + ver + ": " + msg);
                                    _mgr.notifyVersionConstraint(this, _currentURI, ROUTER_SIGNED, "", ver, msg);
                                    return;
                            }

                            String minJava = args.get(MIN_JAVA_VERSION_KEY);
                            if (minJava != null && !SystemVersion.isJava(minJava)) {
                                    String ourJava = System.getProperty("java.version");
                                    String msg = _mgr._t("Requires Java version {0} but installed Java version is {1}", minJava, ourJava);
                                    _log.logAlways(Log.WARN, "Cannot update to version " + ver + ": " + msg);
                                    _mgr.notifyVersionConstraint(this, _currentURI, ROUTER_SIGNED, "", ver, msg);
                                    return;
                            }
                            _log.logAlways(Log.CRIT, "Router is out of date -> " +
                                   "Update advised * Available version: " + ver);

                            // Not supported: a minversion above our version
                            // does not make us look for a second news entry
                            // offering clearnet URLs. The clearnet URLs of this
                            // single entry are used below, if any.
                            Map<UpdateMethod, List<URI>> sourceMap = new HashMap<>(4);
                            // Must do su3 first
                            boolean enableVanillaUpdates = _context.getProperty(PROP_ENABLE_VANILLA_UPDATES, DEFAULT_ENABLE_VANILLA_UPDATES);
                            if (enableVanillaUpdates) {
                                addMethod(HTTP, args.get(I2P_SU3_KEY), sourceMap);
                                boolean enableTorrentUpdates = _context.getProperty(PROP_ENABLE_TORRENT_UPDATES, DEFAULT_ENABLE_TORRENT_UPDATES);
                                if (enableTorrentUpdates) {addMethod(TORRENT, args.get(SU3_KEY), sourceMap);}
                                addMethod(HTTP_CLEARNET, args.get(CLEARNET_HTTP_SU3_KEY), sourceMap);
                                addMethod(HTTPS_CLEARNET, args.get(CLEARNET_HTTPS_SU3_KEY), sourceMap);
                                // notify about all sources at once
                                _mgr.notifyVersionAvailable(this, _currentURI, ROUTER_SIGNED_SU3, "", sourceMap, ver, "");
                            }
                        } else if (_log.shouldDebug()) {_log.debug("Router is up to date (" + ver + ")");}
                        return;
                    } else if (_log.shouldWarn()) {_log.warn("No version in " + buf.toString());}
                } else if (_log.shouldDebug()) {_log.debug("No match in " + buf.toString());}
                buf.setLength(0);
            }
        } catch (IOException ioe) {
            _failMsg = "Error checking the news for an update -> " + ioe.getMessage();
            if (_log.shouldWarn()) {_log.warn(_failMsg);}
            return;
        } finally {
            if (in != null) {
                try {in.close();}
                catch (IOException ioe) { /* ignored */ }
            }
        }
        if (_log.shouldWarn()) {_log.warn("No version found in news.xml file");}
    }

    /**
     * <p>Modified from LoadClientAppsJob and I2PTunnelHTTPClientBase
     * All keys are mapped to lower case.
     *
     * @param args non-null
     * @return the parameter names mapped to their values, keys lower-cased, empty if no args
     * @since 0.9.4
     */
    private static Map<String, String> parseArgs(String args) {
        Map<String, String> rv = new HashMap<>(8);
        char[] data = args.toCharArray();
        StringBuilder buf = new StringBuilder(32);
        boolean isQuoted = false;
        String key = null;
        for (int i = 0; i < data.length; i++) {
            switch (data[i]) {
                case '\'':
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
        if (key != null) {rv.put(key, buf.toString().trim());}
        return rv;
    }

    /**
     * <p>Splits a space separated URL list.
     *
     * @param urls the URL list from the feed
     * @return the URIs parsed
     */
    private static List<URI> tokenize(String urls) {
        StringTokenizer tok = new StringTokenizer(urls, " ,\r\n");
        List<URI> rv = new ArrayList<>();
        while (tok.hasMoreTokens()) {
            try {rv.add(new URI(tok.nextToken().trim()));}
            catch (URISyntaxException use) { /* ignored */ }
        }
        return rv;
    }

    /**
     * <p>Parse URLs and add to the map.
     * @param method the update method to associate the URLs with
     * @param urls may be null
     * @param map the map the shuffled URI list is stored in
     * @since 0.9.9
     */
    private void addMethod(UpdateMethod method, String urls, Map<UpdateMethod, List<URI>> map) {
        if (urls != null) {
            List<URI> uris = tokenize(urls);
            if (!uris.isEmpty()) {
                Collections.shuffle(uris, _context.random());
                map.put(method, uris);
            }
        }
    }

    /** <p>Override to prevent status update. */
    @Override
    public void bytesTransferred(long alreadyTransferred, int currentWrite, long bytesTransferred, long bytesRemaining, String url) {
        // TODO
    }
    /**
     * <p>Overridden to get the last-modified header.
     */
    @Override
    public void headerReceived(String url, int attemptNum, String key, String val) {
        if ("Last-Modified".equals(key)) {
            long lm = RFC822Date.parse822Date(val);
            // _newLastModified was set to start time in fetchNews() above
            if (lm > 0 && lm < _newLastModified) {_newLastModified = lm;}
        }
    }

    /**
     * <p>Copies the file from temp dir to the news location,
     * calls checkForUpdates().
     */
    @Override
    public void transferComplete(long alreadyTransferred, long bytesTransferred, long bytesRemaining, String url, String outputFile, boolean notModified) {
        if (_log.shouldInfo()) {
            _log.info("News fetched from " + url + " with " + (alreadyTransferred+bytesTransferred));
        }

        if (_tempFile.exists() && _tempFile.length() > 0) {
            if (_log.shouldDebug()) {
                _log.debug("Downloaded the news SU3 -> Size: " + _tempFile.length() + " bytes" +
                           "\n* URL: " + url);
                File debugCopy = new File(_context.getTempDir(),
                    "news-debug-" + _context.random().nextInt() + ".su3");
                FileUtil.copy(_tempFile, debugCopy, false, true);
            }
            File from;
            try {from = processSU3();}
            catch (IOException ioe) {
                _log.error("Failed to extract the news file", ioe);
                if (_log.shouldDebug()) {
                    _log.debug("Deleting failed news temp file: " + _tempFile.getAbsolutePath());
                }
                _tempFile.delete();
                return;
            }
            boolean copied = FileUtil.rename(from, _newsFile);
            _tempFile.delete();
            if (copied) {
                // this is either the start time or the Last-Modified header
                String newVer = Long.toString(_newLastModified);
                // fixme su3 version ? but it will be older than file version, which is older than now.
                _mgr.notifyVersionAvailable(this, _currentURI, NEWS, "", HTTP, null, newVer, "");
                _isNewer = true;
                checkForUpdates();
            } else if (_log.shouldError()) {_log.error("Copying the news file failed");}
        } else if (_log.shouldWarn()) {_log.warn("News transfer finished -> No file written, probably Not Modified (304)");}
        _success = true;
    }

    /**
     * <p>Override for status update.
     * @since 0.9.62
     */
    @Override
    public void attemptFailed(String url, long bytesTransferred, long bytesRemaining, int currentAttempt, int numRetries, Exception cause) {
        // only display if manually initiated
        if (_showStatus) {
            String msg = "Unable to connect to news server " + url + ": " + DataHelper.stripHTML(cause.toString());
            updateStatus("<b class=fail>" + msg + "</b>");
            if (_log.shouldWarn()) {_log.warn(msg);}
        }
        _mgr.notifyAttemptFailed(this, url, null); // update manager will also log
    }

    /**
     * <p>Override for status update.
     */
    @Override
    public void transferFailed(String url, long bytesTransferred, long bytesRemaining, int currentAttempt) {
        // only display if manually initiated
        if (_showStatus) {
            String msg = "Failed downloading news from " + url;
            updateStatus("<b class=fail>" + msg + "</b>");
            if (_log.shouldWarn()) {_log.warn(msg);}
        }
        _mgr.notifyAttemptFailed(this, url, null); // update manager will also log
    }

    /**
     * <p>Process the fetched su3 news file _tempFile.
     * Handles 3 types of contained files: xml.gz (preferred), xml, and html (old format fake xml).
     *
     * @return the temp file containing the HTML-format news.xml
     * @throws IOException if the SU3 file fails verification or cannot be read or written
     * @since 0.9.17
     */
    private File processSU3() throws IOException {
        SU3File su3 = new SU3File(_context, _tempFile);
        // real xml, maybe gz, maybe not
        File to1 = new File(_context.getTempDir(), "tmp-" + _context.random().nextInt() + ".xml");
        // real xml
        File to2 = new File(_context.getTempDir(), "tmp2-" + _context.random().nextInt() + ".xml");
        try {
            if (!su3.verifyAndMigrate(to1)) {
                throw new IOException("News SU3 file failed verification (bad signature or corrupt)");
            }
            int type = su3.getFileType();
            if (su3.getContentType() != SU3File.CONTENT_NEWS) {
                throw new IOException("Bad content type: " + su3.getContentType());
            }
            if (type == SU3File.TYPE_HTML) {return to1;}
            if (type != SU3File.TYPE_XML && type != SU3File.TYPE_XML_GZ) {
                throw new IOException("Bad file type: " + type);
            }
            File xml;
            if (type == SU3File.TYPE_XML_GZ) {
                gunzip(to1, to2);
                xml = to2;
                to1.delete();
            } else {xml = to1;}
            NewsXMLParser parser = new NewsXMLParser(_context);
            Node root = parser.parse(xml);
            xml.delete();
            NewsMetadata data = parser.getMetadata();
            List<NewsEntry> entries = parser.getEntries();
            // add entries to the news manager
            ClientAppManager cmgr = _context.clientAppManager();
            if (cmgr != null) {
                NewsManager nmgr = (NewsManager) cmgr.getRegisteredApp(NewsManager.APP_NAME);
                if (nmgr != null) {
                    nmgr.addEntries(entries);
                    List<Node> nodes = NewsXMLParser.getNodes(root, "entry");
                    _gotNewEntry = nmgr.storeEntries(nodes);
                }
            }
            // Persist any new CRL entries
            List<CRLEntry> crlEntries = parser.getCRLEntries();
            if (crlEntries != null) {persistCRLEntries(crlEntries);}
            else if (_log.shouldInfo()) {
                _log.info("No CRL entries found in news feed");
            }

            // Block any new blocklist entries
            BlocklistEntries ble = parser.getBlocklistEntries();
            if (ble != null && ble.isVerified()) {processBlocklistEntries(ble);}
            else if (_log.shouldInfo()) {
                _log.info("No blocklist entries found in news feed");
            }

            // store entries and metadata in old news.xml format
            String sudVersion = su3.getVersionString();
            String signingKeyName = su3.getSignerString();
            File to3 = new File(_context.getTempDir(), "tmp3-" + _context.random().nextInt() + ".xml");
            outputOldNewsXML(data, entries, sudVersion, signingKeyName, to3);
            return to3;
        } finally {to2.delete();}
    }

    /**
     * <p>Gunzip the file.
     *
     * @param from the gzipped file to read
     * @param to the output file the decompressed contents are written to,
     *           overwritten if it exists
     * @throws IOException if the input cannot be read or the output cannot be written
     * @since 0.9.17
     */
    private static void gunzip(File from, File to) throws IOException {
        gunzip(new FileInputStream(from), to);
    }

    /**
     * <p>Decompress one gzip member into the file, taking ownership of the source:
     * it is closed before this returns, however the decompression ends.
     * <p>
     * The close is here or nowhere. {@code release()} parks the pooled stream for
     * reuse without closing what it was reading, and the next {@code initialize()}
     * replaces that source without closing it either, so every gzipped fetch used
     * to leave its file open, up to the eight the pool holds.
     * <p>
     * Package-visible for testing.
     *
     * @param src the gzipped bytes to read, closed by this call
     * @param to the output file the decompressed contents are written to,
     *           overwritten if it exists
     * @throws IOException if the input cannot be read or the output cannot be written
     * @since 0.9.72+
     */
    static void gunzip(InputStream src, File to) throws IOException {
        ReusableGZIPInputStream in = ReusableGZIPInputStream.acquire();
        OutputStream out = null;
        try {
            in.initialize(src);
            out = new SecureFileOutputStream(to);
            DataHelper.copy(in, out);
        } finally {
            if (out != null) try {
                out.close();
            } catch (IOException ioe) { /* ignored */ }
            try {
                src.close();
            } catch (IOException ioe) { /* ignored */ }
            ReusableGZIPInputStream.release(in);
        }
    }

    /**
     * <p>Output any updated CRL entries.
     *
     * @param entries the CRL entries from the news feed, stored one file per entry
     * @since 0.9.26
     */
    private void persistCRLEntries(List<CRLEntry> entries) {
        File dir = new SecureFile(_context.getConfigDir(), "certificates");
        if (!dir.exists() && !dir.mkdir()) {
            _log.error("Failed to create CRL directory " + dir);
            return;
        }
        dir = new SecureFile(dir, "revocations");
        if (!dir.exists() && !dir.mkdir()) {
            _log.error("Failed to create CRL directory " + dir);
            return;
        }
        int i = 0;
        for (CRLEntry e : entries) {
            if (e.id == null || e.data == null) {
                if (_log.shouldWarn())
                    _log.warn("Bad CRL entry received");
                continue;
            }
            byte[] bid = DataHelper.getUTF8(e.id);
            byte[] hash = new byte[32];
            _context.sha().calculateHash(bid, 0, bid.length, hash, 0);
            String name = "crl-" + Base64.encode(hash) + ".crl";
            File f = new File(dir, name);
            if (f.exists() && f.lastModified() >= e.updated)
                continue;
            OutputStream out = null;
            try {
                byte[] data = DataHelper.getUTF8(e.data);
                // test for validity
                CertUtil.loadCRL(new ByteArrayInputStream(data));
                out = new SecureFileOutputStream(f);
                out.write(data);
            } catch (GeneralSecurityException gse) {
                _log.error("Bad CRL", gse);
            } catch (IOException ioe) {
                _log.error("Failed to write CRL", ioe);
            } finally {
                if (out != null) try { out.close(); } catch (IOException ioe) { /* ignored */ }
            }
            f.setLastModified(e.updated);
            i++;
        }
        if (i > 0)
            _log.logAlways(Log.WARN, "Stored " + i + " new CRL " + (i > 1 ? "entries" : "entry"));
    }

    /**
     * <p>Process blocklist entries.
     *
     * @param ble the blocklist feed data, ignored if its update time is
     *            not newer than the stored one
     * @since 0.9.28
     */
    private void processBlocklistEntries(BlocklistEntries ble) {
        long oldTime = _context.getProperty(PROP_BLOCKLIST_TIME, 0L);
        if (ble.updated <= oldTime) {
            _log.warnThrottled("newsfetcher-blocklist-not-newer",
                               "Blocklist feed is not newer than the stored list -> Keeping the current list" +
                               "\n* Feed updated: " + DataHelper.formatTime(ble.updated) +
                               " * Stored: " + DataHelper.formatTime(oldTime));
            return;
        }
        Blocklist bl = _context.blocklist();
        Banlist ban = _context.banlist();
        String reason = "Blocklist feed " + new Date(ble.updated);
        int banned = 0;
        Iterator<String> iter = ble.entries.iterator();
        while (iter.hasNext()) {
            String s = iter.next();
            if (s.length() == 44) {
                byte[] b = Base64.decode(s);
                if (b == null || b.length != Hash.HASH_LENGTH) {
                    iter.remove();
                    continue;
                }
                Hash h = Hash.create(b);
                if (!ban.isBanlistedForever(h)) {
                    BanLogger banLog = BanLogger.getInstance();
                    if (banLog != null) {
                        banLog.logBanForever(h, _context, reason);
                    }
                    ban.banlistRouterForever(h, reason);
                    _context.commSystem().forceDisconnect(h);
                }
            } else {
                byte[] ip = Addresses.getIP(s);
                if (ip == null) {
                    iter.remove();
                    continue;
                }
                if (!bl.isBlocklisted(ip))
                    bl.add(ip);
            }
            if (++banned >= BlocklistEntries.MAX_ENTRIES) {break;} // prevent somebody from destroying the whole network
        }
        // Say so when the cap cut the list short: the rest of a signer's entries
        // were not applied, and the count applied is not the count published.
        if (iter.hasNext()) {
            _log.logAlways(Log.WARN, "Stopped applying the blocklist feed -> Entry cap reached" +
                                     "\n* Blocks: " + BlocklistEntries.MAX_ENTRIES +
                                     " * Feed: " + ble.entries.size());
        }
        for (String s : ble.removes) {
            if (s.length() == 44) {
                byte[] b = Base64.decode(s);
                if (b == null || b.length != Hash.HASH_LENGTH)
                    continue;
                Hash h = Hash.create(b);
                if (ban.isBanlistedForever(h))
                    ban.unbanlistRouter(h);
            } else {
                byte[] ip = Addresses.getIP(s);
                if (ip == null)
                    continue;
                if (bl.isBlocklisted(ip))
                    bl.remove(ip);
            }
        }
        // Save the blocks. We do not save the unblocks.
        File f = _context.feedFile(BLOCKLIST_FILE);
        File dir = f.getParentFile();
        if (dir != null && !dir.isDirectory())
            new SecureDirectory(dir.getPath()).mkdirs();
        boolean fail = false;
        BufferedWriter out = null;
        try {
            out = new BufferedWriter(new OutputStreamWriter(new SecureFileOutputStream(f), StandardCharsets.UTF_8));
            out.write("# ");
            // supdated is the signer's own text, and exactly what was signed, so
            // nothing constrains it: parse3339Date() ignores trailing text, and a
            // newline in here would land in the file as entries the cap below
            // never counted. Write the instant that was parsed and verified.
            out.write(RFC3339Date.to3339Date(ble.updated));
            out.newLine();
            banned = 0;
            for (String s : ble.entries) {
                s = s.replace(':', ';'); // IPv6
                out.write(reason);
                out.write(':');
                out.write(s);
                out.newLine();
                if (++banned >= BlocklistEntries.MAX_ENTRIES)
                    break;
            }
        } catch (IOException ioe) {
            _log.error("Error writing blocklist", ioe);
            fail = true;
        } finally {
            if (out != null) try {out.close();}
            catch (IOException ioe) { /* ignored */ }
        }
        if (!fail) {
            f.setLastModified(ble.updated);
            String upd = Long.toString(ble.updated);
            _context.router().saveConfig(PROP_BLOCKLIST_TIME, upd);
            _mgr.notifyInstalled(BLOCKLIST, Blocklist.ID_FEED, upd);
        }
        _log.infoThrottled("newsfetcher-blocklist-applied",
                           "Applied the blocklist feed -> Updated the router blocklist" +
                           "\n* Blocks: " + ble.entries.size() + " * Unblocks: " + ble.removes.size());
    }

    /**
     * <p>Output in the old format.
     *
     * @param data the news metadata, its first release supplies the version attributes
     * @param entries the news entries to write
     * @param sudVersion the SU3 version string, written as the SUD version
     * @param signingKeyName the SU3 signer key name, written as the signing key
     * @param to the output file to write, overwritten if it exists
     * @throws IOException if the output file cannot be opened or written
     * @since 0.9.17
     */
    private void outputOldNewsXML(NewsMetadata data, List<NewsEntry> entries,
                                  String sudVersion, String signingKeyName, File to) throws IOException {
        NewsMetadata.Release latestRelease = data.releases.get(0);
        Writer out = null;
        try {
            out = new BufferedWriter(new OutputStreamWriter(new SecureFileOutputStream(to), StandardCharsets.UTF_8));
            out.write("<!--\n");
            // update metadata in old format
            out.write(VERSION_PREFIX);
            if (latestRelease.i2pVersion != null)
                out.write(" version=\"" + latestRelease.i2pVersion + '"');
            if (latestRelease.minVersion != null)
                out.write(" minVersion=\"" + latestRelease.minVersion + '"');
            if (latestRelease.minJavaVersion != null)
                out.write(" minJavaVersion=\"" + latestRelease.minJavaVersion + '"');
            String su3Torrent = "";
            String su2Torrent = "";
            List<String> i2pnet = null;
            List<String> clearnet = null;
            List<String> clearnetssl = null;
            for (NewsMetadata.Update update : latestRelease.updates) {
                if (update.torrent != null) {
                    if ("su3".equals(update.type)) {
                        su3Torrent = update.torrent;
                        i2pnet = update.i2pnet;
                        clearnet = update.clearnet;
                        clearnetssl = update.ssl;
                    } else if ("su2".equals(update.type)) {
                        su2Torrent = update.torrent;
                    }
                }
            }
            if (!su2Torrent.isEmpty())
                out.write(" su2Torrent=\"" + su2Torrent + '"');
            if (!su3Torrent.isEmpty())
                out.write(" su3Torrent=\"" + su3Torrent + '"');
            writeList(out, I2P_SU3_KEY, i2pnet);
            writeList(out, CLEARNET_HTTPS_SU3_KEY, clearnetssl);
            writeList(out, CLEARNET_HTTP_SU3_KEY, clearnet);
            out.write("/>\n");
            // su3 and feed metadata for debugging
            out.write("** News version:\t" + DataHelper.stripHTML(sudVersion) + '\n');
            out.write("** Signed by:\t" + signingKeyName + '\n');
            out.write("** Feed:\t" + DataHelper.stripHTML(data.feedTitle) + '\n');
            out.write("** Feed ID:\t" + DataHelper.stripHTML(data.feedID) + '\n');
            out.write("** Feed Date:\t" + (new Date(data.feedUpdated)) + '\n');
            out.write("-->\n");
            if (entries == null)
                return;
            for (NewsEntry e : entries) {
                if (e.title == null || e.content == null) {continue;}
                out.write("<!-- Entry Date: " + e.updated + " -->\n");
                out.write("<h3>");
                // Warning - update NewsHandler.parseNews() if you change the format
                out.write(DataHelper.formatDate(e.updated));
                out.write(": ");
                out.write(e.title);
                out.write("</h3>\n");
                out.write(e.content);
                out.write("\n\n");
            }
        } finally {
            if (out != null) try {
                out.close();
            } catch (IOException ioe) { /* ignored */ }
        }
    }

    /**
     * <p>Write out key="foo,bar,baz".
     * Values cannot contain ','.
     *
     * @param out the writer the attribute is appended to
     * @param key the attribute name to write
     * @param values if null or empty, does nothing
     * @throws IOException if writing to the writer fails
     * @since 0.9.52
     */
    private static void writeList(Writer out, String key, List<String> values) throws IOException {
        if (values == null || values.isEmpty()) {return;}
        out.write(' ');
        out.write(key);
        out.write("=\"");
        int sz = values.size();
        for (int i = 0; i < sz; i++) {
            out.write(values.get(i));
            if (i != sz - 1) {out.write(',');}
        }
        out.write('"');
    }
}
