package org.rrd4j.core;

import java.awt.*;
import java.io.*;
import java.net.JarURLConnection;
import java.net.URI;
import java.net.URISyntaxException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.text.DecimalFormat;
import java.text.NumberFormat;
import java.text.ParseException;
import java.text.SimpleDateFormat;
import java.util.*;
import java.util.concurrent.TimeUnit;
import java.util.regex.Pattern;
import javax.xml.XMLConstants;
import javax.xml.parsers.DocumentBuilder;
import javax.xml.parsers.DocumentBuilderFactory;
import javax.xml.parsers.ParserConfigurationException;
import org.rrd4j.ConsolFun;
import org.rrd4j.core.timespec.TimeParser;
import org.rrd4j.core.timespec.TimeSpec;
import org.w3c.dom.Document;
import org.w3c.dom.Element;
import org.w3c.dom.Node;
import org.w3c.dom.NodeList;
import org.xml.sax.ErrorHandler;
import org.xml.sax.InputSource;
import org.xml.sax.SAXException;
import org.xml.sax.SAXParseException;

/**
 * <p>Class defines various utility functions used in Rrd4j.
 *
 */
public class Util {

    /** <p>Constant <code>MAX_LONG=Long.MAX_VALUE</code> */
    public static final long MAX_LONG = Long.MAX_VALUE;

    /** <p>Constant <code>MIN_LONG=-Long.MAX_VALUE</code> */
    public static final long MIN_LONG = -Long.MAX_VALUE;

    /** <p>Constant <code>MAX_DOUBLE=Double.MAX_VALUE</code> */
    public static final double MAX_DOUBLE = Double.MAX_VALUE;

    /** <p>Constant <code>MIN_DOUBLE=-Double.MAX_VALUE</code> */
    public static final double MIN_DOUBLE = -Double.MAX_VALUE;

    /** <p>DecimalFormat pattern giving the RRDTool-like "+1.234567E+02" rendering */
    static final String PATTERN = "0.0000000000E00";

    /** <p>Name of the directory created under the user home for demo graphs */
    static final String RRD4J_DIR = "rrd4j-demo";

    /** <p>Per-thread {@link NumberFormat} applying {@link #PATTERN} and a leading '+' for positives */
    static final ThreadLocal<NumberFormat> df =
            ThreadLocal.withInitial(
                    () -> {
                        DecimalFormat ldf =
                                (DecimalFormat) NumberFormat.getNumberInstance(Locale.ENGLISH);
                        ldf.applyPattern(PATTERN);
                        ldf.setPositivePrefix("+");
                        return ldf;
                    });

    /** <p>Matches a sprintf-style placeholder in a format string. */
    private static final Pattern SPRINTF_PATTERN =
            Pattern.compile("([^%]|^)%([^a-zA-Z%]*)l(f|g|e)");

    /** <p>Utility class, not intended for instantiation. */
    private Util() {}

    /**
     * <p>Converts an array of long primitives to an array of doubles.
     *
     * @param array input array of long values.
     * @return Same array but with all values as double.
     */
    public static double[] toDoubleArray(final long[] array) {
        double[] values = new double[array.length];
        for (int i = 0; i < array.length; i++) values[i] = array[i];
        return values;
    }

    /**
     * <p>
     * Returns current timestamp in seconds (without milliseconds). Returned timestamp is obtained
     * with the following expression:
     *
     * <p><code>(System.currentTimeMillis() + 500L) / 1000L</code>
     *
     * @return Current timestamp in seconds, rounded to the nearest whole second
     */
    public static long getTime() {
        return (System.currentTimeMillis() + 500L) / 1000L;
    }

    /**
     * <p>Just an alias for {@link #getTime} method.
     *
     * @return Current timestamp (without milliseconds)
     */
    public static long getTimestamp() {
        return getTime();
    }

    /**
     * <p>
     * Rounds the given timestamp to the nearest whole &quot;step&quot;. Rounded value is obtained
     * from the following expression:
     *
     * <p><code>timestamp - timestamp % step;</code>
     *
     * @param timestamp Timestamp in seconds
     * @param step Step in seconds
     * @return the timestamp floored to a multiple of step
     */
    public static long normalize(long timestamp, long step) {
        return timestamp - timestamp % step;
    }

