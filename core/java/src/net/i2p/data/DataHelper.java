package net.i2p.data;

/*
 * free (adj.): unencumbered; not under the control of others
 * Written by jrandom in 2003 and released into the public domain
 * with no warranty of any kind, either expressed or implied.
 * It probably won't make your computer catch on fire, or eat
 * your children, but it might.  Use at your own risk.
 */

import net.i2p.I2PAppContext;
import net.i2p.util.ByteArrayStream;
import net.i2p.util.ByteCache;
import net.i2p.util.FileUtil;
import net.i2p.util.OrderedProperties;
import net.i2p.util.ReusableGZIPInputStream;
import net.i2p.util.ReusableGZIPOutputStream;
import net.i2p.util.SecureFileOutputStream;
import net.i2p.util.SystemVersion;
import net.i2p.util.Translate;

import java.io.BufferedReader;
import java.io.BufferedWriter;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.EOFException;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.io.OutputStream;
import java.io.OutputStreamWriter;
import java.io.PrintWriter;
import java.math.BigInteger;
import java.security.MessageDigest;
import java.text.DateFormat;
import java.text.DecimalFormat;
import java.time.Instant;
import java.util.Arrays;
import java.util.Collection;
import java.util.Collections;
import java.util.Comparator;
import java.util.Date;
import java.util.HashMap;
import java.util.Iterator;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Properties;
import java.util.TimeZone;
import java.util.concurrent.ConcurrentHashMap;
import java.util.regex.Pattern;
import java.util.zip.CRC32;
import java.util.zip.Deflater;

import java.nio.charset.StandardCharsets;

import net.i2p.util.Escapes;

/**
 * <p>Comprehensive utility class for I2P data structure serialization, encoding, and manipulation.
 * <p>DataHelper provides essential utilities for working with I2P data structures:</p>
 * <ul>
 * <li><strong>Serialization:</strong> Read/write primitive types to/from streams</li>
 * <li><strong>Encoding:</strong> Hex encoding/decoding (Base64 and Base32 live in their own classes)</li>
 * <li><strong>Validation:</strong> Data format verification and bounds checking</li>
 * <li><strong>Conversion:</strong> Between different data representations</li>
 * <li><strong>Utilities:</strong> Common operations on collections and arrays</li>
 * </ul>
 * <p><strong>Core Operations:</strong></p>
 * <ul>
 * <li><strong>Primitive I/O:</strong> {@link #readLong}, writeLong(), readString(), writeString()</li>
 * <li><strong>Hex:</strong> {@link #toHexString}, fromHexString() for display and debugging</li>
 * <li><strong>Properties:</strong> {@link #readProperties}, writeProperties() for metadata</li>
 * <li><strong>Collections:</strong> toMap(), {@link #toString()} for data structures</li>
 * </ul>
 * <p><strong>Encoding Support:</strong></p>
 * <ul>
 * <li><strong>Base64/Base32:</strong> provided by the {@link Base64} and {@link Base32} classes, not here</li>
 * <li><strong>Hex:</strong> Hexadecimal encoding for debugging and display</li>
 * <li><strong>UTF-8:</strong> String encoding with proper byte handling</li>
 * </ul>
 * <p><strong>Data Structure Support:</strong></p>
 * <ul>
 * <li><strong>Arrays:</strong> Efficient reading/writing of byte arrays</li>
 * <li><strong>Collections:</strong> Map, List, and Set serialization</li>
 * <li><strong>Dates:</strong> Timestamp handling with proper timezones</li>
 * <li><strong>Properties:</strong> Key-value pair serialization</li>
 * </ul>
 * <p><strong>Validation and Safety:</strong></p>
 * <ul>
 * <li><strong>Bounds Checking:</strong> Prevent buffer overflows and underflows</li>
 * <li><strong>Null Handling:</strong> Safe null value processing</li>
 * <li><strong>Size Limits:</strong> Protection against excessive memory allocation</li>
 * <li><strong>Format Validation:</strong> Data structure integrity checks</li>
 * </ul>
 * <p><strong>Performance Features:</strong></p>
 * <ul>
 * <li><strong>Buffer Reuse:</strong> ByteArrayStream for efficient operations</li>
 * <li><strong>Caching:</strong> Frequently used constants and computations</li>
 * <li><strong>Bulk Operations:</strong> Optimized for large data sets</li>
 * <li><strong>Memory Management:</strong> Careful allocation and cleanup</li>
 * </ul>
 * <p><strong>Common Use Cases:</strong></p>
 * <ul>
 * <li><strong>Network Protocol:</strong> I2NP message serialization</li>
 * <li><strong>Configuration:</strong> Properties file handling</li>
 * <li><strong>Address Display:</strong> via the Base32 class for .b32.i2p</li>
 * <li><strong>Data Storage:</strong> File format serialization</li>
 * <li><strong>Debugging:</strong> Hex dumps and data inspection</li>
 * </ul>
 * <p><strong>Thread Safety:</strong></p>
 * <ul>
 * <li><strong>Static Methods:</strong> All operations are thread-safe</li>
 * <li><strong>No State:</strong> Class maintains no mutable instance state</li>
 * <li><strong>Immutable Data:</strong> Input data is not modified</li>
 * </ul>
 *
 */
@SuppressWarnings("PMD.CloseResource")
public class DataHelper {

    /** <p>Utility class. */
    private DataHelper() {}

    /** <p>See {@link #storeProps(Properties, File)}. 600-750 ms on RPi. */
    private static final boolean SHOULD_SYNC = !(SystemVersion.isAndroid() || SystemVersion.isARM());

    /**
     * <p>Map of String to itself to cache common
     * keys in RouterInfo, RouterAddress, and BlockfileNamingService properties.
     * Reduces Object proliferation caused by frequent deserialization.
     *
     * @since 0.8.12
     */
    private static final Map<String, String> _propertiesKeyCache;

    static {
        String[] keys = {
            // NTCP/SSU RouterAddress options
            "cost",
            "host",
            "port",
            // SSU RouterAddress options
            "key",
            "mtu",
            "ihost0",
            "iport0",
            "ikey0",
            "itag0",
            "iexp0",
            "ihost1",
            "iport1",
            "ikey1",
            "itag1",
            "iexp1",
            "ihost2",
            "iport2",
            "ikey2",
            "itag2",
            "iexp2",
            "ihost3",
            "iport3",
            "ikey3",
            "itag3",
            "iexp3",
            "ih0",
            "ih1",
            "ih2",
            "ih3",
            // RouterInfo options
            "caps",
            "coreVersion",
            "netId",
            "router.version",
            "netdb.knownLeaseSets",
            "netdb.knownRouters",
            "stat_bandwidthReceiveBps.60m",
            "stat_bandwidthSendBps.60m",
            "stat_tunnel.buildClientExpire.60m",
            "stat_tunnel.buildClientReject.60m",
            "stat_tunnel.buildClientSuccess.60m",
            "stat_tunnel.buildExploratoryExpire.60m",
            "stat_tunnel.buildExploratoryReject.60m",
            "stat_tunnel.buildExploratorySuccess.60m",
            "stat_tunnel.participatingTunnels.60m",
            "stat_uptime",
            "family",
            "family.key",
            "family.sig",
            // BlockfileNamingService
            "version",
            "created",
            "upgraded",
            "lists",
            "a",
            "m",
            "s",
            "v",
            "notes",
            // NTCP2 RouterAddress options
            "i", "pq",
            // Tunnel BW params prop. 168
            "l", "r", "b"
        };
        _propertiesKeyCache = new HashMap<>(keys.length);
        for (int i = 0; i < keys.length; i++) {
            _propertiesKeyCache.put(keys[i], keys[i]);
        }
    }

    /** <p>Characters not allowed in a property key. */
    private static final Pattern ILLEGAL_KEY = Pattern.compile("[#=\\r\\n; ]");
    /** <p>Characters not allowed in a property value. */
    private static final Pattern ILLEGAL_VALUE = Pattern.compile("[#\\r\\n]");

    /**
     * <p>The default formatting for date/time, current locale, local time zone.
     *
     * @since 0.9.43
     */
    private static final DateFormat DATE_FORMAT = DateFormat.getDateInstance(DateFormat.MEDIUM);

    /** <p>Formatter for the date and time strings. */
    private static final DateFormat TIME_FORMAT = DateFormat.getDateTimeInstance(DateFormat.MEDIUM, DateFormat.SHORT);
    /** <p>True once the date formatter's time zone is set. */
    private static boolean dateTzSet;
    /** <p>True once the time formatter's time zone is set. */
    private static boolean timeTzSet;

    /**
     * <p>Read a mapping from the stream, as defined by the I2P data structure spec,
     * and store it into a Properties object.
     * <p>
     * A mapping is a set of key / value pairs. It starts with a 2 byte Integer (ala readLong(rawStream, 2))
     * defining how many bytes make up the mapping.  After that comes that many bytes making
     * up a set of UTF-8 encoded characters. The characters are organized as key=value;.
     * The key is a String (ala readString(rawStream)) unique as a key within the current
     * mapping that does not include the UTF-8 characters '=' or ';'.  After the key
     * comes the literal UTF-8 character '='.  After that comes a String (ala readString(rawStream))
     * for the value. Finally after that comes the literal UTF-8 character ';'. This key=value;
     * is repeated until there are no more bytes (not characters!) left as defined by the
     * first two byte integer.
     * <p>
     * As of 0.9.18, throws DataFormatException on duplicate key.
     *
     * @param rawStream stream to read the mapping from
     * @return an {@link net.i2p.util.OrderedProperties} holding the pairs read
     * from the stream, whose key set and entry set iterate in
     * lexicographical key order rather than stream order
     * @throws DataFormatException if the format is invalid
     * @throws IOException if there is a problem reading the data
     */
    public static Properties readProperties(InputStream rawStream) throws DataFormatException, IOException {
        Properties props = new OrderedProperties();
        readProperties(rawStream, props);
        return props;
    }

    /**
     * <p>Ditto, load into an existing properties
     * <p>
     * As of 0.9.18, throws DataFormatException on duplicate key
     * Does NOT enforce key ordering.
     *
     * @param rawStream stream to read the mapping from
     * @param props The Properties to load into.
     *              As of 0.9.38, if null, a new OrderedProperties will be created.
     *
     * @return the parameter props, or (as of 0.9.38) a new OrderedProperties if props is null,
     *         and an immutable EmptyProperties if empty.
     *
     * @throws DataFormatException if the format is invalid
     * @throws IOException if there is a problem reading the data
     * @since 0.8.13
     */
    public static Properties readProperties(InputStream rawStream, Properties props) throws DataFormatException, IOException {
        return readProperties(rawStream, props, false);
    }

    /**
     * <p>Ditto, load into an existing properties
     * <p>
     * As of 0.9.18, throws DataFormatException on duplicate key.
     *
     * @param rawStream stream to read the mapping from
     * @param props The Properties to load into.
     * As of 0.9.38, if null, a new OrderedProperties will be created.
     *
     * @param enforceOrder if true, throw DataFormatException if keys are not ordered
     * @return the parameter props, or (as of 0.9.38) a new OrderedProperties if props is null,
     * and an immutable EmptyProperties if empty.
     *
     * @throws DataFormatException if the format is invalid
     * @throws IOException if there is a problem reading the data
     * @since 0.9.66
     */
    public static Properties readProperties(InputStream rawStream, Properties props, boolean enforceOrder) throws DataFormatException, IOException {
        int size = (int) readLong(rawStream, 2);
        if (size == 0) {
            return (props != null) ? props : EmptyProperties.INSTANCE;
        }
        if (props == null) {
            props = new OrderedProperties();
        }
        byte[] data = new byte[size];
        // full read guaranteed
        read(rawStream, data);
        ByteArrayInputStream in = new ByteArrayInputStream(data);
        String prev = "";
        while (in.available() > 0) {
            String key = readString(in);
            String cached = _propertiesKeyCache.get(key);
            if (cached != null) {
                key = cached;
            }
            if (enforceOrder && key.compareTo(prev) <= 0) {
                throw new DataFormatException("Option key " + key + " out of order (prev: " + prev + ")");
            }
            prev = key;
            int b = in.read();
            if (b != '=') {
                throw new DataFormatException("Bad key");
            }
            String val = readString(in);
            b = in.read();
            if (b != ';') {
                throw new DataFormatException("Bad value");
            }
            Object old = props.put(key, val);
            if (old != null) {
                throw new DataFormatException("Duplicate key " + key);
            }
        }
        return props;
    }

