package net.i2p.router.time;

import java.io.BufferedInputStream;
import java.io.BufferedReader;
import java.io.File;
import java.io.FileInputStream;
import java.io.IOException;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.util.HashMap;
import java.util.Locale;
import java.util.Map;
import net.i2p.I2PAppContext;
import net.i2p.data.DataHelper;
import net.i2p.router.transport.GeoIP;

/**
 * <p>Country to continent mapping for NTP.
 * Logging is unavailable here: Zones is built from the RouterClock
 * constructor and logging would recurse.
 *
 * @since 0.9.20
 */
@SuppressWarnings("PMD.AvoidFieldNameMatchingTypeName")
class Zones {

    /** <p>The context reading the zone files. */
    private final I2PAppContext _context;
    /** <p>NTP region by lower case country code. */
    private final Map<String, String> _countryToZone;
    /** <p>NTP region by upper case continent code. */
    private final Map<String, String> _continentToZone;

    /** <p>Bundled file mapping continents to NTP regions. */
    private static final String CONTINENT_FILE_DEFAULT = "continents.txt";

    /**
     * <p>Ref: <a href="https://www.pool.ntp.org/zone/@">NTP zone list</a>
     */
    private static final String[] ZONES = {
        // not an NTP zone
        //"--", "anonymous-proxy",
        "AF", "africa",
        // not an NTP zone
        //"AN", "antarctica",
        "AS", "asia",
        "EU", "europe",
        "NA", "north-america",
        "OC", "oceania",
        "SA", "south-america"
    };

    /**
     * <p>Reads in the file in the constructor,
     * so hold onto this.
     *
     * @param ctx the app context used to locate the country-to-continent data file
     */
    public Zones(I2PAppContext ctx) {
        _context = ctx;
        _countryToZone = new HashMap<>(256);
        _continentToZone = new HashMap<>(8);
        for (int i = 0; i < ZONES.length; i += 2) {
            _continentToZone.put(ZONES[i], ZONES[i+1]);
        }
        readContinentFile();
    }

    /**
     * <p>NTP zone for a country.
     *
     * @param country non-null, two letter code, case-independent
     * @return lower-case NTP zone, e.g. "africa", or null
     */
    public String getZone (String country) {
        return _countryToZone.get(country.toLowerCase(Locale.US));
    }

    /**
     * <p>Read in and parse the continent file.
     * The file need not be sorted.
     * <p>
     * Format:
     * #comment (# must be in column 1)
     * country code,continent code
     * <p>
     * Example:
     * US,NA
     * <p>
     * Modified from {@link net.i2p.router.transport.GeoIP#readCountryFile}
     * ref: <a href="https://www.pool.ntp.org/zone/">NTP zone list</a>
     */
    private void readContinentFile() {
        String geoDir = _context.getProperty(GeoIP.PROP_GEOIP_DIR, GeoIP.GEOIP_DIR_DEFAULT);
        File geoFile = new File(geoDir);
        if (!geoFile.isAbsolute())
            geoFile = new File(_context.getBaseDir(), geoDir);
        geoFile = new File(geoFile, CONTINENT_FILE_DEFAULT);
        if (!geoFile.exists()) {
            return;
        }
        try (BufferedReader br = new BufferedReader(new InputStreamReader(
                    new BufferedInputStream(new FileInputStream(geoFile)), StandardCharsets.UTF_8))) {
            String line = null;
            while ((line = br.readLine()) != null) {
                try {
                    if (line.charAt(0) == '#')
                        continue;
                    String[] s = DataHelper.split(line, ",");
                    String ucContinent = s[1].toUpperCase(Locale.US).trim();
                    String zone = _continentToZone.get(ucContinent);
                    if (zone == null)
                        continue;
                    String lcCountry = s[0].toLowerCase(Locale.US).trim();
                    _countryToZone.put(lcCountry, zone);
                } catch (IndexOutOfBoundsException ioobe) { /* ignored */ }
            }
        } catch (IOException ioe) {
            System.out.println("Error reading the continent file " + geoFile.getAbsolutePath()); // NOSONAR S106 _log disabled to prevent stack overflow
        }
    }

}