    /**
     * <p>
     * Returns the greater of two double values, but treats NaN as the smallest possible value. Note
     * that <code>Math.max()</code> behaves differently for NaN arguments.
     *
     * @param x the first value, which loses to y when it is NaN
     * @param y the second value, which loses to x when it is NaN
     * @return the lager of arguments
     */
    public static double max(double x, double y) {
        return Double.isNaN(x) ? y : Double.isNaN(y) ? x : Math.max(x, y);
    }

    /**
     * <p>
     * Returns the smaller of two double values, but treats NaN as the greatest possible value. Note
     * that <code>Math.min()</code> behaves differently for NaN arguments.
     *
     * @param x the first value, which loses to y when it is NaN
     * @param y the second value, which loses to x when it is NaN
     * @return the smaller of arguments
     */
    public static double min(double x, double y) {
        return Double.isNaN(x) ? y : Double.isNaN(y) ? x : Math.min(x, y);
    }

    /**
     * <p>Calculates sum of two doubles, but treats NaNs as zeros.
     *
     * @param x First double
     * @param y Second double
     * @return Sum(x,y) calculated as <code>Double.isNaN(x)? y: Double.isNaN(y)? x: x + y;</code>
     */
    public static double sum(double x, double y) {
        return Double.isNaN(x) ? y : Double.isNaN(y) ? x : x + y;
    }

    /**
     * <p>Formats a double value as a string.
     *
     * @param x value to format
     * @param nanString string to use for NaN values
     * @param forceExponents whether to force exponential notation
     * @return formatted string
     */
    static String formatDouble(double x, String nanString, boolean forceExponents) {
        if (Double.isNaN(x)) {
            return nanString;
        }
        if (forceExponents) {
            return df.get().format(x);
        }
        return Double.toString(x);
    }

    /**
     * <p>Formats a double value as a string with default NaN string.
     *
     * @param x value to format
     * @param forceExponents whether to force exponential notation
     * @return formatted string
     */
    static String formatDouble(double x, boolean forceExponents) {
        return formatDouble(x, Double.toString(Double.NaN), forceExponents);
    }

    /**
     * <p>Formats double as a string using exponential notation (RRDTool like). Used for debugging
     * through the project.
     *
     * @param x value to be formatted
     * @return string like "+1.234567E+02"
     */
    public static String formatDouble(double x) {
        return formatDouble(x, true);
    }

    /**
     * <p>
     * Returns <code>Date</code> object for the given timestamp (in seconds, without milliseconds)
     *
     * @param timestamp Timestamp in seconds.
     * @return Corresponding Date object.
     */
    public static Date getDate(long timestamp) {
        return new Date(timestamp * 1000L);
    }

    /**
     * <p>Returns <code>Calendar</code> object for the given timestamp (in seconds, without
     * milliseconds)
     *
     * @param timestamp Timestamp in seconds.
     * @return Corresponding Calendar object.
     */
    public static Calendar getCalendar(long timestamp) {
        Calendar calendar = Calendar.getInstance();
        calendar.setTimeInMillis(timestamp * 1000L);
        return calendar;
    }

    /**
     * <p>Returns <code>Calendar</code> object for the given Date object
     *
     * @param date instant to build the calendar from, in the default time zone
     * @return Corresponding Calendar object.
     */
    public static Calendar getCalendar(Date date) {
        Calendar calendar = Calendar.getInstance();
        calendar.setTime(date);
        return calendar;
    }

    /**
     * <p>Returns timestamp (unix epoch) for the given Date object
     *
     * @param date instant to build the calendar from, in the default time zone
     * @return Corresponding timestamp (without milliseconds)
     */
    public static long getTimestamp(Date date) {
        // round to whole seconds, ignore milliseconds
        return (date.getTime() + 499L) / 1000L;
    }

    /**
     * <p>Returns timestamp (unix epoch) for the given Calendar object
     *
     * @param gc Calendar object
     * @return Corresponding timestamp (without milliseconds)
     */
    public static long getTimestamp(Calendar gc) {
        return getTimestamp(gc.getTime());
    }

    /**
     * <p>Returns timestamp (unix epoch) for the given year, month, day, hour and minute.
     *
     * <p>The date is resolved in the current time zone
     *
     * @param year full year number, such as 2024
     * @param month zero-based month, 0 for January through 11 for December
     * @param day Day in month
     * @param hour hour of day, 0-23
     * @param min minute within the hour, 0-59
     * @return unix epoch timestamp, resolved in the current time zone
     */
    public static long getTimestamp(int year, int month, int day, int hour, int min) {
        Calendar calendar = Calendar.getInstance();
        calendar.clear();
        calendar.set(year, month, day, hour, min);
        return Util.getTimestamp(calendar);
    }

