package net.i2p.router.sybil;

import java.io.BufferedInputStream;
import java.io.BufferedReader;
import java.io.File;
import java.io.FileInputStream;
import java.io.IOException;
import java.io.InputStreamReader;
import java.io.OutputStreamWriter;
import java.io.Writer;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.zip.GZIPInputStream;
import java.util.zip.GZIPOutputStream;
import net.i2p.I2PAppContext;
import net.i2p.app.ClientApp;
import net.i2p.app.ClientAppManager;
import net.i2p.data.DataFormatException;
import net.i2p.data.DataHelper;
import net.i2p.data.Hash;
import net.i2p.router.Blocklist;
import net.i2p.update.UpdateManager;
import net.i2p.update.UpdateType;
import net.i2p.util.FileSuffixFilter;
import net.i2p.util.Log;
import net.i2p.util.SecureDirectory;
import net.i2p.util.SecureFileOutputStream;

/**
 * <p>Store and retrieve analysis files from disk.
 * Each file is named with a timestamp.
 *
 * @since 0.9.38
 */
public class PersistSybil {

    /** <p>The router the analysis runs on. */
    private final I2PAppContext _context;
    /** <p>Logger for this class. */
    private final Log _log;

    /** <p>Directory the analysis data is kept in, under the log directory. */
    private static final String SDIR = "sybil-analysis";
    /** <p>Subdirectory the result files are written to. */
    private static final String DIR = SDIR + "/results";
    /** <p>Start of a result file name. */
    private static final String PFX = "sybil-";
    /** <p>End of a result file name. */
    private static final String SFX = ".txt.gz";
    /** <p>File naming the routers blocked as sybils. */
    private static final String BLOCKLIST_SYBIL_FILE = "blocklist-sybil.txt";

    /**
     * <p>Create a new PersistSybil instance.
     *
     * @param ctx the router context
     */
    public PersistSybil(I2PAppContext ctx) {
        _context = ctx;
        _log = ctx.logManager().getLog(PersistSybil.class);
    }

    /**
     * <p>Store each entry.
     *
     * @param date the timestamp for the file
     * @param entries each one should be "entry" at the root
     * @throws IOException if an I/O error occurs
     */
    public synchronized void store(long date, Map<Hash, Points> entries) throws IOException {
        File dir = new SecureDirectory(_context.getLogDir(), DIR);
        if (!dir.exists())
            dir.mkdirs();
        File file = new File(dir, PFX + date + SFX);
        StringBuilder buf = new StringBuilder(128);
        try (Writer out = new OutputStreamWriter(new GZIPOutputStream(new SecureFileOutputStream(file)), StandardCharsets.UTF_8)) {
            out.write("# Format (one per line)\n");
            out.write("# Base64 router hash:total points%points:reason%points:reason ...\n");
            for (Map.Entry<Hash, Points> entry : entries.entrySet()) {
                Hash h = entry.getKey();
                Points p = entry.getValue();
                buf.append(h.toBase64()).append(':');
                p.toString(buf);
                buf.append('\n');
                out.append(buf);
                buf.setLength(0);
            }
        }
    }

    /**
     * <p>The list of stored analysis sets, as a time stamp.
     *
     * @return non-null, sorted by updated date, newest first
     */
    public synchronized List<Long> load() {
        File dir = new File(_context.getLogDir(), DIR);
        List<Long> rv = new ArrayList<>();
        File[] files = dir.listFiles(new FileSuffixFilter(PFX, SFX));
        if (files == null)
            return rv;
        for (File file : files) {
            try {
                String name = file.getName();
                long d = Long.parseLong(name.substring(PFX.length(), name.length() - SFX.length()));
                rv.add(Long.valueOf(d));
            } catch (NumberFormatException nfe) { /* ignored */ }
        }
        Collections.sort(rv, Collections.reverseOrder());
        return rv;
    }