    /**
     * <p>Write a mapping to the stream, as defined by the I2P data structure spec,
     * and store it into a Properties object.  See readProperties for the format.
     * Output is sorted by property name.
     * Property keys and values must not contain '=' or ';', this is not checked and they are not escaped
     * Keys and values must be 255 bytes or less,
     * Formatted length must not exceed 65535 bytes
     * <p>
     * Properties from the defaults table of props (if any) are not written out by this method.
     *
     * @param rawStream stream to write to
     * @param props properties to write out, may be null
     * @throws DataFormatException if there is not enough valid data to write out,
     *                             or a length limit is exceeded
     *
     * @throws IOException if there is an IO error writing out the data
     */
    public static void writeProperties(OutputStream rawStream, Properties props) throws DataFormatException, IOException {
        writeProperties(rawStream, props, false);
    }

    /**
     * <p>Writes the props to the stream, sorted by property name.
     * See readProperties() for the format.
     * Property keys and values must not contain '=' or ';', this is not checked and they are not escaped
     * Keys and values must be 255 bytes or less,
     * Formatted length must not exceed 65535 bytes
     * <p>
     * Properties from the defaults table of props (if any) are not written out by this method.
     * <p>
     * jrandom disabled UTF-8 in mid-2004, for performance reasons,
     * i.e. slow foo.getBytes("UTF-8")
     * Re-enable it so we can pass UTF-8 tunnel names through the I2CP SessionConfig.
     * <p>
     * Use utf8 = false for RouterAddress (fast, non UTF-8)
     * Use utf8 = true for SessionConfig (slow, UTF-8).
     *
     * @param rawStream stream to write to
     * @param props source may be null
     * @param utf8 if true, encode strings as UTF-8
     * @throws DataFormatException if a length limit is exceeded
     * @throws IOException if there is an IO error
     */
    public static void writeProperties(OutputStream rawStream, Properties props, boolean utf8) throws DataFormatException, IOException {
        writeProperties(rawStream, props, utf8, props != null && props.size() > 1 && !(props instanceof OrderedProperties));
    }

    /**
     * <p>Writes the props to the stream, sorted by property name if sort == true or
     * if props is an OrderedProperties.
     * See readProperties() for the format.
     * Property keys and values must not contain '=' or ';', this is not checked and they are not escaped
     * Keys and values must be 255 bytes or less,
     * Formatted length must not exceed 65535 bytes
     * <p>
     * Properties from the defaults table of props (if any) are not written out by this method.
     * <p>
     * jrandom disabled UTF-8 in mid-2004, for performance reasons,
     * i.e. slow foo.getBytes("UTF-8")
     * Re-enable it so we can pass UTF-8 tunnel names through the I2CP SessionConfig.
     * <p>
     * Use utf8 = false for RouterAddress (fast, non UTF-8)
     * Use utf8 = true for SessionConfig (slow, UTF-8).
     *
     * @param rawStream stream to write to
     * @param props source may be null
     * @param utf8 if true, encode strings as UTF-8
     * @param sort should we sort the properties? (set to false if already sorted, e.g. OrderedProperties)
     * @throws DataFormatException if any string is over 255 bytes long, or if the total length
     * (not including the two length bytes) is greater than 65535 bytes.
     * @throws IOException if there is an IO error
     *
     * @since 0.8.7
     */
    public static void writeProperties(OutputStream rawStream, Properties props, boolean utf8, boolean sort) throws DataFormatException, IOException {
        if (props != null && !props.isEmpty()) {
            Properties p;
            if (sort && props.size() > 1) {
                p = new OrderedProperties();
                p.putAll(props);
            } else {
                p = props;
            }
            ByteArrayOutputStream baos = new ByteArrayOutputStream(p.size() * 64);
            for (Map.Entry<Object, Object> entry : p.entrySet()) {
                String key = (String) entry.getKey();
                String val = (String) entry.getValue();
                if (utf8) {
                    writeStringUTF8(baos, key);
                } else {
                    writeString(baos, key);
                }
                baos.write('=');
                if (utf8) {
                    writeStringUTF8(baos, val);
                } else {
                    writeString(baos, val);
                }
                baos.write(';');
            }
            if (baos.size() > 65535) {
                throw new DataFormatException("Properties too big (65535 max): " + baos.size());
            }
            writeLong(rawStream, 2, baos.size());
            baos.writeTo(rawStream);
        } else {
            writeLong(rawStream, 2, 0);
        }
    }

    /**
     * <p>Writes the props to the byte array, sorted
     * See readProperties() for the format.
     * Property keys and values must not contain '=' or ';', this is not checked and they are not escaped
     * Keys and values must be 255 bytes or less,
     * Formatted length must not exceed 65535 bytes
     * Strings will be UTF-8 encoded in the byte array.
     * Warning - confusing method name, Properties is the source.
     * <p>
     * Properties from the defaults table of props (if any) are not written out by this method.
     *
     * @param target returned array as specified in data structure spec
     * @param offset starting offset in target
     * @param props source may be null
     * @return the offset just past the last byte written, ready for the next field
     * @throws DataFormatException if any string is over 255 bytes long, or if the total length
     * (not including the two length bytes) is greater than 65535 bytes.
     * @throws IOException never thrown here; declared because the ByteArrayStream
     * used to assemble the properties inherits {@link java.io.OutputStream#write(int)}
     */
    public static int toProperties(byte[] target, int offset, Properties props) throws DataFormatException, IOException {
        if (props != null && !props.isEmpty()) {
            Properties p;
            if (props instanceof OrderedProperties) {
                p = props;
            } else {
                p = new OrderedProperties();
                p.putAll(props);
            }
            ByteArrayStream baos = new ByteArrayStream(p.size() * 64);
            for (Map.Entry<Object, Object> entry : p.entrySet()) {
                String key = (String) entry.getKey();
                String val = (String) entry.getValue();
                writeStringUTF8(baos, key);
                baos.write('=');
                writeStringUTF8(baos, val);
                baos.write(';');
            }
            if (baos.size() > 65535) {
                throw new DataFormatException("Properties too big (65535 max): " + baos.size());
            }
            toLong(target, offset, 2, baos.size());
            offset += 2;
            baos.copyTo(target, offset);
            offset += baos.size();
            return offset;
        } else {
            toLong(target, offset, 2, 0);
            return offset + 2;
        }
    }

    /**
     * <p>Reads the props from the byte array and puts them in the Properties target
     * See readProperties() for the format.
     * Warning - confusing method name, Properties is the target.
     * Strings must be UTF-8 encoded in the byte array.
     * <p>
     * As of 0.9.18, throws DataFormatException on duplicate key.
     *
     * @param source byte array holding the UTF-8 encoded props, in readProperties() format
     * @param offset starting offset in source
     * @param target the {@link Properties} to fill in; existing keys are read
     * to detect duplicates
     * @return the offset just past the last byte consumed, ready for the next field
     * @throws DataFormatException if the data is malformed
     */
    public static int fromProperties(byte[] source, int offset, Properties target) throws DataFormatException {
        int size = (int) fromLong(source, offset, 2);
        offset += 2;
        ByteArrayInputStream in = new ByteArrayInputStream(source, offset, size);
        while (in.available() > 0) {
            String key;
            try {
                key = readString(in);
                String cached = _propertiesKeyCache.get(key);
                if (cached != null) {
                    key = cached;
                }
                int b = in.read();
                if (b != '=') {
                    throw new DataFormatException("Bad key");
                }
            } catch (IOException ioe) {
                throw new DataFormatException("Bad key", ioe);
            }
            String val;
            try {
                val = readString(in);
                int b = in.read();
                if (b != ';') {
                    throw new DataFormatException("Bad value");
                }
            } catch (IOException ioe) {
                throw new DataFormatException("Bad value", ioe);
            }
            Object old = target.put(key, val);
            if (old != null) {
                throw new DataFormatException("Duplicate key " + key);
            }
        }
        return offset + size;
    }

    /**
     * <p>Writes the props to returned byte array, not sorted
     * (unless the opts param is an OrderedProperties)
     * Strings will be UTF-8 encoded in the byte array.
     * See readProperties() for the format.
     * Property keys and values must not contain '=' or ';', this is not checked and they are not escaped
     * Keys and values must be 255 bytes or less,
     * Formatted length must not exceed 65535 bytes
     * Warning - confusing method name, Properties is the source.
     * <p>
     * Properties from the defaults table of props (if any) are not written out by this method.
     *
     * @param opts properties to serialize
     * @return byte array containing the serialized properties
     * @throws DataFormatException if key, value, or total is too long
     */
    public static byte[] toProperties(Properties opts) throws DataFormatException {
        try {
            ByteArrayOutputStream baos = new ByteArrayOutputStream(2 + (32 * opts.size()));
            writeProperties(baos, opts, true, false);
            return baos.toByteArray();
        } catch (IOException ioe) {
            throw new RuntimeException("IO error writing to memory?! " + ioe.getMessage());
        }
    }

    /**
     * <p>Pretty print the mapping, unsorted
     * (unless the options param is an OrderedProperties).
     *
     * @param options properties to print, may be null
     * @return string representation
     */
    public static String toString(Properties options) {
        return toString((Map<?, ?>) options);
    }

    /**
     * <p>Pretty print the mapping, unsorted
     * (unless the options param is an OrderedProperties).
     *
     * @param options map to print, may be null
     * @return string representation
     * @since 0.9.4, as of 0.9.38 supports non-String values
     */
    public static String toString(Map<?, ?> options) {
        StringBuilder buf = new StringBuilder();
        if (options != null) {
            for (Map.Entry<?, ?> entry : options.entrySet()) {
                String key = (String) entry.getKey();
                String val = entry.getValue().toString();
                buf.append("[").append(key).append("] = [").append(val).append("]");
            }
        } else {
            buf.append("(null properties map)");
        }
        return buf.toString();
    }

    /**
     * <p>A more efficient Properties.load
     * <p>
     * Some of the other differences:
     * - UTF-8 encoding, not ISO-8859-1
     * - No escaping! This does not process or drop backslashes
     * - '#' or ';' starts a comment line, but '!' does not
     * - Leading whitespace is not trimmed
     * - '=' is the only key-termination character (not ':' or whitespace)
     * <p>
     * As of 0.9.10, an empty value is allowed.
     * <p>
     * As in Java Properties, duplicate keys are allowed, last one wins.
     *
     * @param props the properties object to load into
     * @param file the file to read from
     * @throws IOException if there is an error reading
     */
    public static void loadProps(Properties props, File file) throws IOException {
        loadProps(props, file, false);
    }

    /**
     * <p>Load properties from a file, optionally forcing keys to lower case.
     *
     * @param props the properties object to load into
     * @param file the file to read from
     * @param forceLowerCase if true forces the keys to lower case (not the values)
     * @throws IOException if there is an error reading
     */
    public static void loadProps(Properties props, File file, boolean forceLowerCase) throws IOException {
        loadProps(props, new FileInputStream(file), forceLowerCase);
    }

    /**
     * <p>Load properties from a stream.
     *
     * @param props the properties object to load into
     * @param inStr the input stream to read from
     * @throws IOException if there is an error reading
     */
    public static void loadProps(Properties props, InputStream inStr) throws IOException {
        loadProps(props, inStr, false);
    }

