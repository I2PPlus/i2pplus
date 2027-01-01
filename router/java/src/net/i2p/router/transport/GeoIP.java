package net.i2p.router.transport;

/**
 * <p>Manages geographic IP lookups using Tor geoip format.
 */

import com.maxmind.db.CHMCache;
import com.maxmind.geoip.InvalidDatabaseException;
import com.maxmind.geoip.LookupService;
import com.maxmind.geoip2.DatabaseReader;
import java.io.BufferedReader;
import java.io.BufferedInputStream;
import java.io.BufferedWriter;
import java.io.File;
import java.io.FileInputStream;
import java.io.IOException;
import java.io.InputStreamReader;
import java.net.InetAddress;
import java.net.UnknownHostException;
import java.io.OutputStreamWriter;
import java.nio.charset.StandardCharsets;
import java.text.DateFormat;
import java.text.DecimalFormat;
import java.text.SimpleDateFormat;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.Date;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.HashSet;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicBoolean;

import java.util.regex.Matcher;
import java.util.regex.Pattern;
import net.i2p.I2PAppContext;
import net.i2p.app.ClientAppManager;
import net.i2p.data.DataHelper;
import net.i2p.data.Hash;
import net.i2p.data.router.RouterAddress;
import net.i2p.data.router.RouterInfo;
import net.i2p.router.Blocklist;
import net.i2p.router.Router;
import net.i2p.router.RouterContext;
import net.i2p.router.BanLogger;
import net.i2p.update.UpdateManager;
import net.i2p.update.UpdateType;
import net.i2p.util.Addresses;
import net.i2p.util.Log;
import net.i2p.util.SecureFileOutputStream;
import net.i2p.util.SystemVersion;

/**
 * <p>Manage geoip lookup in a file with the Tor geoip format.
 * <p>
 * The lookup is expensive, so a lookup is queued with add().
 * The actual lookup of multiple IPs is fired with lookup().
 * To get a country for an IP, use get() which returns a lower-case,
 * generally two-letter country code or null.
 * <p>
 * Everything here uses longs, since Java is signed-only, the file is
 * sorted by unsigned, and we don't store the table in memory
 * (unlike in Blocklist.java, where it's in-memory so we want to be
 * space-efficient).
 *
 */
public class GeoIP {
    /** <p>Logger for the GeoIP lookups. */
    private final Log _log;
    /** <p>The app context. */
    private final I2PAppContext _context;
    /** <p>Records why routers were banned. */
    private static volatile BanLogger _banLogger;
    /** <p>Country names, by country code. */
    private final Map<String, String> _codeToName;
    /** <p>Code to itself to prevent String proliferation. */
    private final Map<String, String> _codeCache;

    /**
     * <p>Country codes, keyed by the IP: an IPv4 address as a non-negative
     * long, the first 8 bytes of an IPv6 address as a signed long.
     */
    private final Map<Long, String> _IPToCountry;
    /** <p>Cap for _IPToCountry to prevent unbounded growth. */
    private static final int MAX_IP_CACHE_SIZE = 32768;

    /** <p>IPv4 addresses queued for lookup. */
    private final Set<Long> _pendingSearch;
    /** <p>IPv6 addresses queued for lookup. */
    private final Set<Long> _pendingIPv6Search;
    /** <p>Addresses searched already without a result. */
    private final Set<Long> _notFound;

    /** <p>True while a lookup run is in progress. */
    private final AtomicBoolean _lock;
    /** <p>Lookups run in the current batch. */
    private int _lookupRunCount;
    /** <p>Countries treated as one, by country code. */
    private static final Map<String, List<String>> _associatedCountries;

    /** <p>Reader for the ASN to organization name lookups. */
    private volatile com.maxmind.db.Reader _asnReader;

    /**
     * <p>Reader for direct GeoLite2 country lookups, opened on first use and kept
     * open for the life of the context, the same way the ASN reader is.
     */
    private volatile DatabaseReader _countryReader;

    /**
     * <p>True once the country database has been looked for and could not be
     * opened. Without this a router with no GeoLite2 file pays a failed open - and
     * an ERROR row from the file check - for every address it ever looks up.
     */
    private volatile boolean _countryOpenFailed;

    /** <p>Property: whether GeoIP lookups are enabled. */
    static final String PROP_GEOIP_ENABLED = "routerconsole.geoip.enable";
    /** <p>Normalize ISP/org names from ASN database (strip suffixes, abbreviate, title-case). */
    static final String PROP_NORMALIZE_ISP = "routerconsole.enableISPNameNormalization";
    /**
     * <p>Property: the directory the GeoIP databases are read from.
     */
    public static final String PROP_GEOIP_DIR = "geoip.dir";
    /**
     * <p>Default GeoIP directory, under the router's base directory.
     */
    public static final String GEOIP_DIR_DEFAULT = "geoip";
    /** <p>Default geoip file name. */
    static final String GEOIP_FILE_DEFAULT = "geoip.txt";
    /**
     * <p>GEOIP2_FILE_DEFAULT.
     */
    public static final String GEOIP2_FILE_DEFAULT = "GeoLite2-Country.mmdb";
    /**
     * <p>Default MaxMind ASN database file name.
     */
    public static final String ASN_FILE_DEFAULT = "db-ip-asn.mmdb";
    /** <p>Default country names file name. */
    static final String COUNTRY_FILE_DEFAULT = "countries.txt";
    /**
     * <p>Property: the last country an IP was seen in, set for the console.
     */
    public static final String PROP_IP_COUNTRY = "i2np.lastCountry";
    /**
     * <p>Property: the Debian-packaged IPv4 GeoIP database path.
     */
    public static final String PROP_DEBIAN_GEOIP = "geoip.dat";
    /**
     * <p>PROP_DEBIAN_GEOIPV6.
     */
    public static final String PROP_DEBIAN_GEOIPV6 = "geoip.v6.dat";
    /** <p>Debian's IPv4 GeoIP database path. */
    private static final String DEBIAN_GEOIP_FILE = "/usr/share/GeoIP/GeoIP.dat";
    /** <p>Debian's IPv6 GeoIP database path. */
    private static final String DEBIAN_GEOIPV6_FILE = "/usr/share/GeoIP/GeoIPv6.dat";
    /** <p>Developer switch disabling the Debian databases. */
    private static final boolean DISABLE_DEBIAN = false;
    /**
     * <p>SystemVersion.isAndroid())
     * True where the Debian databases are usable.
     */
    private static final boolean ENABLE_DEBIAN = !DISABLE_DEBIAN && !(SystemVersion.isWindows() || SystemVersion.isAndroid());
    /**
     * <p>Property: whether to refuse tunnels to destinations in our own country.
     */
    public static final String PROP_BLOCK_MY_COUNTRY = "i2np.blockMyCountry";
    /** <p>Maxmind API. */
    private static final String UNKNOWN_COUNTRY_CODE = "--";
    /** <p>Unknown code from db-ip.com (https://db-ip.com/faq.php). */
    private static final String UNKNOWN_COUNTRY_CODE2 = "ZZ";

    static {
        // To block additional countries b,c,d when blocking country a,
        // put the list a,b,c,d for country a.
        _associatedCountries = new HashMap<>(3);
        List<String> c = new ArrayList<>(3);
        c.add("cn");
        c.add("hk");
        c.add("mo");
        _associatedCountries.put("cn", Collections.unmodifiableList(c));
        _associatedCountries.put("hk", Collections.unmodifiableList(c));
        _associatedCountries.put("mo", Collections.unmodifiableList(c));
    }

    /**
     * <p>GeoIP lookup service for IP to country mapping.
     *
     * @param context RouterContext in production, I2PAppContext for testing only
     */
    public GeoIP(I2PAppContext context) {
        _context = context;
        _log = context.logManager().getLog(GeoIP.class);
        _codeToName = new ConcurrentHashMap<>(512);
        _codeCache = new ConcurrentHashMap<>(512);
        _IPToCountry = new ConcurrentHashMap<>(32768);
        _pendingSearch = ConcurrentHashMap.newKeySet();
        _pendingIPv6Search = ConcurrentHashMap.newKeySet();
        _notFound = ConcurrentHashMap.newKeySet();

        _lock = new AtomicBoolean();
        readCountryFile();
    }

    /** <p>Shutdown and release resources. */
    public void shutdown() {
        _codeToName.clear();
        _codeCache.clear();
        _IPToCountry.clear();
        _pendingSearch.clear();
        _pendingIPv6Search.clear();
        _notFound.clear();
        com.maxmind.db.Reader reader = _asnReader;
        if (reader != null) {
            try { reader.close(); } catch (IOException e) { /* ignore */ }
            _asnReader = null;
        }
        DatabaseReader countryReader = _countryReader;
        if (countryReader != null) {
            try { countryReader.close(); } catch (IOException e) { /* ignore */ }
            _countryReader = null;
        }
        // A database installed after startup is found again after a restart.
        _countryOpenFailed = false;
    }

    /**
     * <p>Blocking lookup of all pending IPs.
     * Results will be added to the table and available via get() after completion.
     * <p>
     * Public for BundleRouterInfos.
     */

    public void blockingLookup() {
        if (!_context.getBooleanPropertyDefaultTrue(PROP_GEOIP_ENABLED)) {
            _pendingSearch.clear();
            _pendingIPv6Search.clear();
            return;
        }
        try {
            LookupJob j = new LookupJob();
            long ts = j.runit();
            if (ts > 0) {updateOurCountry(ts);}
        } catch (Exception e) {
            _log.error("Error during GeoIP lookup (" + DataHelper.messageOf(e) + ")");
        }
    }

    /** <p>Runs the GeoIP lookups for the console. */
    private class LookupJob implements Runnable {
        /** <p>Runs one GeoIP lookup for the console. */
        private LookupJob() {}
        /** <p>Lookups between clears of the not-found set. */
        private static final int CLEAR = 8;

        /**
         * <p>Run the current lookup batch.
         */
        @Override
        public void run() {
            runit();
        }

