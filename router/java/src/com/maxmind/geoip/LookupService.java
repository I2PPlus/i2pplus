package com.maxmind.geoip;

import java.io.File;
import java.io.IOException;
import java.io.RandomAccessFile;
import java.io.Writer;
import java.net.InetAddress;
import java.net.UnknownHostException;
import java.nio.ByteBuffer;
import java.nio.charset.CharacterCodingException;
import java.nio.charset.Charset;
import java.nio.charset.CharsetDecoder;
import java.util.Arrays;
import java.util.List;
import java.util.Locale;

/**
 * <p>Provides a lookup service for information based on an IP address. The
 * location of a database file is supplied when creating a lookup service
 * instance. The edition of the database determines what information is
 * available about an IP address. See the DatabaseInfo class for further
 * details.
 * <p>
 *
 * The following code snippet demonstrates looking up the country that an IP
 * address is from:
 *
 * <pre>
 * // First, create a LookupService instance with the location of the database.
 * LookupService lookupService = new LookupService(&quot;c:\\geoip.dat&quot;);
 * // Assume we have a String ipAddress (in dot-decimal form).
 * Country country = lookupService.getCountry(ipAddress);
 * System.out.println(&quot;The country is: &quot; + country.getName());
 * System.out.println(&quot;The country code is: &quot; + country.getCode());
 * </pre>
 *
 * In general, a single LookupService instance should be created and then reused
 * repeatedly.
 * <p>
 *
 * <i>Tip:</i> Those deploying the GeoIP API as part of a web application may
 * find it difficult to pass in a File to create the lookup service, as the
 * location of the database may vary per deployment or may even be part of the
 * web-application. In this case, the database should be added to the classpath
 * of the web-app. For example, by putting it into the WEB-INF/classes directory
 * of the web application. The following code snippet demonstrates how to create
 * a LookupService using a database that can be found on the classpath:
 *
 * <pre>
 * String fileName = getClass().getResource(&quot;/GeoIP.dat&quot;).toExternalForm()
 *         .substring(6);
 * LookupService lookupService = new LookupService(fileName);
 * </pre>
 *
 */
public class LookupService {

    /**
     * <p>Random access handle on the database file.
     */
    private RandomAccessFile file;
    /** <p>The GeoIP database file. */
    private final File databaseFile;

    /**
     * <p>Information about the database.
     */
    private DatabaseInfo databaseInfo;

    /** <p>Charset used for the database strings. */
    private static final Charset charset = Charset.forName("ISO-8859-1");
    /** <p>Decoder for the database strings. */
    private final CharsetDecoder charsetDecoder = charset.newDecoder();

    /**
     * <p>The database type. Default is the country edition.
     */
    private byte databaseType = DatabaseInfo.COUNTRY_EDITION;

    /** <p>Segment start offsets in the database. */
    private int[] databaseSegments;
    /** <p>Record length in bits, from the file. */
    private int recordLength;

    /** <p>Database type flags for this file. */
    private int dboptions;
    /** <p>The whole database, when memory-mapped mode is off. */
    private byte[] dbbuffer;
    /** <p>Cache of the first-level index records. */
    private byte[] index_cache;
    /** <p>Modification time of the database file. */
    private long mtime;
    /** <p>Netmask of the last lookup. */
    private int last_netmask;
    /** <p>Country table offset for US state records. */
    private static final int US_OFFSET = 1;
    /** <p>Country table offset for Canadian province records. */
    private static final int CANADA_OFFSET = 677;
    /** <p>Country table offset for world region records. */
    private static final int WORLD_OFFSET = 1353;
    /** <p>Size of the FIPS country code range. */
    private static final int FIPS_RANGE = 360;
    /** <p>Database offset where country records begin. */
    private static final int COUNTRY_BEGIN = 16776960;
    /** <p>State record start in revision 0 databases. */
    private static final int STATE_BEGIN_REV0 = 16700000;
    /** <p>State record start in revision 1 databases. */
    private static final int STATE_BEGIN_REV1 = 16000000;
    /** <p>Longest structure info field read. */
    private static final int STRUCTURE_INFO_MAX_SIZE = 20;
    /** <p>Longest database info field read. */
    private static final int DATABASE_INFO_MAX_SIZE = 100;
    /**
     * <p>No cache: every node visit is a disk read.
     */
    public static final int GEOIP_STANDARD = 0;
    /**
     * <p>Cache flag: load the whole database into RAM and read records from it.
     */
    public static final int GEOIP_MEMORY_CACHE = 1;
    /**
     * <p>Cache flag: stat the database file on each lookup and reload it if it changed.
     */
    public static final int GEOIP_CHECK_CACHE = 2;
    /**
     * <p>Cache flag: hold the search index in RAM while still reading records from disk.
     */
    public static final int GEOIP_INDEX_CACHE = 4;
    /**
     * <p>NetSpeed edition: the ISP's connection speed is not classified.
     */
    public static final int GEOIP_UNKNOWN_SPEED = 0;
    /**
     * <p>NetSpeed edition: the connection is dialup or slower.
     */
    public static final int GEOIP_DIALUP_SPEED = 1;
    /**
     * <p>NetSpeed edition: the connection is cable or DSL.
     */
    public static final int GEOIP_CABLEDSL_SPEED = 2;
    /**
     * <p>NetSpeed edition: the connection is corporate or faster.
     */
    public static final int GEOIP_CORPORATE_SPEED = 3;

    /** <p>Record length for segment regions, in bytes. */
    private static final int SEGMENT_RECORD_LENGTH = 3;
    /** <p>Record length for standard databases, in bytes. */
    private static final int STANDARD_RECORD_LENGTH = 3;
    /** <p>Record length for org databases, in bytes. */
    private static final int ORG_RECORD_LENGTH = 4;
    /** <p>Longest record length supported. */
    private static final int MAX_RECORD_LENGTH = 4;