    /**
     * <p>Load properties from a stream, optionally forcing keys to lower case.
     *
     * @param props the properties object to load into
     * @param inStr the input stream to read from
     * @param forceLowerCase if true forces the keys to lower case (not the values)
     * @throws IOException if there is an error reading
     */
    public static void loadProps(Properties props, InputStream inStr, boolean forceLowerCase) throws IOException {
        try (BufferedReader in = new BufferedReader(new InputStreamReader(inStr, StandardCharsets.UTF_8), 4 * 1024)) {
            String line = null;
            while ((line = in.readLine()) != null) {
                if (line.trim().isEmpty()) {
                    continue;
                }
                if (line.charAt(0) == '#') {
                    continue;
                }
                if (line.charAt(0) == ';') continue;
                int comment = line.indexOf('#'); // trim off any end of line comment
                if (comment > -1)
                    line = line.substring(0, comment).trim();
                int split = line.indexOf('=');
                if (split <= 0) {
                    continue;
                }
                String key = line.substring(0, split);
                String val = line.substring(split + 1).trim();
                // as of 0.9.10, an empty value is allowed
                if (forceLowerCase) {
                    props.setProperty(key.toLowerCase(Locale.US), val);
                } else {
                    props.setProperty(key, val);
                }
            }
        }
    }

    /**
     * <p>Writes the props to the file, unsorted (unless props is an OrderedProperties)
     * Note that this does not escape the \r or \n in values.
     * As of 0.8.1, file will be mode 600 (best effort; group read/write is
     * also granted where POSIX permissions are supported, e.g. 660 on Linux).
     * <p>
     * Properties from the defaults table of props (if any) are not written out by this method.
     * <p>
     * Leading or trailing whitespace in values is not checked but
     * will be trimmed by {@link #loadProps}.
     *
     * @param props properties to store
     * @param file the file to write to
     * @throws IllegalArgumentException if a key contains any of "#=; " or a CR or LF,
     * or a value contains '#' or a CR or LF
     * @throws IOException if there is an IO error
     */
    public static void storeProps(Properties props, File file) throws IOException {
        IllegalArgumentException iae = null;
        File tmpFile = new File(file.getPath() + ".tmp");
        try (FileOutputStream fos = new SecureFileOutputStream(tmpFile);
             PrintWriter out = new PrintWriter(new BufferedWriter(new OutputStreamWriter(fos, StandardCharsets.UTF_8)))) {
            out.println("# NOTE: This I2P config file must use UTF-8 encoding");
            out.println("# Last saved: " + formatTime(System.currentTimeMillis()));
            for (Map.Entry<Object, Object> entry : props.entrySet()) {
                String name = (String) entry.getKey();
                String val = (String) entry.getValue();
                if (ILLEGAL_KEY.matcher(name).find()) {
                    if (iae == null) {
                        iae = new IllegalArgumentException("Invalid character (one of \"#; =\\r\\n\") in key: \"" + name + "\" = \"" + val + '\"');
                    }
                    continue;
                }
                if (ILLEGAL_VALUE.matcher(val).find()) {
                    if (iae == null) {
                        iae = new IllegalArgumentException("Invalid character (one of \"#\\r\\n\") in value: \"" + name + "\" = \"" + val + '\"');
                    }
                    continue;
                }
                out.println(name + "=" + val);
            }
            if (SHOULD_SYNC) {
                out.flush();
                fos.getFD().sync();
            }
            out.close();
            if (out.checkError()) {
                tmpFile.delete();
                throw new IOException("Failed to write properties to " + tmpFile);
            }
            if (!FileUtil.rename(tmpFile, file)) {
                throw new IOException("Failed rename from " + tmpFile + " to " + file);
            }
            SecureFileOutputStream.setGroupPerms(file);
        }
        if (iae != null) {
            throw iae;
        }
    }

    /**
     * <p>Pretty print the collection.
     *
     * @param col the collection to print, may be null
     * @return string representation
     */
    public static String toString(Collection<?> col) {
        StringBuilder buf = new StringBuilder();
        if (col != null) {
            for (Iterator<?> iter = col.iterator(); iter.hasNext(); ) {
                Object o = iter.next();
                buf.append("[").append(o).append("]");
                if (iter.hasNext()) buf.append(", ");
            }
        } else {
            buf.append("null");
        }
        return buf.toString();
    }

    /**
     * <p>Lower-case hex with leading zeros.
     * Use toHexString(byte[]) to not get leading zeros.
     *
     * @param buf may be null (returns "")
     * @return String of length 2*buf.length
     */
    public static String toString(byte[] buf) {
        if (buf == null) {
            return "";
        }
        return toString(buf, buf.length);
    }

    /** <p>Shared empty byte array, to avoid allocating one. */
    private static final byte[] EMPTY_BUFFER = new byte[0];

    /** <p>Lower-case hex digits, so toString(byte[], int) never calls {@link java.lang.Integer#toHexString}. */
    private static final char[] HEX_CHARS = "0123456789abcdef".toCharArray();

    /**
     * <p>Lower-case hex with leading zeros.
     * Use toHexString(byte[]) to not get leading zeros.
     *
     * @param buf may be null
     * @param len number of bytes. If greater than buf.length, additional zeros will be prepended
     * @return String of length 2*len
     */
    public static String toString(byte[] buf, int len) {
        if (buf == null) {
            buf = EMPTY_BUFFER;
        }
        StringBuilder out = new StringBuilder(len > 0 ? len * 2 : 0);
        if (len > buf.length) {
            for (int i = 0; i < len - buf.length; i++) {
                out.append('0');
                out.append('0');
            }
        }
        int min = Math.min(buf.length, len);
        for (int i = 0; i < min; i++) {
            int bi = buf[i] & 0xff;
            out.append(HEX_CHARS[bi >>> 4]);
            out.append(HEX_CHARS[bi & 0x0f]);
        }
        return out.toString();
    }

    /**
     * <p>Lower-case hex without leading zeros.
     * Use toString(byte[]) to get leading zeros.
     *
     * @param data may be null (returns "00")
     * @return hex string representation
     */
    public static final String toHexString(byte[] data) {
        if ((data == null) || (data.length <= 0)) {
            return "00";
        }
        BigInteger bi = new BigInteger(1, data);
        return bi.toString(16);
    }

    /**
     * <p>Decode a hex string to a byte array.
     * Use {@link net.i2p.data.DataHelper#toString(byte[])} for the reverse operation.
     *
     * @param val non-null, may have leading minus sign
     * @return minimum-length representation (with possible leading 0 byte)
     */
    public static final byte[] fromHexString(String val) {
        BigInteger bv = new BigInteger(val, 16);
        return bv.toByteArray();
    }

    /**
     * <p>Read the stream for an integer as defined by the I2P data structure specification.
     * Integers are a fixed number of bytes (numBytes), stored as unsigned integers in network byte order.
     *
     * @param rawStream stream to read from
     * @param numBytes number of bytes to read and format into a number, 1 to 8
     * @return the value, interpreted as an unsigned big-endian integer
     * @throws DataFormatException if negative (only possible if numBytes = 8) (since 0.8.12)
     * @throws EOFException since 0.8.2, if there aren't enough bytes to read the number
     * @throws IOException if there is an IO error reading the number
     */
    public static long readLong(InputStream rawStream, int numBytes) throws DataFormatException, IOException {
        if (numBytes > 8) {
            throw new DataFormatException("readLong doesn't support reading numbers > 8 bytes");
        }

        long rv = 0;
        for (int i = 0; i < numBytes; i++) {
            int cur = rawStream.read();
            // was DataFormatException
            if (cur == -1) {
                throw new EOFException("EOF reading " + numBytes + " byte value");
            }
            // we loop until we find a nonzero byte (or we reach the end)
            if (cur != 0) {
                // ok, data found, now iterate through it to fill the rv
                rv = cur & 0xff;
                for (int j = i + 1; j < numBytes; j++) {
                    rv <<= 8;
                    cur = rawStream.read();
                    // was DataFormatException
                    if (cur == -1) {
                        throw new EOFException("EOF reading " + numBytes + " byte value");
                    }
                    rv |= cur & 0xff;
                }
                break;
            }
        }

        if (rv < 0) {
            throw new DataFormatException("readLong got a negative? " + rv + " numBytes=" + numBytes);
        }
        return rv;
    }

    /**
     * <p>Write an integer as defined by the I2P data structure specification to the stream.
     * Integers are a fixed number of bytes (numBytes), stored as unsigned integers in network byte order.
     *
     * @param rawStream stream to write to
     * @param numBytes number of bytes to write the number into, 1-8 (padding as necessary)
     * @param value value to write out, non-negative
     * @throws DataFormatException if value is negative or if numBytes not 1-8
     * @throws IOException if there is an IO error writing to the stream
     */
    public static void writeLong(OutputStream rawStream, int numBytes, long value) throws DataFormatException, IOException {
        if (numBytes <= 0 || numBytes > 8) {
            throw new DataFormatException("Bad byte count " + numBytes);
        } // probably got the args backwards
        if (value < 0) {
            throw new DataFormatException("Value is negative (" + value + ")");
        }
        for (int i = (numBytes - 1) * 8; i >= 0; i -= 8) {
            byte cur = (byte) (value >> i);
            rawStream.write(cur);
        }
    }

    /**
     * <p>Big endian.
     *
     * @param numBytes 1-8
     * @param value non-negative
     * @return an array of length numBytes
     * @throws IllegalArgumentException if numBytes is out of range or value is negative
     */
    public static byte[] toLong(int numBytes, long value) throws IllegalArgumentException {
        byte[] val = new byte[numBytes];
        toLong(val, 0, numBytes, value);
        return val;
    }

    /**
     * <p>Big endian.
     *
     * @param target byte array the numBytes long value is written into
     * @param offset starting offset in target
     * @param numBytes 1-8
     * @param value non-negative
     * @throws IllegalArgumentException if numBytes is out of range or value is negative
     */
    public static void toLong(byte[] target, int offset, int numBytes, long value) throws IllegalArgumentException {
        if (numBytes <= 0 || numBytes > 8) throw new IllegalArgumentException("Invalid number of bytes");
        if (value < 0) throw new IllegalArgumentException("Negative value not allowed");

        for (int i = offset + numBytes - 1; i >= offset; i--) {
            target[i] = (byte) value;
            value >>= 8;
        }
    }

    /**
     * <p>Little endian, i.e. backwards. Not for use in I2P protocols.
     *
     * @param target byte array the numBytes long value is written into, backwards
     * @param offset starting offset in target
     * @param numBytes 1-8
     * @param value non-negative
     * @since 0.8.12
     */
    public static void toLongLE(byte[] target, int offset, int numBytes, long value) {
        if (numBytes <= 0 || numBytes > 8) {
            throw new IllegalArgumentException("Invalid number of bytes");
        }
        if (value < 0) {
            throw new IllegalArgumentException("Negative value not allowed");
        }
        int limit = offset + numBytes;
        for (int i = offset; i < limit; i++) {
            target[i] = (byte) value;
            value >>= 8;
        }
    }

    /**
     * <p>Big endian.
     *
     * @param src source byte array, may be null (returns 0)
     * @param offset starting offset in src
     * @param numBytes 1-8
     * @return non-negative
     * @throws ArrayIndexOutOfBoundsException if the source array is too short
     * @throws IllegalArgumentException if negative (only possible if numBytes = 8)
     */
    public static long fromLong(byte[] src, int offset, int numBytes) {
        if (numBytes <= 0 || numBytes > 8) throw new IllegalArgumentException("Invalid number of bytes");
        if ((src == null) || (src.length == 0)) {
            return 0;
        }

        long rv = 0;
        int limit = offset + numBytes;
        for (int i = offset; i < limit; i++) {
            rv <<= 8;
            rv |= src[i] & 0xFF;
        }
        if (rv < 0) {
            throw new IllegalArgumentException("fromLong got a negative? " + rv + ": offset=" + offset + " numBytes=" + numBytes);
        }
        return rv;
    }

