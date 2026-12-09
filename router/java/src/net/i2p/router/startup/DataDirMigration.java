package net.i2p.router.startup;

import java.io.BufferedReader;
import java.io.BufferedWriter;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStreamReader;
import java.io.OutputStreamWriter;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;

import net.i2p.I2PAppContext;
import net.i2p.client.I2PClient;
import net.i2p.client.I2PClientFactory;
import net.i2p.client.I2PSessionException;
import net.i2p.data.DataFormatException;
import net.i2p.data.Destination;
import net.i2p.data.PrivateKey;
import net.i2p.data.PrivateKeyFile;
import net.i2p.data.SigningPrivateKey;
import net.i2p.router.KeyManager;
import net.i2p.util.FileUtil;
import net.i2p.util.Log;
import net.i2p.util.MigrationNotices;
import net.i2p.util.SecureDirectory;
import net.i2p.util.SecureFileOutputStream;

/**
 * The one-time pass that puts the data directory's files into directories of
 * their own: the private key files under <code>PrivateKeys/</code>, the log files
 * under <code>logs/</code>. A long-running installation has both loose in the
 * data directory, mixed in with the config files and the netDb, and the router
 * now reads and writes them in the new places, so an upgraded router would come
 * up with no keys and no log history until this pass moves them.
 *
 * <p>It runs once per installation, gated by the {@link #PROP_LAYOUT} property it
 * writes, and it runs before the event log is opened and before the client
 * applications load their configs - both of which read files the pass moves.
 *
 * <p>Only files in the default location move. A key file kept somewhere else,
 * named by an absolute path outside the data directory, is left exactly where its
 * owner put it, and so is the config value that names it. A key file is only
 * moved once it is confirmed to be one, by parsing it as a
 * {@link PrivateKeyFile}, so a <code>.dat</code> file in some other format is
 * never touched.
 *
 * @since 0.9.72+
 */
public class DataDirMigration {

    /**
     * Config key recording the data-directory layout this router last wrote. The
     * pass runs only when the stored value is below {@link #LAYOUT_VERSION}.
     */
    public static final String PROP_LAYOUT = "router.dataDirLayout";

    /**
     * The layout this build uses: keys under <code>PrivateKeys/</code>, logs under
     * <code>logs/</code>.
     */
    public static final int LAYOUT_VERSION = 1;

    /**
     * Config keys whose value names a private key file. A value that is a bare
     * name needs no rewrite - the key directory supplies the directory - but an
     * absolute value that pointed into the data directory does.
     */
    static final String[] KEY_FILE_PROPS = {"privKeyFile", "option.altPrivKeyFile"};

    /**
     * The directory the deleted-destination key backups used, and what it is called
     * under the key directory.
     */
    static final String KEY_BACKUP_OLD_DIR = "i2ptunnel-keyBackup";

    /**
     * The directory the router's own key mirror used: four files that are
     * byte-for-byte inside {@link CreateRouterInfoJob#KEYS2_FILENAME}. Nothing reads
     * it any more, so the pass removes it.
     */
    static final String KEY_MIRROR_DIR = "keyBackup";

    /** The files of that mirror, by the names the router wrote them under. */
    static final String[] KEY_MIRROR_FILES = {
        "privateEncryption.key", "publicEncryption.key",
        "privateSigning.key", "publicSigning.key",
    };

    /**
     * Log files that used to sit in the data directory, and what they are called
     * in the log directory.
     */
    static final String[][] LOG_FILES = {
        {"eventlog.txt", "eventlog.txt"},
        {"wrapper.log", "wrapper.log"},
    };

    /**
     * The ban log's directory, moved whole under the log directory.
     */
    static final String BAN_DIR = "sessionbans";

    /**
     * The directory the tunnel access filters' recorder and list files used, moved
     * whole under the log directory beside the filters themselves.
     */
    static final String ACCESS_LOG_DIR = "accesslogs";

    /**
     * The tunnel filter's sybil analysis output, moved whole under the log
     * directory beside the logs it is derived from.
     */
    static final String SYBIL_DIR = "sybil-analysis";