    /** <p>Longest org record read. */
    private static final int MAX_ORG_RECORD_LENGTH = 300;
    /** <p>Scratch buffer size for a full record. */
    private static final int FULL_RECORD_LENGTH = 60;

    /** <p>Country returned when nothing matches. */
    private final Country UNKNOWN_COUNTRY = new Country("--", "N/A");

    /** <p>Country codes indexed by the database. */
    private static final String[] countryCode = { "--", "AP", "EU", "AD", "AE",
            "AF", "AG", "AI", "AL", "AM", "CW", "AO", "AQ", "AR", "AS", "AT",
            "AU", "AW", "AZ", "BA", "BB", "BD", "BE", "BF", "BG", "BH", "BI",
            "BJ", "BM", "BN", "BO", "BR", "BS", "BT", "BV", "BW", "BY", "BZ",
            "CA", "CC", "CD", "CF", "CG", "CH", "CI", "CK", "CL", "CM", "CN",
            "CO", "CR", "CU", "CV", "CX", "CY", "CZ", "DE", "DJ", "DK", "DM",
            "DO", "DZ", "EC", "EE", "EG", "EH", "ER", "ES", "ET", "FI", "FJ",
            "FK", "FM", "FO", "FR", "SX", "GA", "GB", "GD", "GE", "GF", "GH",
            "GI", "GL", "GM", "GN", "GP", "GQ", "GR", "GS", "GT", "GU", "GW",
            "GY", "HK", "HM", "HN", "HR", "HT", "HU", "ID", "IE", "IL", "IN",
            "IO", "IQ", "IR", "IS", "IT", "JM", "JO", "JP", "KE", "KG", "KH",
            "KI", "KM", "KN", "KP", "KR", "KW", "KY", "KZ", "LA", "LB", "LC",
            "LI", "LK", "LR", "LS", "LT", "LU", "LV", "LY", "MA", "MC", "MD",
            "MG", "MH", "MK", "ML", "MM", "MN", "MO", "MP", "MQ", "MR", "MS",
            "MT", "MU", "MV", "MW", "MX", "MY", "MZ", "NA", "NC", "NE", "NF",
            "NG", "NI", "NL", "NO", "NP", "NR", "NU", "NZ", "OM", "PA", "PE",
            "PF", "PG", "PH", "PK", "PL", "PM", "PN", "PR", "PS", "PT", "PW",
            "PY", "QA", "RE", "RO", "RU", "RW", "SA", "SB", "SC", "SD", "SE",
            "SG", "SH", "SI", "SJ", "SK", "SL", "SM", "SN", "SO", "SR", "ST",
            "SV", "SY", "SZ", "TC", "TD", "TF", "TG", "TH", "TJ", "TK", "TM",
            "TN", "TO", "TL", "TR", "TT", "TV", "TW", "TZ", "UA", "UG", "UM",
            "US", "UY", "UZ", "VA", "VC", "VE", "VG", "VI", "VN", "VU", "WF",
            "WS", "YE", "YT", "RS", "ZA", "ZM", "ME", "ZW", "A1", "A2", "O1",
            "AX", "GG", "IM", "JE", "BL", "MF", "BQ", "SS", "O1" };