    /**
     * <p>Little endian, i.e. backwards. Not for use in I2P protocols.
     *
     * @param src source byte array, may be null (returns 0)
     * @param offset starting offset in src
     * @param numBytes 1-8
     * @return non-negative
     * @throws ArrayIndexOutOfBoundsException if the source array is too short
     * @throws IllegalArgumentException if negative (only possible if numBytes = 8)
     * @since 0.8.12
     */
    public static long fromLongLE(byte[] src, int offset, int numBytes) {
        if (numBytes <= 0 || numBytes > 8) {
            throw new IllegalArgumentException("Invalid number of bytes");
        }
        long rv = 0;
        for (int i = offset + numBytes - 1; i >= offset; i--) {
            rv <<= 8;
            rv |= src[i] & 0xFF;
        }
        if (rv < 0) {
            throw new IllegalArgumentException("fromLong got a negative? " + rv + ": offset=" + offset + " numBytes=" + numBytes);
        }
        return rv;
    }

    /**
     * <p>Big endian.
     * Same as fromLong(src, offset, 8) but allows negative result.
     *
     * @param src source byte array
     * @param offset starting offset in src
     * @return the long value, possibly negative
     * @throws ArrayIndexOutOfBoundsException if the source array is too short
     * @since 0.9.47 moved from NTCP2Payload
     */
    public static long fromLong8(byte[] src, int offset) {
        long rv = 0;
        int limit = offset + 8;
        for (int i = offset; i < limit; i++) {
            rv <<= 8;
            rv |= src[i] & 0xFF;
        }
        return rv;
    }

    /**
     * <p>Big endian.
     * Same as toLong(target, offset, 8, value) but allows negative value.
     *
     * @param target byte array the 8 byte long value is written into
     * @param offset starting offset in target
     * @param value may be negative, unlike the toLong variants
     * @throws ArrayIndexOutOfBoundsException if the target array is too short
     * @since 0.9.47 moved from NTCP2Payload
     */
    public static void toLong8(byte[] target, int offset, long value) {
        for (int i = offset + 7; i >= offset; i--) {
            target[i] = (byte) value;
            value >>= 8;
        }
    }

    /**
     * <p>Read in a date from the stream as specified by the I2P data structure spec.
     * A date is an 8 byte unsigned integer in network byte order specifying the number of
     * milliseconds since midnight on January 1, 1970 in the GMT timezone. If the number is
     * 0, the date is undefined or null. (yes, this means you can't represent midnight on 1/1/1970).
     *
     * @param in stream to read from
     * @return date read, or null
     * @throws DataFormatException if the stream doesn't contain a validly formatted date
     * @throws IOException if there is an IO error reading the date
     */
    public static Date readDate(InputStream in) throws DataFormatException, IOException {
        long date = readLong(in, DATE_LENGTH);
        if (date == 0L) {
            return null;
        }
        return Date.from(Instant.ofEpochMilli(date));
    }

    /**
     * <p>Write out a date to the stream as specified by the I2P data structure spec.
     *
     * @param out stream to write to
     * @param date date to write (can be null)
     * @throws DataFormatException if the date is not valid
     * @throws IOException if there is an IO error writing the date
     */
    public static void writeDate(OutputStream out, Date date) throws DataFormatException, IOException {
        if (date == null) {
            writeLong(out, DATE_LENGTH, 0L);
        } else {
            writeLong(out, DATE_LENGTH, date.getTime());
        }
    }

    /**
     * <p>Prefer toDate(byte[], int, long).
     *
     * @param date may be null (returns zero date)
     * @return a newly-allocated byte array of length DATE_LENGTH
     * @throws IllegalArgumentException if the time does not fit in DATE_LENGTH bytes
     */
    public static byte[] toDate(Date date) throws IllegalArgumentException {
        if (date == null) {
            return toLong(DATE_LENGTH, 0L);
        } else {
            return toLong(DATE_LENGTH, date.getTime());
        }
    }

    /**
     * <p>Write a date (8-byte timestamp) to a byte array.
     *
     * @param target byte array the 8 byte timestamp is written into
     * @param offset the starting offset
     * @param when the time in milliseconds since epoch
     * @throws IllegalArgumentException if the offset is invalid
     */
    public static void toDate(byte[] target, int offset, long when) throws IllegalArgumentException {
        toLong(target, offset, DATE_LENGTH, when);
    }

    /**
     * <p>Read a date (8-byte timestamp) from a byte array.
     *
     * @param src the source byte array
     * @param offset the starting offset
     * @return the date, or null if the time is zero or negative
     * @throws DataFormatException if there is not enough data
     */
    public static Date fromDate(byte[] src, int offset) throws DataFormatException {
        if ((src == null) || (offset + DATE_LENGTH > src.length)) {
            throw new DataFormatException("Not enough data to read a date");
        }
        try {
            long when = fromLong(src, offset, DATE_LENGTH);
            if (when <= 0) {
                return null;
            } else {
                return Date.from(Instant.ofEpochMilli(when));
            }
        } catch (IllegalArgumentException iae) {
            throw new DataFormatException(iae.getMessage());
        }
    }

    /** <p>Number of bytes in a date field (8). */
    public static final int DATE_LENGTH = 8;

    /**
     * <p>Read in a string from the stream as specified by the I2P data structure spec.
     * A string is 1 or more bytes where the first byte is the number of bytes (not characters!)
     * in the string and the remaining 0-255 bytes are the non-null terminated UTF-8 encoded character array.
     *
     * @param in stream to read from
     * @return UTF-8 string
     * @throws EOFException since 0.8.2, if there aren't enough bytes to read the string
     * @throws IOException if there is an IO error reading the string
     */
    public static String readString(InputStream in) throws IOException {
        int size = in.read();
        if (size == -1) {
            throw new EOFException("EOF reading string");
        }
        if (size == 0) {
            return "";
        } // reduce object proliferation
        size &= 0xff;
        byte[] raw = new byte[size];
        read(in, raw); // full read guaranteed
        // The following constructor throws an UnsupportedEncodingException which is an IOException,
        // but that's only if UTF-8 is not supported. Other encoding errors are not thrown.
        return new String(raw, StandardCharsets.UTF_8);
    }

    /**
     * <p>
     * Write out a string to the stream as specified by the I2P data structure spec.  Note that the max
     * size for a string allowed by the spec is 255 bytes.
     * <p>
     * WARNING - this method destroys the encoding, and therefore violates
     * the data structure spec.
     *
     * @param out stream to write string
     * @param string string to write out: null strings are perfectly valid, but strings of excess length will
     *               cause a DataFormatException to be thrown
     *
     * @throws DataFormatException if the string is not valid
     * @throws IOException if there is an IO error writing the string
     */
    public static void writeString(OutputStream out, String string) throws DataFormatException, IOException {
        if (string == null) {
            out.write((byte) 0);
        } else {
            int len = string.length();
            if (len > 255) {
                throw new DataFormatException("The I2P data spec limits strings to 255 bytes or less, but this is " + len + " bytes [" + string + "]");
            }
            out.write((byte) len);
            for (int i = 0; i < len; i++) {
                out.write((byte) (string.charAt(i) & 0xFF));
            }
        }
    }

    /**
     * <p>
     * Write out a string to the stream as specified by the I2P data structure spec.  Note that the max
     * size for a string allowed by the spec is 255 bytes.
     * <p>
     * This method correctly uses UTF-8.
     *
     * @param out stream to write string
     * @param string UTF-8 string to write out: null strings are perfectly valid, but strings of excess length will
     * cause a DataFormatException to be thrown
     *
     * @throws DataFormatException if the string is not valid
     * @throws IOException if there is an IO error writing the string
     */
    public static void writeStringUTF8(OutputStream out, String string) throws DataFormatException, IOException {
        if (string == null) {
            out.write((byte) 0);
        } else {
            // the following method throws an UnsupportedEncodingException which is an IOException,
            // but that's only if UTF-8 is not supported. Other encoding errors are not thrown.
            byte[] raw = string.getBytes(StandardCharsets.UTF_8);
            int len = raw.length;
            if (len > 255) {
                throw new DataFormatException("The I2P data spec limits strings to 255 bytes or less, but this is " + len + " bytes [" + string + "]");
            }
            out.write((byte) len);
            out.write(raw);
        }
    }


    /**
     * <p>Helper util to compare two objects, including null handling.
     * <p>
     * This treats (null == null) as true, and (null == (!null)) as false.
     *
     * @param lhs first object, may be null
     * @param rhs second object, may be null
     * @return true if equal
     */
    public static final boolean eq(Object lhs, Object rhs) {
        try {
            return (((lhs == null) && (rhs == null)) || ((lhs != null) && (lhs.equals(rhs))));
        } catch (ClassCastException cce) {
            return false;
        }
    }

    /**
     * <p>Run a deep comparison across the two collections.
     * <p>
     * This treats (null == null) as true, (null == (!null)) as false, and then
     * comparing each element via eq(object, object). <p>
     * If the size of the collections are not equal, the comparison returns false.
     * The collection order should be consistent, as this simply iterates across both and compares
     * based on the value of each at each step along the way.
     *
     * @param lhs first collection, may be null
     * @param rhs second collection, may be null
     * @return true if equal
     */
    public static final boolean eq(Collection<?> lhs, Collection<?> rhs) {
        if ((lhs == null) && (rhs == null)) return true;
        if ((lhs == null) || (rhs == null)) return false;
        if (lhs.size() != rhs.size()) return false;
        Iterator<?> liter = lhs.iterator();
        Iterator<?> riter = rhs.iterator();
        while ((liter.hasNext()) && (riter.hasNext())) {
            if (!(eq(liter.next(), riter.next()))) {
                return false;
            }
        }
        return true;
    }

    /**
     * <p>Run a comparison on the byte arrays, byte by byte.  <p>
     * This treats (null == null) as true, (null == (!null)) as false,
     * and unequal length arrays as false.
     * <p>
     * Variable time.
     *
     * @param lhs first byte array, may be null
     * @param rhs second byte array, may be null
     * @return true if the two arrays hold the same bytes, treating two nulls as equal
     */
    public static final boolean eq(byte[] lhs, byte[] rhs) {
        return Arrays.equals(lhs, rhs);
    }

    /**
     * <p>Unlike eq(byte[], byte[]), this returns false if either lhs or rhs is null.
     * Variable time.
     *
     * @param lhs first byte array
     * @param offsetLeft starting offset in lhs
     * @param rhs second byte array
     * @param offsetRight starting offset in rhs
     * @param length number of bytes to compare
     * @return true if equal
     * @throws ArrayIndexOutOfBoundsException if either array isn't long enough
     */
    public static final boolean eq(byte[] lhs, int offsetLeft, byte[] rhs, int offsetRight, int length) {
        if ((lhs == null) || (rhs == null)) {
            return false;
        }
        for (int i = 0; i < length; i++) {
            if (lhs[offsetLeft + i] != rhs[offsetRight + i]) {
                return false;
            }
        }
        return true;
    }

    /**
     * <p>Unlike eq(), this throws NPE if either lhs or rhs is null.
     * Constant time.
     *
     * @param lhs first byte array
     * @param offsetLeft starting offset in lhs
     * @param rhs second byte array
     * @param offsetRight starting offset in rhs
     * @param length number of bytes to compare
     * @return true if equal
     * @throws NullPointerException if lhs or rhs is null
     * @throws ArrayIndexOutOfBoundsException if either array isn't long enough
     * @since 0.9.13
     */
    public static final boolean eqCT(byte[] lhs, int offsetLeft, byte[] rhs, int offsetRight, int length) {
        int r = 0;
        for (int i = 0; i < length; i++) {
            r |= lhs[offsetLeft + i] ^ rhs[offsetRight + i];
        }
        return r == 0;
    }

    /**
     * <p>Copy a range of a byte array into a new array, mirroring
     * {@link java.util.Arrays#copyOfRange(byte[], int, int)} but throwing DataFormatException on
     * invalid bounds so callers in the data layer can handle it with their
     * existing exception flow.
     *
     * @param src source array, must not be null
     * @param from starting index, inclusive
     * @param to ending index, exclusive; must be &gt;= from and &lt;= src.length
     * @return new byte[to - from] containing src[from..to-1]
     * @throws DataFormatException if src is null or the range is invalid
     * @since 0.9.70+
     */
    public static byte[] copyOfRange(byte[] src, int from, int to) throws DataFormatException {
        if (src == null) {
            throw new DataFormatException("Null source array for copyOfRange");
        }
        if (from < 0 || to > src.length || from > to) {
            throw new DataFormatException("Invalid range [" + from + ',' + to + ") for copyOfRange of " +
                                          src.length + " bytes");
        }
        int len = to - from;
        byte[] out = new byte[len];
        System.arraycopy(src, from, out, 0, len);
        return out;
    }