    /**
     * Directories that used to sit in the data directory and move whole under the
     * log directory: the session ban log, the tunnel access filters and the
     * destination lists those filters record.
     */
    static final String[] LOG_DIRS = {BAN_DIR, I2PAppContext.FILTER_DIR_NAME, ACCESS_LOG_DIR, SYBIL_DIR};

    /**
     * The addressbook's log: the file used to sit in the addressbook directory and
     * the config key that named it.
     */
    static final String ADDRESSBOOK_DIR = "addressbook";
    /** Config key in the addressbook config naming its log file. */
    static final String ADDRESSBOOK_LOG_PROP = "log";
    /** The addressbook log's old name, in the addressbook directory. */
    static final String ADDRESSBOOK_OLD_LOG = "log.txt";
    /** The addressbook log's name in the log directory. */
    static final String ADDRESSBOOK_NEW_LOG = "addressbook.log";

    private final I2PAppContext _ctx;
    private final Log _log;
    /** The data directory the loose files sit in. */
    private final File _dataDir;
    /** Where the router keeps its egress files, including its own key file. */
    private final File _routerDir;
    /** Where the key files go. */
    private final File _keyDir;
    /** Where the log files go. */
    private final File _logDir;
    /** Names of the key files moved, in the order they were moved. */
    private final List<String> _movedKeys = new ArrayList<>(16);
    /** Names of the log files moved. */
    private final List<String> _movedLogs = new ArrayList<>(8);
    /** Number of directories moved whole. */
    private int _movedDirs;
    /** Number of directories removed as redundant. */
    private int _removedDirs;
    /** Number of config files whose key-file value was rewritten. */
    private int _rewritten;
    /** Number of files whose absolute path references were rewritten. */
    private int _rewrittenPaths;

    /**
     * Works against the directories of one context.
     *
     * @param ctx the context whose directories are reorganized
     */
    DataDirMigration(I2PAppContext ctx) {
        _ctx = ctx;
        _log = ctx.logManager().getLog(DataDirMigration.class);
        _dataDir = ctx.getConfigDir();
        _routerDir = ctx.getRouterDir();
        _keyDir = ctx.getKeyDir();
        _logDir = ctx.getLogDir();
    }

    /**
     * Run the pass unless this installation already has the current layout.
     *
     * @param ctx the context whose directories are reorganized
     * @return true if the pass ran, so the caller must record the layout version
     */
    public static boolean migrate(I2PAppContext ctx) {
        if (!needed(ctx.getProperty(PROP_LAYOUT, 0))) {return false;}
        new DataDirMigration(ctx).run();
        return true;
    }

    /**
     * Whether the pass still has to run for an installation that recorded the given
     * layout version. A version of zero means the installation has never recorded
     * one, which is every installation predating the split directories.
     *
     * @param version the recorded layout, 0 if none was ever recorded
     * @return true if the pass must run
     */
    static boolean needed(int version) {
        return version < LAYOUT_VERSION;
    }

    /**
     * Move everything, then report what moved.
     */
    private void run() {
        restoreRouterKeysFile();
        moveKeyFiles();
        rewriteKeyPaths();
        removeKeyMirror();
        moveKeyBackupDir();
        moveKeystoreDir();
        moveLogFiles();
        rewritePathRefs();
        moveAddressbookLog();
        report();
    }

    /**
     * Put the router's own key file back in the router directory. A build between
     * the key directory's introduction and this one moved it into the key directory;
     * the router reads it before anything else is in place, and
     * {@link CreateRouterInfoJob#keysFile(I2PAppContext)} looks in the router
     * directory first, so it goes back beside <code>router.info</code>.
     */
    private void restoreRouterKeysFile() {
        File moved = new File(_keyDir, CreateRouterInfoJob.KEYS2_FILENAME);
        if (!moved.isFile()) {return;}
        File active = new File(_routerDir, CreateRouterInfoJob.KEYS2_FILENAME);
        if (active.isFile()) {return;}
        if (move(moved, active) && _log.shouldInfo())
            _log.info("Router key file moved back to the router directory -> " +
                      "It is read before the key directory is open" +
                      "\n* File: " + CreateRouterInfoJob.KEYS2_FILENAME);
    }

