package net.i2p.router.transport;

/**
 * <p>Generates and manages compressed IPv6 geoip database.
 */

import java.io.BufferedInputStream;
import java.io.BufferedOutputStream;
import java.io.BufferedReader;
import java.io.EOFException;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.io.OutputStream;
import java.net.InetAddress;
import java.net.UnknownHostException;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.zip.GZIPInputStream;
import java.util.zip.GZIPOutputStream;
import net.i2p.I2PAppContext;
import net.i2p.data.DataHelper;
import net.i2p.util.Log;

/**
 * <p>Generate compressed geoipv6.dat.gz file, and
 * lookup entries in it.
 * <p>
 * Public only for command line use,
 * not a public API, not for external use.
 */
public class GeoIPv6 {

    /** <p>Utility class. */
    private GeoIPv6() {}

    /** <p>Default GeoIP directory name. */
    private static final String GEOIP_DIR_DEFAULT = "geoip";
    /** <p>Default GeoIPv6 data file name. */
    private static final String GEOIP_FILE_DEFAULT = "geoipv6.dat.gz";
    /** <p>Magic tag of the compressed data file. */
    private static final String MAGIC = "I2PGeoIPv6\0\001\0\0\0\0";
    /** <p>Comment stored in the data file. */
    private static final String COMMENT = "I2P compressed geoipv6 file. See GeoIPv6.java for format.";
    /** <p>Includes magic. */
    private static final int HEADER_LEN = 256;

    /**
     * <p>Lookup search items in the geoip file.
     * See below for format.
     *
     * @param context the I2P app context
     * @param search a sorted array of IPs to search
     * @param codeCache the country code cache
     * @return an array of country codes, same order as the search param,
     *         or a zero-length array on total failure.
     *         Individual array elements will be null for lookup failure of that item.
     */
    public static String[] readGeoIPFile(I2PAppContext context, Long[] search, Map<String, String> codeCache) {
        Log log = context.logManager().getLog(GeoIPv6.class);
        File geoFile = new File(context.getBaseDir(), GEOIP_DIR_DEFAULT);
        geoFile = new File(geoFile, GEOIP_FILE_DEFAULT);
        if (!geoFile.exists()) {
            if (log.shouldWarn())
                log.warn("GeoIP file not found: " + geoFile.getAbsolutePath());
            return new String[0];
        }
        return readGeoIPFile(context, geoFile, search, codeCache, log);
    }

    /**
     * <p>Lookup search items in the geoip file.
     * See below for format.
     *
     * @param context the application context, notified of the data file version
     * @param geoFile the gzip-compressed IPv6 geoip data file to read
     * @param search a sorted array of IPs to search
     * @param codeCache reuses one String per lower-case country code
     * @param log where to log read errors and timing
     * @return an array of country codes, same order as the search param,
     *         or a zero-length array on total failure.
     *         Individual array elements will be null for lookup failure of that item.
     */
    private static String[] readGeoIPFile(I2PAppContext context, File geoFile, Long[] search, Map<String, String> codeCache, Log log) {
        String[] rv = new String[search.length];
        int idx = 0;
        long start = System.currentTimeMillis();
        try (InputStream in = new GZIPInputStream(new BufferedInputStream(new FileInputStream(geoFile)))) {
            GeoIP.notifyVersion(context, "I2Pv6", geoFile.lastModified());
            byte[] magic = new byte[MAGIC.length()];
            DataHelper.read(in, magic);
            if (!DataHelper.eq(magic, DataHelper.getASCII(MAGIC)))
                throw new IOException("Not a IPv6 geoip data file");
            // skip timestamp and comments
            DataHelper.skip(in, (long) HEADER_LEN - MAGIC.length());
            byte[] buf = new byte[18];
            while (idx < search.length) {
                try {
                    DataHelper.read(in, buf);
                } catch (EOFException eofe) {
                    // normal,
                    // we could hit the end before finding everything
                    break;
                }
                long ip1 = readLong(buf, 0);
                long ip2 = readLong(buf, 8);
                while (idx < search.length && search[idx].longValue() < ip1) {
                    idx++;
                }
                while (idx < search.length && search[idx].longValue() >= ip1 && search[idx].longValue() <= ip2) {
                    // written in lower case
                    String lc = new String(buf, 16, 2, StandardCharsets.ISO_8859_1);
                    // replace the new string with the identical one from the cache
                    String cached = codeCache.get(lc);
                    if (cached == null)
                        cached = lc;
                    rv[idx++] = cached;
                }
            }
        } catch (IOException ioe) {
            if (log.shouldError())
                log.error("Error reading GeoIPv6 database file", ioe);
        }

        if (log.shouldInfo())
            log.info("GeoIPv6 processing finished -> Took: " + DataHelper.formatDuration(System.currentTimeMillis() - start));
        return rv;
    }