    /**
     * <p>Constant time string comparison.
     * Null-safe. Different lengths handled in constant time.
     *
     * @param lhs first string, may be null
     * @param rhs second string, may be null
     * @return true if equal
     * @since 0.9.70+
     */
    public static final boolean eqCT(String lhs, String rhs) {
        if (lhs == null || rhs == null) {
            return false;
        }
        int lenL = lhs.length();
        int lenR = rhs.length();
        int maxLen = Math.max(lenL, lenR);
        int r = 0;
        for (int i = 0; i < maxLen; i++) {
            char cL = i < lenL ? lhs.charAt(i) : 0;
            char cR = i < lenR ? rhs.charAt(i) : 0;
            r |= cL ^ cR;
        }
        return r == 0;
    }

    /**
     * <p>Big endian compare, treats bytes as unsigned.
     * Shorter arg is lesser.
     * Args may be null, null is less than non-null.
     * Variable time.
     *
     * @param lhs first byte array, may be null
     * @param rhs second byte array, may be null
     * @return negative, zero, or positive
     */
    public static final int compareTo(byte[] lhs, byte[] rhs) {
        if ((rhs == null) && (lhs == null)) return 0;
        if (lhs == null) return -1;
        if (rhs == null) return 1;
        if (rhs.length < lhs.length) return 1;
        if (rhs.length > lhs.length) return -1;
        for (int i = 0; i < rhs.length; i++) {
            if ((rhs[i] & 0xff) > (lhs[i] & 0xff)) {
                return -1;
            } else if ((rhs[i] & 0xff) < (lhs[i] & 0xff)) {
                return 1;
            }
        }
        return 0;
    }

    /**
     * <p>XOR two byte arrays.
     *
     * @param lhs first byte array, may be null
     * @param rhs second byte array, may be null
     * @return an empty array if either arg is null or the args are not equal length
     */
    public static final byte[] xor(byte[] lhs, byte[] rhs) {
        if ((lhs == null) || (rhs == null) || (lhs.length != rhs.length)) return new byte[0];
        byte[] diff = new byte[lhs.length];
        xor(lhs, 0, rhs, 0, diff, 0, lhs.length);
        return diff;
    }

    /**
     * <p>Xor the lhs with the rhs, storing the result in out.
     *
     * @param lhs one of the source arrays
     * @param startLeft starting index in the lhs array to begin the xor
     * @param rhs the other source array
     * @param startRight starting index in the rhs array to begin the xor
     * @param out output array
     * @param startOut starting index in the out array to store the result
     * @param len how many bytes into the various arrays to xor
     */
    public static final void xor(byte[] lhs, int startLeft, byte[] rhs, int startRight, byte[] out, int startOut, int len) {
        if ((lhs == null) || (rhs == null) || (out == null)) {
            throw new NullPointerException("Null params to xor");
        }
        if (lhs.length < startLeft + len) {
            throw new IllegalArgumentException("Left hand side is too short");
        }
        if (rhs.length < startRight + len) {
            throw new IllegalArgumentException("Right hand side is too short");
        }
        if (out.length < startOut + len) {
            throw new IllegalArgumentException("Result is too short");
        }

        for (int i = 0; i < len; i++) {
            out[startOut + i] = (byte) (lhs[startLeft + i] ^ rhs[startRight + i]);
        }
    }


    /**
     * <p>Calculate the hashcode of the object, using 0 for null.
     *
     * @param obj the object, may be null
     * @return the value of {@code Object.hashCode()}, or 0 for null
     */
    public static int hashCode(Object obj) {
        if (obj == null) {
            return 0;
        }
        return obj.hashCode();
    }

    /**
     * <p>Calculate the hashcode of the date, using 0 for null.
     *
     * @param obj the date, may be null
     * @return the low 32 bits of the time in milliseconds, or 0 for null
     */
    public static int hashCode(Date obj) {
        if (obj == null) {
            return 0;
        }
        return (int) obj.getTime();
    }

    /**
     * <p>Calculate the hashcode of the byte array, using 0 for null.
     *
     * @param b byte array, may be null
     * @return a hash of the contents, using only the first 32 bytes for longer arrays
     */
    public static int hashCode(byte[] b) {
        // Java 5 now has its own method, and the old way
        // was horrible for arrays much smaller than 32.
        // otoh, for sizes >> 32, Java's method may be too slow
        int rv = 0;
        if (b != null) {
            if (b.length <= 32) {
                rv = Arrays.hashCode(b);
            } else {
                for (int i = 0; i < 32; i++) {
                    rv ^= (b[i] << i);
                } // xor better than + in tests
            }
        }
        return rv;
    }

    /**
     * <p>Calculate the hashcode of the collection, using 0 for null.
     *
     * @param col the collection, may be null
     * @return an order-dependent hash of the elements, or 0 for null
     */
    public static int hashCode(Collection<?> col) {
        if (col == null) {
            return 0;
        }
        int c = 0;
        for (Iterator<?> iter = col.iterator(); iter.hasNext(); ) {
            c = 7 * c + hashCode(iter.next());
        }
        return c;
    }

    /**
     * <p>This is different than {@link java.io.InputStream#skip}, in that it
     * does repeated reads until the full amount is skipped.
     * To fix findbugs issues with {@link #skip}.
     * <p>
     * Guaranteed to skip exactly n bytes or throw an IOE.
     * <p>
     * http://stackoverflow.com/questions/14057720/robust-skipping-of-data-in-a-java-io-inputstream-and-its-subtypes
     * http://stackoverflow.com/questions/11511093/java-inputstream-skip-return-value-near-end-of-file
     *
     * @param in the input stream
     * @param n the number of bytes to skip
     * @throws IOException if an I/O error occurs or EOF is reached before all bytes are skipped
     * @throws IllegalArgumentException if n is negative
     * @since 0.9.9
     */
    public static void skip(InputStream in, long n) throws IOException {
        if (n < 0) {
            throw new IllegalArgumentException();
        }
        if (n == 0) {
            return;
        }
        long read = 0;
        long nm1 = n - 1;
        if (nm1 > 0) {
            // skip all but the last byte
            do {
                long c = in.skip(nm1 - read);
                if (c < 0) {
                    throw new EOFException("EOF while skipping " + n + ", read only " + read);
                }
                if (c == 0) {
                    // see second SO link above
                    if (in.read() == -1) {
                        throw new EOFException("EOF while skipping " + n + ", read only " + read);
                    }
                    read++;
                } else {
                    read += c;
                }
            } while (read < nm1);
        }
        // read the last byte to check for EOF
        if (in.read() == -1) {
            throw new EOFException("EOF while skipping " + n + ", read only " + read);
        }
    }

    /**
     * <p>This is different than {@link java.io.InputStream#read(byte[]) read(target)}, in that it
     * does repeated reads until the full data is received.
     * <p>
     * As of 0.9.27, throws EOFException if the full length is not read.
     *
     * @param in the input stream
     * @param target byte array filled with target.length bytes
     * @return the number of bytes read, which is always the full {@code target.length}
     * @throws EOFException if the full length is not read (since 0.9.27)
     * @throws IOException if an I/O error occurs
     */
    public static int read(InputStream in, byte[] target) throws IOException {
        return read(in, target, 0, target.length);
    }

    /**
     * <p>WARNING - This is different than
     * {@link java.io.InputStream#read(byte[], int, int) read(target, offset, length)}
     * for a nonzero offset, in that it
     * returns the new offset (== old offset + length).
     * It also does repeated reads until the full data is received.
     * <p>
     * WARNING - Broken for nonzero offset before 0.9.27.
     * As of 0.9.27, throws EOFException if the full length is not read.
     *
     * @param in the input stream
     * @param target byte array the length bytes are read into
     * @param offset starting offset in target
     * @param length number of bytes to read
     * @return the new offset (== old offset + length)
     * @throws EOFException if the full length is not read (since 0.9.27)
     * @throws IOException if an I/O error occurs
     */
    public static int read(InputStream in, byte[] target, int offset, int length) throws IOException {
        int cur = 0;
        while (cur < length) {
            int numRead = in.read(target, offset + cur, length - cur);
            if (numRead == -1) {
                throw new EOFException("EOF after reading " + cur + " bytes of " + length + " byte value");
            }
            cur += numRead;
        }
        return offset + cur;
    }

    /**
     * <p>Read a newline delimited line from the stream, returning the line without
     * the newline, or null if EOF is reached on an empty line.
     * Warning - strips \n but not \r.
     * Warning - 8KB line length limit as of 0.7.13, throws IOException if exceeded.
     * Warning - not UTF-8.
     *
     * @param in the input stream
     * @return null on EOF
     * @throws IOException if there is an IO error
     */
    public static String readLine(InputStream in) throws IOException {
        return readLine(in, (MessageDigest) null);
    }

    /**
     * <p>Update the hash along the way
     * Warning - strips \n but not \r
     * Warning - 8KB line length limit as of 0.7.13, @throws IOException if exceeded
     * Warning - not UTF-8.
     *
     * @param in the input stream
     * @param hash null OK
     * @return null on EOF
     * @throws IOException if there is an IO error
     * @since 0.8.8
     */
    public static String readLine(InputStream in, MessageDigest hash) throws IOException {
        StringBuilder buf = new StringBuilder(128);
        boolean ok = readLine(in, buf, hash);
        if (ok) {
            return buf.toString();
        } else {
            return null;
        }
    }

    /**
     * <p>Ridiculously long, just to prevent OOM DOS.
     * @since 0.7.13
     */
    private static final int MAX_LINE_LENGTH = 8 * 1024;

    /**
     * <p>Read in a line, placing it into the buffer (excluding the newline).
     * Warning - strips \n but not \r
     * Warning - 8KB line length limit as of 0.7.13, @throws IOException if exceeded
     * Warning - not UTF-8.
     *
     * @param in the input stream
     * @param buf the buffer to append to
     * @return true if the line was read, false if eof was reached on an empty line
     * (returns true for non-empty last line without a newline)
     * @throws IOException if there is an IO error
     */
    public static boolean readLine(InputStream in, StringBuilder buf) throws IOException {
        return readLine(in, buf, (MessageDigest) null);
    }

    /**
     * <p>Update the hash along the way
     * Warning - strips \n but not \r
     * Warning - 8KB line length limit as of 0.7.13, @throws IOException if exceeded
     * Warning - not UTF-8.
     *
     * @param in the input stream
     * @param buf the buffer to append to
     * @param hash null OK
     * @return true if the line was read, false if eof was reached on an empty line
     * (returns true for non-empty last line without a newline)
     * @throws IOException if there is an IO error
     * @since 0.8.8
     */
    public static boolean readLine(InputStream in, StringBuilder buf, MessageDigest hash) throws IOException {
        int c = -1;
        int i = 0;
        while ((c = in.read()) != -1) {
            if (++i > MAX_LINE_LENGTH) {
                throw new IOException("Line too long - max " + MAX_LINE_LENGTH);
            }
            if (hash != null) hash.update((byte) c);
            if (c == '\n') {
                break;
            }
            buf.append((char) c);
        }
        return c != -1 || i > 0;
    }

    /**
     * <p>Write data to the output stream while updating the MessageDigest along the way.
     *
     * @param out the output stream to write to
     * @param data the byte array to write
     * @param hash the MessageDigest to update (non-null)
     * @throws IOException if an I/O error occurs
     * @since 0.8.8
     */
    public static void write(OutputStream out, byte[] data, MessageDigest hash) throws IOException {
        hash.update(data);
        out.write(data);
    }