        /**
         * <p>Loads the GeoIP IPv4 database and reports its timestamp.
         *
         * @return timestamp of the geoip ipv4 file used, or 0 on failure
         */
        public long runit() {
            if (_lock.getAndSet(true))
                return 0;
            int toSearch = 0;
            int found = 0;
            File geoip2 = getGeoIP2();
            DatabaseReader dbr = null;
            long rv = 0;
            long start = _context.clock().now();
            try {
                // clear the negative cache every few runs, to prevent it from getting too big
                if (((++_lookupRunCount) % CLEAR) == 0) {_notFound.clear();}
                // add our detected addresses
                Set<String> addrs = Addresses.getAddresses(false, true);
                for (String ip : addrs) {add(ip);}
                String lastIP = _context.getProperty(Transport.PROP_IP);
                if (lastIP != null) {add(lastIP);}
                lastIP = _context.getProperty(Transport.PROP_IPV6);
                if (lastIP != null) {add(lastIP);}
                // IPv4
                Long[] search = _pendingSearch.toArray(new Long[_pendingSearch.size()]);
                _pendingSearch.clear();
                if (search.length > 0) {
                    toSearch += search.length;
                    Arrays.sort(search);
                    File f = new File(_context.getProperty(PROP_DEBIAN_GEOIP, DEBIAN_GEOIP_FILE));
                    // if we have both, prefer the most recent.
                    // The Debian data can be pretty old.
                    // For now, we use the file date, we don't open it up to get the metadata.
                    if (ENABLE_DEBIAN && f.exists() &&
                        (geoip2 == null || f.lastModified() > geoip2.lastModified())) {
                        // Maxmind v1 database
                        LookupService ls = null;
                        try {
                            ls = new LookupService(f, LookupService.GEOIP_STANDARD);
                            Date date = ls.getDatabaseInfo().getDate();
                            if (date != null) {
                                long time = date.getTime();
                                notifyVersion("GeoIPv4", time);
                                rv = time;
                            }
                            if (_IPToCountry.size() >= MAX_IP_CACHE_SIZE) {_IPToCountry.clear();}
                            for (int i = 0; i < search.length; i++) {
                                Long ipl = search[i];
                                long ip = ipl.longValue();
                                // returns upper case or "--"
                                com.maxmind.geoip.Country cn = ls.getCountry(ip);
                                String uc = cn != null ? cn.getCode() : UNKNOWN_COUNTRY_CODE;
                                if (!uc.equals(UNKNOWN_COUNTRY_CODE)) {
                                    String lc = uc.toLowerCase(Locale.US);
                                    String cached = _codeCache.get(lc);
                                    if (cached == null)
                                        cached = lc;
                                    _IPToCountry.put(ipl, cached);
                                    found++;
                                } else {_notFound.add(ipl);}
                            }
                        } catch (IOException ioe) {
                            _log.error("Looking up GeoIPv4 countries failed", ioe);
                        } catch (InvalidDatabaseException ide) {
                            _log.error("Looking up GeoIPv4 countries failed", ide);
                        } finally {
                            if (ls != null) {ls.close();}
                        }
                    } else if (geoip2 != null) {
                        // Maxmind v2 database
                        try {
                            dbr = openGeoIP2(geoip2);
                            Date buildDate = dbr.getMetadata().getBuildDate();
                            if (buildDate != null) {
                                long time = buildDate.getTime();
                                if (time > 0) {
                                    notifyVersion("GeoIP2", time);
                                    rv = time;
                                }
                            }
                            if (_IPToCountry.size() >= MAX_IP_CACHE_SIZE) {_IPToCountry.clear();}
                            for (int i = 0; i < search.length; i++) {
                                Long ipl = search[i];
                                String ipv4 = toV4(ipl);
                                // returns upper case or null
                                String uc = dbr.country(ipv4);
                                if (uc != null && !uc.equals(UNKNOWN_COUNTRY_CODE2)) {
                                    String lc = uc.toLowerCase(Locale.US);
                                    String cached = _codeCache.get(lc);
                                    if (cached == null)
                                        cached = lc;
                                    _IPToCountry.put(ipl, cached);
                                    found++;
                                } else {
                                    _notFound.add(ipl);
                                }
                            }
                        } catch (IOException ioe) {
                            _log.error("Looking up GeoIP2 IPv4 countries failed", ioe);
                        }
                    } else {
                        // Tor-style database
                        String[] countries = readGeoIPFile(search);
                        if (countries.length > 0) {
                            String geoDir = _context.getProperty(PROP_GEOIP_DIR, GEOIP_DIR_DEFAULT);
                            File geoFile = new File(geoDir);
                            if (!geoFile.isAbsolute())
                                geoFile = new File(_context.getBaseDir(), geoDir);
                            geoFile = new File(geoFile, GEOIP_FILE_DEFAULT);
                            rv = geoFile.lastModified();
                        }
                        if (_IPToCountry.size() >= MAX_IP_CACHE_SIZE) {_IPToCountry.clear();}
                        for (int i = 0; i < countries.length; i++) {
                            if (countries[i] != null) {
                                _IPToCountry.put(search[i], countries[i]);
                                found++;
                            } else {
                                _notFound.add(search[i]);
                            }
                        }
                    }
                }
                // IPv6
                search = _pendingIPv6Search.toArray(new Long[_pendingIPv6Search.size()]);
                _pendingIPv6Search.clear();
                if (search.length > 0) {
                    toSearch += search.length;
                    Arrays.sort(search);
                    File f = new File(_context.getProperty(PROP_DEBIAN_GEOIPV6, DEBIAN_GEOIPV6_FILE));
                    if (ENABLE_DEBIAN && f.exists() &&
                        (geoip2 == null || f.lastModified() > geoip2.lastModified())) {
                        // Maxmind v1 database
                        LookupService ls = null;
                        try {
                            ls = new LookupService(f, LookupService.GEOIP_STANDARD);
                            Date date = ls.getDatabaseInfo().getDate();
                            if (date != null)
                                notifyVersion("GeoIPv6", date.getTime());
                            if (_IPToCountry.size() >= MAX_IP_CACHE_SIZE) {_IPToCountry.clear();}
                            for (int i = 0; i < search.length; i++) {
                                Long ipl = search[i];
                                long ip = ipl.longValue();
                                String ipv6 = toV6(ip);
                                // returns upper case or "--"
                                com.maxmind.geoip.Country cn6 = ls.getCountryV6(ipv6);
                                String uc = cn6 != null ? cn6.getCode() : UNKNOWN_COUNTRY_CODE;
                                if (!uc.equals(UNKNOWN_COUNTRY_CODE)) {
                                    String lc = uc.toLowerCase(Locale.US);
                                    String cached = _codeCache.get(lc);
                                    if (cached == null)
                                        cached = lc;
                                    _IPToCountry.put(ipl, cached);
                                    found++;
                                } else {
                                    _notFound.add(ipl);
                                }
                            }
                        } catch (IOException ioe) {
                            _log.error("Looking up GeoIPv6 countries failed", ioe);
                        } catch (InvalidDatabaseException ide) {
                            _log.error("Looking up GeoIPv6 countries failed", ide);
                        } finally {
                            if (ls != null) ls.close();
                        }
                    } else if (geoip2 != null) {
                        // Maxmind v2 database
                        try {
                            if (dbr == null)
                                dbr = openGeoIP2(geoip2);
                            if (_IPToCountry.size() >= MAX_IP_CACHE_SIZE) {_IPToCountry.clear();}
                            for (int i = 0; i < search.length; i++) {
                                Long ipl = search[i];
                                String ipv6 = toV6(ipl);
                                // returns upper case or null
                                String uc = dbr.country(ipv6);
                                if (uc != null && !uc.equals(UNKNOWN_COUNTRY_CODE2)) {
                                    String lc = uc.toLowerCase(Locale.US);
                                    String cached = _codeCache.get(lc);
                                    if (cached == null)
                                        cached = lc;
                                    _IPToCountry.put(ipl, cached);
                                    found++;
                                } else {
                                    _notFound.add(ipl);
                                }
                            }
                        } catch (IOException ioe) {
                            _log.error("Looking up GeoIP2 IPv6 countries failed", ioe);
                        }
                     } else {
                        // I2P format IPv6 database
                        String[] countries = GeoIPv6.readGeoIPFile(_context, search, _codeCache);
                        if (_IPToCountry.size() >= MAX_IP_CACHE_SIZE) {_IPToCountry.clear();}
                        for (int i = 0; i < countries.length; i++) {
                            if (countries[i] != null) {
                                _IPToCountry.put(search[i], countries[i]);
                                found++;
                            } else {
                                _notFound.add(search[i]);
                            }
                        }
                    }
                }
            } finally {
                if (dbr != null) try { dbr.close(); } catch (IOException ioe) { /* ignored */ }
                _lock.set(false);
            }
            if (_log.shouldInfo())
                _log.info("Finished processing " + toSearch + " GeoIP RouterInfo lookups -> Found: " + found +
                          " (Time taken: " + (_context.clock().now() - start) + "ms)");
            return rv;
        }
    }

    /**
     * <p>Write all IP ranges for country to blocklist-country.txt.
     * Inline, blocking.
     *
     * @param country lower-case two-letter country code
     * @since 0.9.48
     */
    private void countryToIP(String country) {
        while (_lock.getAndSet(true)) {
            try { Thread.sleep(1000); } catch (InterruptedException ie) { Thread.currentThread().interrupt(); return; }
        }
        File geoip2 = getGeoIP2();
        DatabaseReader dbr = null;
        if (_log.shouldInfo())
            _log.info("Generating blocklist for our country " + country);
        long start = _context.clock().now();
        File fout = new File(_context.getConfigDir(), Blocklist.BLOCKLIST_COUNTRY_FILE);
        BufferedWriter out = null;
        List<String> countries = _associatedCountries.get(country);
        if (countries == null)
            countries = Collections.singletonList(country);
        try {
            File f = new File(_context.getProperty(PROP_DEBIAN_GEOIP, DEBIAN_GEOIP_FILE));
            // if we have both, prefer the most recent.
            // The Debian data can be pretty old.
            // For now, we use the file date, we don't open it up to get the metadata.
            if (ENABLE_DEBIAN && f.exists() &&
                (geoip2 == null || f.lastModified() > geoip2.lastModified())) {
                // Maxmind v1 database
                LookupService ls = null; // NOSONAR S2093: LookupService doesn't implement AutoCloseable
                try {
                    out = new BufferedWriter(new OutputStreamWriter(new SecureFileOutputStream(fout), StandardCharsets.UTF_8));
                    ls = new LookupService(f, LookupService.GEOIP_STANDARD);
                    for (String c : countries) {
                        ls.countryToIP(c, out);
                    }
                    out.close();
                    out = null;
                    // App context for unit tests / CLI
                    if (_context.isRouterContext()) {
                        RouterContext ctx = (RouterContext) _context;
                        ctx.blocklist().addCountryFile();
                    }
                } catch (IOException ioe) {
                    _log.error("Exporting the GeoIP country file failed", ioe);
                } catch (InvalidDatabaseException ide) {
                    _log.error("Exporting the GeoIP country file failed", ide);
                } finally {
                    if (ls != null) ls.close();
                }
            } else if (geoip2 != null) {
                // Maxmind v2 database
                try {
                    out = new BufferedWriter(new OutputStreamWriter(new SecureFileOutputStream(fout), StandardCharsets.UTF_8));
                    dbr = openGeoIP2(geoip2);
                    for (String c : countries) {
                        dbr.countryToIP(c, out);
                    }
                    out.close();
                    out = null;
                    // App context for unit tests / CLI
                    if (_context.isRouterContext()) {
                        RouterContext ctx = (RouterContext) _context;
                        ctx.blocklist().addCountryFile();
                    }
                } catch (IOException ioe) {
                    _log.error("Exporting the GeoIP2 country file failed", ioe);
                }
            } else {
                // Tor-style database, unsupported
            }
        } finally {
            if (out != null) try { out.close(); } catch (IOException e) { /* ignored */ }
            if (dbr != null) try { dbr.close(); } catch (IOException ioe) { /* ignored */ }
            _lock.set(false);
        }
        if (_log.shouldInfo())
            _log.info("Finished generating blocklist for our country, time: " + (_context.clock().now() - start));
    }

   /**
    * <p>The GeoIP2 database file to use.
    *
    * @return null if not found
    * @since 0.9.38
    */
    private File getGeoIP2() {
        String geoDir = _context.getProperty(PROP_GEOIP_DIR, GEOIP_DIR_DEFAULT);
        File geoFile = new File(geoDir);
        if (!geoFile.isAbsolute())
            geoFile = new File(_context.getBaseDir(), geoDir);
        geoFile = new File(geoFile, GEOIP2_FILE_DEFAULT);
        if (!geoFile.exists()) {
            if (_log.shouldError())
                _log.error("GeoIP2 file not found: " + geoFile.getAbsolutePath());
            return null;
        }
        return geoFile;
    }

   /**
    * <p>The ASN database file to use.
    *
    * @return null if not found
    * @since 0.9.65+
    */
    private File getASN() {
        String geoDir = _context.getProperty(PROP_GEOIP_DIR, GEOIP_DIR_DEFAULT);
        File geoFile = new File(geoDir);
        if (!geoFile.isAbsolute())
            geoFile = new File(_context.getBaseDir(), geoDir);
        geoFile = new File(geoFile, ASN_FILE_DEFAULT);
        if (!geoFile.exists()) {
            if (_log.shouldDebug())
                _log.debug("ASN database not found: " + geoFile.getAbsolutePath());
            return null;
        }
        return geoFile;
    }

   /**
    * <p>Open the ASN database reader (lazy, cached).
    *
    * @return the reader for the ASN database, or null if the database file is missing
    * @throws IOException if the file exists but cannot be read as a MaxMind database
    */
    private com.maxmind.db.Reader openASN() throws IOException {
        File asnFile = getASN();
        if (asnFile == null) {return null;}
        com.maxmind.db.Reader rv = new com.maxmind.db.Reader(asnFile);
        if (_log.shouldDebug()) {_log.debug("Opened ASN Database, Metadata: " + rv.getMetadata());}
        // The update page formats a numeric version as a date. The db-ip ASN
        // metadata description is a product name ("DB-IP.com - IP to ASN"),
        // not a version, so report the database build date like the other DBs.
        Date buildDate = rv.getMetadata().getBuildDate();
        long ver = buildDate != null ? buildDate.getTime() : asnFile.lastModified();
        notifyVersion(_context, "ASN", ver);
        return rv;
    }