    /**
     * Move every private key file loose in the data directory into the key
     * directory. A file is a key file only if it parses as one, which keeps a
     * <code>.dat</code> file in some other format - the transient session keys, for
     * example - where it is. A file the key directory already holds is left alone,
     * so a half-finished pass does not overwrite what it moved on an earlier run.
     * The router's own key file is the exception: it stays in the router directory,
     * where the router reads it before the key directory is open.
     */
    private void moveKeyFiles() {
        File[] files = _dataDir.listFiles();
        if (files == null) {return;}
        I2PClient client = I2PClientFactory.createClient();
        for (File f : files) {
            String name = f.getName();
            if (CreateRouterInfoJob.KEYS2_FILENAME.equals(name)) {continue;}
            if (!name.toLowerCase(Locale.US).endsWith(".dat") || !f.isFile()) {continue;}
            if (!isKeyFile(f, client)) {continue;}
            if (move(f, new File(_keyDir, name))) {_movedKeys.add(name);}
        }
    }

    /**
     * Rewrite the config values that named a moved key file by absolute path, so a
     * value that used to be <code>/home/user/.i2p/harry.dat</code> becomes the name
     * the key directory resolves. Values that were already a bare name need
     * nothing - they resolve in the key directory now.
     */
    private void rewriteKeyPaths() {
        Set<String> moved = new HashSet<>(_movedKeys);
        if (moved.isEmpty()) {return;}
        for (File cf : configFiles(_dataDir)) {
            if (rewriteValues(cf, KEY_FILE_PROPS, moved, _dataDir)) {_rewritten++;}
        }
    }

    /**
     * Remove the router's key mirror: four files that are byte-for-byte inside
     * {@link CreateRouterInfoJob#KEYS2_FILENAME}, written by a router that no longer
     * writes them. Only a directory holding exactly those files is removed, so a
     * directory of that name holding anything else is left for the operator to look
     * at.
     */
    private void removeKeyMirror() {
        File dir = new File(_dataDir, KEY_MIRROR_DIR);
        if (!dir.isDirectory()) {return;}
        File[] files = dir.listFiles();
        if (files == null) {return;}
        for (File f : files) {
            if (!f.isFile() || !isMirrorName(f.getName())) {
                if (_log.shouldInfo())
                    _log.info("Left the old router key mirror in place -> " +
                              "It holds files the router did not write" +
                              "\n* Directory: " + dir.getPath());
                return;
            }
        }
        for (File f : files) {
            if (!f.delete()) {return;}
        }
        if (dir.delete()) {_removedDirs++;}
    }

    /**
     * Whether a file is one the router's key mirror held.
     *
     * @param name the file's name
     * @return true if the mirror wrote a file of that name
     */
    static boolean isMirrorName(String name) {
        for (String n : KEY_MIRROR_FILES) {
            if (n.equals(name)) {return true;}
        }
        return false;
    }

    /**
     * Move the deleted-destination key backups under the key directory, keeping
     * their contents.
     */
    private void moveKeyBackupDir() {
        File from = new File(_dataDir, KEY_BACKUP_OLD_DIR);
        if (!from.isDirectory()) {return;}
        if (move(from, new File(_keyDir, I2PAppContext.KEY_BACKUP_DIR_NAME))) {_movedDirs++;}
    }

    /**
     * Move the Java keystores under the key directory. They hold private keys like
     * the destination key files do, and every reader resolves a bare keystore name
     * through {@link I2PAppContext#keystoreFile(String)}.
     */
    private void moveKeystoreDir() {
        File from = new File(_dataDir, I2PAppContext.KEYSTORE_DIR_NAME);
        if (!from.isDirectory()) {return;}
        if (move(from, new File(_keyDir, I2PAppContext.KEYSTORE_DIR_NAME))) {_movedDirs++;}
    }