    /**
     * <p>Format a duration in milliseconds to a human-readable string.
     * NOTE: {@link #formatDuration2} recommended in most cases for readability.
     * <p>A duration of a second or more is seconds, to one decimal at most - "1.6s", not
     * "1613ms". Milliseconds are only used below a second, where they are the unit the
     * reader needs. The seconds band runs to three minutes and the minute band to two
     * hours, as they always did, and a coarser unit carries no decimals at all.
     *
     * @param ms the duration in milliseconds; a negative one renders with a leading "-"
     * @return a compact string like "500ms", "1.6s", "30m", "2h", "3d"
     */
    public static String formatDuration(long ms) {
        if (ms < 0) {
            // Callers subtract two clocks and do not always know which is ahead, and the
            // tenth rounding below would turn -5s into "-4.-9s".
            return ms == Long.MIN_VALUE ? "n/a" : '-' + formatDuration(-ms);
        } else if (ms < 1000) {
            return ms + "ms";
        } else if (ms < 3 * 60 * 1000) {
            // Whole tenths, rounded - a tenth of a second is the finest grain a reader
            // acts on, and a whole second prints without a decimal point.
            long tenths = (ms + 50) / 100;
            long rest = tenths % 10;
            return rest == 0 ? (tenths / 10) + "s" : (tenths / 10) + "." + rest + "s";
        } else if (ms < 120 * 60 * 1000) {
            return (ms / (60 * 1000)) + "m";
        } else if (ms < 3 * 24 * 60 * 60 * 1000) {
            return (ms / (60 * 60 * 1000)) + "h";
        } else if (ms < 3L * 365 * 24 * 60 * 60 * 1000) {
            return (ms / (24 * 60 * 60 * 1000)) + "d";
        } else if (ms < 1000L * 365 * 24 * 60 * 60 * 1000) {
            return (ms / (365L * 24 * 60 * 60 * 1000)) + "y";
        } else {
            return "n/a";
        }
    }

    /**
     * <p>Text that came from the network, made safe to put in a log line: control
     * characters become spaces, since a CR or an LF writes a line the router
     * never logged and breaks the {@code \n* } continuation layout, and the
     * value is cut at {@code max} characters, so a length bounded only by a
     * remote peer cannot make one log line as long as it likes.
     * <p>
     * Use it on anything that is not a hash, a number or a constant we wrote
     * ourselves - a tracker's failure reason, an HTTP header value, a peer's
     * own name for itself.
     *
     * @param value the text to make safe; null becomes the empty string
     * @param max the most characters to keep; 0 or less gives the empty string
     * @return the value with no control characters and at most {@code max}
     *         characters
     * @since 0.9.72+
     */
    public static String sanitizeLogValue(String value, int max) {
        if (value == null || max <= 0) {return "";}
        int len = Math.min(value.length(), max);
        StringBuilder rv = new StringBuilder(len);
        for (int i = 0; i < len; i++) {
            char c = value.charAt(i);
            if (c < ' ') {c = ' ';}
            rv.append(c);
        }
        return rv.toString();
    }

    /**
     * <p>Like formatDuration but with a non-breaking space after the number,
     * 0 is unitless, and the unit is translated.
     * This seems consistent with most style guides out there.
     * Use only in HTML.
     * Thresholds are a little lower than in {@link #formatDuration} also,
     * as precision is less important in the GUI than in logging.
     * <p>
     * Negative numbers handled correctly.
     *
     * @param ms the duration in milliseconds
     * @return a translated string like "5&nbsp;sec", "30&nbsp;min", "2&nbsp;hours"
     * @since 0.8.2
     */
    public static String formatDuration2(long ms) {
        if (ms == 0) {
            return "0";
        }
        String t;
        long ams = ms >= 0 ? ms : 0 - ms;
        if (ams < 3 * 1000) {
            /*
             * NOTE TO TRANSLATORS: Feel free to translate all these as you see fit, there are several options...
             * spaces or not, '.' or not, plural or not. Try not to make it too long, it is used in
             * a lot of tables.
             * milliseconds
             * Note to translators, may be negative or zero, 2999 maximum.
             * {0,number,####} prevents 1234 from being output as 1,234 in the English locale.
             * If you want the digit separator in your locale, translate as {0}.
             * alternates: msec, msecs
             */
            t = ngettext("{0,number,####} ms", "{0,number,####} ms", (int) ms);
        } else if (ams < 5 * 60 * 1000) {
            // seconds
            // alternates: secs, sec. 'seconds' is probably too long.
            t = ngettext("{0} sec", "{0} sec", (int) (ms / 1000));
        } else if (ams < 240 * 60 * 1000) {
            // minutes
            // alternates: mins, min. 'minutes' is probably too long.
            t = ngettext("{0} min", "{0} min", (int) (ms / (60 * 1000)));
        } else if (ams < 4 * 24 * 60 * 60 * 1000) {
            // hours
            // alternates: hrs, hr., hrs.
            t = ngettext("{0} hour", "{0} hours", (int) (ms / (60 * 60 * 1000)));
        } else if (ams < 3L * 365 * 24 * 60 * 60 * 1000) {
            // days
            t = ngettext("{0} day", "{0} days", (int) (ms / (24 * 60 * 60 * 1000)));
        } else if (ams < 1000L * 365 * 24 * 60 * 60 * 1000) {
            // years
            t = ngettext("{0} year", "{0} years", (int) (ms / (365L * 24 * 60 * 60 * 1000)));
        } else {
            return _t("n/a");
        }
        /*
         * Replace minus sign to work around
         * bug in Chrome (and IE?), line breaks at the minus sign
         * http: *code.google.com/p/chromium/issues/detail?id=46683
         * &minus; seems to work on text browsers OK
         * Although it's longer than a standard '-' on graphical browsers
         * http: *www.cs.tut.fi/~jkorpela/dashes.html
         */
        if (ms < 0) {
            t = t.replace("-", "&minus; ");
        }
        return t.replace(" ", "&nbsp;"); // do it here to keep &nbsp; out of the tags for translator sanity
    }

    /**
     * <p>Like formatDuration2(long) but with microsec and nanosec also.
     *
     * @param ms the duration in milliseconds (fractional values supported)
     * @return a translated string with appropriate units (ns, &mu;s, ms, sec, min, etc.)
     * @since 0.9.19
     */
    public static String formatDuration2(double ms) {
        if (ms == 0d) {
            return "0";
        }
        String t;
        double adms = ms >= 0 ? ms : 0 - ms;
        long lms = (long) ms;
        long ams = lms >= 0 ? lms : 0 - lms;
        if (adms < 0.000000001d) {
            return "0";
        } else if (adms < 0.001d) {
            t = ngettext("{0,number,####} ns", "{0,number,###} ns", (int) Math.round(ms * 1000000d));
        } else if (adms < 1.0d) {
            t = ngettext("{0,number,####} μs", "{0,number,###} μs", (int) Math.round(ms * 1000d));
        } else if (ams < 3 * 1000) {
            t = ngettext("{0,number,####} ms", "{0,number,####} ms", (int) Math.round(ms));
        } else if (ams < 2 * 60 * 1000) {
            t = ngettext("{0} sec", "{0} sec", (int) (ms / 1000));
        } else if (ams < 120 * 60 * 1000) {
            t = ngettext("{0} min", "{0} min", (int) (ms / (60 * 1000)));
        } else if (ams < 2 * 24 * 60 * 60 * 1000) {
            t = ngettext("{0} hour", "{0} hours", (int) (ms / (60 * 60 * 1000)));
        } else if (ams < 3L * 365 * 24 * 60 * 60 * 1000) {
            // days
            t = ngettext("{0} day", "{0} days", (int) (ms / (24 * 60 * 60 * 1000)));
        } else if (ams < 1000L * 365 * 24 * 60 * 60 * 1000) {
            // years
            t = ngettext("{0} year", "{0} years", (int) (ms / (365L * 24 * 60 * 60 * 1000)));
        } else {
            return _t("n/a");
        }
        if (ms < 0) {
            t = t.replace("-", "&minus; ");
        }
        return t.replace(" ", "&nbsp;");
    }

    /** <p>Name of the translation resource bundle. */
    private static final String BUNDLE_NAME = "net.i2p.util.messages";

    /**
     * <p>Translates a string in the default bundle.
     *
     * @param key the string to translate
     * @return the translated string
     */
    private static String _t(String key) {
        return Translate.getString(key, I2PAppContext.getGlobalContext(), BUNDLE_NAME);
    }

    /**
     * <p>Translates a countable string, picking the plural form.
     *
     * @param s the singular form
     * @param p the plural form
     * @param n the count to match
     * @return the form matching the count
     */
    private static String ngettext(String s, String p, int n) {
        return Translate.getString(n, s, p, I2PAppContext.getGlobalContext(), BUNDLE_NAME);
    }

    /**
     * <p>This is binary, i.e. multiples of 1024.
     * For decimal, see {@link #formatSize2Decimal}.
     * <p>
     * Caller should append 'B' or 'b' as appropriate.
     * <p>
     * No space between the number and the letter.
     * NOTE: {@link #formatSize2} recommended in most cases for readability.
     *
     * @param bytes the number of bytes
     * @return e.g. "123.05Ki"
     */
    public static String formatSize(long bytes) {
        float val = bytes;
        int scale = 0;
        while (val >= 1024.0f) {
            scale++;
            val /= 1024.0f;
        }

        DecimalFormat fmt = new DecimalFormat("##0.00");

        if (bytes <= 1 * 512) {
            fmt.setMaximumFractionDigits(2);
        } // 512 bytes
        else if (bytes <= 1 * 1024 * 1024) {
            fmt.setMaximumFractionDigits(1);
        } // 1MB/s

        String str = fmt.format(val);
        switch (scale) {
            case 1: return str + "Ki";
            case 2: return str + "Mi";
            case 3: return str + "Gi";
            case 4: return str + "Ti";
            case 5: return str + "Pi";
            case 6: return str + "Ei";
            case 7: return str + "Zi";
            case 8: return str + "Yi";
            default: return Long.toString(bytes);
        }
    }

    /**
     * <p>This is binary, i.e. multiples of 1024.
     * For decimal, see formatSize2Decimal().
     * <p>
     * Caller should append 'B' or 'b' as appropriate.
     * Like formatSize but with a non-breaking space after the number
     * This seems consistent with most style guides out there.
     * Use only in HTML, and not inside form values (use
     * formatSize2(bytes, false) there instead).
     *
     * @param bytes the number of bytes
     * @return e.g. "123.05&amp;#8239;Ki"
     * @since 0.7.14, uses thin non-breaking space since 0.9.31
     */
    public static String formatSize2(long bytes) {
        return formatSize2(bytes, true);
    }

    /**
     * <p>This is binary, i.e. multiples of 1024.
     * For decimal, see formatSize2Decimal().
     * <p>
     * Caller should append 'B' or 'b' as appropriate,
     * Like formatSize but with a space after the number
     * This seems consistent with most style guides out there.
     *
     * @param bytes the number of bytes
     * @param nonBreaking use an HTML thin non-breaking space (&amp;#8239;)
     * @return e.g. "123.05&amp;#8239;Ki" or "123.05 Ki"
     * @since 0.9.31
     */
    public static String formatSize2(long bytes, boolean nonBreaking) {
        String space = nonBreaking ? "&#8239; " : " ";
        if (bytes < 1024) {
            return bytes + space;
        }
        double val = bytes;
        int scale = 0;
        while (val >= 1024) {
            scale++;
            val /= 1024;
        }

        DecimalFormat fmt = new DecimalFormat("##0.#");

        if (scale <= 1) {
            fmt.setMaximumFractionDigits(0);
        } // KiB, MiB
        else if (scale <= 3) {
            fmt.setMaximumFractionDigits(1);
        } // GiB, TiB
        else {
            fmt.setMaximumFractionDigits(2);
        } // PiB and above

        String str = fmt.format(val) + space;
        switch (scale) {
            case 1: return str + "Ki";
            case 2: return str + "Mi";
            case 3: return str + "Gi";
            case 4: return str + "Ti";
            case 5: return str + "Pi";
            case 6: return str + "Ei";
            case 7: return str + "Zi";
            case 8: return str + "Yi";
            default: return str + "Unknown"; // scale should never exceed 8 for realistic values
        }
    }