   /**
    * <p>Read in and parse multiple IPv6 geoip CSV files,
    * merge them, and write out a gzipped binary IPv6 geoip file.
    * <p>
    * Acceptable input formats (IPv6 only). A line starting with <code>#</code> in
    * column 1 is a comment. Quotes and spaces are optional, sorting is not
    * required, and the country code is case-insensitive. This is identical to the
    * format of the MaxMind GeoLite IPv6 file.
    * <table class="doc-table">
    * <caption>The CSV input row, in column order</caption>
    * <thead><tr><th>Column</th><th>Holds</th><th>Used</th></tr></thead>
    * <tbody>
    * <tr><td>1</td><td>range start, as text</td><td>yes</td></tr>
    * <tr><td>2</td><td>range end, as text</td><td>yes</td></tr>
    * <tr><td>3</td><td>range start, as a big integer</td><td>no</td></tr>
    * <tr><td>4</td><td>range end, as a big integer</td><td>no</td></tr>
    * <tr><td>5</td><td>two letter country code</td><td>yes</td></tr>
    * <tr><td>6</td><td>country name</td><td>no</td></tr>
    * </tbody>
    * </table>
    * <p>
    * Example:
    * <pre>
    * "2001:200::", "2001:200:ffff:ffff:ffff:ffff:ffff:ffff", "42540528726795050063891204319802818560", "42540528806023212578155541913346768895", "JP", "Japan"
    * </pre>
    * <table class="doc-table">
    * <caption>The binary output file</caption>
    * <thead><tr><th>Bytes</th><th>Holds</th></tr></thead>
    * <tbody>
    * <tr><td>0-9</td><td>magic number <code>I2PGeoIPv6</code></td></tr>
    * <tr><td>10-11</td><td>version, <code>0x0001</code></td></tr>
    * <tr><td>12-15</td><td>flags, currently 0</td></tr>
    * <tr><td>16-23</td><td>date written, as a long</td></tr>
    * <tr><td>24-255</td><td>comment in UTF-8, then null padding</td></tr>
    * <tr><td>256 onward</td><td>18 byte records: 8 byte range start, 8 byte range
    * end, both a <code>/64</code>, then the two byte country code in lower case
    * ASCII</td></tr>
    * </tbody>
    * </table>
    * <p>
    * The records must be sorted as signed twos complement and must not overlap.
    * <p>
    * SLOW. For preprocessing only!
    *
    * @param inFiles the CSV files to merge, each plain or gzip-compressed
    * @param outFile the merged binary database to write, gzip-compressed
    * @return true if the merged database was written, false on an I/O error
     */
    private static boolean compressGeoIPv6CSVFiles(List<File> inFiles, File outFile) {
        boolean DEBUG = false;
        List<V6Entry> entries = new ArrayList<>(20000);
        for (File geoFile : inFiles) {
            int count = 0;
            try (InputStream rawIn = new BufferedInputStream(new FileInputStream(geoFile));
                 InputStream gzIn = geoFile.getName().endsWith(".gz") ? new GZIPInputStream(rawIn) : rawIn) {
                try (BufferedReader br = new BufferedReader(new InputStreamReader(gzIn, StandardCharsets.ISO_8859_1))) {
                    String buf = null;
                    while ((buf = br.readLine()) != null) {
                        try {
                            if (buf.charAt(0) == '#') {
                                continue;
                            }
                            String[] s = DataHelper.split(buf, ",");
                            String ips1 = s[0].replace("\"", "").trim();
                            String ips2 = s[1].replace("\"", "").trim();
                            byte[] ip1 = InetAddress.getByName(ips1).getAddress();
                            byte[] ip2 = InetAddress.getByName(ips2).getAddress();
                            String country = s[4].replace("\"", "").trim().toLowerCase(Locale.US);
                            entries.add(new V6Entry(ip1, ip2, country));
                            count++;
                        } catch (UnknownHostException uhe) {
                            uhe.printStackTrace();
                        } catch (RuntimeException re) {
                            re.printStackTrace();
                        }
                    }
                    System.err.println("Read " + count + " entries from " + geoFile); // NOSONAR S106 CLI tool
                }
            } catch (IOException ioe) {
                ioe.printStackTrace();
                return false;
            }
        }
        Collections.sort(entries);
        // merge
        V6Entry old = null;
        for (int i = 0; i < entries.size(); i++) {
            V6Entry e = entries.get(i);
            if (DEBUG)
                System.out.println("proc " + e.toString()); // NOSONAR S106 CLI debug output
            if (old != null) {
                if (e.from == old.from && e.to == old.to) {
                    // dup
                    if (DEBUG)
                        System.out.println("remove dup " + e); // NOSONAR S106 CLI debug output
                    entries.remove(i);
                    i--;
                    continue;
                }
                if (e.from <= old.to) {
                    // overlap
                    // truncate old
                    if (e.from < old.to) {
                        V6Entry rewrite = new V6Entry(old.from, e.from - 1, old.cc);
                        if (DEBUG)
                            System.out.println("rewrite old to " + rewrite); // NOSONAR S106 CLI debug output
                        entries.set(i - 1, rewrite);
                    }
                    if (e.to < old.to) {
                        // e inside old, add new after e
                        V6Entry insert = new V6Entry(e.to + 1, old.to, old.cc);
                        if (DEBUG)
                            System.out.println("insert " + insert); // NOSONAR S106 CLI debug output
                        int j = i + 1;
                        while (j < entries.size() && insert.compareTo(entries.get(j)) > 0) {
                            j++;
                        }
                        entries.add(j, insert);
                    }
                }
            }
            old = e;
        }
        try (OutputStream out = new GZIPOutputStream(new BufferedOutputStream(new FileOutputStream(outFile)))) {
            out.write(DataHelper.getASCII(MAGIC));
            writeLong(out, System.currentTimeMillis());
            byte[] comment = DataHelper.getUTF8(COMMENT);
            out.write(comment);
            out.write(new byte[256 - (16 + 8 + comment.length)]);
            for (V6Entry e : entries) {
                writeLong(out, e.from);
                writeLong(out, e.to);
                out.write(DataHelper.getASCII(e.cc));
            }
            System.err.println("Wrote " + entries.size() + " entries to " + outFile); // NOSONAR S106 CLI tool
        } catch (IOException ioe) {
            ioe.printStackTrace();
            return false;
        }
        return true;
    }