    /**
     * <p>The organization name for an IP from the local ASN database.
     * Returns the AS organization (e.g. "Google LLC") or null if not found.
     *
     * @param ipAddress IPv4 or IPv6 address string, anything else is not in the
     *                  database and yields null
     * @return org name or null
     * @since 0.9.65+
     */
    public String getOrgName(String ipAddress) {
        if (ipAddress == null || ipAddress.isEmpty()) {return null;}
        // The database is keyed by address, so a value that is not one - an
        // address with its port still attached, say - cannot be in it, and
        // parsing it is what wrote a warning for every call.
        if (!Addresses.isIPAddress(ipAddress)) {
            if (_log.shouldDebug())
                _log.debug("ASN lookup skipped -> Not an IP address (Address: " + ipAddress + ')');
            return null;
        }
        try {
            com.maxmind.db.Reader reader = _asnReader;
            if (reader == null) {
                synchronized (this) {
                    reader = _asnReader;
                    if (reader == null) {
                        reader = openASN();
                        _asnReader = reader;
                    }
                }
            }
            if (reader == null) {return null;}
            InetAddress ia = InetAddress.getByName(ipAddress);
            Object result = reader.get(ia);
            if (result instanceof Map) {
                @SuppressWarnings("unchecked")
                Map<String, Object> map = (Map<String, Object>) result;
                Object org = map.get("autonomous_system_organization");
                if (org instanceof String) {
                    String raw = (String) org;
                    if (_context.getProperty(PROP_NORMALIZE_ISP, true)) {
                        return normalizeOrgName(raw);
                    }
                    return raw;
                }
            }
        } catch (Exception e) {
            if (_log.shouldWarn())
                _log.warn("ASN lookup failed for " + ipAddress + " -> " + DataHelper.messageOf(e));
        }
        return null;
    }


    /** <p>Known broken org names in the MaxMind ASN DB — straight replacements. */
    private static final Map<String, String> ASN_DB_OVERRIDES;
    static {
        ASN_DB_OVERRIDES = new HashMap<>();
        // Word-by-word character-reversed names from MaxMind ASN DB
        ASN_DB_OVERRIDES.put("setarimE moceleT puorG oC talasitepuorG CSJP", "Emirates Telecom Group");
        ASN_DB_OVERRIDES.put("ciT san. ireltemziH misiliB moceleT sitnaltA", "Atlantis Telecom Bilisim Hizmetleri Tic. San.");
        ASN_DB_OVERRIDES.put("CSJP )puorG talasite( oC puorG moceleT setarimE", "Emirates Telecom Group (etisalat Group)");
        ASN_DB_OVERRIDES.put("eteicoS esiacnarF uD enohpeletoidaR", "SFR");
        ASN_DB_OVERRIDES.put("eteicoS esiacnarF uD enohpeletoidaR - RFS", "SFR");
        ASN_DB_OVERRIDES.put("RFS - enohpeletoidaR uD esiacnarF eteicoS", "SFR");
        ASN_DB_OVERRIDES.put("eteicoS esiacnarF uD enohpeletoidaR - RFS  SFR - Radiotelephone Du Francaise Societe", "SFR");
        // NetCologne (German ISP) — doubly reversed
        ASN_DB_OVERRIDES.put("engolocteN tfahcslleseG ruF noitakinummokeleT mbH", "NetCologne");
        ASN_DB_OVERRIDES.put("Hbm Telekommunikation Fur Gesellschaft Netcologne", "NetCologne");
        ASN_DB_OVERRIDES.put("engolocteN tfahcslleseG ruF noitakinummokeleT mbH  Hbm Telekommunikation Fur Gesellschaft Netcologne", "NetCologne");
        // Peru Telecom infrastructure company — fully reversed string
        ASN_DB_OVERRIDES.put("ollorraseD arutcurtsearfnI moceleT UREP .S C", "Peru Telecom");
        ASN_DB_OVERRIDES.put("C S. PERU Telecom Infraestructura Desarrollo", "Peru Telecom");
        ASN_DB_OVERRIDES.put("etavirP namssenisuB vonayruB nitnatsnoK", "Private Business von Knutsen");
        ASN_DB_OVERRIDES.put("oixenI eigolonhcetsnoitamrofnI dnU", "Und Informationstechnologie Inexio");
        // Moroccan ONPT — fully reversed French name
        ASN_DB_OVERRIDES.put("MAI /tpnO moceleT tE setsoP seD ltaN eciffO", "Morocco Telecom");
        ASN_DB_OVERRIDES.put("Office Natl Des Postes Et Telecom Onpt/ IAM", "Morocco Telecom");
        // First/last char case-swap corrupted names from MaxMind ASN DB
        ASN_DB_OVERRIDES.put("techteL LMDS comunicacioneS interactivaS S", "Techtel");
        ASN_DB_OVERRIDES.put("lethceT SDML senoicacinumoC savitcaretnI S", "Techtel");
        // Vodafone Portugal — doubly reversed Portuguese name
        ASN_DB_OVERRIDES.put("enofadoV lagutroP - seocacinummoC siaosseP S", "Vodafone Portugal");
        ASN_DB_OVERRIDES.put("S Pessoais Communicacoes - Portugal Vodafone", "Vodafone Portugal");
        // Doubly-reversed "Cloud Technologies LLC Trading ..." with domain fragments
        ASN_DB_OVERRIDES.put("Cloud Seigolonhcet CLL Gnidart Sa Ur.duolc", "Cloud.RU");
        ASN_DB_OVERRIDES.put("Ur.duolc Sa Gnidart CLL Seigolonhcet Cloud", "Cloud.RU");
        // Word-order + char-reversed: "Matteo Martelloni Trading as Deluxhost"
        ASN_DB_OVERRIDES.put("Tsohxuled Sa Gnidart Inolletram Oettam", "Matteo Martelloni");
        // Title-case variant of Techtel not caught by existing reversed-word overrides
        ASN_DB_OVERRIDES.put("Techtel LMDS Comunicaciones Interactivas S", "Techtel");
        // Personal name with "as trading" reversed
        ASN_DB_OVERRIDES.put("Matteo Filiberto Sciacca Trading Sa Loclix", "Matteo Filiberto Sciacca Trading");
        // Word-order reversed personal name
        ASN_DB_OVERRIDES.put("Ip-projects Sa Trading Schinzel Sebastian Michael", "IP Projects");
        // db-ip.com ASN DB naming fixes
        ASN_DB_OVERRIDES.put("Telefonica Germany GMBH & Co.ohg", "Telefonica Germany");
        ASN_DB_OVERRIDES.put("PJSC Rostelecom", "Rostelecom");
        ASN_DB_OVERRIDES.put("Comcast Cable Comms", "Comcast Cable");
        ASN_DB_OVERRIDES.put("AT&T Enterprises, LLC", "AT&T");
        ASN_DB_OVERRIDES.put("AT&T Enterprises", "AT&T");
        ASN_DB_OVERRIDES.put("AT&T Services, Inc.", "AT&T");
        ASN_DB_OVERRIDES.put("&T Enterprises", "AT&T");
        ASN_DB_OVERRIDES.put("&t Enterprises", "AT&T");
        ASN_DB_OVERRIDES.put("&T", "AT&T");
        ASN_DB_OVERRIDES.put("&t", "AT&T");
    }

    /**
     * <p>Common org/internet words used to detect character-reversed names.
     * If enough words in a name match their reversed form, the name is auto-reversed.
     */
    private static final Set<String> KNOWN_WORDS = new HashSet<>(Arrays.asList(
        // Core business/org terms
        "private", "business", "telecom", "group", "network", "internet",
        "services", "systems", "technology", "communications", "corporate",
        "trading", "international", "national", "global", "online", "digital",
        "security", "hosting", "solutions", "consulting", "management",
        "information", "development", "engineering",
        "university", "college", "institute", "foundation", "association",
        "government", "municipal", "regional", "local", "federal",
        // Infrastructure
        "cable", "wireless", "mobile", "broadband", "fiber", "optical",
        "data", "cloud", "server", "host", "domain", "portal",
        "connection", "direct", "perfect",
        // Science/education
        "research", "science", "physics", "logical", "mathematics",
        "medical", "health", "education",
        // Media
        "media", "entertainment", "production", "broadcast", "radio",
        "television", "telephone", "satellite", "space",
        // Industry
        "energy", "power", "electric", "gas", "oil", "mining",
        "finance", "bank", "insurance", "investment", "capital",
        "real", "estate", "property", "construction", "building",
        "transport", "logistics", "shipping", "airline", "marine",
        "food", "agriculture", "environment", "ecology",
        "software", "hardware", "electronics", "semiconductor",
        "automotive", "aerospace", "defense", "military",
        // Domain/tech abbreviations
        "com", "net", "org", "edu", "gov", "co", "ltd", "inc",
        "corp", "gmbh", "sarl", "sas", "bv", "nv", "ab", "kk",
        "pjsc", "jsc", "sa", "sl", "s.a.", "s.l.", "s.r.l.", "sas",
        // Country/region names
        "france", "germany", "spain", "italy", "china", "japan",
        "korea", "india", "brazil", "russia", "canada", "australia",
        "emirates", "saudi", "egypt", "nigeria", "kenya",
        // City names
        "amsterdam", "london", "berlin", "paris", "tokyo",
        "virginia", "california", "texas", "florida", "york",
        // Common brand/org words
        "radio", "telephone", "telecom", "societe", "residential",
        "people", "communicate", "recommend", "balance",
        "academy", "pharmacy", "hospital", "clinic",
        "studio", "laboratory", "library", "museum",
        "church", "temple", "mosque",
        "market", "store", "shop", "retail",
        "travel", "hotel", "restaurant",
        "sports", "fitness", "gym",
        "design", "creative", "art",
        "legal", "law", "accounting",
        "marketing", "advertising", "publishing",
        "printing", "packaging", "manufacturing",
        "industrial", "chemical", "pharmaceutical",
        "biotechnology", "nanotechnology",
        "automobile", "aviation", "navigation",
        "robotics", "automation", "instrumentation",
        // German compound words common in MaxMind ASN DB
        "telekommunikation", "informationstechnologie", "dienstleistung",
        "versicherung", "elektronik", "netzwerk", "datenverarbeitung",
        "nachrichtentechnik", "systemhaus", "systemintegration",
        "unternehmen", "dienstanbieter", "breitband", "glasfaser",
        // French/Spanish/Portuguese common org words
        "telecomunicaciones", "telecomunicacao", "informatica",
        "soluciones", "servicios", "tecnologia", "comunicacoes",
        "provedores", "redes", "societe", "entreprise",
        // Telecom brand names (for case-swap detection)
        "etisalat", "techtel"
    ));

    /**
     * <p>Reverse a single word.
     *
     * @param word the characters to reverse
     * @return the same characters in the opposite order
     */
    private static String reverseWord(String word) {
        return new StringBuilder(word).reverse().toString();
    }