    /** <p>Country names indexed by the database. */
    private static final String[] countryName = { "N/A", "Asia/Pacific Region",
            "Europe", "Andorra", "United Arab Emirates", "Afghanistan",
            "Antigua and Barbuda", "Anguilla", "Albania", "Armenia", "Curacao",
            "Angola", "Antarctica", "Argentina", "American Samoa", "Austria",
            "Australia", "Aruba", "Azerbaijan", "Bosnia and Herzegovina",
            "Barbados", "Bangladesh", "Belgium", "Burkina Faso", "Bulgaria",
            "Bahrain", "Burundi", "Benin", "Bermuda", "Brunei Darussalam",
            "Bolivia", "Brazil", "Bahamas", "Bhutan", "Bouvet Island",
            "Botswana", "Belarus", "Belize", "Canada",
            "Cocos (Keeling) Islands", "Congo, The Democratic Republic of the",
            "Central African Republic", "Congo", "Switzerland",
            "Cote D'Ivoire", "Cook Islands", "Chile", "Cameroon", "China",
            "Colombia", "Costa Rica", "Cuba", "Cape Verde", "Christmas Island",
            "Cyprus", "Czech Republic", "Germany", "Djibouti", "Denmark",
            "Dominica", "Dominican Republic", "Algeria", "Ecuador", "Estonia",
            "Egypt", "Western Sahara", "Eritrea", "Spain", "Ethiopia",
            "Finland", "Fiji", "Falkland Islands (Malvinas)",
            "Micronesia, Federated States of", "Faroe Islands", "France",
            "Sint Maarten (Dutch part)", "Gabon", "United Kingdom", "Grenada",
            "Georgia", "French Guiana", "Ghana", "Gibraltar", "Greenland",
            "Gambia", "Guinea", "Guadeloupe", "Equatorial Guinea", "Greece",
            "South Georgia and the South Sandwich Islands", "Guatemala",
            "Guam", "Guinea-Bissau", "Guyana", "Hong Kong",
            "Heard Island and McDonald Islands", "Honduras", "Croatia",
            "Haiti", "Hungary", "Indonesia", "Ireland", "Israel", "India",
            "British Indian Ocean Territory", "Iraq",
            "Iran, Islamic Republic of", "Iceland", "Italy", "Jamaica",
            "Jordan", "Japan", "Kenya", "Kyrgyzstan", "Cambodia", "Kiribati",
            "Comoros", "Saint Kitts and Nevis",
            "Korea, Democratic People's Republic of", "Korea, Republic of",
            "Kuwait", "Cayman Islands", "Kazakhstan",
            "Lao People's Democratic Republic", "Lebanon", "Saint Lucia",
            "Liechtenstein", "Sri Lanka", "Liberia", "Lesotho", "Lithuania",
            "Luxembourg", "Latvia", "Libya", "Morocco", "Monaco",
            "Moldova, Republic of", "Madagascar", "Marshall Islands",
            "Macedonia", "Mali", "Myanmar", "Mongolia", "Macau",
            "Northern Mariana Islands", "Martinique", "Mauritania",
            "Montserrat", "Malta", "Mauritius", "Maldives", "Malawi", "Mexico",
            "Malaysia", "Mozambique", "Namibia", "New Caledonia", "Niger",
            "Norfolk Island", "Nigeria", "Nicaragua", "Netherlands", "Norway",
            "Nepal", "Nauru", "Niue", "New Zealand", "Oman", "Panama", "Peru",
            "French Polynesia", "Papua New Guinea", "Philippines", "Pakistan",
            "Poland", "Saint Pierre and Miquelon", "Pitcairn Islands",
            "Puerto Rico", "Palestinian Territory", "Portugal", "Palau",
            "Paraguay", "Qatar", "Reunion", "Romania", "Russian Federation",
            "Rwanda", "Saudi Arabia", "Solomon Islands", "Seychelles", "Sudan",
            "Sweden", "Singapore", "Saint Helena", "Slovenia",
            "Svalbard and Jan Mayen", "Slovakia", "Sierra Leone", "San Marino",
            "Senegal", "Somalia", "Suriname", "Sao Tome and Principe",
            "El Salvador", "Syrian Arab Republic", "Swaziland",
            "Turks and Caicos Islands", "Chad", "French Southern Territories",
            "Togo", "Thailand", "Tajikistan", "Tokelau", "Turkmenistan",
            "Tunisia", "Tonga", "Timor-Leste", "Turkey", "Trinidad and Tobago",
            "Tuvalu", "Taiwan", "Tanzania, United Republic of", "Ukraine",
            "Uganda", "United States Minor Outlying Islands", "United States",
            "Uruguay", "Uzbekistan", "Holy See (Vatican City State)",
            "Saint Vincent and the Grenadines", "Venezuela",
            "Virgin Islands, British", "Virgin Islands, U.S.", "Vietnam",
            "Vanuatu", "Wallis and Futuna", "Samoa", "Yemen", "Mayotte",
            "Serbia", "South Africa", "Zambia", "Montenegro", "Zimbabwe",
            "Anonymous Proxy", "Satellite Provider", "Other", "Aland Islands",
            "Guernsey", "Isle of Man", "Jersey", "Saint Barthelemy",
            "Saint Martin", "Bonaire, Saint Eustatius and Saba", "South Sudan",
            "Other" };

    /* init the hashmap once at startup time */
    static {
        if (countryCode.length != countryName.length) {
            throw new AssertionError("countryCode.length!=countryName.length");
        }
    }

    /**
     * <p>Create a new lookup service using the specified database file.
     *
     * @param databaseFile
     *                     String representation of the database file.
     * @throws IOException
     *                     if an error occured creating the lookup service from the
     *                     database file.
     */
    public LookupService(String databaseFile) throws IOException {
        this(new File(databaseFile));
    }

    /**
     * <p>Create a new lookup service using the specified database file.
     *
     * @param databaseFile
     *                     the database file.
     * @throws IOException
     *                     if an error occured creating the lookup service from the
     *                     database file.
     */
    public LookupService(File databaseFile) throws IOException {
        this.databaseFile = databaseFile;
        file = new RandomAccessFile(databaseFile, "r");
        init();
    }

    /**
     * <p>Create a new lookup service using the specified database file.
     *
     * @param databaseFile
     *                     String representation of the database file.
     * @param options
     *                database flags to use when opening the database GEOIP_STANDARD
     *                read database from disk GEOIP_MEMORY_CACHE cache the database
     *                in RAM and read it from RAM
     * @throws IOException
     *                     if an error occured creating the lookup service from the
     *                     database file.
     */
    public LookupService(String databaseFile, int options) throws IOException {
        this(new File(databaseFile), options);
    }

    /**
     * <p>Create a new lookup service using the specified database file.
     *
     * @param databaseFile
     *                     the database file.
     * @param options
     *                database flags to use when opening the database GEOIP_STANDARD
     *                read database from disk GEOIP_MEMORY_CACHE cache the database
     *                in RAM and read it from RAM
     * @throws IOException
     *                     if an error occured creating the lookup service from the
     *                     database file.
     */
    public LookupService(File databaseFile, int options) throws IOException {
        this.databaseFile = databaseFile;
        file = new RandomAccessFile(databaseFile, "r");
        dboptions = options;
        init();
    }