    /**
     * Move the log files that used to sit in the data directory into the log
     * directory. The router's own rotating logs are not listed: their filename
     * pattern already puts them there.
     */
    private void moveLogFiles() {
        for (String[] pair : LOG_FILES) {
            File from = new File(_dataDir, pair[0]);
            if (!from.isFile()) {continue;}
            if (move(from, new File(_logDir, pair[1]))) {_movedLogs.add(pair[1]);}
        }
        for (String name : LOG_DIRS) {
            File from = new File(_dataDir, name);
            if (from.isDirectory() && move(from, new File(_logDir, name))) {_movedDirs++;}
        }
    }

    /**
     * Rewrite the absolute paths that named a file under one of the moved
     * directories, so a tunnel config that pointed at
     * <code>/data/filter/webserver.txt</code> points at the new place, a definition
     * line recording to <code>/data/accesslogs/visitors.txt</code> keeps recording
     * beside it, and a tunnel naming its keystore by absolute path finds it under the
     * key directory. Only a path under this data directory matches, so a file the
     * operator put somewhere else stays exactly where it is.
     *
     * <p>The filter definition files themselves are rewritten as well: they are the
     * files that name the recorder and list files, and they are now in the filter
     * directory under the log directory.
     */
    private void rewritePathRefs() {
        List<String[]> prefixes = new ArrayList<>(4);
        for (String name : LOG_DIRS) {
            prefixes.add(new String[] {new File(_dataDir, name).getPath() + File.separator,
                                       new File(_logDir, name).getPath() + File.separator});
        }
        String ksOld = new File(_dataDir, I2PAppContext.KEYSTORE_DIR_NAME).getPath() + File.separator;
        String ksNew = new File(_keyDir, I2PAppContext.KEYSTORE_DIR_NAME).getPath() + File.separator;
        prefixes.add(new String[] {ksOld, ksNew});
        List<File> files = new ArrayList<>(configFiles(_dataDir));
        File[] defs = new File(_logDir, I2PAppContext.FILTER_DIR_NAME).listFiles();
        if (defs != null) {
            for (File f : defs) {
                if (f.isFile()) {files.add(f);}
            }
        }
        for (File f : files) {
            if (rewritePaths(f, prefixes)) {_rewrittenPaths++;}
        }
    }

    /**
     * Move the addressbook's log into the log directory and rewrite the config
     * value that named it, so the page that reads the log and the daemon that
     * writes it both find it in the one place.
     */
    private void moveAddressbookLog() {
        File dir = new File(_dataDir, ADDRESSBOOK_DIR);
        File old = new File(dir, ADDRESSBOOK_OLD_LOG);
        File to = new File(_logDir, ADDRESSBOOK_NEW_LOG);
        if (old.isFile() && move(old, to)) {_movedLogs.add(ADDRESSBOOK_NEW_LOG);}
        File loose = new File(_dataDir, ADDRESSBOOK_NEW_LOG);
        if (loose.isFile() && move(loose, to)) {_movedLogs.add(ADDRESSBOOK_NEW_LOG);}
        if (rewriteValue(new File(dir, "config.txt"), ADDRESSBOOK_LOG_PROP, ADDRESSBOOK_OLD_LOG,
                         ADDRESSBOOK_NEW_LOG)) {
            _rewritten++;
        }
    }

    /**
     * One warning naming what happened, and one status line per moved key file for
     * the tunnel manager's status display, which is where an operator notices a
     * key file has a new home.
     */
    private void report() {
        int keys = _movedKeys.size();
        int logs = _movedLogs.size();
        boolean nothing = keys == 0 && logs == 0 && _movedDirs == 0 &&
                          _removedDirs == 0 && _rewritten == 0 && _rewrittenPaths == 0;
        if (nothing) {return;}
        StringBuilder buf = new StringBuilder(128);
        buf.append("Data directory layout updated -> Files moved into directories of their own")
           .append("\n* Key files: ").append(keys)
           .append(" * Log files: ").append(logs)
           .append(" * Directories moved: ").append(_movedDirs)
           .append(" * Directories removed: ").append(_removedDirs)
           .append("\n* Config files rewritten: ").append(_rewritten)
           .append(" * Files with paths rewritten: ").append(_rewrittenPaths);
        _log.warn(buf.toString());

        String dir = I2PAppContext.KEYS_DIR_NAME + '/';
        for (String name : _movedKeys) {
            MigrationNotices.add("▲ Private key moved to " + dir + name);
        }
        if (keys > MigrationNotices.MAX_NOTICES) {
            MigrationNotices.add("▲ " + (keys - MigrationNotices.MAX_NOTICES) +
                                 " more private keys moved to " + dir);
        }
    }