    /** <p>Suffixes to strip from org names — single combined alternation (44→1). */
    private static final Pattern SUFFIX_ALL = Pattern.compile(
        "(?:,?\\s+Pty\\.?\\s+Ltd\\.?|,?\\s+PTY\\s+LTD\\.?|" +
        ",?\\s+Limited\\s+Liability\\s+Partnership\\.?|" +
        ",?\\s+Limited\\.?|,?\\s+LIMITED\\.?|" +
        ",?\\s+Ltd\\.?\\s+Co\\.?|,?\\s+LTD\\.?\\s+CO\\.?|" +
        ",?\\s+Ltd\\.?|,?\\s+LTD\\.?|,\\s*Ltd\\.?|,\\s*LTD\\.?|" +
        ",?\\s+Inc\\.?|,?\\s+INC\\.?|,?\\s+Incorporated\\.?|" +
        ",?\\s+LLC\\.?|,?\\s+LLP\\.?|" +
        ",?\\s+Corporation\\.?|,?\\s+CORPORATION\\.?|" +
        ",?\\s+Corp\\.?\\s+Co\\.?|,?\\s+Corp\\.?|,?\\s+CORP\\.?|" +
        ",?\\s+Company\\.?|,?\\s+COMPANY\\.?|" +
        ",?\\s+Co\\.?\\s+Ltd\\.?|,?\\s+CO\\.?\\s+LTD\\.?|" +
        ",?\\s+Co\\.?|,?\\s+CO\\.?|" +
        ",?\\s+S\\.?\\s+A\\.?\\s+R\\.?\\s+L\\.?|" +
        ",?\\s+S\\.?\\s+r\\.?\\s+l\\.?|" +
        ",?\\s+S\\.?\\s+A\\.?|,?\\s+SA\\.?|" +
        ",?\\s+GmbH\\s*&\\s+Co\\.?\\s+KG\\.?|" +
        ",?\\s+GmbH\\s*&\\s+Co\\.?|,?\\s+GmbH\\.?|" +
        ",?\\s+B\\.?\\s*V\\.?|,?\\s+BV\\.?|" +
        ",?\\s+N\\.?\\s+V\\.?|,?\\s+NV\\.?|" +
        ",?\\s+PLC\\.?|" +
        ",?\\s+Group\\.?|,?\\s+GROUP\\.?|" +
        ",?\\s+SpA\\.?|" +
        ",?\\s+Sp\\.?\\s+Z\\s+o\\.?\\s+o\\.?\\s+L\\.?|" +
        ",?\\s+Pvt\\.?\\s*(?:Ltd\\.?)?|" +
        ",?\\s+PVT\\.?\\s*(?:LTD\\.?)?|" +
        ",?\\s+PJSC\\.?|,?\\s+Copjsc\\.?)$",
        Pattern.CASE_INSENSITIVE
    );

    /** <p>Words to keep uppercase. */
    private static final Set<String> KEEP_UPPER = new HashSet<>(Arrays.asList(
        "IP", "IPv4", "IPv6", "ATM", "TV", "DNS", "IPTV", "AS",
        "USA", "UK", "EU", "APAC", "EMEA", "LAN", "WAN", "DSL",
        "ISDN", "GSM", "CDMA", "UMTS", "LTE", "WiFi", "WiMAX",
        "LLC", "LTD", "INC", "CORP", "GMBH", "PLC", "AG", "SE", "AB", "KK",
        "JSC", "OAO", "ZAO", "OOO", "CN",
        "IMS", "TOT", "ISPS",
        "ABSA", "MTN", "VOD", "TELKOM", "SBC", "BT", "AT&T", "NTL",
        "RCN", "MCI"
    ));

    /** <p>Brand names that should keep their exact casing. */
    private static final Map<String, String> BRAND_NAMES = new HashMap<>();
    static {
        String[][] brands = {
            {"SoftBank", "SoftBank"}, {"T-Mobile", "T-Mobile"}, {"Telia", "Telia"},
            {"KPN", "KPN"}, {"IIJ", "IIJ"}, {"NTT", "NTT"}, {"KDDI", "KDDI"},
            {"SK", "SK"}, {"LG", "LG"}, {"Qwest", "Qwest"}, {"Sprint", "Sprint"},
            {"Verizon", "Verizon"}, {"Comcast", "Comcast"}, {"Charter", "Charter"},
            {"Cogent", "Cogent"}, {"Hurricane", "Hurricane"}, {"Telenor", "Telenor"},
            {"Tele2", "Tele2"}, {"Swisscom", "Swisscom"}, {"Deutsche", "Deutsche"},
            {"Orange", "Orange"}, {"Telefonica", "Telefonica"},
        };
        for (String[] b : brands) {BRAND_NAMES.put(b[0], b[1]);}
    }

    /**
     * <p>Vodafone subsidiaries: "Vodafone &lt;Country&gt;" names, longest first so a
     * multi-word country matches before a shorter prefix of it.
     */
    private static final List<String> VODAFONE_COUNTRIES;
    /** <p>Vodafone regional brand aliases that are not country names. */
    private static final Map<String, String> VODAFONE_ALIASES;
    static {
        List<String> countries = new ArrayList<>(Arrays.asList(
            // Multi-word first so "Czech Republic" wins over a shorter prefix
            "Czech Republic", "New Zealand", "South Africa", "United Kingdom",
            "United States", "Saudi Arabia", "Costa Rica", "Dominican Republic",
            "El Salvador", "Puerto Rico", "Papua New Guinea", "Trinidad and Tobago",
            "Bosnia and Herzegovina", "North Macedonia", "Equatorial Guinea",
            "Ivory Coast", "Cape Verde", "Sierra Leone", "Sri Lanka", "South Korea",
            "North Korea", "United Arab Emirates", "Hong Kong", "Timor Leste",
            "Solomon Islands", "Marshall Islands", "Cayman Islands", "Virgin Islands",
            "Antigua and Barbuda", "Saint Kitts and Nevis", "Saint Lucia",
            "Saint Vincent and the Grenadines", "San Marino", "Vatican City",
            "Falkland Islands", "Faroe Islands", "Turks and Caicos",
            "Netherlands Antilles", "Central African Republic", "South Sudan",
            "Democratic Republic of the Congo", "Trinidad and Tobago",
            // Single-word countries (English and local spellings as in the ASN DB)
            "Albania", "Algeria", "Argentina", "Armenia", "Australia", "Austria",
            "Azerbaijan", "Bahrain", "Bangladesh", "Belarus", "Belgium", "Bolivia",
            "Botswana", "Brazil", "Brunei", "Bulgaria", "Cambodia", "Cameroon",
            "Canada", "Chile", "China", "Colombia", "Congo", "Croatia", "Cuba",
            "Cyprus", "Denmark", "Ecuador", "Egypt", "Estonia", "Ethiopia",
            "Fiji", "Finland", "France", "Gabon", "Gambia", "Georgia", "Germany",
            "Ghana", "Greece", "Guatemala", "Honduras", "Hungary", "Iceland",
            "India", "Indonesia", "Iran", "Iraq", "Ireland", "Israel", "Italia",
            "Italy", "Jamaica", "Japan", "Jordan", "Kazakhstan", "Kenya",
            "Kosovo", "Kuwait", "Kyrgyzstan", "Latvia", "Lebanon", "Lesotho",
            "Liberia", "Libya", "Lithuania", "Luxembourg", "Madagascar",
            "Malawi", "Malaysia", "Maldives", "Mali", "Malta", "Mauritania",
            "Mauritius", "Mexico", "Moldova", "Mongolia", "Montenegro",
            "Morocco", "Mozambique", "Myanmar", "Namibia", "Nepal",
            "Netherlands", "Nicaragua", "Niger", "Nigeria", "Norway", "Oman",
            "Pakistan", "Palestine", "Panama", "Paraguay", "Peru", "Philippines",
            "Poland", "Portugal", "Qatar", "Romania", "Russia", "Rwanda",
            "Senegal", "Serbia", "Singapore", "Slovakia", "Slovenia", "Somalia",
            "Spain", "Sudan", "Suriname", "Swaziland", "Sweden", "Switzerland",
            "Syria", "Taiwan", "Tajikistan", "Tanzania", "Thailand", "Togo",
            "Tunisia", "Turkiye", "Turkey", "Turkmenistan", "Uganda", "Ukraine",
            "Uruguay", "Uzbekistan", "Venezuela", "Vietnam", "Yemen", "Zambia",
            "Zimbabwe", "Espana", "UAE", "UK", "USA"
        ));
        countries.sort((a, b) -> b.length() - a.length());
        VODAFONE_COUNTRIES = Collections.unmodifiableList(countries);
        Map<String, String> aliases = new HashMap<>();
        // Vodafone Ono was the Spanish cable operator, merged into Vodafone Espana
        aliases.put("Ono", "Espana");
        VODAFONE_ALIASES = Collections.unmodifiableMap(aliases);
    }

    /** <p>Trailing generic words to drop (redundant suffixes like "Communications", "Services"). */
    private static final Pattern TRAILING_VERBOSE = Pattern.compile(
        "\\s*(?:\\bCommunications?\\b|\\bTelecommunications?\\b|\\bNetworks?\\b|\\bSolutions?\\b|" +
        "\\bServices?\\b|\\bSystems?\\b|\\bTechnolog(?:y|ies)\\b|\\bComputer\\b|\\bPrivate\\b)\\s*$",
        Pattern.CASE_INSENSITIVE
    );

    /**
     * <p>China carrier network labels and region designators to drop (China169 backbone,
     * IP Network, Province, Municipality, Autonomous Region); leftover spaces are
     * collapsed by the DOUBLE_SPACE step below.
     */
    private static final Pattern CHINA_VERBOSE = Pattern.compile(
        "(?:China169|Backbone|IP Networks?|Province|Municipality|Autonomous Region)",
        Pattern.CASE_INSENSITIVE
    );

    /** <p>Abbreviation map for verbose words. */
    private static final Map<String, String> ABBREV_MAP;
    /** <p>Single combined abbreviation pattern. */
    private static final Pattern ABBREV_ALL;
    static {
        Map<String, String> map = new HashMap<>();
        String[][] entries = {
            {"Telecomunicaciones", "Telecom"}, {"Telecomunicacoes", "Telecom"},
            {"Companhia", "Co"}, {"Compania", "Co"},
            {"Servicios", "Svc"}, {"Servicio", "Svc"}, {"Servicos", "Svc"},
            {"Redes", "Net"}, {"Cooperativa", "Coop"}, {"Sociedad", "SA"},
            {"Comunicacao", "Comms"}, {"Comunicacoes", "Comms"},
            {"Communications", "Comms"},
            {"Informatica", "IT"}, {"Tecnologia", "Tech"},
            {"Technology", "Tech"}, {"Technologies", "Tech"},
            {"Multimidia", "Multi"}, {"Equipamentos", "Equip"},
            {"Provedores", "Prov"}, {"Provedor", "Prov"},
            {"Solucoes", "Sols"}, {"Solutions", "Sols"},
            {"Associacao", "Assoc"}, {"Comercio", "Comm"},
            {"Desenvolvimento", "Dev"}, {"Economico", "Econ"},
            {"Nacional", "Natl"}, {"Internacional", "Intl"},
            {"University", "Univ"}, {"Company", "Co"},
            {"Telekomunikasyon", "Telecom"}, {"Komunikasi", "Comms"},
            {"Informatika", "IT"}, {"Sirketi", "Co"}, {"Ticaret", "Trade"},
            {"Limited", "Ltd"}, {"Mbh", "GmbH"}, {"Information", "Info"},
            {"Centre", "Center"}, {"Department", "Dept"}, {"Agricultural", "Agri"},
            {"Technical", "Tech"}, {"Metropolitan", "Metro"}, {"Headquarters", "HQ"},
            {"Corporation", "Corp"}, {"Organization", "Org"}, {"Institution", "Inst"},
            {"Administration", "Admin"}, {"Commission", "Comm"}, {"Authority", "Auth"},
            {"Institute", "Inst"}, {"Foundation", "Fdn"}, {"Association", "Assoc"},
            {"Committee", "Comm"}, {"Division", "Div"}, {"Directorate", "Dir"},
            {"Ministry", "Min"}, {"National", "Natl"}, {"Federal", "Fed"},
            {"Telecommunications", "Telecom"}, {"Infrastructure", "Infra"},
            {"Industries", "Ind"}, {"Industrial", "Ind"},
            {"Multimedia", "Multi"}, {"Negocios", "Biz"},
            {"Ingenieria", "Eng"}, {"Ingenieur", "Eng"},
            {"Kommunale", "Muni"}, {"Regionalis", "Regional"},
            {"Autonomous", "Auto"}, {"Non-profit", "Nonprofit"},
            {"Networks", "Net"}, {"Services", "Svc"}, {"Telephone", "Phone"},
        };
        for (String[] e : entries) { map.put(e[0].toLowerCase(Locale.ROOT), e[1]); }
        ABBREV_MAP = Collections.unmodifiableMap(map);
        // Build alternation: longest-first for word-boundary matching
        List<String> keys = new ArrayList<>(map.keySet());
        keys.sort((a, b) -> b.length() - a.length());
        StringBuilder sb = new StringBuilder();
        sb.append("\\b(");
        for (int i = 0; i < keys.size(); i++) {
            if (i > 0) sb.append("|");
            sb.append(Pattern.quote(keys.get(i)));
        }
        sb.append(")\\b");
        ABBREV_ALL = Pattern.compile(sb.toString(), Pattern.CASE_INSENSITIVE);
    }