    /**
     * <p>Reads meta-data from the database file.
     *
     * @throws IOException
     *                     if an error occurs reading from the database file.
     */
    private synchronized void init() throws IOException {
        byte[] delim = new byte[3];
        byte[] buf = new byte[SEGMENT_RECORD_LENGTH];

        if (file == null) {
            return;
        }
        if ((dboptions & GEOIP_CHECK_CACHE) != 0) {
            mtime = databaseFile.lastModified();
        }
        file.seek(file.length() - 3);
        for (int i = 0; i < STRUCTURE_INFO_MAX_SIZE; i++) {
            file.readFully(delim);
            if (delim[0] == -1 && delim[1] == -1 && delim[2] == -1) {
                databaseType = file.readByte();
                if (databaseType >= 106) {
                    // Backward compatibility with databases from April 2003 and
                    // earlier
                    databaseType -= 105;
                }
                // Determine the database type.
                if (databaseType == DatabaseInfo.REGION_EDITION_REV0) {
                    databaseSegments = new int[1];
                    databaseSegments[0] = STATE_BEGIN_REV0;
                    recordLength = STANDARD_RECORD_LENGTH;
                } else if (databaseType == DatabaseInfo.REGION_EDITION_REV1) {
                    databaseSegments = new int[1];
                    databaseSegments[0] = STATE_BEGIN_REV1;
                    recordLength = STANDARD_RECORD_LENGTH;
                } else if (databaseType == DatabaseInfo.CITY_EDITION_REV0
                        || databaseType == DatabaseInfo.CITY_EDITION_REV1
                        || databaseType == DatabaseInfo.ORG_EDITION
                        || databaseType == DatabaseInfo.ORG_EDITION_V6
                        || databaseType == DatabaseInfo.ISP_EDITION
                        || databaseType == DatabaseInfo.ISP_EDITION_V6
                        || databaseType == DatabaseInfo.DOMAIN_EDITION
                        || databaseType == DatabaseInfo.DOMAIN_EDITION_V6
                        || databaseType == DatabaseInfo.ASNUM_EDITION
                        || databaseType == DatabaseInfo.ASNUM_EDITION_V6
                        || databaseType == DatabaseInfo.NETSPEED_EDITION_REV1
                        || databaseType == DatabaseInfo.NETSPEED_EDITION_REV1_V6
                        || databaseType == DatabaseInfo.CITY_EDITION_REV0_V6
                        || databaseType == DatabaseInfo.CITY_EDITION_REV1_V6) {
                    databaseSegments = new int[1];
                    databaseSegments[0] = 0;
                    if (databaseType == DatabaseInfo.CITY_EDITION_REV0
                            || databaseType == DatabaseInfo.CITY_EDITION_REV1
                            || databaseType == DatabaseInfo.ASNUM_EDITION_V6
                            || databaseType == DatabaseInfo.NETSPEED_EDITION_REV1
                            || databaseType == DatabaseInfo.NETSPEED_EDITION_REV1_V6
                            || databaseType == DatabaseInfo.CITY_EDITION_REV0_V6
                            || databaseType == DatabaseInfo.CITY_EDITION_REV1_V6
                            || databaseType == DatabaseInfo.ASNUM_EDITION) {
                        recordLength = STANDARD_RECORD_LENGTH;
                    } else {
                        recordLength = ORG_RECORD_LENGTH;
                    }
                    file.readFully(buf);
                    for (int j = 0; j < SEGMENT_RECORD_LENGTH; j++) {
                        databaseSegments[0] += (unsignedByteToInt(buf[j]) << (j * 8));
                    }
                }
                break;
            } else {
                file.seek(file.getFilePointer() - 4);
            }
        }
        if ((databaseType == DatabaseInfo.COUNTRY_EDITION)
                || (databaseType == DatabaseInfo.COUNTRY_EDITION_V6)
                || (databaseType == DatabaseInfo.PROXY_EDITION)
                || (databaseType == DatabaseInfo.NETSPEED_EDITION)) {
            databaseSegments = new int[1];
            databaseSegments[0] = COUNTRY_BEGIN;
            recordLength = STANDARD_RECORD_LENGTH;
        }
        if ((dboptions & GEOIP_MEMORY_CACHE) == 1) {
            int l = (int) file.length();
            dbbuffer = new byte[l];
            file.seek(0);
            file.readFully(dbbuffer, 0, l);
            databaseInfo = getDatabaseInfo();
            file.close();
        }
        if ((dboptions & GEOIP_INDEX_CACHE) != 0) {
            int l = databaseSegments[0] * recordLength * 2;
            index_cache = new byte[l];
            file.seek(0);
            file.readFully(index_cache, 0, l);
        } else {
            index_cache = null;
        }
    }

    /**
     * <p>Closes the lookup service.
     */
    public synchronized void close() {
        try {
            if (file != null) {
                file.close();
            }
            file = null;
        } catch (IOException e) {
            // Here for backward compatibility.
        }
    }

    /**
     * <p>The country names the loaded database can resolve, as a copy of its
     * internal name table.
     *
     * @return The list of all known country names
     */
    public List<String> getAllCountryNames() {
        return Arrays.asList(Arrays.copyOf(countryName, countryName.length));
    }

    /**
     * <p>The ISO country codes the loaded database can resolve, as a copy of its
     * internal code table.
     *
     * @return The list of all known country codes
     */
    public List<String> getAllCountryCodes() {
        return Arrays.asList(Arrays.copyOf(countryCode, countryCode.length));
    }

    /**
     * <p>Returns the country the IP address is in.
     *
     * @param ipAddress
     *                   String version of an IPv6 address, i.e. "::127.0.0.1"
     * @return the country the IP address is from.
     */
    public Country getCountryV6(String ipAddress) {
        InetAddress addr;
        try {
            addr = InetAddress.getByName(ipAddress);
        } catch (UnknownHostException e) {
            return UNKNOWN_COUNTRY;
        }
        return getCountryV6(addr);
    }

    /**
     * <p>Returns the country the IP address is in.
     *
     * @param ipAddress
     *                   String version of an IP address, i.e. "127.0.0.1"
     * @return the country the IP address is from.
     */
    public Country getCountry(String ipAddress) {
        InetAddress addr;
        try {
            addr = InetAddress.getByName(ipAddress);
        } catch (UnknownHostException e) {
            return UNKNOWN_COUNTRY;
        }
        return getCountry(addr);
    }

    /**
     * <p>Returns the country the IP address is in.
     *
     * @param ipAddress
     *                   the IP address.
     * @return the country the IP address is from.
     */
    public synchronized Country getCountry(InetAddress ipAddress) {
        return getCountry(bytesToLong(ipAddress.getAddress()));
    }