    /**
     * <p>Load the analysis for a certain date.
     *
     * @param date the timestamp for the file
     * @return non-null, unsorted
     * @throws IOException if an I/O error occurs
     */
    public synchronized Map<Hash, Points> load(long date) throws IOException {
        File dir = new File(_context.getLogDir(), DIR);
        File file = new File(dir, PFX + date + SFX);
        Map<Hash, Points> rv = new HashMap<>();
        try (BufferedReader in = new BufferedReader(new InputStreamReader(new GZIPInputStream(new BufferedInputStream(new FileInputStream(file))), StandardCharsets.UTF_8))) {
            String line;
            while ((line = in.readLine()) != null) {
                if (line.startsWith("#"))
                    continue;
                int colon = line.indexOf(':');
                if (colon != 44)
                    continue;
                if (line.length() < 46)
                    continue;
                Hash h = new Hash();
                try {
                    h.fromBase64(line.substring(0, 44));
                } catch (DataFormatException dfe) {
                    continue;
                }
                Points p = Points.fromString(line.substring(45));
                if (p == null)
                    continue;
                rv.put(h, p);
            }
        }
        return rv;
    }

    /**
     * <p>Load all the analysis for a certain hash.
     *
     * @param h the hash to load
     * @return non-null, unsorted
     * @throws IOException if an I/O error occurs
     */
    public synchronized Map<Long, Points> load(Hash h) throws IOException {
        String bh = h.toBase64() + ':';
        File dir = new File(_context.getLogDir(), DIR);
        Map<Long, Points> rv = new HashMap<>();
        List<Long> dates = load();
        for (Long date : dates) {
            File file = new File(dir, PFX + date + SFX);
            try (BufferedReader in = new BufferedReader(new InputStreamReader(new GZIPInputStream(new BufferedInputStream(new FileInputStream(file))), StandardCharsets.UTF_8))) {
                String line;
                while ((line = in.readLine()) != null) {
                    if (!line.startsWith(bh))
                        continue;
                    if (line.length() < 46)
                        continue;
                    Points p = Points.fromString(line.substring(45));
                    if (p == null)
                        continue;
                    rv.put(date, p);
                }
            }
        }
        return rv;
    }

    /**
     * <p>Remove all files older than configured threshold
     * Inline for now, thread later if necessary.
     *
     * @since 0.9.41
     */
    public synchronized void removeOld() {
        // if we don't have a console, don't keep too many
        long removeTime = Analysis.SHORT_REMOVE_TIME;
        ClientAppManager cmgr = _context.clientAppManager();
        if (cmgr != null) {
            ClientApp console = cmgr.getRegisteredApp("console");
            if (console != null)
                removeTime = Analysis.DEFAULT_REMOVE_TIME;
        }
        long age = _context.getProperty(Analysis.PROP_REMOVETIME, removeTime);
        // 0 means never delete
        if (age <= 0)
            return;
        long freq2 = 2 * _context.getProperty(Analysis.PROP_FREQUENCY, Analysis.DEFAULT_FREQUENCY);
        if (age < freq2)
            age = freq2;
        if (age < 60*1000)
            return;
        long cutoff = _context.clock().now() - age;
        File dir = new File(_context.getLogDir(), DIR);
        File[] files = dir.listFiles(new FileSuffixFilter(PFX, SFX));
        if (files == null)
            return;
        int deleted = 0;
        for (File file : files) {
            try {
                String name = file.getName();
                long d = Long.parseLong(name.substring(PFX.length(), name.length() - SFX.length()));
                if (d < cutoff) {
                    if (file.delete())
                        deleted++;
                    else if (_log.shouldWarn())
                        _log.warn("Failed to delete: " + file);
                }
            } catch (NumberFormatException nfe) { /* ignored */ }
        }
        if (deleted > 0 && _log.shouldWarn())
            _log.warn("Deleted " + deleted + " old analysis files");
    }


    /**
     * <p>Delete the file for a particular date.
     *
     * @param date the timestamp for the file
     * @return true if the file was deleted
     */
    public synchronized boolean delete(long date) {
        File dir = new File(_context.getLogDir(), DIR);
        File file = new File(dir, PFX + date + SFX);
        return file.delete();
    }

    /**
     * <p>Get the blocklist path.
     *
     * @return the blocklist file
     * @since 0.9.57
     */
    public File getBlocklistFile() {
        File f = new File(_context.getLogDir(), SDIR);
        return new File(f, BLOCKLIST_SYBIL_FILE);
    }