    /**
     * <p>Single-pass abbreviation replacement (was 29× replaceAll).
     *
     * @param name the organisation name to shorten
     * @return the name with every verbose-word match replaced by its abbreviation
     */
    private static String applyAbbreviation(String name) {
        StringBuilder sb = new StringBuilder(name.length() + 16);
        Matcher m = ABBREV_ALL.matcher(name);
        int last = 0;
        while (m.find()) {
            sb.append(name, last, m.start());
            sb.append(ABBREV_MAP.get(m.group(1).toLowerCase(Locale.ROOT)));
            last = m.end();
        }
        sb.append(name, last, name.length());
        return sb.toString();
    }

    /** <p>Filler prepositions/articles to drop. */
    private static final Pattern FILLER_DROP = Pattern.compile(
        "\\b(?:de|do|da|dos|das|em|para|por|com|e|y|o|a|os|as|dan|serta|untuk|dari|ke|pada|" +
        "im|am|von|der|den|del|della|delle|dello|alla|alle|il|le|la|i|gli|un|una|sul|negli|nel|" +
        "ve|fuer|and|of|the|for|in|on|at(?!&)|to|by|with|from|as|is|or)\\b",
        Pattern.CASE_INSENSITIVE
    );

    /** <p>Embedded ASN numbers (e.g. AS12345). */
    private static final Pattern ASN_EMBEDDED = Pattern.compile("\\bAS\\d+\\b\\s*", Pattern.CASE_INSENSITIVE);
    /** <p>Matches a trailing AS number in an organization name. */
    private static final Pattern ASN_TRAILING = Pattern.compile("\\s*\\bAS\\d+\\b$", Pattern.CASE_INSENSITIVE);

    /** <p>Paired single quotes around text (e.g. 'TIMEWEB') — keeps internal apostrophes like O'Brien. */
    private static final Pattern PAIRED_SINGLE_QUOTES = Pattern.compile("'([^']{2,})'");

    /** <p>Parentheticals to strip (anywhere, not just trailing). */
    private static final Pattern PAREN_ALL = Pattern.compile("\\s*\\([^)]{0,50}\\)\\s*");

    /** <p>Normalize mangled dash separators: "hosted- -vdsina" → "hosted - vdsina". */
    private static final Pattern DASH_SPACE_DASH = Pattern.compile("(\\w)-\\s+-(\\w)");

    /** <p>Leading/trailing junk. */
    private static final Pattern LEADING_JUNK = Pattern.compile("^[-\u2013\u2014\\s\"']+");
    /** <p>Matches trailing punctuation in an organization name. */
    private static final Pattern TRAILING_JUNK = Pattern.compile("[-\u2013\u2014\\s\"']+$");
    /** <p>Matches doubled commas in an organization name. */
    private static final Pattern DOUBLE_COMMA = Pattern.compile(",\\s*,");
    /** <p>Matches doubled spaces in an organization name. */
    private static final Pattern DOUBLE_SPACE = Pattern.compile("  +");
    /** <p>Whitespace split. */
    private static final Pattern SPACE_SPLIT = Pattern.compile("\\s+");
    /** <p>Leading/trailing punctuation trim. */
    private static final Pattern LEADING_TRAILING_JUNK = Pattern.compile("^[ ,.]+|[ ,.]+$");

    /** <p>Verbose prefixes to strip — single combined alternation (3→1). */
    private static final Pattern STRIP_PREFIX_ALL = Pattern.compile(
        "^(?:Internet Domain Name System|" +
        "Internet (?:Backbone|Network|Service|Provider|Telecom|Communications)|" +
        "Autonomous System(?:\\s+Number)?\\s+(?:of|for))\\s+",
        Pattern.CASE_INSENSITIVE
    );

    /** <p>Filler words that can be trimmed from long names. */
    private static final Pattern FILLER_WORDS = Pattern.compile(
        "\\b(?:Center|Centre|Engineering|Development|Technical|Technology|Information|" +
        "Communications?|Telecommunications?|Network(?:s)?|Services?|Solutions?|Systems?|" +
        "Global|International)\\b",
        Pattern.CASE_INSENSITIVE
    );

    /** <p>Precompiled pattern for short all-caps acronym detection. */
    private static final Pattern ACRONYM_PATTERN = Pattern.compile("[A-Z]+");

    /** <p>Names that should be returned as-is — single combined pattern vs array. */
    private static final Pattern SKIP_ALL = Pattern.compile(
        "^(?:Reserved\\s+AS|Autonomous\\s+System\\s+number|N/?A)$",
        Pattern.CASE_INSENSITIVE
    );

    /**
     * <p>Detect and fix character-reversed words from MaxMind ASN DB.
     * e.g. "eteicoS esiacnarF uD enohpeletoidaR" -&gt; "Societe France Du RadioTelephone"
     * <p>
     * Detection passes:
     * 1. Word-by-word: words starting lowercase and ending uppercase are likely reversed.
     * 2. Full-string: try reversing the entire name for compound words without spaces.
     * 3. First/last char case-swap: turns "techteL" back into "Techtel".
     * 4. Full word-level char reversal: reverse every word unconditionally, catching
     * all-lowercase reversed words like "enofadov" where decode isn't in known-words.
     * 5. Word-order reversal: flip the word order (catches "loclix as trading...").
     * 6. Combined: char-reversal then word-order, catching both at once, as in
     * "tsohxuled sa gnidart inolletram oettam".
     * Also detects "as trading" pattern which strongly signals word-order is reversed.
     * Picks whichever pass scores highest (known-word matches + title-case words).
     * <p>
     * AS numbers must be stripped before calling this (see normalizeOrgName).
     *
     * @param name the organisation name as read from the database
     * @return the corrected name, or the input unchanged if no reversal was detected
     */
    private static String fixReversedWords(String name) {
        String[] words = SPACE_SPLIT.split(name);
        if (words.length < 1) {return name;}

        // Pass 1: full-string reversal (handles compound words and whole-string reversals)
        String fullResult = tryFullStringReversal(name);

        // Pass 2: word-by-word reversal using case-pattern + known-word detection
        String wordResult = tryWordReversal(words);

        // Pass 3: first/last char case-swap (handles "techteL" → "Techtel" corruption)
        String caseResult = tryCaseSwap(words);

        // Pass 4: full word-level character reversal (every word, no detection needed)
        String allWordResult = tryFullWordReversal(words);

        // Pass 5: word-order reversal (reverse word sequence)
        String wordOrderResult = tryWordOrderReversal(name);

        // Pass 6: combined — char-reversal then word-order reversal
        // Catches names reversed at both levels like "tsohxuled sa gnidart inolletram oettam"
        String combinedResult = "";
        if (!allWordResult.isEmpty()) {
            combinedResult = tryWordOrderReversal(allWordResult);
        }

        // "as trading" pattern detection — strong signal of word-order reversal
        String asTradingResult = tryFixAsTrading(name, allWordResult);

        // Score by known-word matches (weighted) + title-case words
        int fullScore = scoreCandidate(fullResult);
        int wordScore = scoreCandidate(wordResult);
        int caseScore = scoreCandidate(caseResult);
        int allWordScore = scoreCandidate(allWordResult);
        int wordOrderScore = scoreCandidate(wordOrderResult);
        int combinedScore = scoreCandidate(combinedResult);
        int asTradingScore = scoreCandidate(asTradingResult);

        // Pick the best scoring result
        String best = name;
        int bestScore = scoreCandidate(name);
        if (fullScore > bestScore) {best = fullResult; bestScore = fullScore;}
        if (wordScore > bestScore) {best = wordResult; bestScore = wordScore;}
        if (caseScore > bestScore) {best = caseResult; bestScore = caseScore;}
        if (allWordScore > bestScore) {best = allWordResult; bestScore = allWordScore;}
        if (wordOrderScore > bestScore) {best = wordOrderResult; bestScore = wordOrderScore;}
        if (combinedScore > bestScore) {best = combinedResult; bestScore = combinedScore;}
        if (asTradingScore > bestScore) {best = asTradingResult;}

        // Fallback: if any pass detected reversed words, accept even without known-word matches
        if (best.equals(name) && !wordResult.isEmpty()) {return wordResult;}
        if (best.equals(name) && !allWordResult.isEmpty() && allWordScore > scoreCandidate(name)) {
            return allWordResult;
        }
        return best;
    }

    /**
     * <p>Score a candidate by known-word matches (weighted 3x) plus title-case word count.
     * Title-case words are a strong signal because ASN org names are stored title-cased,
     * and reversed names are all-lowercase.
     *
     * @param text the candidate name to score
     * @return the score, or -1 for an empty candidate so that it always loses
     */
    private static int scoreCandidate(String text) {
        if (text.isEmpty()) return -1;
        return countKnownWordMatches(text) * 3 + countTitleCaseWords(text);
    }

    /**
     * <p>Count words starting with uppercase (title-case signal for proper org names).
     *
     * @param text the name to scan
     * @return how many space-separated words of two or more characters start with an
     *         uppercase letter
     */
    private static int countTitleCaseWords(String text) {
        int count = 0;
        for (String w : SPACE_SPLIT.split(text)) {
            if (w.length() >= 2 && Character.isUpperCase(w.charAt(0))) {
                count++;
            }
        }
        return count;
    }

    /**
     * <p>Detect "as trading" pattern (lowercase), a strong signal that word order is
     * reversed.
     * A correct org name has "Trading as X", but word-order reversal produces
     * "X as trading".
     * Also checks the char-reversed candidate for the same pattern.
     *
     * @param name the original organisation name
     * @param allWordReversed the candidate with every word char-reversed, may be empty
     * @return the reordered name when the "as trading" pattern is present, otherwise ""
     */
    private static String tryFixAsTrading(String name, String allWordReversed) {
        // Check original name
        String direct = tryWordOrderIfHasAsTrading(name);
        if (!direct.isEmpty()) return direct;
        // Check char-reversed name (catches "sa gnidart" in "tsohxuled sa gnidart...")
        if (!allWordReversed.isEmpty()) {
            String viaCharRev = tryWordOrderIfHasAsTrading(allWordReversed);
            if (!viaCharRev.isEmpty()) return viaCharRev;
        }
        return "";
    }

    /**
     * <p>If text contains "as trading", reverse word order and check for "trading as".
     *
     * @param text the candidate name to test
     * @return the reordered name if it now reads "trading as", otherwise ""
     */
    private static String tryWordOrderIfHasAsTrading(String text) {
        String lower = text.toLowerCase(Locale.US);
        if (!lower.contains("as trading")) return "";
        String reversed = tryWordOrderReversal(text);
        if (reversed.isEmpty()) return "";
        if (reversed.toLowerCase(Locale.US).contains("trading as")) return reversed;
        return "";
    }

    /**
     * <p>Try reversing individual words that look reversed (lowercase start, uppercase end).
     *
     * @param words the name split on spaces
     * @return the name with the reversed-looking words flipped, "" if none look reversed
     */
    private static String tryWordReversal(String[] words) {
        boolean anyReversed = false;
        for (String w : words) {
            if (looksReversed(w)) {anyReversed = true; break;}
        }
        if (!anyReversed) {return "";}

        StringBuilder fixed = new StringBuilder();
        for (int i = 0; i < words.length; i++) {
            if (i > 0) {fixed.append(' ');}
            fixed.append(looksReversed(words[i]) ? reverseWord(words[i]) : words[i]);
        }
        return fixed.toString();
    }

