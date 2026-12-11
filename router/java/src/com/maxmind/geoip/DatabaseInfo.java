package com.maxmind.geoip;

import java.text.ParseException;
import java.text.SimpleDateFormat;
import java.util.Date;
import java.util.Locale;

/**
 * <p>Encapsulates metadata about the GeoIP database. The database has a date, is a
 * premium or standard version, and is one of the following types:
 *
 * <ul>
 * <li>Country edition -- this is the most common version of the database. It
 * includes the name of the country and it's ISO country code given an IP
 * address.
 * <li>Region edition -- includes the country information as well as what U.S.
 * state or Canadian province the IP address is from if the IP address is from
 * the U.S. or Canada.
 * <li>City edition -- includes country, region, city, postal code, latitude,
 * and longitude information.
 * <li>Org edition -- includes netblock owner.
 * <li>ISP edition -- ISP information.
 * </ul>
 *
 * @see com.maxmind.geoip.LookupService#getDatabaseInfo()
 */
public class DatabaseInfo {

    /** <p>Country edition */
    public static final int COUNTRY_EDITION = 1;
    /** <p>Region edition revision 0 */
    public static final int REGION_EDITION_REV0 = 7;
    /** <p>Region edition revision 1 */
    public static final int REGION_EDITION_REV1 = 3;
    /** <p>City edition revision 0 */
    public static final int CITY_EDITION_REV0 = 6;
    /** <p>City edition revision 1 */
    public static final int CITY_EDITION_REV1 = 2;
    /** <p>Organization edition */
    public static final int ORG_EDITION = 5;
    /** <p>ISP edition */
    public static final int ISP_EDITION = 4;
    /** <p>Proxy edition */
    public static final int PROXY_EDITION = 8;
    /** <p>AS number edition */
    public static final int ASNUM_EDITION = 9;
    /** <p>Net speed edition */
    public static final int NETSPEED_EDITION = 10;
    /** <p>Domain edition */
    public static final int DOMAIN_EDITION = 11;
    /** <p>Country edition IPv6 */
    public static final int COUNTRY_EDITION_V6 = 12;
    /** <p>AS number edition IPv6 */
    public static final int ASNUM_EDITION_V6 = 21;
    /** <p>ISP edition IPv6 */
    public static final int ISP_EDITION_V6 = 22;
    /** <p>Organization edition IPv6 */
    public static final int ORG_EDITION_V6 = 23;
    /** <p>Domain edition IPv6 */
    public static final int DOMAIN_EDITION_V6 = 24;
    /** <p>City edition revision 1 IPv6 */
    public static final int CITY_EDITION_REV1_V6 = 30;
    /** <p>City edition revision 0 IPv6 */
    public static final int CITY_EDITION_REV0_V6 = 31;
    /** <p>Net speed edition revision 1 */
    public static final int NETSPEED_EDITION_REV1 = 32;
    /** <p>Net speed edition revision 1 IPv6 */
    public static final int NETSPEED_EDITION_REV1_V6 = 33;

    /**
     * <p>Parses the database build date.
     * <p>
     * ROOT: the eight digits are read back as a Gregorian date, and a default of another
     * calendar (Thai Buddhist, Hijra) turns the same digits into a different year.
     */
    private static final SimpleDateFormat formatter =
            new SimpleDateFormat("yyyyMMdd", Locale.ROOT);

    /** <p>The info string stored in the database. */
    private String info;

    /**
     * <p>Creates a new DatabaseInfo object given the database info String.
     *
     * @param info raw database info string, holding the type code, build date and FREE marker
     */
    public DatabaseInfo(String info) {
        this.info = info;
    }

    /**
     * <p>Returns the edition code for the loaded database, one of the
     * COUNTRY_EDITION, REGION_EDITION_* or CITY_EDITION_* constants declared
     * in this class. An empty or missing info string reads as COUNTRY_EDITION.
     *
     * @return the database type code
     */
    public int getType() {
        if (info == null || info.length() == 0) {
            return COUNTRY_EDITION;
        } else {
            // Get the type code from the database info string and then
            // subtract 105 from the value to preserve compatability with
            // databases from April 2003 and earlier.
            return Integer.parseInt(info.substring(4, 7)) - 105;
        }
    }

    /**
     * <p>Returns true if the database is the premium version.
     *
     * @return true if the premium version of the database.
     */
    public boolean isPremium() {
        return !info.contains("FREE");
    }

    /**
     * <p>Returns the date of the database.
     *
     * @return the date of the database.
     */
    public Date getDate() {
        for (int i = 0; i < info.length() - 9; i++) {
            if (Character.isWhitespace(info.charAt(i))) {
                String dateString = info.substring(i + 1, i + 9);
                try {
                    synchronized (formatter) {
                        return formatter.parse(dateString);
                    }
                } catch (ParseException pe) { /* ignored */ }
                break;
            }
        }
        return null;
    }

    @Override
    public String toString() {
        return info;
    }
}