    /**
     * <p>Used to temporarily hold, sort, and merge entries before compressing.
     */
    private static class V6Entry implements Comparable<V6Entry> {
        /** <p>First address of the range, as a long. */
        public final long from;
        /** <p>Last address of the range, as a long. */
        public final long to;
        /** <p>Two letter country code of the range. */
        public final String cc;

        /**
         * <p>Builds one range from address bytes.
         *
         * @param f the first address of the range
         * @param t the last address of the range
         * @param c the two letter country code
         */
        public V6Entry(byte[] f, byte[] t, String c) {
            if (f.length != 16 || t.length != 16 || c.length() != 2)
                throw new IllegalArgumentException();
            from = toLong(f);
            to = toLong(t);
            cc = c;
            if (to < from)
                throw new IllegalArgumentException(toString());
        }

        /**
         * <p>Builds one range from long addresses.
         *
         * @param f the first address as a long
         * @param t the last address as a long
         * @param c the two letter country code
         */
        public V6Entry(long f, long t, String c) {
            from = f;
            to = t;
            cc = c;
            if (t < f)
                throw new IllegalArgumentException(toString());
        }

        /** <p>Two's complement. */
        public int compareTo(V6Entry r) {
            if (from < r.from) return -1;
            if (r.from < from) return 1;
            if (to < r.to) return -1;
            if (r.to < to) return 1;
            return 0;
        }