    /**
     * <p>Try swapping the case of first and last characters in each word.
     * Handles MaxMind corruption where "Techtel" becomes "techteL", with the first and
     * last characters' case swapped.
     * Only acts if at least one word has the corruption signature, a lowercase start
     * with an uppercase end; words that don't match the pattern are left unchanged.
     *
     * @param words the name split on spaces
     * @return the name with the corrupted words' case swapped, "" if none are corrupted
     */
    private static String tryCaseSwap(String[] words) {
        boolean anyCorrupted = false;
        for (String w : words) {
            if (looksReversed(w)) {anyCorrupted = true; break;}
        }
        if (!anyCorrupted) {return "";}

        StringBuilder fixed = new StringBuilder();
        for (int i = 0; i < words.length; i++) {
            if (i > 0) {fixed.append(' ');}
            fixed.append(looksReversed(words[i]) ? swapFirstLastCase(words[i]) : words[i]);
        }
        return fixed.toString();
    }

    /**
     * <p>Swap the case of the first and last characters of a word.
     *
     * @param word the word to swap; returned as-is if shorter than two characters
     * @return the word with its first and last characters' case flipped
     */
    private static String swapFirstLastCase(String word) {
        if (word.length() < 2) {return word;}
        char first = word.charAt(0);
        char last = word.charAt(word.length() - 1);
        char newFirst = Character.isLowerCase(first) ? Character.toUpperCase(first) : Character.toLowerCase(first);
        char newLast = Character.isLowerCase(last) ? Character.toUpperCase(last) : Character.toLowerCase(last);
        return newFirst + word.substring(1, word.length() - 1) + newLast;
    }

    /**
     * <p>Try reversing the entire string as one block (for compound words).
     *
     * @param name the organisation name to reverse as a whole
     * @return the reversed name if some word of it starts with an uppercase letter,
     *         otherwise ""
     */
    private static String tryFullStringReversal(String name) {
        String reversed = reverseWord(name);
        // Only use if the reversed form looks like normal text
        // (contains at least one word starting with uppercase)
        String[] revWords = SPACE_SPLIT.split(reversed);
        for (String w : revWords) {
            if (w.length() > 1 && Character.isUpperCase(w.charAt(0))) {return reversed;}
        }
        return "";
    }

    /**
     * <p>Reverse every word at character level unconditionally.
     * Catches all-lowercase reversed words like "enofadov" where the decoded
     * form ("vodafone") isn't in the known-words list, so case-pattern detection
     * wouldn't trigger.
     *
     * @param words the name split on spaces
     * @return every word reversed, in the original word order
     */
    private static String tryFullWordReversal(String[] words) {
        StringBuilder fixed = new StringBuilder();
        for (int i = 0; i < words.length; i++) {
            if (i > 0) {fixed.append(' ');}
            fixed.append(reverseWord(words[i]));
        }
        return fixed.toString();
    }

    /**
     * <p>Reverse the order of words.
     * Catches word-order reversal like "loclix as trading sciacca filiberto matteo"
     * → "matteo filiberto sciacca trading as loclix".
     *
     * @param name the organisation name to reorder
     * @return the words in reverse order, "" if there are fewer than two words
     */
    private static String tryWordOrderReversal(String name) {
        String[] words = SPACE_SPLIT.split(name);
        if (words.length < 2) {return "";}
        StringBuilder fixed = new StringBuilder();
        for (int i = words.length - 1; i >= 0; i--) {
            if (i < words.length - 1) {fixed.append(' ');}
            fixed.append(words[i]);
        }
        return fixed.toString();
    }

    /**
     * <p>Count how many space-separated words match known words.
     *
     * @param text the name to scan
     * @return how many of its words are in the known-words set, ignoring case
     */
    private static int countKnownWordMatches(String text) {
        if (text.isEmpty()) {return 0;}
        int count = 0;
        for (String w : SPACE_SPLIT.split(text)) {
            if (KNOWN_WORDS.contains(w.toLowerCase(Locale.US))) {count++;}
        }
        return count;
    }

    /**
     * <p>A word looks reversed if:
     * 1. Its first letter is lowercase and last letter is uppercase
     * (e.g. "puorG" → "Group"), OR
     * 2. Reversing its letters yields a known word (e.g. "CSJP" → "PJSC").
     * <p>
     * Leading/trailing non-letter characters are ignored for the letter check
     * so that "talasite(" and ")puorG" are correctly detected.
     *
     * @param word the word to test
     * @return true if the word's case pattern, or the word its letters decode to when
     *         reversed, suggests it was stored reversed
     */
    private static boolean looksReversed(String word) {
        if (word.length() < 2) {return false;}
        // Find first and last letter characters, skipping punctuation
        int firstIdx = 0;
        while (firstIdx < word.length() && !Character.isLetter(word.charAt(firstIdx))) {
            firstIdx++;
        }
        int lastIdx = word.length() - 1;
        while (lastIdx > firstIdx && !Character.isLetter(word.charAt(lastIdx))) {
            lastIdx--;
        }
        if (lastIdx - firstIdx + 1 < 2) {return false;}
        char first = word.charAt(firstIdx);
        char last = word.charAt(lastIdx);
        // Case-pattern: lowercase start + uppercase end
        if (Character.isLowerCase(first) && Character.isUpperCase(last)) {return true;}
        // Known-word check: strip non-letters, reverse, see if result is a known word
        // e.g. "CSJP" → strip → "CSJP" → reverse → "PJSC" → "pjsc" ∈ KNOWN_WORDS
        // e.g. "talasite(" → strip → "talasite" → reverse → "etisalat" → "etisalat" ∈ KNOWN_WORDS
        String stripped = word.substring(firstIdx, lastIdx + 1);
        String rev = new StringBuilder(stripped).reverse().toString();
        return KNOWN_WORDS.contains(rev.toLowerCase(Locale.US));
    }

    /**
     * <p>Normalize an ISP/org name from the ASN database.
     * Strips suffixes, abbreviates verbose words, title-cases with acronym preservation.
     *
     * @param raw original org name from MMDB
     * @return the normalized organisation name, or the input if it was null or empty
     * @since 0.9.70+
     */
    public static String normalizeOrgName(String raw) {
        if (raw == null || raw.isEmpty()) {return raw;}

        String name = raw.trim();

        // Skip reserved / non-org names
        if (SKIP_ALL.matcher(name).find()) {return name;}

        // Strip embedded AS numbers before override check and reversal detection
        name = ASN_EMBEDDED.matcher(name).replaceAll("");
        name = ASN_TRAILING.matcher(name).replaceAll("");
        name = name.trim();

        // Known broken org names in the MaxMind ASN DB (reversed strings, etc.)
        String fixed = ASN_DB_OVERRIDES.get(name);
        if (fixed != null) return fixed;

        // Auto-detect reversed words: if multiple words look character-reversed, fix them
        name = fixReversedWords(name);

        // Strip verbose prefixes
        name = STRIP_PREFIX_ALL.matcher(name).replaceAll("");

        // Drop trailing generic words (communications, services, computer, etc.)
        while (true) {
            String before = name;
            name = TRAILING_VERBOSE.matcher(name).replaceAll("").trim();
            if (name.equals(before) || name.isEmpty()) break;
            // Don't drop if it would leave fewer than 2 words (preserves "Alaska Communications")
            if (name.indexOf(' ') < 0) {
                name = before;
                break;
            }
        }

        // Drop China carrier network labels and region designators (China169, Backbone,
        // IP Network, Province, Municipality, Autonomous Region)
        name = CHINA_VERBOSE.matcher(name).replaceAll("");

        // Abbreviate verbose words
        name = applyAbbreviation(name);

        // Drop filler prepositions/articles
        name = FILLER_DROP.matcher(name).replaceAll(" ");
        name = DOUBLE_SPACE.matcher(name).replaceAll(" ");
        name = name.trim();

        // Strip corporate suffixes
        name = SUFFIX_ALL.matcher(name).replaceAll("");
        name = name.trim();

        // Strip parentheticals
        name = PAREN_ALL.matcher(name).replaceAll("");

        // Fix mangled dash separators: "hosted- -vdsina" → "hosted - vdsina"
        name = DASH_SPACE_DASH.matcher(name).replaceAll("$1 - $2");

        // Clean punctuation
        name = LEADING_JUNK.matcher(name).replaceAll("");
        name = TRAILING_JUNK.matcher(name).replaceAll("");
        name = name.replace("\"", "");
        name = PAIRED_SINGLE_QUOTES.matcher(name).replaceAll("$1");
        name = name.replace("''", "'");
        name = DOUBLE_COMMA.matcher(name).replaceAll(",");
        name = DOUBLE_SPACE.matcher(name).replaceAll(" ");
        name = LEADING_TRAILING_JUNK.matcher(name).replaceAll("");

        // Title case with acronym preservation
        name = titleCasePreserve(name);

        // Final trim
        name = LEADING_TRAILING_JUNK.matcher(name).replaceAll("");

        // Collapse Vodafone subsidiary names to "Vodafone <Country>"
        name = collapseVodafoneCountry(name);

        // If still too long, trim trailing filler words
        if (name.length() > 40) {
            String[] words = SPACE_SPLIT.split(name);
            StringBuilder trimmed = new StringBuilder();
            for (int i = words.length - 1; i >= 0; i--) {
                if (trimmed.length() > 0 && trimmed.length() + words[i].length() + 1 > 40
                    && FILLER_WORDS.matcher(words[i]).matches()) {
                    continue;
                }
                if (trimmed.length() > 0) {trimmed.insert(0, ' ');}
                trimmed.insert(0, words[i]);
            }
            if (trimmed.length() > 5) {
                name = trimmed.toString();
            }
        }

        // Absolute cap
        if (name.length() > 50) {
            name = name.substring(0, 47);
            int lastSpace = name.lastIndexOf(' ');
            if (lastSpace > 10) {name = name.substring(0, lastSpace);}
            name += "...";
        }

        return name;
    }

    /**
     * <p>Collapse "Vodafone &lt;Country&gt; ..." names, with corporate-suffix cruft from
     * truncated MaxMind entries, to just "Vodafone &lt;Country&gt;".
     * Country matching is multi-word aware ("Czech Republic", "New Zealand").
     * Non-country Vodafone names (Group, Idea, etc.) pass through unchanged.
     *
     * @param name the already-normalized organisation name
     * @return collapsed name if a known country was matched, else the input
     */
    private static String collapseVodafoneCountry(String name) {
        if (name == null || name.isEmpty()) {return name;}
        String lower = name.toLowerCase(Locale.ROOT);
        if (!lower.startsWith("vodafone")) {return name;}
        // "Vodafone" alone or followed directly by non-space
        if (name.length() <= 8 || !Character.isWhitespace(name.charAt(8))) {return name;}
        String rest = name.substring(9).trim();
        if (rest.isEmpty()) {return name;}
        // Some DB entries repeat the brand: "Vodafone Vodafone Germany"
        while (rest.length() > 8 && rest.regionMatches(true, 0, "Vodafone ", 0, 9)) {
            rest = rest.substring(9).trim();
            if (rest.isEmpty()) {return name;}
        }
        // Alias: Vodafone Ono (Spanish cable operator) → Espana
        String alias = VODAFONE_ALIASES.get(firstWord(rest));
        if (alias != null) {return "Vodafone " + alias;}
        // Longest country match wins; boundary check after the country name
        for (String country : VODAFONE_COUNTRIES) {
            if (rest.regionMatches(true, 0, country, 0, country.length())) {
                if (rest.length() == country.length() ||
                    !Character.isLetterOrDigit(rest.charAt(country.length()))) {
                    return "Vodafone " + country;
                }
            }
        }
        return name;
    }

    /**
     * <p>First whitespace-delimited word of a string with trailing punctuation stripped,
     * or the whole string.
     *
     * @param s the string to take the first word of
     * @return the text up to the first space, without trailing non-alphanumerics
     */
    private static String firstWord(String s) {
        int i = s.indexOf(' ');
        String w = i > 0 ? s.substring(0, i) : s;
        int j = w.length();
        while (j > 0 && !Character.isLetterOrDigit(w.charAt(j - 1))) {j--;}
        return w.substring(0, j);
    }