    /**
     * Move one file or directory, leaving it in place when the destination already
     * exists - the destination existing means an earlier run of this pass, or an
     * installation that already has the file where it belongs.
     *
     * @param from the file or directory to move
     * @param to the destination path
     * @return true if it was moved
     */
    private boolean move(File from, File to) {
        if (to.exists()) {
            if (_log.shouldDebug())
                _log.debug("Leaving " + from.getName() + " in place -> " + to.getPath() + " already exists");
            return false;
        }
        File parent = to.getParentFile();
        if (parent != null && !parent.isDirectory()) {
            SecureDirectory sd = new SecureDirectory(parent.getPath());
            if (!sd.mkdir()) {return false;}
        }
        boolean rv = FileUtil.rename(from, to);
        if (!rv)
            _log.warn("Moving " + from.getName() + " failed -> Destination: " + to.getPath());
        return rv;
    }

    /**
     * The config files the router's applications read: the <code>*.config</code>
     * files in the data directory and in each <code>*.config.d</code> directory
     * beside them.
     *
     * @param dir the data directory to scan
     * @return the config files, empty if none; never null
     */
    static List<File> configFiles(File dir) {
        List<File> rv = new ArrayList<>(24);
        File[] files = dir.listFiles();
        if (files == null) {return rv;}
        for (File f : files) {
            String name = f.getName().toLowerCase(Locale.US);
            if (f.isFile() && name.endsWith(".config")) {
                rv.add(f);
            } else if (f.isDirectory() && name.endsWith(".config.d")) {
                File[] inner = f.listFiles();
                if (inner == null) {continue;}
                for (File g : inner) {
                    if (g.isFile() && g.getName().toLowerCase(Locale.US).endsWith(".config")) {rv.add(g);}
                }
            }
        }
        return rv;
    }

    /**
     * Rewrite the values of the named keys in one config file, replacing a value
     * that resolves to a moved file with that file's bare name. The file is
     * rewritten in place, line by line, so its comments, its key order and its
     * other values survive untouched.
     *
     * @param file the config file, rewritten only if a value changes
     * @param props the config keys whose values may name a key file
     * @param moved the names of the files that moved
     * @param base the directory a relative value is resolved against
     * @return true if the file was rewritten
     */
    static boolean rewriteValues(File file, String[] props, Set<String> moved, File base) {
        return rewrite(file, (key, value) -> {
            for (String prop : props) {
                if (!key.equals(prop) || value.isEmpty()) {continue;}
                File vf = new File(value);
                String name = vf.getName();
                if (value.equals(name) || !moved.contains(name)) {continue;}
                if (vf.isAbsolute() && !base.equals(vf.getParentFile())) {continue;}
                return name;
            }
            return null;
        });
    }

    /**
     * Replace one key's value in one config file, in place, leaving every other
     * line - comments, key order and all - exactly as it was.
     *
     * @param file the config file, rewritten only if the value is present
     * @param key the config key to change
     * @param oldValue the value that marks the line to change
     * @param newValue the value to write
     * @return true if the file was rewritten
     */
    static boolean rewriteValue(File file, String key, String oldValue, String newValue) {
        return rewrite(file, (k, value) -> key.equals(k) && oldValue.equals(value) ? newValue : null);
    }

    /**
     * Decides the replacement for one config line's value.
     */
    interface ValueRewriter {

        /**
         * Decide the replacement for one line, if any.
         *
         * @param key the config key of the line, already trimmed
         * @param value the line's value, already trimmed
         * @return the value to write, or null to leave the line alone
         */
        String rewrite(String key, String value);
    }