    /**
     * <p>Returns the country the IP address is in.
     *
     * @param addr
     *              the IP address as Inet6Address.
     * @return the country the IP address is from.
     */
    public synchronized Country getCountryV6(InetAddress addr) {
        if (file == null && (dboptions & GEOIP_MEMORY_CACHE) == 0) {
            throw new IllegalStateException("Database has been closed.");
        }
        int ret = seekCountryV6(addr) - COUNTRY_BEGIN;
        if (ret == 0) {
            return UNKNOWN_COUNTRY;
        } else {
            return new Country(countryCode[ret], countryName[ret]);
        }
    }

    /**
     * <p>Returns the country the IP address is in.
     *
     * @param ipAddress
     *                   the IP address in long format.
     * @return the country the IP address is from.
     */
    public synchronized Country getCountry(long ipAddress) {
        if (file == null && (dboptions & GEOIP_MEMORY_CACHE) == 0) {
            throw new IllegalStateException("Database has been closed.");
        }
        int ret = seekCountry(ipAddress) - COUNTRY_BEGIN;
        if (ret == 0) {
            return UNKNOWN_COUNTRY;
        } else {
            return new Country(countryCode[ret], countryName[ret]);
        }
    }

    /**
     * <p>I2P -
     * Write all IPv4 address ranges for the given country to out.
     *
     * @param country ISO two-letter code, matched case-insensitively
     * @param out caller must close
     * @throws IOException if a range line cannot be written to out
     * @since 0.9.48
     */
    public synchronized void countryToIP(String country, Writer out) throws IOException {
        if (file == null && (dboptions & GEOIP_MEMORY_CACHE) == 0) {
            throw new IllegalStateException("Database has been closed.");
        }
        country = country.toUpperCase(Locale.US);
        // get the country ID we're looking for
        int id = 0;
        for (int i = 0; i < countryCode.length; i++) {
            if (countryCode[i].equals(country)) {
                id = i;
                break;
            }
        }
        if (id <= 0)
            return;
        // segment
        id += COUNTRY_BEGIN;
        Walker walker = new Walker(id, out);
        out.write("# IPs for country " + country + " from GeoIP database\n");
        walker.walk();
    }

    /**
     * <p>Walks the search tree once, writing every address that maps to one segment.
     * @since 0.9.48
     */
    private class Walker {
        /** <p>Country segment index to walk. */
        private final int _country;
        /** <p>Where the walk writes its output. */
        private final Writer _out;
        /** <p>Scratch buffer for one node pair. */
        private final byte[] _buf = new byte[2 * MAX_RECORD_LENGTH];
        /** <p>Child offsets read from a node. */
        private final int[] _x = new int[2];
        /** <p>Start offset of the first database segment. */
        private final int _dbs0 = databaseSegments[0];

        /**
         * <p>Prepares to walk the database records for one country.
         * @param country the segment index of the country's record
         * @param out where the walk writes its output
         * @throws IOException declared by the signature, not thrown here
         */
        public Walker(int country, Writer out) throws IOException {
            _country = country;
            _out = out;
        }

        /**
         * <p>Only call once.
         *
         * @throws IOException if the database read fails
         */
        public void walk() throws IOException {
            walk(0, 0, 31);
        }

        /**
         * <p>Recursive, depth first.
         *
         * @param offset the node offset to walk from
         * @param ip the IPv4 address being walked, packed big endian
         * @param depth the current depth in the tree
         * @throws IOException if the database read fails
         */
        private void walk(int offset, int ip, int depth) throws IOException {
            if (offset >= _dbs0) {
                if (offset == _country) {
                    String sip = ((ip >> 24) & 0xff) + "." +
                                 ((ip >> 16) & 0xff) + '.' +
                                 ((ip >> 8) & 0xff) + '.' +
                                 (ip & 0xff);
                    _out.write(sip);
                    if (depth >= 0) {
                        _out.write('/');
                        _out.write(Integer.toString(31 - depth));
                    }
                    _out.write('\n');
                }
                return;
            }
            if (depth < 0)
                return;
            readNode(_buf, _x, offset);
            int x1 = _x[1];
            walk(_x[0], ip, depth - 1);
            ip |= 1 << depth;
            walk(x1, ip, depth - 1);
        }
    }

    /**
     * <p>Looks up the database record ID covering the given IP address.
     *
     * @param ipAddress the address to look up, as a name or a numeric literal
     * @return the database ID for the given IP
     */
    public int getID(String ipAddress) {
        InetAddress addr;
        try {
            addr = InetAddress.getByName(ipAddress);
        } catch (UnknownHostException e) {
            return 0;
        }
        return getID(bytesToLong(addr.getAddress()));
    }

    /**
     * <p>Looks up the database record ID covering the given IP address.
     *
     * @param ipAddress the address to look up
     * @return the database ID for the given IP
     */
    public int getID(InetAddress ipAddress) {
        return getID(bytesToLong(ipAddress.getAddress()));
    }

    /**
     * <p>Looks up the database record ID covering the given IP address.
     *
     * @param ipAddress the IPv4 address in long format, most significant byte first
     * @return the database ID for the given IP
     */
    public synchronized int getID(long ipAddress) {
        if (file == null && (dboptions & GEOIP_MEMORY_CACHE) == 0) {
            throw new IllegalStateException("Database has been closed.");
        }
        return seekCountry(ipAddress) - databaseSegments[0];
    }

    /**
     * <p>Returns the prefix length that the last search stopped at.
     *
     * @return the netmask from the last lookup
     */
    public int last_netmask() {
        return last_netmask;
    }

    /**
     * <p>Sets the prefix length that {@link #last_netmask()} reports.
     *
     * @param nm the prefix length in bits, 0-32 for IPv4 or 0-128 for IPv6
     */
    public void netmask(int nm) {
        last_netmask = nm;
    }