    /**
     * <p>Title-case a name while preserving acronyms and brand names.
     *
     * @param name the name to re-case, split on spaces
     * @return the re-cased name, with brand names, short all-caps acronyms and
     *         KEEP_UPPER words left as they are
     */
    private static String titleCasePreserve(String name) {
        String[] words = SPACE_SPLIT.split(name);
        StringBuilder result = new StringBuilder();
        for (int i = 0; i < words.length; i++) {
            String w = words[i];
            String clean = w.endsWith(".") ? w.substring(0, w.length() - 1) : w;
            // Check brand names (exact match)
            String brand = BRAND_NAMES.get(clean);
            if (brand != null) {
                if (result.length() > 0) {result.append(' ');}
                result.append(brand);
            } else if (KEEP_UPPER.contains(clean.toUpperCase(Locale.ROOT))) {
                if (result.length() > 0) {result.append(' ');}
                result.append(w.toUpperCase(Locale.ROOT));
            } else if (w.length() <= 4 && w.equals(w.toUpperCase(Locale.ROOT)) && ACRONYM_PATTERN.matcher(w).matches()) {
                // Short all-caps in source — likely acronym
                if (result.length() > 0) {result.append(' ');}
                result.append(w);
            } else {
                if (result.length() > 0) {result.append(' ');}
                result.append(Character.toUpperCase(w.charAt(0)));
                if (w.length() > 1) {result.append(w.substring(1).toLowerCase(Locale.ROOT));}
            }
        }
        return result.toString();
    }

     /**
      * <p>Open a GeoIP2 database.
      *
      * @param geoFile the GeoIP2 database file to open
      * @return a reader with a 256-entry cache, whose build date is also reported to
      *         the update manager
      * @throws IOException if the file cannot be read, or is not a valid MaxMind database
      * @since 0.9.38
      */
    private DatabaseReader openGeoIP2(File geoFile) throws IOException {
        DatabaseReader.Builder b = new DatabaseReader.Builder(geoFile);
        b.withCache(new CHMCache(256));
        DatabaseReader rv = b.build();
        if (_log.shouldDebug()) {_log.debug("Opened GeoIP2 Database, Metadata: " + rv.getMetadata());}
        long time = rv.getMetadata().getBuildDate().getTime();
        notifyVersion("GeoIP2", time);
        return rv;
    }

   /**
    * <p>Formats a database build date for the console, e.g. "Oct 22, 2026".
    * One formatter per thread, as SimpleDateFormat is not thread-safe.
    *
    * @since 0.9.65+
    */
    private static final ThreadLocal<DateFormat> _GEOIP_DATE_FORMAT = ThreadLocal.withInitial(() -> new SimpleDateFormat("MMM d, yyyy", Locale.US));

    /**
     * <p>Return the country database's build date, size and path, for the console.
     * @return the HTML build info, or a not-found or error message
     * @since 0.9.65+
     */
    public String getGeoIPBuildInfo() {
        File geoFile = getGeoIP2();
        if (geoFile == null) {return "GeoIP Db not found";}

        long fileSize = geoFile.length();
        double fileSizeMB = fileSize / (1024.0 * 1024.0);
        DecimalFormat df = new DecimalFormat("#.0");
        String formattedFileSize = df.format(fileSizeMB);
        String filePath = geoFile.getAbsolutePath();

        try (DatabaseReader reader = openGeoIP2(geoFile)) {
            long buildTime = reader.getMetadata().getBuildDate().getTime();
            Date buildDate = new Date(buildTime);
            return "<b>Built:</b> " + _GEOIP_DATE_FORMAT.get().format(buildDate) + "&ensp;<b>Size:</b> " + formattedFileSize + "MB&ensp;<b>Location:</b> " + filePath;
        } catch (Exception e) {return "Unknown GeoIP Db version";}
    }

    /**
     * <p>Return the current ASN database version.
     * @return the HTML build info, or a not-found or error message
     * @since 0.9.65+
     */
    public String getASNBuildInfo() {
        File asnFile = getASN();
        if (asnFile == null) {return "ASN Db not found";}

        long fileSize = asnFile.length();
        double fileSizeMB = fileSize / (1024.0 * 1024.0);
        DecimalFormat df = new DecimalFormat("#.0");
        String formattedFileSize = df.format(fileSizeMB);
        String filePath = asnFile.getAbsolutePath();

        try (com.maxmind.db.Reader reader = openASN()) {
            if (reader == null) {return "ASN Db not found";}
            long buildTime = reader.getMetadata().getBuildDate().getTime();
            Date buildDate = new Date(buildTime);
            return "<b>Built:</b> " + _GEOIP_DATE_FORMAT.get().format(buildDate) + "&ensp;<b>Size:</b> " + formattedFileSize + "MB&ensp;<b>Location:</b> " + filePath;
        } catch (Exception e) {return "Unknown ASN Db version";}
    }

   /**
    * <p>Read in and parse the country file.
    * The file need not be sorted.
    * <p>
    * Acceptable formats:
    * #comment (# must be in column 1)
    * code,full name
    * <p>
    * Example:
    * US,UNITED STATES
    * <p>
    * To create:
    * wget https://web.archive.org/web/2010id_/http://ip-to-country.webhosting.info/downloads/ip-to-country.csv.zip
    * unzip ip-to-country.csv.zip
    * cut -d, -f3,5 &lt; ip-to-country.csv|sed 's/"//g' | sort | uniq &gt; countries.txt.
    */
    private void readCountryFile() {
        String geoDir = _context.getProperty(PROP_GEOIP_DIR, GEOIP_DIR_DEFAULT);
        File geoFile = new File(geoDir);
        if (!geoFile.isAbsolute())
            geoFile = new File(_context.getBaseDir(), geoDir);
        geoFile = new File(geoFile, COUNTRY_FILE_DEFAULT);
        if (!geoFile.exists()) {
            if (_log.shouldError())
                _log.error("Country file not found: " + geoFile.getAbsolutePath());
            return;
        }
        try (BufferedReader br = new BufferedReader(new InputStreamReader(
                    new BufferedInputStream(new FileInputStream(geoFile)), StandardCharsets.UTF_8))) {
            String line = null;
            while ( (line = br.readLine()) != null) {
                try {
                    if (line.isEmpty() || line.charAt(0) == '#') {
                        continue;
                    }
                    String[] s = DataHelper.split(line, ",");
                    if (s.length < 2) {continue;}
                    String lc = s[0].toLowerCase(Locale.US);
                    _codeToName.put(lc, s[1]);
                    _codeCache.put(lc, lc);
                } catch (IndexOutOfBoundsException ioobe) { /* ignored */ }
            }
        } catch (IOException ioe) {
            if (_log.shouldError())
                _log.error("Error reading the Country File", ioe);
        }
    }

   /**
    * <p>Read in and parse the geoip file.
    * The geoip file must be sorted, and may not contain overlapping entries.
    * <p>
    * Acceptable formats (IPV4 only):
    * #comment (# must be in column 1)
    * integer IP,integer IP, country code
    * <p>
    * Example:
    * 121195296,121195327,IT
    * <p>
    * This is identical to the Tor geoip file, which can be found in
    * src/config/geoip in their distribution, or /usr/local/lib/share/tor/geoip
    * in their installation.
    * <p>
    * To create:
    * wget https://web.archive.org/web/2010id_/http://ip-to-country.webhosting.info/downloads/ip-to-country.csv.zip
    * unzip ip-to-country.csv.zip
    * cut -d, -f0-3 &lt; ip-to-country.csv|sed 's/"//g' &gt; geoip.txt.
    *
    * @param search a sorted array of IPs to search
    * @return an array of country codes, same order as the search param, with null for
    *         an IP outside every range in the file; a zero-length array if the file is
    *         missing
    */
    private String[] readGeoIPFile(Long[] search) {
        String geoDir = _context.getProperty(PROP_GEOIP_DIR, GEOIP_DIR_DEFAULT);
        File geoFile = new File(geoDir);
        if (!geoFile.isAbsolute()) {geoFile = new File(_context.getBaseDir(), geoDir);}
        geoFile = new File(geoFile, GEOIP_FILE_DEFAULT);
        if (!geoFile.exists()) {
            if (_log.shouldError()) {_log.error("GeoIP file not found: " + geoFile.getAbsolutePath());}
            return new String[0];
        }
        String[] rv = new String[search.length];
        int idx = 0;
        try (BufferedReader br = new BufferedReader(new InputStreamReader(new BufferedInputStream(new FileInputStream(geoFile)), StandardCharsets.ISO_8859_1))) {
            String buf = null;
            notifyVersion("Torv4", geoFile.lastModified());
            while ((buf = br.readLine()) != null && idx < search.length) {
                try {
                    if (buf.isEmpty() || buf.charAt(0) == '#') {continue;}
                    String[] s = DataHelper.split(buf, ",");
                    if (s.length < 3) {continue;}
                    long ip1 = Long.parseLong(s[0]);
                    long ip2 = Long.parseLong(s[1]);
                    while (idx < search.length && search[idx].longValue() < ip1) {idx++;}
                    while (idx < search.length && search[idx].longValue() >= ip1 && search[idx].longValue() <= ip2) {
                        String lc = s[2].toLowerCase(Locale.US);
                        // replace the new string with the identical one from the cache
                        String cached = _codeCache.get(lc);
                        if (cached == null) {cached = lc;}
                        rv[idx++] = cached;
                    }
                } catch (IndexOutOfBoundsException ioobe) { /* ignored */ }
                catch (NumberFormatException nfe) { /* ignored */ }
            }
        } catch (IOException ioe) {
            if (_log.shouldError()) {_log.error("Error reading the GeoIP file", ioe);}
        }

        return rv;
    }

    /**
     * <p>Tell the update manager.
     *
     * @param subtype the updater subtype recorded against the GEOIP update type
     * @param version the version number to report; zero or below is ignored
     * @since 0.9.45
     */
    private void notifyVersion(String subtype, long version) {
        notifyVersion(_context, subtype, version);
    }

    /**
     * <p>Tell the update manager.
     *
     * @param ctx the application context whose client app manager holds the registered update manager
     * @param subtype the updater subtype recorded against the GEOIP update type, e.g. "GeoIP"
     * @param version the version number being reported; anything zero or below is ignored
     * @since 0.9.45
     */
    static void notifyVersion(I2PAppContext ctx, String subtype, long version) {
        if (version <= 0) {return;}
        notifyVersion(ctx, subtype, Long.toString(version));
    }

    /**
     * <p>Tell the update manager, with a version string as-is, e.g. the
     * product version embedded in a database's metadata.
     *
     * @param ctx the application context whose client app manager holds the registered update manager
     * @param subtype the updater subtype recorded against the GEOIP update type, e.g. "ASN"
     * @param version the version being reported; null or empty is ignored
     * @since 0.9.71
     */
    static void notifyVersion(I2PAppContext ctx, String subtype, String version) {
        if (version == null || version.isEmpty()) {return;}
        ClientAppManager cmgr = ctx.clientAppManager();
        if (cmgr != null) {
            UpdateManager umgr = (UpdateManager) cmgr.getRegisteredApp(UpdateManager.APP_NAME);
            if (umgr != null) {
                umgr.notifyInstalled(UpdateType.GEOIP, subtype, version);
            }
        }
    }