    /**
     * <p>Returns timestamp (unix epoch) for the given year, month and day.
     *
     * <p>The date is resolved in the current time zone
     *
     * @param year full year number, such as 2024
     * @param month zero-based month, 0 for January through 11 for December
     * @param day Day in month
     * @return unix epoch timestamp for midnight in the current time zone
     */
    public static long getTimestamp(int year, int month, int day) {
        return Util.getTimestamp(year, month, day, 0, 0);
    }

    /**
     * <p>Parses at-style time specification and returns the corresponding timestamp. For example:
     *
     * <pre>
     * long t = Util.getTimestamp("now-1d");
     * </pre>
     *
     * @param atStyleTimeSpec at-style time specification. For the complete explanation of the
     *                        syntax allowed see RRDTool's <code>rrdfetch</code> man page.
     * @return timestamp in seconds since epoch.
     */
    public static long getTimestamp(String atStyleTimeSpec) {
        TimeSpec timeSpec = new TimeParser(atStyleTimeSpec).parse();
        return timeSpec.getTimestamp();
    }

    /**
     * <p>Parses two related at-style time specifications and returns corresponding timestamps. For
     * example:
     *
     * <pre>
     * long[] t = Util.getTimestamps("end-1d","now");
     * </pre>
     *
     * @param atStyleTimeSpec1 Starting at-style time specification. For the complete explanation of
     *                         the syntax allowed see RRDTool's <code>rrdfetch</code> man page.
     * @param atStyleTimeSpec2 Ending at-style time specification. For the complete explanation of
     *                         the syntax allowed see RRDTool's <code>rrdfetch</code> man page.
     * @return An array of two longs representing starting and ending timestamp in seconds since
     *         epoch.
     */
    public static long[] getTimestamps(String atStyleTimeSpec1, String atStyleTimeSpec2) {
        TimeSpec timeSpec1 = new TimeParser(atStyleTimeSpec1).parse();
        TimeSpec timeSpec2 = new TimeParser(atStyleTimeSpec2).parse();
        return TimeSpec.getTimestamps(timeSpec1, timeSpec2);
    }

    /**
     * <p>
     * Parses input string as a double value. If the value cannot be parsed, Double.NaN is returned
     * (NumberFormatException is never thrown).
     *
     * @param valueStr String representing double value
     * @return a double corresponding to the input string
     */
    public static double parseDouble(String valueStr) {
        double value;
        try {
            value = Double.parseDouble(valueStr);
        } catch (NumberFormatException nfe) {
            value = Double.NaN;
        }
        return value;
    }

    /**
     * <p>Checks if a string can be parsed as double.
     *
     * @param s Input string
     * @return <code>true</code> if the string can be parsed as double, <code>false</code> otherwise
     */
    public static boolean isDouble(String s) {
        try {
            Double.parseDouble(s);
            return true;
        } catch (NumberFormatException nfe) {
            return false;
        }
    }

    /**
     * <p>Parses input string as a boolean value. The parser is case insensitive.
     *
     * @param valueStr String representing boolean value
     * @return <code>true</code>, if valueStr equals to 'true', 'on', 'yes', 'y' or '1'; <code>false
     *         </code> in all other cases.
     */
    public static boolean parseBoolean(String valueStr) {
        return valueStr != null
                && (valueStr.equalsIgnoreCase("true")
                        || valueStr.equalsIgnoreCase("on")
                        || valueStr.equalsIgnoreCase("yes")
                        || valueStr.equalsIgnoreCase("y")
                        || valueStr.equalsIgnoreCase("1"));
    }

    /**
     * <p>Parses input string as color. The color string should be of the form #RRGGBB (no alpha
     * specified, opaque color) or #RRGGBBAA (alpa specified, transparent colors). Leading character
     * '#' is optional.
     *
     * @param valueStr Input string, for example #FFAA24, #AABBCC33, 010203 or ABC13E4F
     * @return Paint object
     * @throws java.lang.IllegalArgumentException If the input string is not 6 or 8 characters long
     *                                            (without optional '#')
     */
    public static Paint parseColor(String valueStr) {
        String c = valueStr.startsWith("#") ? valueStr.substring(1) : valueStr;
        if (c.length() != 6 && c.length() != 8) {
            throw new IllegalArgumentException("Invalid color specification: " + valueStr);
        }
        String r = c.substring(0, 2), g = c.substring(2, 4), b = c.substring(4, 6);
        if (c.length() == 6) {
            return new Color(
                    Integer.parseInt(r, 16), Integer.parseInt(g, 16), Integer.parseInt(b, 16));
        } else {
            String a = c.substring(6);
            return new Color(
                    Integer.parseInt(r, 16),
                    Integer.parseInt(g, 16),
                    Integer.parseInt(b, 16),
                    Integer.parseInt(a, 16));
        }
    }