    /**
     * Read one config file, apply the rewriter to each <code>key=value</code> line,
     * and write the file back only if something changed.
     *
     * @param file the config file
     * @param rewriter the per-line decision
     * @return true if the file was rewritten
     */
    static boolean rewrite(File file, ValueRewriter rewriter) {
        List<String> lines = readLines(file);
        if (lines == null) {return false;}
        boolean changed = false;
        for (int i = 0; i < lines.size(); i++) {
            String line = lines.get(i);
            int eq = line.indexOf('=');
            if (eq <= 0) {continue;}
            String key = line.substring(0, eq).trim();
            String value = line.substring(eq + 1).trim();
            String repl = rewriter.rewrite(key, value);
            if (repl == null) {continue;}
            lines.set(i, key + '=' + repl);
            changed = true;
        }
        return changed && writeLines(file, lines);
    }

    /**
     * Replace every reference to a moved directory in one file, leaving every line
     * that names no such path exactly as it was. A tunnel config names its filter
     * definition by absolute path, and a definition line names its list or recorder
     * file the same way, so both have to follow the directory they pointed into.
     * Only a path under the data directory is matched, so a file the operator kept
     * somewhere else is never rewritten.
     *
     * @param file the file to rewrite
     * @param prefixes pairs of an old absolute path prefix and its replacement, each
     *                 ending with the file separator
     * @return true if the file was rewritten
     */
    static boolean rewritePaths(File file, List<String[]> prefixes) {
        List<String> lines = readLines(file);
        if (lines == null) {return false;}
        boolean changed = false;
        for (int i = 0; i < lines.size(); i++) {
            String line = lines.get(i);
            String repl = line;
            for (String[] pair : prefixes) {
                if (repl.contains(pair[0])) {repl = repl.replace(pair[0], pair[1]);}
            }
            if (repl.equals(line)) {continue;}
            lines.set(i, repl);
            changed = true;
        }
        return changed && writeLines(file, lines);
    }

    /**
     * Read a text file's lines.
     *
     * @param file the file to read
     * @return its lines, without terminators, or null if it is not a readable file
     */
    static List<String> readLines(File file) {
        if (!file.isFile()) {return null;}
        List<String> lines = new ArrayList<>(64);
        try (BufferedReader r = new BufferedReader(
                 new InputStreamReader(new FileInputStream(file), StandardCharsets.UTF_8))) {
            String line;
            while ((line = r.readLine()) != null) {lines.add(line);}
        } catch (IOException e) {
            return null;
        }
        return lines;
    }

    /**
     * Write a text file's lines back over it, each terminated.
     *
     * @param file the file to write
     * @param lines the lines to write
     * @return true if the file was written
     */
    static boolean writeLines(File file, List<String> lines) {
        try (BufferedWriter w = new BufferedWriter(
                 new OutputStreamWriter(new SecureFileOutputStream(file), StandardCharsets.UTF_8))) {
            for (String line : lines) {
                w.write(line);
                w.newLine();
            }
        } catch (IOException e) {
            return false;
        }
        return true;
    }

    /**
     * Whether a file holds a private key file - a destination, an encryption
     * private key and a signing private key, the format {@link PrivateKeyFile}
     * reads. Parsing alone is not enough: the format is fixed-size, so any file of
     * the right size parses. The file must also be exactly the three structures,
     * with nothing before or after them, which is what a file in some other format
     * - the transient session keys, a scratch file - fails.
     *
     * @param f the file to check
     * @param client the client used to read the file, reused across calls
     * @return true if the file is a private key file
     */
    static boolean isKeyFile(File f, I2PClient client) {
        // A cheap floor, far below the smallest real key file, so a stray small
        // file never reaches the parser
        if (!f.isFile() || f.length() < 128) {return false;}
        try {
            PrivateKeyFile pkf = new PrivateKeyFile(f, client);
            Destination dest = pkf.getDestination();
            PrivateKey pk = pkf.getPrivKey();
            SigningPrivateKey spk = pkf.getSigningPrivKey();
            if (dest == null || pk == null || spk == null) {return false;}
            long size = dest.toByteArray().length + pk.toByteArray().length + spk.toByteArray().length;
            return size == f.length();
        } catch (I2PSessionException e) {
            return false;
        } catch (DataFormatException e) {
            return false;
        } catch (IOException e) {
            return false;
        }
    }

}