        @Override
        public int hashCode() { return (((int) from) ^ ((int) to)) ^ (cc != null ? cc.hashCode() : 0); }

        @Override
        public boolean equals(Object o) { return (o instanceof V6Entry) && compareTo((V6Entry)o) == 0; }

        @Override
        public String toString() {
                return "0x" + Long.toHexString(from) + " -> 0x" + Long.toHexString(to) + " : " + cc;
        }
    }

    /**
     * <p>Converts an address to a long.
     *
     * @param ip the address bytes
     * @return the address as a long
     */
    private static long toLong(byte[] ip) {
        long rv = 0;
        for (int i = 0; i < 8; i++)
            rv |= (ip[i] & 0xffL) << ((7-i)*8);
        return rv;
    }

    /**
     * <p>Like {@link net.i2p.data.DataHelper#writeLong} but allows negative values.
     *
     * @param rawStream where to write the eight big-endian bytes
     * @param value the value to write, negative allowed
     * @throws IOException if the stream write fails
     */
    private static void writeLong(OutputStream rawStream, long value) throws IOException {
        for (int i = 56; i >= 0; i -= 8) {
            byte cur = (byte) (value >> i);
            rawStream.write(cur);
        }
    }

    /**
     * <p>Like {@link net.i2p.data.DataHelper#readLong} but allows negative values.
     *
     * @param src the bytes to read eight big-endian bytes from
     * @param offset index of the first byte to read
     * @return the decoded value, negative when the high bit is set
     */
    private static long readLong(byte[] src, int offset) {
        long rv = 0;
        int limit = offset + 8;
        for (int i = offset; i < limit; i++) {
            rv <<= 8;
            rv |= src[i] & 0xFF;
        }
        return rv;
    }

    /**
     * <p>Merge and compress CSV files to I2P compressed format
     * <p>
     * GeoIPv6 infile1.csv[.gz] [infile2.csv[.gz]...] outfile.dat.gz
     * <p>
     * Used to create the file for distribution, do not comment out.
     * @param args command line arguments
     */
    public static void main(String[] args) {
        if (args.length < 2) {
            System.err.println("Usage: GeoIPv6 infile1.csv [infile2.csv...] outfile.dat.gz"); // NOSONAR S106 CLI output
            System.exit(1);
        }
        List<File> infiles = new ArrayList<>();
        for (int i = 0; i < args.length - 1; i++) {
            infiles.add(new File(args[i]));
        }
        File outfile = new File(args[args.length - 1]);
        boolean success = compressGeoIPv6CSVFiles(infiles, outfile);
        if (!success) {
            System.err.println("Failed"); // NOSONAR S106 CLI output
            System.exit(1);
        }
        // readback for testing
        readGeoIPFile(I2PAppContext.getGlobalContext(), outfile, new Long[] { Long.MAX_VALUE },
                      Collections.<String, String> emptyMap(), new Log(GeoIPv6.class));
    }
}
