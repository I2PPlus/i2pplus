/*
 * By zzz 2008, released into the public domain
 * with no warranty of any kind, either expressed or implied.
 */
package net.i2p.client.naming;

import java.io.ByteArrayOutputStream;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Properties;
import java.util.StringTokenizer;
import java.util.regex.Pattern;
import net.i2p.I2PAppContext;
import net.i2p.data.Destination;
import net.i2p.util.EepGet;

/**
 * <p>A network-based naming service using HTTP, with in-memory caching.
 * Fetches from one or more remote (in-i2p) CGI services using HTTP GET.
 * <p>
 * The remote HTTP service takes a CGI parameter and must return (only) the
 * 516-byte Base64 destination, or hostname=dest.
 * A trailing \n or \r\n is acceptable.
 * <p>
 * Should be used from {@link MetaNamingService}, after HostsTxtNamingService.
 * Cannot be used as the only NamingService! Be sure any naming service hosts
 * are in hosts.txt.
 * Supports caching, b32, and b64.
 * <p>
 * Sample config to put in configadvanced.jsp (restart required):
 * <p>
 * {@code i2p.naming.impl}=net.i2p.client.naming.MetaNamingService
 * {@code i2p.nameservicelist}=net.i2p.client.naming.HostsTxtNamingService,net.i2p.client.naming.EepGetNamingService
 * {@code i2p.naming.eepget.list}=http://namingservice.i2p/cgi-bin/lkup.cgi?host=,http://i2host.i2p/cgi-bin/i2hostquery?
 *
 */
public class EepGetNamingService extends DummyNamingService {

    /** <p>Property listing the naming sites to query. */
    private static final String PROP_EEPGET_LIST = "i2p.naming.eepget.list";
    /** <p>The naming sites queried when the property is unset. */
    private static final String DEFAULT_EEPGET_LIST = "http://i2host.i2p/cgi-bin/i2hostquery?";
    /** <p>Characters allowed in a name being looked up. */
    private static final Pattern VALID_DEST_CHARS = Pattern.compile("[a-zA-Z0-9~-]");

    /**
     * <p>The naming service should only be constructed and accessed through the
     * application context.  This constructor should only be used by the
     * appropriate application context itself.
     *
     * @param context the application context
     */
    public EepGetNamingService(I2PAppContext context) {
        super(context);
    }

    /**
     * <p>Reads the naming sites from the config.
     *
     * @return the sites to try, in order
     */
    private List<String> getURLs() {
        String list = _context.getProperty(PROP_EEPGET_LIST, DEFAULT_EEPGET_LIST);
        StringTokenizer tok = new StringTokenizer(list, ",");
        List<String> rv = new ArrayList<>(tok.countTokens());
        while (tok.hasMoreTokens()) rv.add(tok.nextToken());
        return rv;
    }

    @Override
    public Destination lookup(String hostname, Properties lookupOptions, Properties storedOptions) {
        Destination d = super.lookup(hostname, null, null);
        if (d != null) return d;

        hostname = hostname.toLowerCase(Locale.US);
        // Base32 failed?
        if (hostname.length() == BASE32_HASH_LENGTH + 8 && hostname.endsWith(".b32.i2p")) return null;

        List<String> URLs = getURLs();
        if (URLs.isEmpty()) return null;

        // prevent lookup loops - this cannot be the only lookup service
        for (int i = 0; i < URLs.size(); i++) {
            String url = URLs.get(i);
            if (url.startsWith("http://" + hostname + "/")) {
                if (_log.shouldWarn())
                    _log.warn("Lookup loop: " + hostname);
                return null;
            }
        }

        // lookup
        for (int i = 0; i < URLs.size(); i++) {
            String url = URLs.get(i);
            String key = fetchAddr(url, hostname);
            if (key != null) {
                if (_log.shouldInfo())
                    _log.info("Success: " + url + hostname);
                d = lookupBase64(key);
                putCache(hostname, d);
                return d;
            }
        }
        return null;
    }

    // FIXME allow larger Dests for non-null Certs
    /** <p>Largest response accepted for a destination, allowing for the headers. */
    private static final int MAX_RESPONSE = DEST_SIZE + 68 + 10; // allow for hostname= and some trailing stuff

    /**
     * <p>Fetches one destination from a naming site.
     *
     * @param url the site's query URL
     * @param hostname the name being looked up
     * @return the destination, null if the site has none
     */
    private String fetchAddr(String url, String hostname) {
        ByteArrayOutputStream baos = new ByteArrayOutputStream(MAX_RESPONSE);

        try {
            // Do a proxied eepget into our ByteArrayOutputStream with 0 retries
            EepGet get = new EepGet(
                    _context,
                    true,
                    "localhost",
                    4444,
                    0,
                    DEST_SIZE,
                    MAX_RESPONSE,
                    null,
                    baos,
                    url + hostname,
                    false,
                    null,
                    null);
            // 10s header timeout, 15s total timeout, unlimited inactivity timeout
            if (get.fetch(10 * 1000L, 15 * 1000L, -1L)) {
                if (baos.size() < DEST_SIZE) {
                    if (_log.shouldWarn())
                        _log.warn("Short response: " + url + hostname);
                    return null;
                }
                String key = baos.toString("UTF-8");
                if (key.startsWith(hostname + "=")) key = key.substring(hostname.length() + 1);
                key = key.substring(0, DEST_SIZE);
                if (!key.endsWith("AA")) {
                    if (_log.shouldWarn())
                        _log.warn("Invalid key: " + url + hostname);
                    return null;
                }
                if (!VALID_DEST_CHARS.matcher(key).replaceAll("").isEmpty()) {
                    if (_log.shouldWarn())
                        _log.warn("Invalid chars: " + url + hostname);
                    return null;
                }
                return key;
            }
            if (_log.shouldWarn())
                _log.warn("Transfer failed: " + url + hostname);
            return null;
        } catch (Throwable t) {
            _log.error("Error fetching the addr", t);
        }
        if (_log.shouldWarn())
            _log.warn("Caught from: " + url + hostname);
        return null;
    }
}