    /**
     * <p>Put our country code in the config, where others (such as Timestamper) can get it,
     * and it will be there next time at startup.
     * <p>
     * Does nothing in {@link I2PAppContext}.
     * @param ts the timestamp of the geoip file that was read, greater than zero
     */
    private void updateOurCountry(long ts) {
        if (! (_context instanceof RouterContext)) {return;}
        RouterContext ctx = (RouterContext) _context;
        String oldCountry = ctx.router().getConfigSetting(PROP_IP_COUNTRY);
        boolean isHidden = ctx.getBooleanProperty(Router.PROP_HIDDEN_HIDDEN);
        boolean blockMyCountry = ctx.getBooleanProperty(PROP_BLOCK_MY_COUNTRY);
        RouterInfo us = ctx.router().getRouterInfo();
        String country = null;

        // we should always have a RouterInfo by now, but we had one report of an NPE here
        if (us != null) {
            // try our published addresses
            for (RouterAddress ra : us.getAddresses()) {
                byte[] ip = ra.getIP();
                if (ip != null) {
                    country = get(ip);
                    if (country != null) {break;}
                }
            }
        }
        if (country == null) {
            // try our detected addresses
            Set<String> addrs = Addresses.getAddresses(false, true);
            for (String ip : addrs) {
                country = get(ip);
                if (country != null) {break;}
            }
            if (country == null) {
                String lastIP = _context.getProperty(Transport.PROP_IP);
                if (lastIP != null) {
                    country = get(lastIP);
                    if (country == null) {
                        lastIP = _context.getProperty(Transport.PROP_IPV6);
                        if (lastIP != null) {country = get(lastIP);}
                    }
                }
            }
        }
        if (country != null && !country.equals(oldCountry)) {
            if (_log.shouldDebug()) {
                _log.debug("Our router's previously identified country was " + oldCountry + " -> New country is " + country);
            }
            boolean wasStrict = ctx.commSystem().isInStrictCountry();
            String wasStrictCountry = wasStrict ? "strict" : "non-strict";
            ctx.router().saveConfig(PROP_IP_COUNTRY, country);
            boolean isStrict = ctx.commSystem().isInStrictCountry();
            String isStrictCountry = isStrict ? "strict" : "non-strict";
            if (_log.shouldInfo() && isStrict != wasStrict) {
                _log.info("Our country changed from " + oldCountry + " to " + country +
                          " -> Designation changed from " + wasStrictCountry + " to " + isStrictCountry);
            }
            if (isStrict || isHidden || blockMyCountry) {
                countryToIP(country); // generate country blocklist
                banCountry(ctx, country); // go thru the netdb
                if ((blockMyCountry || isHidden) && _log.shouldWarn()) {
                    _log.warn("Banning all routers from our country (" + country + ") -> " +
                              (isHidden ? "Hidden Mode is active" : "Enabled via configuration"));
                }
            } else {
                // remove country blocklist, won't take effect until restart
                File bc = new File(_context.getConfigDir(), Blocklist.BLOCKLIST_COUNTRY_FILE);
                bc.delete(); // NOSONAR false positive S899
                if (_log.shouldWarn()) {
                    _log.warn("Removing global ban for all routers from our country (" + country + ") -> " +
                              "Restart required");
                }
            }
            if (wasStrict != isStrict && !isHidden) {
                if (isStrict) {
                    String name = fullName(country);
                    if (name == null) {name = country;}
                    _log.logAlways(Log.WARN, "Enabling Hidden mode for additional security features in " + name +
                                             "\n* You may override this setting on the network configuration page if required");
                }
                ctx.router().rebuildRouterInfo();
            }
        } else if (country != null) {
            // No change, but we may need to update blocklist-country.txt
            boolean isStrict = ctx.commSystem().isInStrictCountry();
            if (isStrict || isHidden || blockMyCountry) {
                File bc = new File(_context.getConfigDir(), Blocklist.BLOCKLIST_COUNTRY_FILE); // check country blocklist timestamp
                long lm = bc.lastModified();
                if (lm < ts) {countryToIP(country);} // regenerate blocklist
                if (_lookupRunCount == 1) {banCountry(ctx, country);} // go thru the netdb
            }
        }
    }

    /**
     * <p>Bans routers located in a specified country.
     * <p>
     * This method iterates through all known routers in the network database
     * and adds those located in the specified country to the banlist.
     * Routers are banned indefinitely with a reason message that reflects
     * whether the application is in 'block my country' mode or 'hidden' mode.
     *
     * @param ctx the RouterContext instance providing access to network database and banlist
     * @param country the country code (ISO 3166-1 alpha-2 format) of the country whose routers should be banned
     * @since 0.9.48 Introduced method for banning routers by country
     */
    public static void banCountry(RouterContext ctx, String country) {
        if (!ctx.banlist().isCountryBanEnabled()) return;
        BanLogger bl = _banLogger;
        if (bl == null) {
            synchronized (GeoIP.class) {
                bl = _banLogger;
                if (bl == null) {
                    bl = BanLogger.get(ctx);
                    _banLogger = bl;
                }
            }
        }
        boolean blockMyCountry = ctx.getBooleanProperty(PROP_BLOCK_MY_COUNTRY);
        for (Hash h : ctx.netDb().getAllRouters()) {
            String hisCountry = ctx.commSystem().getCountry(h);
            if (country.equals(hisCountry)) {
                if (blockMyCountry) {
                    _banLogger.logBanForever(h, ctx, "In our country (banned via config)");
                    ctx.banlist().banlistRouterForever(h, "In our country (banned via config)");
                } else {
                    _banLogger.logBanForever(h, ctx, "In our country (we are in Hidden mode)");
                    ctx.banlist().banlistRouterForever(h, "In our country (we are in Hidden mode)");
                }
            }
        }
    }

    /**
     * <p>Add to the list needing lookup
     * Public for BundleRouterInfos.
     *
     * @param ip IPv4 or IPv6
     */
    public void add(String ip) {
        byte[] pib = Addresses.getIPOnly(ip);
        if (pib == null) {return;}
        add(pib);
    }

    /**
     * <p>Add to the list needing lookup
     * Public for BundleRouterInfos.
     *
     * @param ip IPv4 or IPv6
     */
    public void add(byte[] ip) {
        if (ip == null) {return;}
        // skip he.net tunnel 2001:470:: so we will get correct geoip from IPv4
        // ditto route48
        if (ip.length == 16 &&
            ((ip[0] == 0x20 && ip[1] == 0x01 &&
              ip[2] == 0x04 && ip[3] == 0x70) ||
             (ip[0] == 0x2a && ip[1] == 0x06 &&
              ip[2] == (byte) 0xa0 && ip[3] == 0x04))) {
            return;
        }
        add(toLong(ip));
    }

    /**
     * <p>See above for ip-to-long mapping.
     *
     * @param ip the address as a long, IPv4 in the low 32 bits, IPv6 as the first 8 bytes
     */
    private void add(long ip) {
        Long li = Long.valueOf(ip);
        if (!(_IPToCountry.containsKey(li) || _notFound.contains(li))) {
            if (ip >= 0 && ip < (1L << 32)) {_pendingSearch.add(li);}
            else {_pendingIPv6Search.add(li);}
        }
    }

    /**
     * <p>The country for an IP from the cache.
     * Public for BundleRouterInfos.
     *
     * @param ip IPv4 or IPv6
     * @return lower-case code, generally two letters, or null.
     */
    public String get(String ip) {
        byte[] pib = Addresses.getIPOnly(ip);
        if (pib == null) return null;
        return get(pib);
    }

    /**
     * <p>The country for an address read straight out of the GeoLite2 database,
     * with the answer folded into the in-memory table so the next lookup for that
     * address is a map read.
     * <p>{@link #get(byte[])} answers from that table and nothing else, and the
     * table holds only the addresses some other subsystem queued - so a miss there
     * does not mean the database has no record for the address, it means nobody
     * asked for it yet. A caller recording an address it has just seen, as the ban
     * log does, needs the database's answer. The read is a local file lookup, the
     * same kind {@link #getOrgName(String)} performs for the ASN column.
     *
     * @param ip the address to look up, IPv4 or IPv6, without a port
     * @return the lower-case two-letter country code, or null when the database is
     *         missing, unreadable, or has no record for the address
     * @since 0.9.72+
     */
    public String getCountryFromDatabase(String ip) {
        // A literal address only, and the same gate every other country entry
        // point uses: handing a peer-chosen name to the resolver would send it out
        // over DNS and block the caller on the answer. This accepts IPv6 as well,
        // which the byte-parsing helper used by get() does not.
        if (ip == null || !Addresses.isIPAddress(ip)) {return null;}
        byte[] ipb;
        try {
            ipb = InetAddress.getByName(ip).getAddress();
        } catch (UnknownHostException e) {return null;}
        DatabaseReader reader = _countryReader;
        if (reader == null && !_countryOpenFailed) {
            synchronized (this) {
                reader = _countryReader;
                if (reader == null && !_countryOpenFailed) {
                    try {
                        File geoFile = getGeoIP2();
                        if (geoFile != null) {reader = openGeoIP2(geoFile);}
                    } catch (IOException e) {
                        // Named, not narrated: without this the only sign a router
                        // has an unreadable country database is a country column
                        // that stays empty.
                        if (_log.shouldWarn())
                            _log.warn("Country database open failed -> " + DataHelper.messageOf(e));
                        reader = null;
                    }
                    if (reader == null) {
                        // Missing or unreadable. Tried once, not once per address -
                        // the file check logs at ERROR.
                        _countryOpenFailed = true;
                    }
                    _countryReader = reader;
                }
            }
        }
        if (reader == null) {return null;}
        try {
            String code = reader.country(ip);
            if (code == null) {return null;}
            // The table is keyed lower-case, and every reader of it - the console's
            // country columns, the strict-country gate - compares lower-case.
            String lc = code.toLowerCase(Locale.US);
            if (_IPToCountry.size() >= MAX_IP_CACHE_SIZE) {_IPToCountry.clear();}
            _IPToCountry.put(toLong(ipb), lc);
            return lc;
        } catch (Exception e) {
            if (_log.shouldDebug())
                _log.debug("Country database lookup failed for " + ip + " -> " + DataHelper.messageOf(e));
            return null;
        }
    }

    /**
     * <p>The country for an IP from the cache.
     * @param ip IPv4 or IPv6
     * @return lower-case code, generally two letters, or null.
     */
    String get(byte[] ip) {
        if (ip == null) {return null;}
        // skip he.net tunnel 2001:470:: so we will get correct geoip from IPv4
        if (ip.length == 16 && ip[0] == 0x20 && ip[1] == 0x01 && ip[2] == 0x04 && ip[3] == 0x70) {return null;}
        return get(toLong(ip));
    }

    /**
     * <p>The country for an IP from the cache.
     * See above for ip-to-long mapping.
     *
     * @param ip the address as a long, IPv4 in the low 32 bits, IPv6 as the first 8 bytes
     * @return lower-case code, generally two letters, or null if not cached
     */
    private String get(long ip) {return _IPToCountry.get(Long.valueOf(ip));}

    /**
     * <p>Convert an address to the long form used as the cache key.
     * See above for ip-to-long mapping.
     *
     * @param ip four bytes for IPv4, sixteen bytes for IPv6
     * @return IPv4 as a non-negative long, IPv6 as the first 8 bytes as a signed long
     */
    private static long toLong(byte[] ip) {
        long rv = 0;
        if (ip.length == 16) {
            for (int i = 0; i < 8; i++) {rv |= (ip[i] & 0xffL) << ((7-i)*8);}
            return rv;
        } else {
            for (int i = 0; i < 4; i++) {rv |= (ip[i] & 0xff) << ((3-i)*8);}
            return rv & 0xFFFFFFFFL;
        }
    }

    /**
     * <p>The given IPv4 as a dotted-quad string.
     * @param ip the IPv4 address as a non-negative long
     * @return the address in dotted-quad form, for example 1.2.3.4
     * @since 0.9.38 for maxmind
     */
    private static String toV4(long ip) {
        StringBuilder buf = new StringBuilder(15);
        for (int i = 0; i < 4; i++) {
            buf.append(Long.toString((ip >> ((3-i)*8)) & 0xff));
            if (i == 3) {break;}
            buf.append('.');
        }
        return buf.toString();
    }

    /**
     * <p>The given IPv6 as a hex string.
     * @param ip the first 8 bytes of the IPv6 address as a long
     * @return the address in hex form, for example aabb:ccdd:eeff:1122::
     * @since 0.9.26 for maxmind
     */
    private static String toV6(long ip) {
        StringBuilder buf = new StringBuilder(21);
        for (int i = 0; i < 4; i++) {
            buf.append(Long.toHexString((ip >> ((3-i)*16)) & 0xffff));
            buf.append(':');
        }
        buf.append(':');
        return buf.toString();
    }

    /**
     * <p>The untranslated country name for a country code.
     * Public for BundleRouterInfos.
     *
     * @param code two-letter lower case code
     * @return untranslated name or null
     */
    public String fullName(String code) {
        if (code != null && !code.equals("a0")) {return _codeToName.get(code);}
        else {return null;}
    }

    /**
     * <p>The country code map.
     *
     * @return Map of two-letter lower case code to untranslated country name, unmodifiable
     * @since 0.9.53
     */
    public Map<String, String> getCountries() {
        return Collections.unmodifiableMap(_codeToName);
    }


}