    /**
     * <p>This is decimal, i.e. multiples of 1000.
     * For binary, see formatSize2().
     * <p>
     * Caller should append 'B' or 'b' as appropriate.
     * Like formatSize but with a space after the number
     * This seems consistent with most style guides out there.
     *
     * @param bytes the number of bytes
     * @return e.g. "123.05&amp;#8239;K"
     * @since 0.9.34
     */
    public static String formatSize2Decimal(long bytes) {
        return formatSize2Decimal(bytes, true);
    }

    /**
     * <p>This is decimal, i.e. multiples of 1000.
     * For binary, see formatSize2().
     * <p>
     * Caller should append 'B' or 'b' as appropriate.
     * Like formatSize but with a space after the number
     * This seems consistent with most style guides out there.
     *
     * @param bytes the number of bytes
     * @param nonBreaking use an HTML thin non-breaking space (&amp;#8239;)
     * @return e.g. "123.05&amp;#8239;K" or "123.05 K"
     * @since 0.9.34
     */
    public static String formatSize2Decimal(long bytes, boolean nonBreaking) {
        String space = nonBreaking ? "&#8239; " : " ";
        if (bytes < 1000) {
            return bytes + space;
        }
        double val = bytes;
        int scale = 0;
        while (val >= 1000) {
            scale++;
            val /= 1000;
        }
        DecimalFormat fmt = new DecimalFormat("##0.##");
        if (val >= 200) {
            fmt.setMaximumFractionDigits(0);
        } else if (val >= 20) {
            fmt.setMaximumFractionDigits(1);
        }
        String str = fmt.format(val) + space;
        switch (scale) {
            case 1: return str + "K";
            case 2: return str + "M";
            case 3: return str + "G";
            case 4: return str + "T";
            case 5: return str + "P";
            case 6: return str + "E";
            case 7: return str + "Z";
            case 8: return str + "Y";
            default: return bytes + space;
        }
    }

    /**
     * <p>The default formatting for date, current locale, local time zone.
     * Warning - NOT UTC!
     * Examples:
     * en: Aug 30, 2019
     * de: 30.08.2019.
     *
     * @param now the timestamp in milliseconds since epoch
     * @return the formatted date string
     * @since 0.9.43
     */
    public static String formatDate(long now) {
        synchronized (DATE_FORMAT) {
            if (!dateTzSet) {
                // delayed set, too early if done in static block
                TimeZone tz = SystemVersion.getSystemTimeZone();
                DATE_FORMAT.setTimeZone(tz);
                dateTzSet = true;
            }
            return DATE_FORMAT.format(Date.from(Instant.ofEpochMilli(now)));
        }
    }

    /**
     * <p>The default formatting for date/time, current locale, local time zone.
     * Warning - NOT UTC!
     * Examples:
     * en: Aug 30, 2019 12:38 PM
     * de: 30.08.2019 12:38.
     *
     * @param now the timestamp in milliseconds since epoch
     * @return the formatted date/time string
     * @since 0.9.43
     */
    public static String formatTime(long now) {
        synchronized (TIME_FORMAT) {
            if (!timeTzSet) {
                // delayed set, too early if done in static block
                TimeZone tz = SystemVersion.getSystemTimeZone();
                TIME_FORMAT.setTimeZone(tz);
                timeTzSet = true;
            }
            return TIME_FORMAT.format(Date.from(Instant.ofEpochMilli(now)));
        }
    }

    /**
     * <p>Strip out any HTML (simply removing any less than / greater than symbols).
     *
     * @param orig may be null, returns empty string if null
     * @return the stripped string, or "" if null
     */
    public static String stripHTML(String orig) {
        if (orig == null) {
            return "";
        }
        String t1 = orig.replace('<', ' ');
        String rv = t1.replace('>', ' ');
        rv = rv.replace('\"', ' ');
        rv = rv.replace('\'', ' ');
        return rv;
    }

    /**
     * <p>Escape a string for inclusion in HTML.
     * Delegates to {@link Escapes#html}, which also encodes the backtick.
     *
     * @param unescaped the unescaped string, may be null
     * @return the escaped string, or null if null is passed in
     */
    public static String escapeHTML(String unescaped) {
        return Escapes.html(unescaped);
    }

    /**
     * <p>Maximum uncompressed size.
     */
    public static final int MAX_UNCOMPRESSED = 40 * 1024;

    /**
     * <p>Appx. 30% slower, 2.5% smaller than MEDIUM_COMPRESSION.
     */
    public static final int MAX_COMPRESSION = Deflater.BEST_COMPRESSION;

    /**
     * <p>Appx. 15% slower, 1.5% smaller than MEDIUM_COMPRESSION.
     *
     * @since 0.9.47
     */
    public static final int HIGH_COMPRESSION = 8;

    /**
     * <p>New default as of 0.9.47.
     *
     * @since 0.9.47
     */
    public static final int MEDIUM_COMPRESSION = 5;

    /** <p>No compression (level 0). */
    public static final int NO_COMPRESSION = Deflater.NO_COMPRESSION;

    /**
     * <p>Compress the data and return a new GZIP compressed byte array.
     * The compressed data conforms to RFC 1952,
     * with a 10-byte gzip header and a 8-byte gzip checksum footer.
     * <p>
     * Prior to 0.9.29, this would return a zero-length output
     * for a zero-length input. As of 0.9.29, output is valid for
     * a zero-length input also.
     * <p>
     * As of 0.9.47, this uses a level of MEDIUM_COMPRESSION,
     * which is a good space/speed tradeoff.
     * Prior to that, it used MAX_COMPRESSION.
     *
     * @param orig the data to compress
     * @return null if orig is null
     * @throws IllegalArgumentException if input size is over 40KB
     * @throws IllegalStateException on compression failure, as of 0.9.29
     */
    public static byte[] compress(byte[] orig) {
        return compress(orig, 0, orig.length);
    }

    /**
     * <p>Compress the data and return a new GZIP compressed byte array.
     * The compressed data conforms to RFC 1952,
     * with a 10-byte gzip header and a 8-byte gzip checksum footer.
     * <p>
     * Prior to 0.9.29, this would return a zero-length output
     * for a zero-length input. As of 0.9.29, output is valid for
     * a zero-length input also.
     * <p>
     * As of 0.9.47, this uses a level of MEDIUM_COMPRESSION,
     * which is a good space/speed tradeoff.
     * Prior to that, it used MAX_COMPRESSION.
     *
     * @param orig the data to compress
     * @param offset the offset into the data
     * @param size the number of bytes to compress
     * @return null if orig is null
     * @throws IllegalArgumentException if size is over 40KB
     * @throws IllegalStateException on compression failure, as of 0.9.29
     */
    public static byte[] compress(byte[] orig, int offset, int size) {
        return compress(orig, offset, size, MEDIUM_COMPRESSION);
    }

    /**
     * <p>Compress the data and return a new GZIP compressed byte array.
     * The compressed data conforms to RFC 1952,
     * with a 10-byte gzip header and a 8-byte gzip checksum footer.
     * <p>
     * Prior to 0.9.29, this would return a zero-length output
     * for a zero-length input. As of 0.9.29, output is valid for
     * a zero-length input also.
     *
     * @param orig the data to compress
     * @param offset the offset into orig at which to start
     * @param size the number of bytes to compress
     * @param level the compression level, 0 to 9
     * @return null if orig is null
     * @throws IllegalArgumentException if size is over 40KB
     * @throws IllegalStateException on compression failure, as of 0.9.29
     */
    public static byte[] compress(byte[] orig, int offset, int size, int level) {
        if (orig == null) return orig;
        if (level == NO_COMPRESSION && size <= 32767) return zeroCompress(orig, offset, size);
        if (size > MAX_UNCOMPRESSED) throw new IllegalArgumentException("tell jrandom size=" + size);
        ReusableGZIPOutputStream out = ReusableGZIPOutputStream.acquire();
        out.setLevel(level);
        try {
            out.write(orig, offset, size);
            out.finish();
            out.flush();
            byte[] rv = out.getData();

            // ticket 1915
            // If we have a bug where the deflator didn't flush, this will catch it.
            // gzip header is 10 bytes and footer is 8 bytes.
            // size for zero-length input is 20.
            if (rv.length <= 18) throw new IllegalStateException("Compression failed, input size: " + size + " output size: " + rv.length);
            return rv;
        } catch (IOException ioe) {
            // Apache Harmony 5.0M13
            // java.io.IOException: attempt to write after finish
            // at java.util.zip.DeflaterOutputStream.write(DeflaterOutputStream.java:181)
            // at net.i2p.util.ResettableGZIPOutputStream.write(ResettableGZIPOutputStream.java:122)
            // at net.i2p.data.DataHelper.compress(DataHelper.java:1048)
            //   ...
            ioe.printStackTrace();
            throw new IllegalStateException("Compression failed, input size: " + size, ioe);
        } finally {
            ReusableGZIPOutputStream.release(out);
        }
    }

    /**
     * <p>Fast NO_COMPRESSION.
     * 135x faster for 23 bytes, 15x faster for 1752 bytes.
     * <p>
     * Ref: RFC 1951, RFC 1952, ResettableGzipOutputStream.
     *
     * @param in the data to wrap in a stored gzip stream
     * @param off the offset in in where the data begins
     * @param len 32767 max
     * @return 23 bytes longer
     * @since 0.9.46
     */
    private static byte[] zeroCompress(byte[] in, int off, int len) {
        if (len > 32767) {
            throw new IllegalArgumentException();
        }
        byte[] rv = new byte[len + 23];
        rv[0] = 0x1F;
        rv[1] = (byte) 0x8B;
        rv[2] = 0x08;
        rv[8] = 0x02; // XFL max compression slowest algorithm
        rv[9] = (byte) 0xFF; // unknown OS
        rv[10] = 0x01; // BFINAL, BTYPE = 0 (no compression)
        rv[11] = (byte) (len & 0xff);
        rv[12] = (byte) ((len >> 8) & 0xff);
        rv[13] = (byte) ~rv[11];
        rv[14] = (byte) ~rv[12];
        System.arraycopy(in, off, rv, 15, len);
        CRC32 crc = new CRC32();
        crc.update(in, off, len);
        long val = crc.getValue();
        toLongLE(rv, rv.length - 8, 4, val);
        rv[rv.length - 4] = rv[11];
        rv[rv.length - 3] = rv[12];
        return rv;
    }

    /**
     * <p>The shared output buffer for {@link #decompress(byte[])}.
     * <p>
     * A holder class rather than a static field of DataHelper, so the lookup is
     * done once and I2PAppContext is still not initialized until the first call.
     * The entry size is invariant, so the cache never needs resizing.
     *
     * @since 0.9.72+
     */
    private static final class DecompressCacheHolder {
        /** <p>Not a DataHelper static field - see the class comment. */
        private static final ByteCache CACHE = ByteCache.getInstance(8, MAX_UNCOMPRESSED);

        /** <p>Not called, the cache holder class is never instantiated. */
        private DecompressCacheHolder() {}
    }

    /**
     * <p>Decompress the GZIP compressed data (returning null on error).
     *
     * @param orig the GZIP compressed data
     * @return null if orig is null
     * @throws IOException if uncompressed is over 40 KB,
     *                     or on a decompression error
     *
     */
    public static byte[] decompress(byte[] orig) throws IOException {
        return (orig != null ? decompress(orig, 0, orig.length) : null);
    }