    /**
     * <p>Returns file system separator string.
     *
     * @return File system separator ("/" on Unix, "\" on Windows)
     */
    public static String getFileSeparator() {
        return System.getProperty("file.separator");
    }

    /**
     * <p>Returns path to user's home directory.
     *
     * @return Path to users home directory, with file separator appended.
     */
    public static String getUserHomeDirectory() {
        return System.getProperty("user.home") + getFileSeparator();
    }

    /**
     * <p>Returns path to directory used for placement of Rrd4j demo graphs and creates it if
     * necessary.
     *
     * @return Path to demo directory (defaults to $HOME/rrd4j/) if directory exists or was
     *         successfully created. Null if such directory could not be created.
     */
    public static String getRrd4jDemoDirectory() {
        Path root;
        if (System.getProperty("rrd4j.demopath") != null) {
            root = Paths.get(System.getProperty("rrd4j.demopath"));
        } else {
            root = Paths.get(getUserHomeDirectory(), RRD4J_DIR);
        }
        try {
            root = Files.createDirectories(root.toAbsolutePath().normalize());
            return root.toString() + File.separator;
        } catch (IOException e) {
            return null;
        }
    }

    /**
     * <p>Returns full path to the file stored in the demo directory of Rrd4j
     *
     * @param filename Partial path to the file stored in the demo directory of Rrd4j (just name and
     *                 extension, without parent directories)
     * @return Full path to the file
     */
    public static String getRrd4jDemoPath(String filename) {
        String demoDir = getRrd4jDemoDirectory();
        if (demoDir != null) {
            return demoDir + filename;
        } else {
            return null;
        }
    }
    /**
     * <p>Tells whether two paths denote the same existing file, resolving symbolic links
     *
     * @param pathname1 first file path, absolute or relative
     * @param pathname2 second file path, absolute or relative
     * @return <code>true</code> if both paths exist and resolve to one file, <code>false</code> if
     *         their existence differs or neither path exists
     * @throws java.io.IOException Thrown if a path cannot be resolved to its canonical form
     */
    static boolean sameFilePath(String pathname1, String pathname2) throws IOException {
        Path path1 = Paths.get(pathname1);
        Path path2 = Paths.get(pathname2);
        if (Files.exists(path1) != Files.exists(path2)) {
            return false;
        } else if (Files.exists(path1) && Files.exists(path2)) {
            path1 = Paths.get(pathname1).toRealPath().normalize();
            path2 = Paths.get(pathname2).toRealPath().normalize();
            return Files.isSameFile(path1, path2);
        } else {
            return false;
        }
    }

    /**
     * <p>Looks up in <code>rrd2</code> the datasource sharing the name of datasource
     * <code>dsIndex</code> of <code>rrd1</code>
     *
     * @param rrd1 database to read the datasource name from
     * @param dsIndex zero-based datasource index within <code>rrd1</code>
     * @param rrd2 database to search by name
     * @return matching datasource index in <code>rrd2</code>, or -1 if no datasource has that name
     * @throws java.io.IOException Thrown if either database cannot be read
     */
    static int getMatchingDatasourceIndex(RrdDb rrd1, int dsIndex, RrdDb rrd2) throws IOException {
        String dsName = rrd1.getDatasource(dsIndex).getName();
        try {
            return rrd2.getDsIndex(dsName);
        } catch (IllegalArgumentException e) {
            return -1;
        }
    }

    /**
     * <p>Looks up in <code>rrd2</code> the archive whose consolidation function and row count match
     * archive <code>arcIndex</code> of <code>rrd1</code>
     *
     * @param rrd1 database to read the archive properties from
     * @param arcIndex zero-based archive index within <code>rrd1</code>
     * @param rrd2 database to search by consolidation function and step count
     * @return matching archive index in <code>rrd2</code>, or -1 if no archive matches
     * @throws java.io.IOException Thrown if either database cannot be read
     */
    static int getMatchingArchiveIndex(RrdDb rrd1, int arcIndex, RrdDb rrd2) throws IOException {
        Archive archive = rrd1.getArchive(arcIndex);
        ConsolFun consolFun = archive.getConsolFun();
        int steps = archive.getSteps();
        try {
            return rrd2.getArcIndex(consolFun, steps);
        } catch (IllegalArgumentException e) {
            return -1;
        }
    }