    /**
     * <p>Delete the blocklist.
     *
     * @since 0.9.63+
     */
    public void deleteBlocklistFile() {
        File blocklistFile = getBlocklistFile();
        if (blocklistFile.exists()) {
            boolean deleted = blocklistFile.delete();
            if (deleted) {
                System.out.println("Successfully deleted sybil blocklist file: " + blocklistFile);
            } else {
                if (_log.shouldWarn())
                    _log.warn("Failed to delete sybil blocklist file:  " + blocklistFile);
            }
        } else {
            if (_log.shouldWarn())
                _log.warn("Cannot delete non-existent sybil blocklist file: " + blocklistFile);
        }
    }

    /**
     * <p>Read the blocklist.
     *
     * @return map of ip or hash to expiration (ms), or null on failure
     * @since 0.9.50
     */
    Map<String, Long> readBlocklist() {
        File f = getBlocklistFile();
        Map<String, Long> rv = readBlocklist(f);
        if (rv != null)
            notifyVersion(f.lastModified());
        return rv;
    }

    /**
     * <p>Read the blocklist.
     *
     * @param blFile the blocklist file to read
     * @return map of ip or hash to expiration (ms), or null on failure
     * @since 0.9.50
     */
    private synchronized Map<String, Long> readBlocklist(File blFile) {
        Map<String, Long> rv = null;
        if (blFile.exists()) {
            try (BufferedReader br = new BufferedReader(new InputStreamReader(
                        new BufferedInputStream(new FileInputStream(blFile)), StandardCharsets.UTF_8))) {
                rv = new HashMap<>();
                String buf = null;
                long now = _context.clock().now() + 5*60*1000L;
                while ((buf = br.readLine()) != null) {
                    int index = buf.indexOf('#');
                    if (index == 0)
                        continue;
                    String[] ss = DataHelper.split(buf, ",", 2);
                    if (ss.length != 2)
                        continue;
                    try {
                        long exp = Long.parseLong(ss[1]);
                        if (exp < now)
                            continue;
                        rv.put(ss[0], Long.valueOf(exp));
                    } catch (NumberFormatException nfe) { /* ignored */ }
                }
            } catch (IOException ioe) {
                if (_log.shouldWarn())
                    _log.warn("Reading blocklist file failed -> Starting with no entries" +
                              " * File: " + blFile + Log.errorWords(ioe));
            }
        }
        return rv;
    }

    /**
     * <p>Write the blocklist.
     * The format is different than other blocklists because we include an expiration.
     * Format: One per line: ip or hash,expiration time (ms).
     *
     * @param blocks non-empty, will be merged with existing entries
     * @param blockUntil the expiration time in ms
     * @since 0.9.50
     */
    synchronized void storeBlocklist(Set<String> blocks, long blockUntil) {
        File dir = new SecureDirectory(_context.getLogDir(), SDIR);
        if (!dir.exists())
            dir.mkdirs();
        File blFile = new File(dir, BLOCKLIST_SYBIL_FILE);
        Map<String, Long> map = readBlocklist(blFile);
        if (map == null)
            map = new HashMap<>();
        Long until = Long.valueOf(blockUntil);
        for (String s : blocks) {
            Long old = map.put(s, until);
            if (old != null && old.longValue() > blockUntil) {
                // unlikely
                map.put(s, old);
            }
        }
        try (Writer out = new OutputStreamWriter(new SecureFileOutputStream(blFile), StandardCharsets.UTF_8)) {
            out.write("# Format (one per line)\n");
            out.write("# IP or Base64 router hash,expiration (ms)\n");
            for (Map.Entry<String, Long> e : map.entrySet()) {
                out.write(e.getKey());
                out.write(',');
                out.write(e.getValue().toString());
                out.write('\n');
            }
            notifyVersion(_context.clock().now());
        } catch (IOException ioe) {
            if (_log.shouldWarn())
                _log.warn("Writing blocklist file failed -> Trying again on next save" +
                          " * File: " + blFile + Log.errorWords(ioe));
        }
    }

    /**
     * <p>Notify the update manager of a new blocklist version.
     *
     * @param v the newly installed blocklist version number
     * @since 0.9.50
     */
    private void notifyVersion(long v) {
        ClientAppManager cmgr = _context.clientAppManager();
        if (cmgr != null) {
            UpdateManager umgr = (UpdateManager) cmgr.getRegisteredApp(UpdateManager.APP_NAME);
            if (umgr != null)
                umgr.notifyInstalled(UpdateType.BLOCKLIST, Blocklist.ID_SYBIL, Long.toString(v));
        }
    }

}
