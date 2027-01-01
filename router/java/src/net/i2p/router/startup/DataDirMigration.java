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
import java.nio.file.Files;
import java.nio.file.attribute.PosixFilePermission;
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
 * <p>The one-time pass that puts the data directory's files into directories of
 * their own: the private key files under <code>PrivateKeys/</code>, the log files
 * under <code>logs/</code>, the address books and the naming-service database under
 * <code>addressbook/</code>, the regenerable caches under <code>cache/</code>, the
 * fetched feed files under <code>feed/</code>, the HTTP blocklists under
 * <code>httpblock/</code> and the process files under <code>run/</code>. A
 * long-running installation has all of them loose in the
 * data directory, mixed in with the config files and the netDb, and the router now
 * reads and writes them in the new places, so an upgraded router would come up with
 * no keys, no log history and an empty cache until this pass moves them.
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
     * <p>Config key recording the data-directory layout this router last wrote. The
     * pass runs only when the stored value is below {@link #LAYOUT_VERSION}.
     */
    public static final String PROP_LAYOUT = "router.dataDirLayout";

    /**
     * <p>The layout this build uses: keys under <code>PrivateKeys/</code>, logs under
     * <code>logs/</code>, address books under <code>addressbook/</code>, caches under
     * <code>cache/</code>, feed files under <code>feed/</code>, the HTTP blocklists
     * under <code>httpblock/</code>, the process files under <code>run/</code> and the
     * router's own identity under <code>routerId/</code>.
     */
    public static final int LAYOUT_VERSION = 2;

    /**
     * <p>Config keys whose value names a private key file. A value that is a bare
     * name needs no rewrite - the key directory supplies the directory - but an
     * absolute value that pointed into the data directory does.
     */
    static final String[] KEY_FILE_PROPS = {"privKeyFile", "option.altPrivKeyFile"};

    /**
     * <p>The directory the deleted-destination key backups used, and what it is called
     * under the key directory.
     */
    static final String KEY_BACKUP_OLD_DIR = "i2ptunnel-keyBackup";

    /**
     * <p>The directory the router's own key mirror used: four files that are
     * byte-for-byte inside {@link CreateRouterInfoJob#KEYS2_FILENAME}. Nothing reads
     * it any more, so the pass removes it.
     */
    static final String KEY_MIRROR_DIR = "keyBackup";

    /** <p>The files of that mirror, by the names the router wrote them under. */
    static final String[] KEY_MIRROR_FILES = {
        "privateEncryption.key", "publicEncryption.key",
        "privateSigning.key", "publicSigning.key",
    };

    /**
     * <p>The name the service wrapper writes its own log under, and the prefix of its
     * rotations. The wrapper holds this file open for the whole run, so it is the one
     * log file the pass must never move out from under a running wrapper.
     */
    static final String WRAPPER_LOG_PREFIX = "wrapper.log";

    /**
     * <p>Log files that used to sit in the data directory, and what they are called
     * in the log directory. The wrapper's own rotations go with the log they are
     * rotations of - the wrapper writes its rotations beside the file it rotates,
     * and that file is now in the log directory.
     */
    static final String[][] LOG_FILES = {
        {"eventlog.txt", "eventlog.txt"},
        {"wrapper.log", "wrapper.log"},
        {"wrapper.log.1", "wrapper.log.1"},
        {"wrapper.log.2", "wrapper.log.2"},
        {"wrapper.log.3", "wrapper.log.3"},
    };

    /**
     * <p>The ban log's directory, moved whole under the log directory.
     */
    static final String BAN_DIR = "sessionbans";

    /**
     * <p>The directory the tunnel access filters' recorder and list files used, moved
     * whole under the log directory beside the filters themselves.
     */
    static final String ACCESS_LOG_DIR = "accesslogs";

    /**
     * <p>The tunnel filter's sybil analysis output, moved whole under the log
     * directory beside the logs it is derived from.
     */
    static final String SYBIL_DIR = "sybil-analysis";

    /**
     * <p>Directories that used to sit in the data directory and move whole under the
     * log directory: the session ban log, the tunnel access filters and the
     * destination lists those filters record.
     */
    static final String[] LOG_DIRS = {BAN_DIR, I2PAppContext.FILTER_DIR_NAME, ACCESS_LOG_DIR, SYBIL_DIR};

    /**
     * <p>The addressbook's log: the file used to sit in the addressbook directory and
     * the config key that named it.
     */
    static final String ADDRESSBOOK_DIR = I2PAppContext.ADDRESSBOOK_DIR_NAME;
    /** <p>Config key in the addressbook config naming its log file. */
    static final String ADDRESSBOOK_LOG_PROP = "log";
    /** <p>The addressbook log's old name, in the addressbook directory. */
    static final String ADDRESSBOOK_OLD_LOG = "log.txt";
    /** <p>The addressbook log's name in the log directory. */
    static final String ADDRESSBOOK_NEW_LOG = "addressbook.log";

    /**
     * <p>The addressbook's own files that used to sit loose in the data directory: the
     * database the naming service writes, and the three address books the config
     * reached with a <code>../</code>.
     */
    static final String[] ADDRESSBOOK_FILES = {
        "hostsdb.blockfile", "hosts.txt", "userhosts.txt", "privatehosts.txt",
    };

    /**
     * <p>The addressbook config keys that named those books, with the name each one
     * uses now that the books sit in the addressbook directory itself.
     */
    static final String[][] ADDRESSBOOK_BOOK_PROPS = {
        {"router_addressbook", "hosts.txt"},
        {"master_addressbook", "userhosts.txt"},
        {"private_addressbook", "privatehosts.txt"},
    };

    /**
     * <p>The router's own regenerable caches that used to sit loose in the data
     * directory: the reverse DNS cache and the blinded build cache. Named here as the
     * writers name them - the writers live in modules this one does not link against.
     */
    static final String[] CACHE_FILES = {
        "rdnscache.txt", "router.blindcache.dat",
    };

    /**
     * <p>The graphs' round-robin database directory, moved whole under the cache
     * directory.
     */
    static final String RRD_DIR = "rrd";

    /**
     * <p>The console's news feed, and the router blocklist the same signed feed carries,
     * moved out of the data directory's <code>docs/</code> - which held nothing but
     * fetched feed files - into the feed directory by the names the fetcher and
     * {@code net.i2p.router.Blocklist} now use.
     */
    static final String[][] FEED_FILES = {
        {"docs/news.xml", "news.xml"},
        {"docs/feed/blocklist/blocklist.txt", "blocklist.txt"},
    };

    /** <p>The fetched news archive's old directory, and its name under the cache directory. */
    static final String NEWS_ARCHIVE_OLD_DIR = "docs/feed/news";
    /** <p>The fetched news archive's name under the cache directory. */
    static final String NEWS_ARCHIVE_NEW_DIR = "news";

    /**
     * <p>The directories the feed moves leave behind, deepest first. Only an empty one
     * is removed, so an operator's own file under <code>docs/</code> keeps the
     * directory it sits in.
     */
    static final String[] DOCS_DIRS = {"docs/feed/blocklist", "docs/feed", "docs"};

    /**
     * <p>The process files that used to sit loose in the data directory: the launcher's
     * pid, status, anchor and command files, the JVM pid file an install may ask the
     * wrapper for, and the router's own ping file. They describe a running process
     * rather than the installation, so they go in the run directory, which the
     * launcher script and the wrapper configuration are pointed at as well.
     */
    static final String[] RUN_FILES = {
        "i2p.pid", "i2p.status", "i2p.java.status", "i2p.anchor", "i2p.command", "router.ping",
        "routerjvm.pid",
    };

    /**
     * <p>The process file the wrapper writes first and the launcher script reads to find
     * the running service. Its contents are the wrapper's pid, which the wrapper also
     * hands the JVM as <code>wrapper.pid</code>, so the pass can tell a live pid file
     * from a leftover - see {@link #wrapperWritesInDataDir()}.
     */
    static final String PID_FILE = "i2p.pid";

    /**
     * <p>The process file the router writes itself, in the pid directory. It is never
     * swept as a stale copy, because the running router owns it whatever the launcher
     * script says.
     */
    static final String PING_FILE = "router.ping";

    /**
     * <p>The HTTP server tunnels' blocklists, moved into the blocklist directory by the
     * names the tunnels now resolve: the URL patterns the operator writes, and the
     * client destinations the tunnels have blocked for themselves. The second is
     * written by the tunnels, so an installation that has already run the cache round
     * holds it under the cache directory, and both places are looked in.
     */
    static final String[][] HTTPBLOCK_FILES = {
        {"http_blocklist.txt", "httpblocklist.txt"},
        {"http_blocklist_clients.txt", "blockedclients.txt"},
        {I2PAppContext.CACHE_DIR_NAME + "/http_blocklist_clients.txt", "blockedclients.txt"},
    };

    /**
     * <p>The router's own identity files, moved into the identity directory under the
     * names they already have: the published router info, the key file holding its
     * private keys, and the old-format key file an installation that old may still
     * hold. They are the whole identity, so they move as a set - a router with the
     * key file in one place and the router info in another has two identities, not
     * one. A key file an intermediate build put under the key directory is picked up
     * from there as well.
     */
    static final String[] IDENTITY_FILES = {
        CreateRouterInfoJob.INFO_FILENAME,
        CreateRouterInfoJob.KEYS2_FILENAME,
        CreateRouterInfoJob.KEYS_FILENAME,
    };

    /** <p>The context the directories and the layout version are read from. */
    private final I2PAppContext _ctx;
    /** <p>Logs what moved, what was left, and what could not be written. */
    private final Log _log;
    /** <p>The data directory the loose files sit in. */
    private final File _dataDir;
    /** <p>Where the router keeps its egress files, including its own key file. */
    private final File _routerDir;
    /** <p>Where the key files go. */
    private final File _keyDir;
    /** <p>Where the key file of each running destination goes. */
    private final File _destDir;
    /** <p>Where the log files go. */
    private final File _logDir;
    /** <p>Where the regenerable cache files go. */
    private final File _cacheDir;
    /** <p>Where the fetched feed files go. */
    private final File _feedDir;
    /** <p>Where the process files go. */
    private final File _runDir;
    /** <p>Where the HTTP blocklists go. */
    private final File _httpblockDir;
    /** <p>Where the router's own identity goes. */
    private final File _identityDir;
    /** <p>Names of the key files moved, in the order they were moved. */
    private final List<String> _movedKeys = new ArrayList<>(16);
    /** <p>Names of the log files moved. */
    private final List<String> _movedLogs = new ArrayList<>(8);
    /** <p>Number of log files left where a running wrapper holds them open. */
    private int _leftLogs;
    /** <p>Number of addressbook files moved into the addressbook directory. */
    private int _movedBooks;
    /** <p>Number of cache files moved into the cache directory. */
    private int _movedCache;
    /** <p>Number of feed files moved into the feed directory. */
    private int _movedFeed;
    /** <p>Number of process files moved into the run directory. */
    private int _movedRun;
    /** <p>Number of process files left where a launcher script is still writing them. */
    private int _leftRun;
    /** <p>Number of stale process files removed - a leftover copy of one that is live. */
    private int _removedRun;
    /** <p>Number of HTTP blocklist files moved into the blocklist directory. */
    private int _movedHttpBlock;
    /** <p>Number of identity files moved into the identity directory. */
    private int _movedIdentity;
    /** <p>Number of launcher script lines rewritten. */
    private int _launcherLines;
    /** <p>Number of directories moved whole. */
    private int _movedDirs;
    /** <p>Number of directories removed as redundant. */
    private int _removedDirs;
    /** <p>Number of stale log files removed. */
    private int _removedLogs;
    /** <p>Number of config files whose key-file value was rewritten. */
    private int _rewritten;
    /** <p>Number of files whose absolute path references were rewritten. */
    private int _rewrittenPaths;

    /**
     * <p>Works against the directories of one context.
     *
     * @param ctx the context whose directories are reorganized
     */
    DataDirMigration(I2PAppContext ctx) {
        _ctx = ctx;
        _log = ctx.logManager().getLog(DataDirMigration.class);
        _dataDir = ctx.getConfigDir();
        _routerDir = ctx.getRouterDir();
        _keyDir = ctx.getKeyDir();
        _destDir = ctx.getDestinationsDir();
        _logDir = ctx.getLogDir();
        _cacheDir = ctx.getCacheDir();
        _feedDir = ctx.getFeedDir();
        _runDir = ctx.getPIDDir();
        _httpblockDir = ctx.getHttpblockDir();
        _identityDir = ctx.getIdentityDir();
    }

    /**
     * <p>Run the pass unless this installation already has the current layout.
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
     * <p>Reconcile this start with the launcher script that started it: point an older
     * script at the run and logs directories for the start after this one, and put the
     * process files where the script that is running actually writes them. Unlike the
     * rest of the pass this runs on every start - an installation keeps using the
     * script it has, and a pass that ran once would leave the run directory holding a
     * pid for a service that stopped three restarts ago.
     *
     * @param ctx the context whose directories are reconciled
     * @return the number of files moved into the run directory or removed as stale
     * @since 0.9.72+
     */
    public static int reconcile(I2PAppContext ctx) {
        DataDirMigration m = new DataDirMigration(ctx);
        m.patchLauncherScript();
        m.moveRunFiles();
        m.notifyRunFiles();
        return m._movedRun + m._removedRun;
    }

    /**
     * <p>Say what the process-file reconciliation did. An INFO row, not a warning: the
     * router is running exactly as its launcher script says, and the run directory is
     * where the files go from the start after the script is updated.
     */
    private void notifyRunFiles() {
        if (_leftRun == 0) {return;}
        if (_log.shouldInfo())
            _log.info("Process files stay in the data directory -> The launcher script " +
                      "writes them here" +
                      "\n* Files: " + _leftRun +
                      " * Stale copies removed: " + _removedRun +
                      "\n* Script: i2prouter in the install directory");
    }

    /**
     * <p>Point an older launcher script at the run and logs directories, so an upgraded
     * installation converges on the layout on its own - the update job and this pass
     * both run at startup, and the script is fixed on the first start after either.
     * Takes effect on the start after that one, since the wrapper read the script
     * before this JVM ran.
     *
     * <p>Only the lines the shipped script writes are changed, and only while they still
     * hold exactly that text. The script carries settings the router has no business
     * rewriting - the install and data directory paths, the JVM options - and an operator
     * who set either directory or the service account by hand is answered by their own
     * choice, not by ours.
     */
    private void patchLauncherScript() {
        File script = new File(_ctx.getBaseDir(), LAUNCHER_SCRIPT);
        if (!script.isFile() || !script.canWrite()) {return;}
        List<String> lines = readLines(script);
        if (lines == null) {return;}
        int changed = patchLauncher(lines, System.getProperty("user.name"));
        if (changed == 0) {return;}
        if (!writeScript(script, lines)) {
            if (_log.shouldWarn())
                _log.warn("Launcher script not updated -> The directories could not be " +
                          "written" +
                          "\n* Script: i2prouter in the install directory" +
                          " * Lines: " + changed);
            return;
        }
        _launcherLines = changed;
        if (_log.shouldInfo())
            _log.info("Launcher script updated -> Process and log files move to their own " +
                      "directories" +
                      "\n* Lines rewritten: " + changed +
                      " * Takes effect: the next start");
    }

    /**
     * <p>Rewrite the launcher's process-file and log-file directory lines in place, and
     * name the account the service runs as.
     *
     * <p>The commented <code>RUN_AS_USER</code> line is how every release ships it, and
     * with it commented the service runs as whoever typed the start command - root, for
     * a systemd or <code>i2psvc</code> start - against a data directory, key ring and log
     * set that belong to one account. The account this router runs under is that account,
     * so it is the one to name. An account of <code>root</code> names nothing: there is
     * no better answer than the default, and writing it would pin one.
     *
     * @param lines the script's lines, changed in place
     * @param account the account the router runs under, or null to leave that line alone
     * @return the number of lines changed, 0 if the script needs nothing - an already
     *         updated script, or one whose settings someone else chose
     */
    static int patchLauncher(List<String> lines, String account) {
        boolean named = account != null && !account.isEmpty() && !"root".equals(account);
        int changed = 0;
        for (int i = 0; i < lines.size(); i++) {
            String line = lines.get(i);
            if (line.equals(LAUNCHER_PIDDIR)) {
                lines.set(i, "PIDDIR=\"$I2P_CONFIG_DIR/" + I2PAppContext.RUN_DIR_NAME + '"');
                changed++;
            } else if (line.equals(LAUNCHER_LOGDIR)) {
                lines.set(i, "LOGDIR=\"$I2P_CONFIG_DIR/" + I2PAppContext.LOG_DIR_NAME + '"');
                changed++;
            } else if (named && line.equals(LAUNCHER_RUN_AS)) {
                lines.set(i, "RUN_AS_USER=" + account);
                changed++;
            }
        }
        return changed;
    }

    /**
     * <p>Write the script back with its mode intact - a launcher that loses its execute bit
     * does not start the service at all, and a script the operator gave a mode of their
     * own keeps that mode. The new text goes into a file beside the script and is moved
     * in over it, so a start interrupted mid-write leaves the old script readable.
     *
     * @param script the launcher script to rewrite
     * @param lines the lines to write
     * @return true if the script now holds the new lines
     */
    static boolean writeScript(File script, List<String> lines) {
        Set<PosixFilePermission> mode = null;
        try {
            mode = Files.getPosixFilePermissions(script.toPath());
        } catch (IOException | UnsupportedOperationException e) {
            // no POSIX permissions to read, Windows - the execute bit is restored by hand below
        }
        File tmp = new File(script.getParentFile(), script.getName() + ".new");
        try (BufferedWriter w = new BufferedWriter(
                 new OutputStreamWriter(new FileOutputStream(tmp), StandardCharsets.UTF_8))) {
            for (String line : lines) {
                w.write(line);
                w.newLine();
            }
        } catch (IOException e) {
            tmp.delete();
            return false;
        }
        if (!tmp.renameTo(script)) {
            tmp.delete();
            return false;
        }
        if (mode != null) {
            try {
                Files.setPosixFilePermissions(script.toPath(), mode);
            } catch (IOException | UnsupportedOperationException e) {
                FileUtil.setExecutable(script);
            }
        } else {
            FileUtil.setExecutable(script);
        }
        return true;
    }

    /**
     * <p>Whether the pass still has to run for an installation that recorded the given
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
     * <p>Move everything, then report what moved.
     */
    private void run() {
        moveIdentityFiles();
        moveKeyFiles();
        rewriteKeyPaths();
        removeKeyMirror();
        moveKeyBackupDir();
        moveKeystoreDir();
        moveLogFiles();
        moveCacheFiles();
        moveHttpBlockFiles();
        moveFeedFiles();
        moveRunFiles();
        rewritePathRefs();
        moveAddressbookLog();
        moveAddressbookFiles();
        patchLauncherScript();
        notifyRunFiles();
        report();
    }

    /**
     * <p>Move the router's identity into the identity directory: the published router
     * info and the key file it is built from, plus the old-format key file of an
     * installation old enough to still have one. A build between the key directory's
     * introduction and this one put the key file under the key directory, so that
     * place is looked in as well. They move as a set because the directory is the
     * thing an operator copies to move the identity elsewhere, or removes to force a
     * new one - a copy missing either half is not an identity.
     */
    private void moveIdentityFiles() {
        for (String name : IDENTITY_FILES) {
            File to = new File(_identityDir, name);
            File loose = new File(_routerDir, name);
            if (loose.isFile() && move(loose, to)) {_movedIdentity++;}
            File inKeys = new File(_keyDir, name);
            if (inKeys.isFile() && move(inKeys, to)) {_movedIdentity++;}
        }
    }

    /**
     * <p>Move every private key file loose in the data directory into the destination
     * key directory. A file is a key file only if it parses as one, which keeps a
     * <code>.dat</code> file in some other format - the transient session keys, for
     * example - where it is. A file the destination directory already holds is left
     * alone, so a half-finished pass does not overwrite what it moved on an earlier
     * run.
     * The router's own key file is the exception: it is part of the identity, and
     * {@link #moveIdentityFiles()} has already put it in the identity directory.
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
            if (move(f, new File(_destDir, name))) {_movedKeys.add(name);}
        }
    }

    /**
     * <p>Rewrite the config values that named a moved key file by absolute path, so a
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
     * <p>Remove the router's key mirror: four files that are byte-for-byte inside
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
     * <p>Whether a file is one the router's key mirror held.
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
     * <p>Move the deleted-destination key backups under the key directory, keeping
     * their contents, and away from the keys of the destinations still running.
     */
    private void moveKeyBackupDir() {
        File from = new File(_dataDir, KEY_BACKUP_OLD_DIR);
        if (!from.isDirectory()) {return;}
        if (move(from, new File(_keyDir, I2PAppContext.DESTINATION_BACKUP_DIR_NAME))) {_movedDirs++;}
    }

    /**
     * <p>Move the Java keystores under the key directory. They hold private keys like
     * the destination key files do, and every reader resolves a bare keystore name
     * through {@link I2PAppContext#keystoreFile(String)}.
     */
    private void moveKeystoreDir() {
        File from = new File(_dataDir, I2PAppContext.KEYSTORE_DIR_NAME);
        if (!from.isDirectory()) {return;}
        if (move(from, new File(_keyDir, I2PAppContext.KEYSTORE_DIR_NAME))) {_movedDirs++;}
    }

    /**
     * <p>Move the log files that used to sit in the data directory into the log
     * directory. The router's own rotating logs are not listed: their filename
     * pattern already puts them there.
     */
    private void moveLogFiles() {
        // The wrapper holds its own log open and rotates it, so moving the file it is
        // writing splits one log across two inodes - the running half in the log
        // directory and a fresh file at the old path. Those files move on the start
        // after the launcher script is updated, when the loose ones are leftovers.
        boolean wrapper = wrapperWritesInDataDir();
        for (String[] pair : LOG_FILES) {
            File from = new File(_dataDir, pair[0]);
            if (!from.isFile()) {continue;}
            if (wrapper && pair[0].startsWith(WRAPPER_LOG_PREFIX)) {_leftLogs++; continue;}
            if (move(from, new File(_logDir, pair[1]))) {_movedLogs.add(pair[1]);}
        }
        for (String name : LOG_DIRS) {
            File from = new File(_dataDir, name);
            if (from.isDirectory() && move(from, new File(_logDir, name))) {_movedDirs++;}
        }
    }

    /**
     * <p>Move the router's regenerable caches into the cache directory: the reverse DNS
     * cache, the blinded build cache, the client list the HTTP blocklist accumulates,
     * and the round-robin databases the graphs are drawn from. None of it is
     * configuration - a cache directory loses nothing but work if it goes - so it
     * belongs apart from the config files it used to sit among. Every writer
     * resolves the name through {@link I2PAppContext#cacheFile(String)}.
     */
    private void moveCacheFiles() {
        for (String name : CACHE_FILES) {
            File from = new File(_dataDir, name);
            if (!from.isFile()) {continue;}
            if (move(from, new File(_cacheDir, name))) {_movedCache++;}
        }
        File from = new File(_dataDir, RRD_DIR);
        if (from.isDirectory() && move(from, new File(_cacheDir, RRD_DIR))) {_movedDirs++;}
    }

    /**
     * <p>Move the HTTP server tunnels' blocklists into the blocklist directory - the URL
     * patterns the operator edits and the client list the tunnels accumulate. They
     * belong together: one feature reads and writes both, and the readme that
     * explains the format sits beside them. Every reader resolves the names through
     * {@link I2PAppContext#httpblockFile(String)}.
     */
    private void moveHttpBlockFiles() {
        for (String[] pair : HTTPBLOCK_FILES) {
            File from = new File(_dataDir, pair[0]);
            if (!from.isFile()) {continue;}
            if (move(from, new File(_httpblockDir, pair[1]))) {_movedHttpBlock++;}
        }
    }

    /**
     * <p>Move the fetched feed files out of the data directory's <code>docs/</code>: the
     * news feed the console renders and the blocklist the same signed feed carries go
     * into the feed directory, and the archive of fetched entries goes under the
     * cache directory. The directory they came out of is not documentation at all -
     * the real docs are in the installation directory - so the pass removes it once
     * it is empty.
     */
    private void moveFeedFiles() {
        for (String[] pair : FEED_FILES) {
            File from = new File(_dataDir, pair[0]);
            if (!from.isFile()) {continue;}
            if (move(from, new File(_feedDir, pair[1]))) {_movedFeed++;}
        }
        File archive = new File(_dataDir, NEWS_ARCHIVE_OLD_DIR);
        if (archive.isDirectory() && move(archive, new File(_cacheDir, NEWS_ARCHIVE_NEW_DIR))) {
            _movedDirs++;
        }
        for (String name : DOCS_DIRS) {
            File dir = new File(_dataDir, name);
            if (!dir.isDirectory()) {continue;}
            String[] children = dir.list();
            if (children != null && children.length == 0 && dir.delete()) {_removedDirs++;}
        }
    }

    /**
     * <p>The unix launcher script, at the install root. It names the directories the
     * service wrapper writes its pid, status and log files into, and passes them on the
     * wrapper's command line, where they override anything in <code>wrapper.config</code>
     * - so an install that keeps an older copy of the script keeps writing those files
     * in the data directory however many times the pass runs.
     */
    static final String LAUNCHER_SCRIPT = "i2prouter";

    /** <p>The launcher's process-file directory line, as the release before the run directory wrote it. */
    static final String LAUNCHER_PIDDIR = "PIDDIR=\"$I2P_CONFIG_DIR\"";

    /** <p>The launcher's log-file directory line, as the release before the logs directory wrote it. */
    static final String LAUNCHER_LOGDIR = "LOGDIR=\"$I2P_CONFIG_DIR\"";

    /** <p>The launcher's service-account line, as every release ships it - commented out. */
    static final String LAUNCHER_RUN_AS = "#RUN_AS_USER=";

    /**
     * <p>Move the process files into the run directory - unless the launcher script that
     * started this router is still writing them in the data directory, in which case
     * they stay where they are and the run directory's copies are the stale ones. The
     * launcher script and the service unit name the run directory, so a router started
     * by an updated script writes its pid and status there from that start, and the
     * files an older start left loose move here.
     *
     * <p>A live pid file must never be moved: the wrapper wrote it before the JVM
     * started and the script reads it to stop or verify the service, so moving it
     * leaves the script looking for a file that is not there, and a restart reports a
     * service that did not start.
     */
    private void moveRunFiles() {
        boolean launcher = wrapperWritesInDataDir();
        for (String name : RUN_FILES) {
            File from = new File(_dataDir, name);
            File to = new File(_runDir, name);
            // the router writes its own ping file into the run directory whatever the
            // launcher script says, so that one is never kept as the live copy
            if (launcher && !PING_FILE.equals(name)) {
                // this start's launcher wrote the file in the data directory, so it is
                // live and the run directory holds a copy of a start that has stopped
                if (from.isFile()) {_leftRun++;}
                if (to.isFile() && to.delete()) {_removedRun++;}
                continue;
            }
            if (!from.isFile()) {continue;}
            // the live copy is already in the run directory - the loose one is what an
            // older start left behind
            if (to.isFile()) {
                if (from.delete()) {_removedRun++;}
                continue;
            }
            if (move(from, to)) {_movedRun++;}
        }
    }

    /**
     * <p>Whether the launcher script that started this router still names the data
     * directory for the process files. The pid file loose there holds the pid of the
     * wrapper, and the wrapper hands that same pid to the JVM as
     * <code>wrapper.pid</code>, so the two are compared rather than guessed at. A
     * router started without the wrapper has no such property, and its loose files are
     * leftovers like any other.
     *
     * @return true if a live wrapper is writing the process files here
     */
    private boolean wrapperWritesInDataDir() {
        String pid = System.getProperty("wrapper.pid");
        if (pid == null || pid.isEmpty()) {return false;}
        return pid.equals(readPid(new File(_dataDir, PID_FILE)));
    }

    /**
     * <p>The pid a launcher wrote, which the wrapper writes as one line and nothing else.
     *
     * @param file the pid file to read
     * @return the pid it names, or null if the file cannot be read
     */
    static String readPid(File file) {
        if (!file.isFile()) {return null;}
        try (BufferedReader r = new BufferedReader(
                 new InputStreamReader(new FileInputStream(file), StandardCharsets.UTF_8))) {
            String line = r.readLine();
            return line != null ? line.trim() : null;
        } catch (IOException e) {
            return null;
        }
    }

    /**
     * <p>Rewrite the absolute paths that named a file under one of the moved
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
        File abDir = new File(_dataDir, ADDRESSBOOK_DIR);
        for (String name : ADDRESSBOOK_FILES) {
            prefixes.add(new String[] {new File(_dataDir, name).getPath(),
                                       new File(abDir, name).getPath()});
        }
        for (String name : CACHE_FILES) {
            prefixes.add(new String[] {new File(_dataDir, name).getPath(),
                                       new File(_cacheDir, name).getPath()});
        }
        for (String[] pair : HTTPBLOCK_FILES) {
            prefixes.add(new String[] {new File(_dataDir, pair[0]).getPath(),
                                       new File(_httpblockDir, pair[1]).getPath()});
        }
        for (String name : IDENTITY_FILES) {
            prefixes.add(new String[] {new File(_routerDir, name).getPath(),
                                       new File(_identityDir, name).getPath()});
            prefixes.add(new String[] {new File(_keyDir, name).getPath(),
                                       new File(_identityDir, name).getPath()});
        }
        prefixes.add(new String[] {new File(_dataDir, RRD_DIR).getPath() + File.separator,
                                   new File(_cacheDir, RRD_DIR).getPath() + File.separator});
        for (String[] pair : FEED_FILES) {
            prefixes.add(new String[] {new File(_dataDir, pair[0]).getPath(),
                                       new File(_feedDir, pair[1]).getPath()});
        }
        prefixes.add(new String[] {new File(_dataDir, NEWS_ARCHIVE_OLD_DIR).getPath() + File.separator,
                                   new File(_cacheDir, NEWS_ARCHIVE_NEW_DIR).getPath() + File.separator});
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
     * <p>Move the addressbook's log into the log directory and rewrite the config
     * value that named it, so the page that reads the log and the daemon that
     * writes it both find it in the one place.
     * <p>
     * A file of the same name loose in the data directory is not that log: it is the
     * host checker's lifecycle log an older build wrote there, and nothing reads it
     * any more - the checker logs through the router's log manager. It is removed
     * rather than moved, so the data directory does not keep a file no writer opens.
     */
    private void moveAddressbookLog() {
        File dir = new File(_dataDir, ADDRESSBOOK_DIR);
        File old = new File(dir, ADDRESSBOOK_OLD_LOG);
        File to = new File(_logDir, ADDRESSBOOK_NEW_LOG);
        File loose = new File(_dataDir, ADDRESSBOOK_NEW_LOG);
        if (loose.isFile() && !loose.equals(to) && loose.delete()) {_removedLogs++;}
        if (old.isFile() && move(old, to)) {_movedLogs.add(ADDRESSBOOK_NEW_LOG);}
        if (rewriteValue(new File(dir, "config.txt"), ADDRESSBOOK_LOG_PROP, ADDRESSBOOK_OLD_LOG,
                         ADDRESSBOOK_NEW_LOG)) {
            _rewritten++;
        }
    }

    /**
     * <p>Move the addressbook's database and its three address books into the
     * addressbook directory, and rewrite the config values that reached them from
     * the data directory with a <code>../</code>. Every reader resolves a bare book
     * name through {@link I2PAppContext#addressbookFile(String)}, so the books and
     * the database move together with the config that names them. A value naming a
     * book somewhere else - the published book in the eepsite docroot - keeps its
     * path, and a file that is not there is not moved.
     */
    private void moveAddressbookFiles() {
        File dir = new File(_dataDir, ADDRESSBOOK_DIR);
        for (String name : ADDRESSBOOK_FILES) {
            File from = new File(_dataDir, name);
            if (!from.isFile()) {continue;}
            if (move(from, new File(dir, name))) {_movedBooks++;}
        }
        File config = new File(dir, "config.txt");
        for (String[] pair : ADDRESSBOOK_BOOK_PROPS) {
            if (rewriteValue(config, pair[0], "../" + pair[1], pair[1])) {_rewritten++;}
        }
    }

    /**
     * <p>One warning naming what happened, and one status line per moved key file for
     * the tunnel manager's status display, which is where an operator notices a
     * key file has a new home.
     */
    private void report() {
        int keys = _movedKeys.size();
        int logs = _movedLogs.size();
        boolean nothing = keys == 0 && logs == 0 && _movedBooks == 0 && _movedCache == 0 &&
                          _movedFeed == 0 && _movedRun == 0 && _removedRun == 0 &&
                          _movedHttpBlock == 0 && _movedIdentity == 0 && _launcherLines == 0 &&
                          _movedDirs == 0 &&
                          _removedDirs == 0 &&
                          _removedLogs == 0 && _rewritten == 0 && _rewrittenPaths == 0;
        if (nothing) {return;}
        StringBuilder buf = new StringBuilder(128);
        buf.append("Data directory layout updated -> Files moved into directories of their own")
           .append("\n* Identity files: ").append(_movedIdentity)
           .append(" * Key files: ").append(keys)
           .append(" * Log files: ").append(logs)
           .append(" * Wrapper logs left in place: ").append(_leftLogs)
           .append("\n* Addressbook files: ").append(_movedBooks)
           .append(" * Cache files: ").append(_movedCache)
           .append(" * Feed files: ").append(_movedFeed)
           .append("\n* Blocklist files: ").append(_movedHttpBlock)
           .append(" * Process files: ").append(_movedRun)
           .append(" * Stale process files removed: ").append(_removedRun)
           .append(" * Launcher script lines: ").append(_launcherLines)
           .append("\n* Directories moved: ").append(_movedDirs)
           .append(" * Directories removed: ").append(_removedDirs)
           .append(" * Log files removed: ").append(_removedLogs)
           .append("\n* Config files rewritten: ").append(_rewritten)
           .append(" * Files with paths rewritten: ").append(_rewrittenPaths);
        if (_log.shouldWarn())
            _log.warn(buf.toString());

        String dir = I2PAppContext.KEYS_DIR_NAME + '/' + I2PAppContext.DESTINATIONS_DIR_NAME + '/';
        for (String name : _movedKeys) {
            MigrationNotices.add("▲ Private key moved to " + dir + name);
        }
        if (keys > MigrationNotices.MAX_NOTICES) {
            MigrationNotices.add("▲ " + (keys - MigrationNotices.MAX_NOTICES) +
                                 " more private keys moved to " + dir);
        }
        if (_movedIdentity > 0) {
            MigrationNotices.add("▲ Router identity moved to " + I2PAppContext.IDENTITY_DIR_NAME +
                                 "/ - its key file and router info, the whole identity");
        }
    }

    /**
     * <p>Move one file or directory, leaving it in place when the destination already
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
            if (_log.shouldWarn()) {
                _log.warn("Moving " + from.getName() + " failed -> Destination: " + to.getPath());
            }
        return rv;
    }

    /**
     * <p>The config files the router's applications read: the <code>*.config</code>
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
     * <p>Rewrite the values of the named keys in one config file, replacing a value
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
     * <p>Replace one key's value in one config file, in place, leaving every other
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
     * <p>Decides the replacement for one config line's value.
     */
    interface ValueRewriter {

        /**
         * <p>Decide the replacement for one line, if any.
         *
         * @param key the config key of the line, already trimmed
         * @param value the line's value, already trimmed
         * @return the value to write, or null to leave the line alone
         */
        String rewrite(String key, String value);
    }

    /**
     * <p>Read one config file, apply the rewriter to each <code>key=value</code> line,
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
     * <p>Replace every reference to a moved directory in one file, leaving every line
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
     * <p>Read a text file's lines.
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
     * <p>Write a text file's lines back over it, each terminated.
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
     * <p>Whether a file holds a private key file - a destination, an encryption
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