    /**
     * <p>Creates a new empty temporary file with the <code>rrd4j_</code> prefix and
     * <code>.tmp</code> suffix
     *
     * @return canonical path to the newly created file
     * @throws java.io.IOException Thrown if the file cannot be created or its path not resolved
     */
    static String getTmpFilename() throws IOException {
        return File.createTempFile("rrd4j_", ".tmp").getCanonicalPath();
    }

    /** <p>The single date pattern {@link #getCalendar(String)} accepts and names on failure */
    static final String ISO_DATE_FORMAT = "yyyy-MM-dd HH:mm:ss"; // ISO

    /**
     * <p>Creates Calendar object from a string. The string should represent either a long integer
     * (UNIX timestamp in seconds without milliseconds, like "1002354657") or a human readable date
     * string in the format "yyyy-MM-dd HH:mm:ss" (like "2004-02-25 12:23:45").
     *
     * @param timeStr Input string
     * @return Calendar object
     */
    public static Calendar getCalendar(String timeStr) {
        // try to parse it as long
        try {
            long timestamp = Long.parseLong(timeStr);
            return Util.getCalendar(timestamp);
        } catch (NumberFormatException e) { /* ignored */ }
        // not a long timestamp, try to parse it as data
        // ROOT: the pattern is ISO 8601, read back as a Gregorian instant, and a
        // default of another calendar (Thai Buddhist, Hijra) parses the same digits
        // to a different date.
        SimpleDateFormat df = new SimpleDateFormat(ISO_DATE_FORMAT, Locale.ROOT);
        df.setLenient(false);
        try {
            Date date = df.parse(timeStr);
            return Util.getCalendar(date);
        } catch (ParseException e) {
            throw new IllegalArgumentException(
                    "Time/date not in " + ISO_DATE_FORMAT + " format: " + timeStr);
        }
    }

    /** <p>Various DOM utility functions. */
    public static class Xml {
        /**
         * <p>SingletonHelper class.
         */

        private static class SingletonHelper {
            /** <p>Holds the one Util instance, created on demand. */
            private SingletonHelper() {}
            /** <p>Shared factory for parsing XML. */
            private static final DocumentBuilderFactory factory;

            static {
                factory = DocumentBuilderFactory.newInstance();
                try {
                    factory.setIgnoringComments(true);
                    factory.setFeature(
                            "http://apache.org/xml/features/nonvalidating/load-external-dtd",
                            false);
                    factory.setFeature(
                            "http://xml.org/sax/features/external-general-entities", false);
                    factory.setFeature(
                            "http://xml.org/sax/features/external-parameter-entities", false);
                    factory.setFeature(XMLConstants.FEATURE_SECURE_PROCESSING, true);
                    factory.setValidating(false);
                    factory.setNamespaceAware(false);
                } catch (ParserConfigurationException e) {
                    throw new UnsupportedOperationException(
                            "Missing DOM feature: " + e.getMessage(), e);
                }
            }
        }

        /** <p>Handler reporting XML errors through the logging system. */
        private static final ErrorHandler eh =
                new ErrorHandler() {
                    /**
                     * <p>Rethrows a recoverable parse error rather than continuing.
                     */
                    public void error(SAXParseException exception) throws SAXException {
                        throw exception;
                    }
                    /** <p>Fatal error */
                    public void fatalError(SAXParseException exception) throws SAXException {
                        throw exception;
                    }
                    public void warning(SAXParseException exception) throws SAXException {
                        throw exception;
                    }
                };

        /** <p>Utility class, not intended for instantiation. */
        private Xml() {}

        /**
         * <p>Returns every element child of the given node
         *
         * @param parentNode node whose children are collected
         * @return element children in document order, empty if there are none
         */
        public static Node[] getChildNodes(Node parentNode) {
            return getChildNodes(parentNode, null);
        }