    /**
     * <p>Returns information about the database.
     *
     * @return the database edition and build epoch, or an empty DatabaseInfo if the
     *         file carries no trailing info block
     */
    public synchronized DatabaseInfo getDatabaseInfo() {
        if (databaseInfo != null) {
            return databaseInfo;
        }
        try {
            _check_mtime();
            boolean hasStructureInfo = false;
            byte[] delim = new byte[3];
            // Advance to part of file where database info is stored.
            file.seek(file.length() - 3);
            for (int i = 0; i < STRUCTURE_INFO_MAX_SIZE; i++) {
                int read = file.read(delim);
                if (read == 3 && (delim[0] & 0xFF) == 255
                        && (delim[1] & 0xFF) == 255 && (delim[2] & 0xFF) == 255) {
                    hasStructureInfo = true;
                    break;
                }
                file.seek(file.getFilePointer() - 4);

            }
            if (hasStructureInfo) {
                file.seek(file.getFilePointer() - 6);
            } else {
                // No structure info, must be pre Sep 2002 database, go back to
                // end.
                file.seek(file.length() - 3);
            }
            // Find the database info string.
            for (int i = 0; i < DATABASE_INFO_MAX_SIZE; i++) {
                file.readFully(delim);
                if (delim[0] == 0 && delim[1] == 0 && delim[2] == 0) {
                    byte[] dbInfo = new byte[i];
                    file.readFully(dbInfo);
                    // Create the database info object using the string.
                    databaseInfo = new DatabaseInfo(new String(dbInfo, charset));
                    return databaseInfo;
                }
                file.seek(file.getFilePointer() - 4);
            }
        } catch (IOException e) {
            throw new InvalidDatabaseException("Error reading database info", e);
        }
        return new DatabaseInfo("");
    }

    /** <p>Void */
    synchronized void _check_mtime() {
        try {
            if ((dboptions & GEOIP_CHECK_CACHE) != 0) {
                long t = databaseFile.lastModified();
                if (t != mtime) {
                    /* GeoIP Database file updated */
                    /* refresh filehandle */
                    close();
                    file = new RandomAccessFile(databaseFile, "r");
                    databaseInfo = null;
                    init();
                }
            }
        } catch (IOException e) {
            throw new InvalidDatabaseException("Database not found", e);
        }
    }

    /**
     * <p>Looks up the city record for an IPv6 address.
     *
     * Requires the GeoIP City database.
     *
     * @param str the address to look up, as a name or a numeric literal
     * @return the location, or null if str names no address
     */
    public Location getLocationV6(String str) {
        InetAddress addr;
        try {
            addr = InetAddress.getByName(str);
        } catch (UnknownHostException e) {
            return null;
        }

        return getLocationV6(addr);
    }

    /**
     * <p>Looks up the city record for an IPv4 address.
     *
     * Requires the GeoIP City database.
     *
     * @param addr the address to look up
     * @return the location, or null if the database holds no city record for it
     */
    public Location getLocation(InetAddress addr) {
        return getLocation(bytesToLong(addr.getAddress()));
    }

    /**
     * <p>Looks up the city record for an IPv4 address.
     *
     * Requires the GeoIP City database.
     *
     * @param str the address to look up, as a name or a numeric literal
     * @return the location, or null if str names no address
     */
    public Location getLocation(String str) {
        InetAddress addr;
        try {
            addr = InetAddress.getByName(str);
        } catch (UnknownHostException e) {
            return null;
        }

        return getLocation(addr);
    }

    /**
     * <p>Looks up the region record for an IPv4 address.
     *
     * @param str the address to look up, as a name or a numeric literal
     * @return the region, or null if str names no address
     */
    public synchronized Region getRegion(String str) {
        InetAddress addr;
        try {
            addr = InetAddress.getByName(str);
        } catch (UnknownHostException e) {
            return null;
        }

        return getRegion(bytesToLong(addr.getAddress()));
    }

    /**
     * <p>Looks up the region record for an IPv4 address.
     *
     * @param addr the address to look up
     * @return the country code, country name and two-letter region code
     */
    public synchronized Region getRegion(InetAddress addr) {
        return getRegion(bytesToLong(addr.getAddress()));
    }

    /**
     * <p>Looks up the region record for an IPv4 address.
     *
     * @param ipnum the address in long format, most significant byte first
     * @return the region, blank if the database is not a region edition
     */
    public synchronized Region getRegion(long ipnum) {
        Region record = new Region();
        int seek_region;
        if (databaseType == DatabaseInfo.REGION_EDITION_REV0) {
            seek_region = seekCountry(ipnum) - STATE_BEGIN_REV0;
            char[] ch = new char[2];
            if (seek_region >= 1000) {
                record.countryCode = "US";
                record.countryName = "United States";
                ch[0] = (char) (((seek_region - 1000) / 26) + 65);
                ch[1] = (char) (((seek_region - 1000) % 26) + 65);
                record.region = new String(ch);
            } else {
                record.countryCode = countryCode[seek_region];
                record.countryName = countryName[seek_region];
                record.region = "";
            }
        } else if (databaseType == DatabaseInfo.REGION_EDITION_REV1) {
            seek_region = seekCountry(ipnum) - STATE_BEGIN_REV1;
            char[] ch = new char[2];
            if (seek_region < US_OFFSET) {
                record.countryCode = "";
                record.countryName = "";
                record.region = "";
            } else if (seek_region < CANADA_OFFSET) {
                record.countryCode = "US";
                record.countryName = "United States";
                ch[0] = (char) (((seek_region - US_OFFSET) / 26) + 65);
                ch[1] = (char) (((seek_region - US_OFFSET) % 26) + 65);
                record.region = new String(ch);
            } else if (seek_region < WORLD_OFFSET) {
                record.countryCode = "CA";
                record.countryName = "Canada";
                ch[0] = (char) (((seek_region - CANADA_OFFSET) / 26) + 65);
                ch[1] = (char) (((seek_region - CANADA_OFFSET) % 26) + 65);
                record.region = new String(ch);
            } else {
                record.countryCode = countryCode[(seek_region - WORLD_OFFSET)
                        / FIPS_RANGE];
                record.countryName = countryName[(seek_region - WORLD_OFFSET)
                        / FIPS_RANGE];
                record.region = "";
            }
        }
        return record;
    }