    /**
     * <p>Decompress the GZIP compressed data (returning null on error).
     *
     * @param orig the GZIP compressed data
     * @param offset the offset into orig at which the compressed data starts
     * @param length the number of compressed bytes to decompress
     * @return null if orig is null
     * @throws IOException if uncompressed is over 40 KB,
     *                     or on a decompression error
     *
     */
    public static byte[] decompress(byte[] orig, int offset, int length) throws IOException {
        if (orig == null) return orig;
        // normal overhead is 23 bytes, but a compress of zero bytes is 20 bytes
        if (length < 20) throw new IOException("length");
        if (length < 65559 && orig[offset + 10] == 0x01) return zeroDecompress(orig, offset, length);
        if (offset + length > orig.length) throw new IOException("Bad params arrlen " + orig.length + " off " + offset + " len " + length);

        ReusableGZIPInputStream in = ReusableGZIPInputStream.acquire();
        in.initialize(new ByteArrayInputStream(orig, offset, length));

        ByteCache cache = DecompressCacheHolder.CACHE;
        ByteArray outBuf = cache.acquire();
        try {
            int written = 0;
            while (true) {
                int read = in.read(outBuf.getData(), written, MAX_UNCOMPRESSED - written);
                if (read == -1) {
                    break;
                }
                written += read;
                if (written >= MAX_UNCOMPRESSED) {
                    if (in.available() > 0) {
                        throw new IOException("Uncompressed data larger than " + MAX_UNCOMPRESSED);
                    }
                    break;
                }
            }
            byte[] rv = new byte[written];
            System.arraycopy(outBuf.getData(), 0, rv, 0, written);
            return rv;
        } finally {
            cache.release(outBuf);
            ReusableGZIPInputStream.release(in);
        }
    }

    /**
     * <p>Fast NO_COMPRESSION.
     * ~30x faster for typ. lengths, ~20x faster for 4 KB or more.
     * <p>
     * Ref: RFC 1951, RFC 1952, ResettableGzipOutputStream.
     *
     * @param in in[off + 10] MUST BE VALIDATED == 1 before calling this.
     * @param off the offset in in where the gzip stream begins
     * @param len 65558 max
     * @return 23 bytes shorter
     * @throws IOException on all errors
     * @since 0.9.47
     */
    private static byte[] zeroDecompress(byte[] in, int off, int len) throws IOException {
        if (len > 65535 + 23) {
            throw new IOException("length");
        }
        try {
            final int olen = len - 23;
            if (in[off++] != 0x1F || in[off++] != (byte) 0x8B || in[off] != 0x08) {
                throw new IOException("header");
            }
            off += 8;
            if (in[off++] != 0x01 || fromLongLE(in, off, 2) != olen) {
                throw new IOException("header");
            }
            off += 2;
            if (in[off] != (byte) ~in[off - 2] || in[off + 1] != (byte) ~in[off - 1]) {
                throw new IOException("header");
            }
            off += 2;
            final int trailer = off + olen;
            if (fromLongLE(in, trailer + 4, 4) != olen) {
                throw new IOException("trailer");
            }
            CRC32 crc = new CRC32();
            crc.update(in, off, olen);
            long val = crc.getValue();
            if (val != fromLongLE(in, trailer, 4)) {
                throw new IOException("CRC");
            }
            final byte[] rv = new byte[olen];
            System.arraycopy(in, off, rv, 0, olen);
            return rv;
        } catch (ArrayIndexOutOfBoundsException aioobe) {
            throw new IOException(aioobe);
        }
    }

    /**
     * <p>Same as orig.getBytes("UTF-8") but throws an unchecked RuntimeException
     * instead of an UnsupportedEncodingException if no UTF-8, for ease of use.
     *
     * @param orig the string to encode as UTF-8
     * @return the UTF-8 bytes, an empty array if orig is null
     * @throws RuntimeException never thrown - StandardCharsets.UTF_8 is always available
     */
    public static byte[] getUTF8(String orig) {
        if (orig == null) return new byte[0];
        return orig.getBytes(StandardCharsets.UTF_8);
    }

    /**
     * <p>Same as new String(orig, "UTF-8") but throws an unchecked RuntimeException
     * instead of an UnsupportedEncodingException if no UTF-8, for ease of use.
     * Used by Syndie.
     *
     * @param orig the UTF-8 bytes to decode into a String
     * @return null if orig is null
     * @throws RuntimeException never thrown - StandardCharsets.UTF_8 is always available
     */
    public static String getUTF8(byte[] orig) {
        if (orig == null) {
            return null;
        }
        return new String(orig, StandardCharsets.UTF_8);
    }

    /**
     * <p>Same as new String(orig, "UTF-8") but throws an unchecked RuntimeException
     * instead of an UnsupportedEncodingException if no UTF-8, for ease of use.
     *
     * @param orig the UTF-8 bytes to decode into a String
     * @param offset the offset into orig at which the encoded string starts
     * @param len the number of bytes to decode
     * @return null if orig is null
     * @throws RuntimeException never thrown - StandardCharsets.UTF_8 is always available
     */
    public static String getUTF8(byte[] orig, int offset, int len) {
        if (orig == null) {
            return null;
        }
        return new String(orig, offset, len, StandardCharsets.UTF_8);
    }

    /**
     * <p>Roughly the same as orig.getBytes("ISO-8859-1") but much faster and
     * will not throw an exception.
     * <p>
     * Warning - misnamed, converts to ISO-8859-1.
     *
     * @param orig non-null, truncates to 8-bit chars
     * @return the ISO-8859-1 bytes of orig
     * @since 0.9.5
     */
    public static byte[] getASCII(String orig) {
        byte[] rv = new byte[orig.length()];
        for (int i = 0; i < rv.length; i++) {
            rv[i] = (byte) orig.charAt(i);
        }
        return rv;
    }

    /**
     * <p>Same as s.split(regex) but caches the compiled pattern for speed.
     * This saves about 10 microseconds (Bulldozer) on subsequent invocations.
     * <p>
     * Note: For an input "" this returns [""], not a zero-length array.
     * This is the same behavior as {@link java.lang.String#split}.
     *
     * @param s non-null
     * @param regex non-null, don't forget to enclose multiple choices with []
     * @return the array of strings
     * @throws java.util.regex.PatternSyntaxException unchecked, if the regex is
     * not a valid pattern
     * @since 0.9.24
     */
    public static String[] split(String s, String regex) {
        return split(s, regex, 0);
    }

    /** <p>Cache of the compiled patterns. */
    private static final ConcurrentHashMap<String, Pattern> patterns = new ConcurrentHashMap<>(64);

    /**
     * <p>Same as s.split(regex, limit) but caches the compiled pattern for speed.
     * This saves about 10 microseconds (Bulldozer) on subsequent invocations.
     * <p>
     * Note: For an input "" this returns [""], not a zero-length array.
     * This is the same behavior as {@link java.lang.String#split}.
     *
     * @param s non-null
     * @param regex non-null, don't forget to enclose multiple choices with []
     * @param limit passed through to {@code String.split()}: a positive value caps
     * the number of results, zero leaves the result uncapped,
     * and a negative value keeps trailing empty strings
     * @return the array of strings
     * @throws java.util.regex.PatternSyntaxException unchecked, if the regex is
     * not a valid pattern
     * @since 0.9.24
     */
    public static String[] split(String s, String regex, int limit) {
        Pattern p = patterns.get(regex);
        if (p == null) {
            p = patterns.computeIfAbsent(regex, Pattern::compile);
        }
        return p.split(s, limit);
    }

    /**
     * <p>Copy in to out. Caller MUST close the streams.
     *
     * @param in non-null
     * @param out non-null
     * @throws IOException if in cannot be read or out cannot be written
     * @since 0.9.29
     */
    public static void copy(InputStream in, OutputStream out) throws IOException {
        final ByteCache cache = CopyCacheHolder.CACHE;
        final ByteArray ba = cache.acquire();
        try {
            final byte[] buf = ba.getData();
            int read;
            while ((read = in.read(buf)) != -1) {
                out.write(buf, 0, read);
            }
        } finally {
            cache.release(ba);
        }
    }

    /**
     * <p>
     * The shared buffer for {@link #copy(InputStream, OutputStream)}, resolved once for the same reason and in the
     * same way as {@link DecompressCacheHolder}.
     *
     * @since 0.9.72+
     */
    private static final class CopyCacheHolder {
        /** <p>Not a DataHelper static field - see DecompressCacheHolder. */
        private static final ByteCache CACHE = ByteCache.getInstance(8, 8 * 1024);

        /** <p>Not called, the cache holder class is never instantiated. */
        private CopyCacheHolder() {}
    }

    /**
     * <p>
     * Same as {@link java.util.Collections#sort}, but guaranteed not to throw an IllegalArgumentException if the
     * sort is unstable. As of Java 7, TimSort will throw an IAE if the underlying sort order
     * changes during the sort.
     * <p>
     * This catches the IAE, retries once, and then returns.
     * If an IAE is thrown twice, this method will return, with the list possibly unsorted.
     *
     * @param <T> the element type of the list and of the comparator
     * @param list the list to be sorted.
     * @param c the comparator to determine the order of the list. A null value indicates that the elements' natural ordering should be used.
     * @since 0.9.34
     */
    public static <T> void sort(List<T> list, Comparator<? super T> c) {
        try {
            Collections.sort(list, c);
        } catch (IllegalArgumentException iae1) {
            try {
                Thread.sleep(5);
            } catch (InterruptedException ie) { Thread.currentThread().interrupt(); /* ignored */ }
            try {
                Collections.sort(list, c);
            } catch (IllegalArgumentException iae2) { /* ignored */ }
        }
    }

    /**
     * <p>
     * Same as {@link java.util.Arrays#sort}, but guaranteed not to throw an IllegalArgumentException if the
     * sort is unstable. As of Java 7, TimSort will throw an IAE if the underlying sort order
     * changes during the sort.
     * <p>
     * This catches the IAE, retries once, and then returns.
     * If an IAE is thrown twice, this method will return, with the array possibly unsorted.
     *
     * @param <T> the element type of the array and of the comparator
     * @param a the array to be sorted.
     * @param c the comparator to determine the order of the array. A null value indicates that the elements' natural ordering should be used.
     * @since 0.9.34
     */
    public static <T> void sort(T[] a, Comparator<? super T> c) {
        try {
            Arrays.sort(a, c);
        } catch (IllegalArgumentException iae1) {
            try {
                Thread.sleep(5);
            } catch (InterruptedException ie) { Thread.currentThread().interrupt(); /* ignored */ }
            try {
                Arrays.sort(a, c);
            } catch (IllegalArgumentException iae2) { /* ignored */ }
        }
    }

    /**
     * <p>The throwable's message, never null.
     * <p>{@link Throwable#getMessage} returns null routinely, and not only for
     * exotic exceptions: a stream that dies mid-read produces an
     * {@link java.io.IOException} with no message at all. Four sites in the HTTP
     * server and client tunnels called {@code getMessage().indexOf(...)} on it
     * anyway, and each threw a {@link NullPointerException} from inside its own
     * catch block - which replaced the diagnostic it was trying to log with a
     * stack trace, and left the original failure unexplained.
     * <p>Falls back to the throwable's class name, because "what failed" is
     * recoverable from the type even when there is no message, whereas the bare
     * string "null" would make two different failures read identically in a log.
     *
     * @param t the throwable, which may be null
     * @return the message, or the simple class name when there is none, or the
     * empty string when the throwable itself is null
     * @since 0.9.71+
     */
    public static String messageOf(Throwable t) {
        if (t == null) {return "";}
        String msg = t.getMessage();
        return (msg != null && !msg.isEmpty()) ? msg : t.getClass().getSimpleName();
    }
    /**
     * <p>Replace all instances of "from" with "to" in the StringBuilder buf.
     * Same as {@link java.lang.String#replace}, but in-memory with no object churn,
     * as long as "to" is equal size or smaller than "from", or buf has capacity.
     * Use for large Strings or for multiple replacements in a row.
     *
     * @param buf contains the string to be searched
     * @param from the string to be replaced
     * @param to the replacement string
     * @since 0.9.34
     */
    public static void replace(StringBuilder buf, String from, String to) {
        int oidx = 0;
        while (oidx < buf.length()) {
            int idx = buf.indexOf(from, oidx);
            if (idx < 0) {
                break;
            }
            buf.replace(idx, idx + from.length(), to);
            oidx = idx + to.length();
        }
    }
}