        /**
         * <p>Returns the element children of the given node whose name matches
         *
         * @param parentNode node whose children are collected
         * @param childName element name to match, or <code>null</code> to accept every element
         * @return matching element children in document order, empty if there are none
         */
        public static Node[] getChildNodes(Node parentNode, String childName) {
            ArrayList<Node> nodes = new ArrayList<>();
            NodeList nodeList = parentNode.getChildNodes();
            for (int i = 0; i < nodeList.getLength(); i++) {
                Node node = nodeList.item(i);
                if (node.getNodeType() == Node.ELEMENT_NODE
                        && (childName == null || node.getNodeName().equals(childName))) {
                    nodes.add(node);
                }
            }
            return nodes.toArray(new Node[0]);
        }

        /**
         * <p>Returns the first element child carrying the requested name
         *
         * @param parentNode node whose children are searched
         * @param childName element name to match
         * @return the first matching element child
         * @throws java.lang.IllegalArgumentException If no child carries that name
         */
        public static Node getFirstChildNode(Node parentNode, String childName) {
            Node[] childs = getChildNodes(parentNode, childName);
            if (childs.length > 0) {
                return childs[0];
            }
            throw new IllegalArgumentException("XML Error, no such child: " + childName);
        }
        /**
         * <p>Checks whether the given node has an element child of the requested name
         *
         * @param parentNode node whose children are searched
         * @param childName element name to match
         * @return <code>true</code> if at least one child carries that name
         */
        public static boolean hasChildNode(Node parentNode, String childName) {
            Node[] childs = getChildNodes(parentNode, childName);
            return childs.length > 0;
        }

        /**
         * <p>Returns the trimmed text of the first child element carrying the requested name
         *
         * @param parentNode node whose children are searched
         * @param childName element name to match
         * @return text of the first matching child element, trimmed
         * @throws java.lang.IllegalStateException If no child carries that name
         */
        public static String getChildValue(Node parentNode, String childName) {
            return getChildValue(parentNode, childName, true);
        }

        /**
         * <p>Returns the text of the first child element carrying the requested name
         *
         * @param parentNode node whose children are searched
         * @param childName element name to match
         * @param trim whether to strip leading and trailing whitespace from the text
         * @return text of the first matching child element, trimmed if requested
         * @throws java.lang.IllegalStateException If no child carries that name
         */
        public static String getChildValue(Node parentNode, String childName, boolean trim) {
            NodeList children = parentNode.getChildNodes();
            for (int i = 0; i < children.getLength(); i++) {
                Node child = children.item(i);
                if (child.getNodeName().equals(childName)) {
                    return getValue(child, trim);
                }
            }
            throw new IllegalStateException("XML Error, no such child: " + childName);
        }

        /**
         * <p>Returns the trimmed text of the node's first child
         *
         * @param node element whose child supplies the text
         * @return text of the first child, trimmed, or <code>null</code> if the node has no child
         */
        public static String getValue(Node node) {
            return getValue(node, true);
        }

        /**
         * <p>Returns the text of the node's first child
         *
         * @param node element whose child supplies the text
         * @param trimValue whether to strip leading and trailing whitespace from the text
         * @return text of the first child, trimmed if requested, or <code>null</code> if the node
         *         has no child at all (an empty element such as <code>&lt;x/&gt;</code>)
         */
        public static String getValue(Node node, boolean trimValue) {
            String value = null;
            Node child = node.getFirstChild();
            if (child != null) {
                value = child.getNodeValue();
                if (value != null && trimValue) {
                    value = value.trim();
                }
            }
            return value;
        }

        /**
         * <p>Reads a child element's text as an <code>int</code>
         *
         * @param parentNode node whose children are searched
         * @param childName element name to match
         * @return the text parsed as an int, typically a row or step count
         * @throws java.lang.IllegalStateException If no child carries that name
         * @throws java.lang.NumberFormatException If the text is not a valid int
         */
        public static int getChildValueAsInt(Node parentNode, String childName) {
            String valueStr = getChildValue(parentNode, childName);
            return Integer.parseInt(valueStr);
        }

        /**
         * <p>Reads a node's text as an <code>int</code>
         *
         * @param node element whose child supplies the text
         * @return the text parsed as an int, typically a row or step count
         * @throws java.lang.NumberFormatException If the text is not a valid int
         */
        public static int getValueAsInt(Node node) {
            String valueStr = getValue(node);
            return Integer.parseInt(valueStr);
        }

        /**
         * <p>Reads a child element's text as a <code>long</code>
         *
         * @param parentNode node whose children are searched
         * @param childName element name to match
         * @return the text parsed as a long, typically a timestamp in seconds or a heartbeat span
         * @throws java.lang.IllegalStateException If no child carries that name
         * @throws java.lang.NumberFormatException If the text is not a valid long
         */
        public static long getChildValueAsLong(Node parentNode, String childName) {
            String valueStr = getChildValue(parentNode, childName);
            return Long.parseLong(valueStr);
        }