    /**
     * <p>Looks up the city record for an IPv6 address.
     *
     * @param addr the address to look up
     * @return the location, or null if the database holds no city record for it
     */
    public synchronized Location getLocationV6(InetAddress addr) {
        int seek_country;

        try {
            seek_country = seekCountryV6(addr);
            return readCityRecord(seek_country);
        } catch (IOException e) {
            throw new InvalidDatabaseException("Error while seting up segments", e);
        }
    }

    /**
     * <p>Looks up the city record for an IPv4 address.
     *
     * @param ipnum the address in long format, most significant byte first
     * @return the location, or null if the database holds no city record for it
     */
    public synchronized Location getLocation(long ipnum) {
        int seek_country;

        try {
            seek_country = seekCountry(ipnum);
            return readCityRecord(seek_country);
        } catch (IOException e) {
            throw new InvalidDatabaseException("Error while seting up segments", e);
        }
    }

    /**
     * <p>Reads the city record for a country seek position.
     *
     * @param seekCountry the country record offset
     * @return the location, or null if absent
     * @throws IOException if the database read fails
     */
    private Location readCityRecord(int seekCountry) throws IOException {
        if (seekCountry == databaseSegments[0]) {
            return null;
        }
        ByteBuffer buffer = readRecordBuf(seekCountry, FULL_RECORD_LENGTH);

        Location record = new Location();
        int country = unsignedByteToInt(buffer.get());

        // get country
        record.countryCode = countryCode[country];
        record.countryName = countryName[country];

        record.region = readString(buffer);
        record.city = readString(buffer);
        record.postalCode  = readString(buffer);
        record.latitude = readAngle(buffer);
        record.longitude = readAngle(buffer);

        if (databaseType == DatabaseInfo.CITY_EDITION_REV1) {
            // get DMA code
            if ("US".equals(record.countryCode)) {
                int metroarea_combo = readMetroAreaCombo(buffer);
                record.metro_code = record.dma_code = metroarea_combo / 1000;
                record.area_code = metroarea_combo % 1000;
            }
        }
        return record;
    }

    /**
     * <p>Reads a record's bytes into a buffer.
     *
     * @param seek the offset to read from
     * @param maxLength the most bytes to read
     * @return the record bytes
     * @throws IOException if the database read fails
     */
    private ByteBuffer readRecordBuf(int seek, int maxLength) throws IOException {

        int recordPointer = seek + (2 * recordLength - 1)
                * databaseSegments[0];

        ByteBuffer buffer;
        if ((dboptions & GEOIP_MEMORY_CACHE) == 1) {
            buffer = ByteBuffer.wrap(dbbuffer, recordPointer, Math
                    .min(dbbuffer.length - recordPointer, maxLength));
        } else {
            byte[] recordBuf = new byte[maxLength];
            // read from disk
            file.seek(recordPointer);
            file.read(recordBuf);
            buffer = ByteBuffer.wrap(recordBuf);
        }
        return buffer;
    }

    /**
     * <p>Reads a NUL-terminated string from the buffer.
     *
     * @param buffer the record buffer
     * @return the decoded text
     * @throws CharacterCodingException if the bytes are not decodable
     */
    private String readString(ByteBuffer buffer) throws CharacterCodingException {
        int start = buffer.position();
        int oldLimit = buffer.limit();

        while (buffer.hasRemaining() && buffer.get() != 0) { /* ignored */ }

        int end = buffer.position() - 1;
        String str = null;
        if (end > start) {
            buffer.position(start);
            buffer.limit(end);
            str = charsetDecoder.decode(buffer).toString();
            buffer.limit(oldLimit);
        }
        buffer.position(end + 1);
        return str;
    }

    /**
     * <p>Reads a latitude or longitude value from the buffer.
     *
     * @param buffer the record buffer
     * @return the angle in degrees
     */
    private static float readAngle(ByteBuffer buffer) {
        if (buffer.remaining() < 3) {
            throw new InvalidDatabaseException("Unexpected end of data record when reading angle");
        }
        double num = 0;
        for (int j = 0; j < 3; j++) {
            num += unsignedByteToInt(buffer.get()) << (j * 8);
        }
        return (float) num / 10000 - 180;
    }

    /**
     * <p>Reads the combined metro area code from the buffer.
     *
     * @param buffer the record buffer
     * @return the metro area code
     */
    private static int readMetroAreaCombo(ByteBuffer buffer) {
        if (buffer.remaining() < 3) {
            throw new InvalidDatabaseException("Unexpected end of data record when reading metro area");
        }
        int metroareaCombo = 0;
        for (int j = 0; j < 3; j++) {
            metroareaCombo += unsignedByteToInt(buffer.get()) << (j * 8);
        }
        return metroareaCombo;
    }

    /**
     * <p>Looks up the owning organisation for an IPv4 address.
     *
     * @param addr the address to look up
     * @return the organisation name, or null if the database holds no record for it
     */
    public String getOrg(InetAddress addr) {
        return getOrg(bytesToLong(addr.getAddress()));
    }

    /**
     * <p>Looks up the owning organisation for an IPv4 address.
     *
     * @param str the address to look up, as a name or a numeric literal
     * @return the organisation name, or null if str names no address
     */
    public String getOrg(String str) {
        InetAddress addr;
        try {
            addr = InetAddress.getByName(str);
        } catch (UnknownHostException e) {
            return null;
        }
        return getOrg(addr);
    }