        /**
         * <p>Reads a node's text as a <code>long</code>
         *
         * @param node element whose child supplies the text
         * @return the text parsed as a long, typically a timestamp in seconds or a heartbeat span
         * @throws java.lang.NumberFormatException If the text is not a valid long
         */
        public static long getValueAsLong(Node node) {
            String valueStr = getValue(node);
            return Long.parseLong(valueStr);
        }

        /**
         * <p>Reads a child element's text as a <code>double</code>, yielding NaN when unparsable
         *
         * @param parentNode node whose children are searched
         * @param childName element name to match
         * @return the text parsed as a double, or NaN if it is not a valid double
         * @throws java.lang.IllegalStateException If no child carries that name
         */
        public static double getChildValueAsDouble(Node parentNode, String childName) {
            String valueStr = getChildValue(parentNode, childName);
            return Util.parseDouble(valueStr);
        }

        /**
         * <p>Reads a node's text as a <code>double</code>, yielding NaN when unparsable
         *
         * @param node element whose child supplies the text
         * @return the text parsed as a double, or NaN if it is not a valid double
         */
        public static double getValueAsDouble(Node node) {
            String valueStr = getValue(node);
            return Util.parseDouble(valueStr);
        }

        /**
         * <p>Reads a child element's text as a boolean
         *
         * @param parentNode node whose children are searched
         * @param childName element name to match
         * @return <code>true</code> for true/on/yes/y/1 (any case), <code>false</code> for anything
         *         else including a missing text
         * @throws java.lang.IllegalStateException If no child carries that name
         */
        public static boolean getChildValueAsBoolean(Node parentNode, String childName) {
            String valueStr = getChildValue(parentNode, childName);
            return Util.parseBoolean(valueStr);
        }

        /**
         * <p>Reads a node's text as a boolean
         *
         * @param node element whose child supplies the text
         * @return <code>true</code> for true/on/yes/y/1 (any case), <code>false</code> for anything
         *         else including a missing text
         */
        public static boolean getValueAsBoolean(Node node) {
            String valueStr = getValue(node);
            return Util.parseBoolean(valueStr);
        }

        /**
         * <p>Parses an RRD XML document and returns its root element
         *
         * @param inputSource source of the XML text, for example a file or a string reader
         * @return the document element of the parsed document
         * @throws java.io.IOException Thrown if the source cannot be read
         * @throws java.lang.RuntimeException Thrown if the source is not well-formed XML
         */
        public static Element getRootElement(InputSource inputSource) throws IOException {
            try {
                DocumentBuilder builder = SingletonHelper.factory.newDocumentBuilder();
                builder.setErrorHandler(eh);
                Document doc = builder.parse(inputSource);
                return doc.getDocumentElement();
            } catch (ParserConfigurationException | SAXException e) {
                throw new RuntimeException(e.getMessage(), e);
            }
        }

        /**
         * <p>Parses RRD XML held in a string and returns its root element
         *
         * @param xmlString the XML text
         * @return the document element of the parsed document
         * @throws java.io.IOException Thrown if the string cannot be read
         * @throws java.lang.RuntimeException Thrown if the string is not well-formed XML
         */
        public static Element getRootElement(String xmlString) throws IOException {
            return getRootElement(new InputSource(new StringReader(xmlString)));
        }

        /**
         * <p>Parses an RRD XML file, read as UTF-8, and returns its root element
         *
         * @param xmlFile file holding the XML text
         * @return the document element of the parsed document
         * @throws java.io.IOException Thrown if the file cannot be opened or read
         * @throws java.lang.RuntimeException Thrown if the file is not well-formed XML
         */
        public static Element getRootElement(File xmlFile) throws IOException {
            try (Reader reader =
                    new InputStreamReader(new FileInputStream(xmlFile), StandardCharsets.UTF_8)) {
                return getRootElement(new InputSource(reader));
            }
        }
    }

    /** <p>When the previous lap of the timer ended. */
    private static long lastLap = System.currentTimeMillis();

    /**
     * <p>Function used for debugging purposes and performance bottlenecks detection. Probably of no
     * use for end users of Rrd4j.
     *
     * @return String representing time in seconds since last <code>getLapTime()</code> method call.
     */
    public static String getLapTime() {
        long newLap = System.currentTimeMillis();
        double seconds = (newLap - lastLap) / 1000.0;
        lastLap = newLap;
        return "[" + seconds + " sec]";
    }