    /**
     * <p>Looks up the owning organisation for an IPv4 address.
     *
     * @param ipnum the address in long format, most significant byte first
     * @return the organisation name, or null if the database holds no record for it
     */
    public synchronized String getOrg(long ipnum) {
        try {
            int seekOrg = seekCountry(ipnum);
            return readOrgRecord(seekOrg);

        } catch (IOException e) {
            throw new InvalidDatabaseException("Error while reading org", e);
        }
    }

    /**
     * <p>Looks up the owning organisation for an IPv6 address.
     *
     * @param str the address to look up, as a name or a numeric literal
     * @return the organisation name, or null if str names no address
     */
    public String getOrgV6(String str) {
        InetAddress addr;
        try {
            addr = InetAddress.getByName(str);
        } catch (UnknownHostException e) {
            return null;
        }
        return getOrgV6(addr);
    }

    /**
     * <p>Looks up the owning organisation for an IPv6 address.
     *
     * @param addr the address to look up
     * @return the organisation name, or null if the database holds no record for it
     */
    public synchronized String getOrgV6(InetAddress addr) {
          try {
            int seekOrg = seekCountryV6(addr);
             return readOrgRecord(seekOrg);
        } catch (IOException e) {
            throw new InvalidDatabaseException("Error while reading org", e);
        }
    }

    /**
     * <p>Reads the organization name for a seek position.
     *
     * @param seekOrg the record offset
     * @return the organization name
     * @throws IOException if the database read fails
     */
    private String readOrgRecord(int seekOrg) throws IOException {
        if (seekOrg == databaseSegments[0]) {
            return null;
        }
        ByteBuffer buf = readRecordBuf(seekOrg, MAX_ORG_RECORD_LENGTH);
        return readString(buf);
    }

    /**
     * <p>Finds the country index value given an IPv6 address.
     *
     * @param addr
     *              the ip address to find in long format.
     * @return the country index.
     */
    private synchronized int seekCountryV6(InetAddress addr) {
        byte[] v6vec = addr.getAddress();

        if (v6vec.length == 4) {
            // sometimes java returns an ipv4 address for IPv6 input
            // we have to work around that feature
            // It happens for ::ffff:24.24.24.24
            byte[] t = new byte[16];
            System.arraycopy(v6vec, 0, t, 12, 4);
            v6vec = t;
        }

        byte[] buf = new byte[2 * MAX_RECORD_LENGTH];
        int[] x = new int[2];
        int offset = 0;
        _check_mtime();
        for (int depth = 127; depth >= 0; depth--) {
            readNode(buf, x, offset);

            int bnum = 127 - depth;
            int idx = bnum >> 3;
            int b_mask = 1 << (bnum & 7 ^ 7);
            if ((v6vec[idx] & b_mask) > 0) {
                if (x[1] >= databaseSegments[0]) {
                    last_netmask = 128 - depth;
                    return x[1];
                }
                offset = x[1];
            } else {
                if (x[0] >= databaseSegments[0]) {
                    last_netmask = 128 - depth;
                    return x[0];
                }
                offset = x[0];
            }
        }

        throw new InvalidDatabaseException("Error seeking country while searching for "
                + addr.getHostAddress());
    }

    /**
     * <p>Finds the country index value given an IP address.
     *
     * @param ipAddress
     *                   the ip address to find in long format.
     * @return the country index.
     */
    private synchronized int seekCountry(long ipAddress) {
        byte[] buf = new byte[2 * MAX_RECORD_LENGTH];
        int[] x = new int[2];
        int offset = 0;
        _check_mtime();
        for (int depth = 31; depth >= 0; depth--) {
            readNode(buf, x, offset);

            if ((ipAddress & (1 << depth)) > 0) {
                if (x[1] >= databaseSegments[0]) {
                    last_netmask = 32 - depth;
                    return x[1];
                }
                offset = x[1];
            } else {
                if (x[0] >= databaseSegments[0]) {
                    last_netmask = 32 - depth;
                    return x[0];
                }
                offset = x[0];
            }
        }
        throw new InvalidDatabaseException("Error seeking country while searching for "
                + ipAddress);
    }

    /**
     * <p>Reads one node's two child offsets into x.
     *
     * @param buf the buffer holding the node
     * @param x where the child offsets are stored
     * @param offset the node offset in the database
     */
    private void readNode(byte[] buf, int[] x, int offset) {
        if ((dboptions & GEOIP_MEMORY_CACHE) == 1) {
            // read from memory
            System.arraycopy(dbbuffer, (2 * recordLength * offset), buf, 0, 2 * recordLength);
        } else if ((dboptions & GEOIP_INDEX_CACHE) != 0) {
            // read from index cache
            System.arraycopy(index_cache, (2 * recordLength * offset), buf, 0, 2 * recordLength);
        } else {
            // read from disk
            try {
                file.seek(2 * recordLength * offset);
                file.read(buf);
            }  catch (IOException e) {
                throw new InvalidDatabaseException("Error seeking in database", e);
            }
        }
        for (int i = 0; i < 2; i++) {
            x[i] = 0;
            for (int j = 0; j < recordLength; j++) {
                int y = buf[i * recordLength + j];
                if (y < 0) {
                    y += 256;
                }
                x[i] += (y << (j * 8));
            }
        }
    }

    /**
     * <p>Returns the long version of an IP address given an InetAddress object.
     *
     * @param address
     *                 the InetAddress.
     * @return the long form of the IP address.
     */
    private static long bytesToLong(byte[] address) {
        long ipnum = 0;
        for (int i = 0; i < 4; ++i) {
            long y = address[i];
            if (y < 0) {
                y += 256;
            }
            ipnum += y << ((3 - i) * 8);
        }
        return ipnum;
    }

    /**
     * <p>Converts a byte to its unsigned value.
     *
     * @param b the byte
     * @return the value from 0 to 255
     */
    private static int unsignedByteToInt(byte b) {
        return (int) b & 0xFF;
    }
}