    /**
     * <p>Returns the root directory of the Rrd4j distribution. Useful in some demo applications,
     * probably of no use anywhere else.
     *
     * <p>The function assumes that all Rrd4j .class files are placed under the &lt;root&gt;/classes
     * subdirectory and that all jars (libraries) are placed in the &lt;root&gt;/lib subdirectory
     * (the original Rrd4j directory structure).
     *
     * @return absolute path to Rrd4j's home directory
     */
    public static String getRrd4jHomeDirectory() {
        String homedir = null;
        try {
            String className = Util.class.getName().replace('.', '/');
            URI uri = Util.class.getResource("/" + className + ".class").toURI();
            if ("file".equals(uri.getScheme())) {
                homedir = Paths.get(uri).toString();
            } else if ("jar".equals(uri.getScheme())) {
                // JarURLConnection doesn't open the JAR
                JarURLConnection connection = (JarURLConnection) uri.toURL().openConnection();
                homedir = connection.getJarFileURL().getFile();
            }
        } catch (URISyntaxException | IOException e) { /* ignored */ }
        if (homedir != null) {
            return Paths.get(homedir).toAbsolutePath().toString();
        } else {
            return null;
        }
    }

    /**
     * <p>Compares two doubles but treats all NaNs as equal. In Java (by default) Double.NaN ==
     * Double.NaN always returns <code>false</code>
     *
     * @param x the first value
     * @param y the second value
     * @return <code>true</code> if x and y are both equal to Double.NaN, or if x == y. <code>false
     *         </code> otherwise
     */
    public static boolean equal(double x, double y) {
        return (Double.isNaN(x) && Double.isNaN(y)) || (x == y);
    }

    /**
     * <p>Returns canonical file path for the given file path
     *
     * @param path Absolute or relative file path
     * @return Canonical file path
     * @throws java.io.IOException Thrown if canonical file path could not be resolved
     */
    public static String getCanonicalPath(String path) throws IOException {
        return Paths.get(path).toRealPath().toString();
    }

    /**
     * <p>Returns last modification time for the given file.
     *
     * @param file File object representing file on the disk
     * @return Last modification time in seconds (without milliseconds)
     * @deprecated use #getLastModifiedTime, that can throws exceptions if needed
     */
    @Deprecated
    public static long getLastModified(String file) {
        try {
            return Files.getLastModifiedTime(Paths.get(file)).to(TimeUnit.SECONDS);
        } catch (IOException e) {
            // For compatibility with old API
            return 0;
        }
    }

    /**
     * <p>Returns last modification time for the given file.
     *
     * @param file File object representing file on the disk
     * @return Last modification time in seconds (without milliseconds)
     * @throws IOException Thrown if the file cannot be read or the path cannot be resolved
     */
    public static long getLastModifiedTime(String file) throws IOException {
        return Files.getLastModifiedTime(Paths.get(file)).to(TimeUnit.SECONDS);
    }

    /**
     * <p>Checks if the file with the given file name exists
     *
     * @param filename File name
     * @return <code>true</code> if file exists, <code>false</code> otherwise
     */
    public static boolean fileExists(String filename) {
        return Files.exists(Paths.get(filename));
    }

    /**
     * <p>Finds max value for an array of doubles (NaNs are ignored). If all values in the array are
     * NaNs, NaN is returned.
     *
     * @param values Array of double values
     * @return max value in the array (NaNs are ignored)
     */
    public static double max(double[] values) {
        double max = Double.NaN;
        for (double value : values) {
            max = Util.max(max, value);
        }
        return max;
    }

    /**
     * <p>Finds min value for an array of doubles (NaNs are ignored). If all values in the array are
     * NaNs, NaN is returned.
     *
     * @param values Array of double values
     * @return min value in the array (NaNs are ignored)
     */
    public static double min(double[] values) {
        double min = Double.NaN;
        for (double value : values) {
            min = Util.min(min, value);
        }
        return min;
    }

    /**
     * <p>Equivalent of the C-style sprintf function.
     *
     * @param l a {@link java.util.Locale} object.
     * @param format Format string
     * @param args Arbitrary list of arguments
     * @return Formatted string
     */
    public static String sprintf(Locale l, String format, Object... args) {
        String fmt = SPRINTF_PATTERN.matcher(format).replaceAll("$1%$2$3");
        return String.format(l, fmt, args);
    }
}
