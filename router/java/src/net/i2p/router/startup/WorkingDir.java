package net.i2p.router.startup;

import java.io.BufferedInputStream;
import java.io.BufferedOutputStream;
import java.io.BufferedWriter;
import java.io.File;
import java.io.FileInputStream;
import java.io.IOException;
import java.io.OutputStreamWriter;
import java.io.PrintStream;
import java.io.PrintWriter;
import java.nio.charset.StandardCharsets;
import java.util.Properties;
import net.i2p.I2PAppContext;
import net.i2p.data.DataHelper;
import net.i2p.util.SecureDirectory;
import net.i2p.util.SecureFileOutputStream;
import net.i2p.util.SystemVersion;

/**
 * <p>Provides the working directory for i2p.
 * <p>
 * For the location, first try the system property {@code i2p.dir.config}
 * Next try $HOME/.i2p on linux or %LOCALAPPDATA%\I2P on Windows.
 * <p>
 * If the dir exists, return it.
 * Otherwise, attempt to create it, and copy files from the base directory.
 * To successfully copy, the base install dir must be the system property {@code i2p.dir.base}
 * or else must be in $CWD.
 * <p>
 * If I2P was run from the install directory in the past,
 * and migrateOldData = true, copy the
 * necessary data files (except i2psnark/) over to the new working directory.
 * <p>
 * Otherwise, just copy over a limited number of files over.
 * <p>
 * Do not ever copy or move the old i2psnark/ directory, as if the
 * old and new locations are on different file systems, this could
 * be quite slow.
 * <p>
 * Modify some files while copying, see methods below.
 * <p>
 * After migration, the router will run using the new directory.
 * The wrapper, however, must be stopped and restarted from the new script - until then,
 * it will continue to write to wrapper.log* in the old directory.
 */
public class WorkingDir {

    /** <p>Not called, the class is only a collection of static methods. */
    private WorkingDir() {}

    /** <p>Config key of the base directory. */
    private static final String PROP_BASE_DIR = "i2p.dir.base";
    /** <p>Config key of the working directory. */
    private static final String PROP_WORKING_DIR = "i2p.dir.config";
    /** <p>Default working directory on Windows. */
    private static final String WORKING_DIR_DEFAULT_WINDOWS = "I2P";
    /** <p>Default working directory on Mac. */
    private static final String WORKING_DIR_DEFAULT_MAC = "i2p";
    /** <p>Default working directory on other systems. */
    private static final String WORKING_DIR_DEFAULT = ".i2p";
    /** <p>Default working directory in daemon mode. */
    private static final String WORKING_DIR_DEFAULT_DAEMON = "i2p-config";
    /** <p>We do a couple of things differently if this is the username. */
    private static final String PROP_WRAPPER_LOG = "wrapper.logfile";
    /** <p>Default wrapper log file name. */
    private static final String DEFAULT_WRAPPER_LOG = "wrapper.log";
    /** <p>Feb 16 2006. */
    private static final long EEPSITE_TIMESTAMP = 1140048000000L;

    /**
     * <p>Only call this once on router invocation.
     * Caller should store the return value for future reference.
     * <p>
     * This also redirects stdout and stderr to a wrapper.log file if there is no wrapper present,
     * unless system property I2P_DISABLE_OUTPUT_OVERRIDE is set.
     *
     * @param envProps the launcher's environment properties, or null to use the system properties
     * @param migrateOldConfig whether to copy all data over from an existing install
     * @return the working dir
     */
    public static String getWorkingDir(Properties envProps, boolean migrateOldConfig) {
        String dir = null;
        if (envProps != null)
            dir = envProps.getProperty(PROP_WORKING_DIR);
        if (dir == null)
            dir = System.getProperty(PROP_WORKING_DIR);

        boolean isWindows = SystemVersion.isWindows();
        File dirf = null;
        String gentooWarning = null;
        if (dir != null) {
            dirf = new SecureDirectory(dir);
        } else {
            String home = System.getProperty("user.home");
            if (isWindows) {
                String localappdata = System.getenv("LOCALAPPDATA");
                if (localappdata != null) {
                    home = localappdata;
                }
                // Don't mess with existing Roaming Application Data installs,
                // in case somebody is using roaming appdata for a reason
                // already. In new installs, use local appdata by default. -idk
                String appdata = System.getenv("APPDATA");
                if (appdata != null) {
                    File checkOld = new File(appdata, WORKING_DIR_DEFAULT_WINDOWS);
                    if (checkOld.exists() && checkOld.isDirectory()){
                        File routerConfig = new File(checkOld.getAbsolutePath(), "router.config");
                        // The Firefox profile installer was mistakenly using the Roaming application data
                        // which is synced between devices on some Windows machines using MS cloud services,
                        // instead of the local application data which is used by default.
                        // It would create the router.config file in an empty directory, which the router would
                        // then attempt to use, resulting in a router with no client applications. Checking
                        // for clients.config.d determines if the directory is "Real" or not.
                        File clientAppsConfig = new File(checkOld.getAbsolutePath(), "clients.config.d");
                        if (routerConfig.exists() && clientAppsConfig.exists() && clientAppsConfig.isDirectory()) {
                            home = appdata;
                        } else {
                            clientAppsConfig = new File(checkOld.getAbsolutePath(), "clients.config");
                            if (routerConfig.exists() && clientAppsConfig.exists())
                                home = appdata;
                        }
                        System.err.println("System is Windows: " + home); // NOSONAR S106 setup tool output
                    }
                }
                dirf = new SecureDirectory(home, WORKING_DIR_DEFAULT_WINDOWS);
            } else if (SystemVersion.isMac()) {
                String appdata = "/Library/Application Support/";
                File old = new File(home,WORKING_DIR_DEFAULT);
                if (old.exists() && old.isDirectory())
                    dirf = new SecureDirectory(home, WORKING_DIR_DEFAULT);
                else {
                    home = home+appdata;
                    dirf = new SecureDirectory(home, WORKING_DIR_DEFAULT_MAC);
                }
            } else {
                if (SystemVersion.isLinuxService()) {
                    if (SystemVersion.isGentoo() &&
                        SystemVersion.GENTOO_USER.equals(System.getProperty("user.name"))) {
                        // whoops, we didn't recognize Gentoo as a service until 0.9.29,
                        // so the config dir was /var/lib/i2p/.i2p through 0.9.28
                        // and changed to /var/lib/i2p/i2p-config in 0.9.29.
                        // Look for both to decide which to use.
                        // We prefer .i2p if neither exists.
                        // We prefer the newer if both exist.
                        File d1 = new SecureDirectory(home, WORKING_DIR_DEFAULT);
                        File d2 = new SecureDirectory(home, WORKING_DIR_DEFAULT_DAEMON);
                        boolean e1 = isSetup(d1);
                        boolean e2 = isSetup(d2);
                        if (e1 && e2) {
                            // d1 is probably older. Switch if it isn't.
                            if (d2.lastModified() < d1.lastModified()) {
                                File tmp = d2;
                                d2 = d1;
                                d1 = tmp;
                                // d1 now is the older one
                            }
                            dirf = d2;
                            gentooWarning = "Warning - Found both an old configuration directory " + d1.getAbsolutePath() +
                                            " and new configuration directory " + d2.getAbsolutePath() +
                                            " created due to a bug in release 0.9.29\n. Using the new configuration" +
                                            " directory. To use the old directory instead, stop i2p," +
                                            " delete the new directory, and restart.";
                        } else if (e1 && !e2) {
                            dirf = d1;
                        } else if (!e1 && e2) {
                            dirf = d2;
                        } else {
                            dirf = d1;
                        }
                    } else {
                        dirf = new SecureDirectory(home, WORKING_DIR_DEFAULT_DAEMON);
                    }
                } else {
                    dirf = new SecureDirectory(home, WORKING_DIR_DEFAULT);
                }
            }
        }

        // where we are now
        String cwd = null;
        if (envProps != null)
            cwd = envProps.getProperty(PROP_BASE_DIR);
        if (cwd == null) {
            cwd = System.getProperty(PROP_BASE_DIR);
            if (cwd == null)
                cwd = System.getProperty("user.dir");
        }

        // Check for a hosts.txt file, if it exists then I2P is there
        File oldDirf = new File(cwd);
        File test = new File(oldDirf, "hosts.txt");
        if (!test.exists()) {
            setupSystemOut(cwd);
            System.err.println("ERROR - Cannot find the I2P installation in " + cwd +
                  "\n* The router will have no apps and no console" +
                  "\n* Set the working directory to the I2P installation" +
                  " and start the router from there"); // NOSONAR S106 setup tool output
            // we are probably doomed...
            return cwd;
        }

        // apparently configured for "portable" ?
        try {
            if (oldDirf.getCanonicalPath().equals(dirf.getCanonicalPath())) {
                setupSystemOut(cwd);
                return cwd;
            }
        } catch (IOException ioe) { /* ignored */ }

        // where we want to go
        String rv = dirf.getAbsolutePath();
        if (dirf.exists()) {
            if (dirf.isDirectory()) {
                if (isSetup(dirf)) {
                    setupSystemOut(rv);
                    // see above for why
                    if (gentooWarning != null)
                        System.err.println(gentooWarning); // NOSONAR S106 setup tool output
                    return rv; // all is good, we found the user directory
                }
            }
            else {
                setupSystemOut(null);
                System.err.println("Wanted to use " + rv + " for a working directory but it is not a directory"); // NOSONAR S106 setup tool output
                return cwd;
            }
        }
        // Check for a router.keys file or logs dir, if either exists it's an old install,
        // and only migrate the data files if told to do so
        // (router.keys could be deleted later by a killkeys())
        test = new File(oldDirf, CreateRouterInfoJob.KEYS_FILENAME);
        boolean oldInstall = test.exists();
        if (!oldInstall) {
            test = new File(oldDirf, "logs");
            oldInstall = test.exists();
        }
        // keep everything where it is, in one place...
        if (oldInstall && !migrateOldConfig) {
            setupSystemOut(cwd);
            return cwd;
        }
        boolean migrateOldData = false; // this is a terrible idea

        if (!dirf.exists() && !dirf.mkdir()) {
            setupSystemOut(null);
            System.err.println("Wanted to use " + rv + " for a working directory but could not create it"); // NOSONAR S106 setup tool output
            return cwd;
        }

        setupSystemOut(dirf.getAbsolutePath());
        System.err.println("Setting up new user directory " + rv); // NOSONAR S106 setup tool output
        boolean success = migrate(MIGRATE_BASE, oldDirf, dirf);
        // the default address book goes in the addressbook directory, not here
        success &= migrateAddressbook(oldDirf, dirf);
        // this one must be after MIGRATE_BASE
        File oldEep = new File(oldDirf, "eepsite");
        File newEep = new File(dirf, "eepsite");
        String newPath = newEep.getAbsolutePath() + File.separatorChar;
        success &= migrateJettyXml(oldEep, newEep, "jetty.xml", "./eepsite/", newPath);
        success &= migrateJettyXml(oldEep, newEep, "jetty-ssl.xml", "./eepsite/", newPath);
        success &= migrateJettyXml(oldEep, newEep, "contexts/base-context.xml", "./eepsite/", newPath);
        success &= migrateJettyXml(oldEep, newEep, "contexts/cgi-context.xml", "./eepsite/", newPath);
        success &= migrateClientsConfig(oldDirf, dirf);
        // no docs/ in the data directory: the news fetcher creates feed/ when it
        // first fetches, and the real docs are in the installation directory
        // prevent correlation of eepsite timestamps with router first-seen time
        touchRecursive(new File(dirf, "eepsite/docroot"), EEPSITE_TIMESTAMP);

        // Report success or failure
        if (success) {
            System.err.println("Successfully copied data files to new user directory " + rv); // NOSONAR S106 setup tool output
            return rv;
        } else {
            System.err.println("FAILED copy of some or all data files to new directory " + rv); // NOSONAR S106 setup tool output
            System.err.println("Check logs for details"); // NOSONAR S106 setup tool output
            System.err.println("Continung to use data files in old directory " + cwd); // NOSONAR S106 setup tool output
            return cwd;
        }
    }

    /**
     * <p>Tests if <code>dir</code> has been set up as an I2P working directory.<br>
     * Returns <code>false</code> if a directory is empty, or contains nothing that
     * is usually migrated from the base install.
     * This allows to pre-install plugins before the first router start.
     *
     * @param dir the directory to check for files migrated from the base install
     * @return true if already set up
     */
    private static boolean isSetup(File dir) {
        if (dir.isDirectory()) {
            String[] files = dir.list();
            if (files == null)
                return false;
            String[] migrated = DataHelper.split(MIGRATE_BASE, ",");
            for (String file: files) {
                for (int i = 0; i < migrated.length; i++) {
                    if (file.equals(migrated[i]))
                        return true;
                }
            }
        }
        return false;
    }

    /**
     * <p>Redirect stdout and stderr to a wrapper.log file if there is no wrapper,
     * unless system property I2P_DISABLE_OUTPUT_OVERRIDE is set.
     * <p>
     * If there is no -Dwrapper.log=/path/to/wrapper.log on the java command line
     * to specify a log file, check for existence of wrapper.log in CWD,
     * for backward compatibility in old installations (don't move it).
     * Otherwise, use (data directory)/logs/wrapper.log, or the system temp dir
     * when there is no data directory.
     * Create if it doesn't exist, and append to it if it does.
     * Put the location in the environment as an absolute path, so logs.jsp can find it.
     *
     * @param dir if null, use Java temp dir; System property wrapper.logfile overrides
     * @since 0.8.13
     */
    private static void setupSystemOut(String dir) {
        if (SystemVersion.hasWrapper())
            return;
        if (System.getProperty("I2P_DISABLE_OUTPUT_OVERRIDE") != null)
            return;
        String path = System.getProperty(PROP_WRAPPER_LOG);
        File logfile = path != null ? new File(path) : wrapperLogFile(dir);
        File parent = logfile.getParentFile();
        if (parent != null)
            parent.mkdirs();
        System.setProperty(PROP_WRAPPER_LOG, logfile.getAbsolutePath());
        try {
            PrintStream ps = new PrintStream(new SecureFileOutputStream(logfile, true), true, "UTF-8");
            System.setOut(ps);
            System.setErr(ps);
        } catch (IOException ioe) {
            ioe.printStackTrace();
        }
    }

    /**
     * <p>The file stdout and stderr go to when there is no wrapper. A data directory
     * keeps its logs in a logs/ directory of its own, so that is where this file
     * goes; with no data directory, the Java temp dir, as before. A wrapper.log
     * already sitting in the current directory is left where it is.
     *
     * @param dir the data directory, or null for the Java temp dir
     * @return the log file, which may not exist yet
     * @since 0.9.72+
     */
    static File wrapperLogFile(String dir) {
        File local = new File(DEFAULT_WRAPPER_LOG);
        if (local.exists())
            return local;
        File parent = dir != null ? new File(dir, I2PAppContext.LOG_DIR_NAME)
                                  : new File(System.getProperty("java.io.tmpdir"));
        return new File(parent, DEFAULT_WRAPPER_LOG);
    }

    /**
     * <p>Files and directories from the base install to copy over.
     * None of these should be included in i2pupdate.zip
     * <p>
     * The user should not delete these in the old location, leave them as templates for new users.
     */
    private static final String MIGRATE_BASE =
        // base install - dirs
        // We don't currently have a default addressbook/ in the base distribution,
        // but distros might put one in
        "addressbook,eepsite," +
        // 0.9.15 support bundled router infos
        "netDb," +
        // base install - files
        // We don't currently have a default router.config, logger.config, susimail.config, or webapps.config in the base distribution,
        // but distros might put one in
        // blocklist.txt now accessed in base dir, user can add another in config dir if desired
        // The default address book is not listed here: it goes in the addressbook
        // directory, see ADDRESSBOOK_BOOK.
        "i2psnark.config,i2ptunnel.config,jetty-i2psnark.xml," +
        "logger.config,router.config,susimail.config,systray.config,webapps.config";

    /**
     * <p>The base install's default address book, copied into the addressbook directory
     * instead of loose in the data directory - that is where the naming service and
     * the addressbook app read their books from.
     */
    private static final String ADDRESSBOOK_BOOK = "hosts.txt";

    /**
     * <p>Copies the base install's default address book into the addressbook directory
     * of the new data directory.
     *
     * @param olddir the directory holding the unmodified copy
     * @param todir the data directory to copy into
     * @return true if copied, or if the file was not there to begin with; false on failure
     */
    private static boolean migrateAddressbook(File olddir, File todir) {
        return copy(new File(olddir, ADDRESSBOOK_BOOK),
                    new File(todir, I2PAppContext.ADDRESSBOOK_DIR_NAME));
    }

    /**
     * <p>Moves the listed files to the new directory.
     *
     * @param list the file names to move
     * @param olddir the directory to move from
     * @param todir the directory to move to
     * @return true if the files moved
     */
    private static boolean migrate(String list, File olddir, File todir) {
        boolean rv = true;
        String[] files = DataHelper.split(list, ",");
        for (int i = 0; i < files.length; i++) {
            File from = new File(olddir, files[i]);
            if (!copy(from, todir)) {
                System.err.println("Error copying file: " + from.getAbsolutePath()); // NOSONAR S106 setup tool output
                rv = false;
            }
        }
        return rv;
    }

    /**
     * <p>Copy over the {@code clients.config} file with modifications.
     *
     * @param olddir the directory holding the unmodified copy
     * @param todir the directory to write the modified copy to
     * @return true if copied, or if the file was not there to begin with; false on failure
     */
    private static boolean migrateClientsConfig(File olddir, File todir) {
        File oldFile = new File(olddir, "clients.config");
        if (!oldFile.exists())
            return true;
        File newFile = new File(todir, "clients.config");
        try (BufferedInputStream in = new BufferedInputStream(new FileInputStream(oldFile));
             PrintWriter out = new PrintWriter(new BufferedWriter(new OutputStreamWriter(new SecureFileOutputStream(newFile), StandardCharsets.UTF_8)))) {
            out.println("# Modified by I2P User dir migration script");
            String s = null;
            boolean isDaemon = SystemVersion.isLinuxService();
            while ((s = DataHelper.readLine(in)) != null) {
                if (s.endsWith("\r"))
                    s = s.substring(0, s.length() - 1);
                if (s.endsWith("=\"eepsite/jetty.xml\"")) {
                    s = s.replace("=\"eepsite/jetty.xml\"", "=\"" + todir.getAbsolutePath() +
                                                            File.separatorChar + "eepsite" +
                                                            File.separatorChar + "jetty.xml\"");
                } else if (isDaemon && s.equals("clientApp.4.startOnLoad=true")) {
                    s = "clientApp.4.startOnLoad=false";
                }
                out.println(s);
            }
            System.err.println("Copied file: " + oldFile + " with modifications"); // NOSONAR S106 setup tool output
            if (out.checkError())
                throw new IOException("Failed write to " + newFile);
            return true;
        } catch (IOException ioe) {
            System.err.println("FAILED copy of: " + oldFile + ": " + ioe); // NOSONAR S106 setup tool output
            return false;
        }
    }

    /**
     * <p>Copy over the jetty.xml file with modifications
     * It was already copied over once in {@link #migrate}, throw that out and
     * do it again with modifications.
     *
     * @param olddir the directory holding the unmodified copy
     * @param todir the directory to write the modified copy to
     * @param filename the name of the file in both directories
     * @param oldString the text to search for in each line
     * @param newString the replacement for oldString
     * @return true if the copy succeeded, false if the file could not be read or written
     */
    static boolean migrateJettyXml(File olddir, File todir, String filename, String oldString, String newString) {
        File oldFile = new File(olddir, filename);
        if (!oldFile.exists())
            return true;
        File newFile = new File(todir, filename);
        try {
            migrateFileXML(oldFile, newFile, oldString, newString, null, null);
            System.err.println("Copied " + oldFile + " with modifications"); // NOSONAR S106 setup tool output
            return true;
        } catch (IOException ioe) {
            System.err.println("FAILED copy " + oldFile + ": " + ioe); // NOSONAR S106 setup tool output
            return false;
        }
    }

    /**
     * <p>Copy over a XML file with modifications.
     * Will overwrite any existing newFile.
     *
     * @param oldFile the source XML file to read
     * @param newFile the destination file, overwritten if it already exists
     * @param oldString the literal text to search for on each line
     * @param newString the text that replaces it
     * @param oldString2 a second literal text to search for, or null to skip
     * @param newString2 the text that replaces it, ignored when oldString2 is null
     * @throws IOException if the source cannot be read or the destination cannot be written
     * @since 0.9.66
     */
    static void migrateFileXML(File oldFile, File newFile, String oldString, String newString,
                               String oldString2, String newString2) throws IOException {
        try (BufferedInputStream in = new BufferedInputStream(new FileInputStream(oldFile));
             PrintWriter out = new PrintWriter(new BufferedWriter(new OutputStreamWriter(new SecureFileOutputStream(newFile), StandardCharsets.UTF_8)))) {
            String s = null;
            while ((s = DataHelper.readLine(in)) != null) {
                if (s.endsWith("\r"))
                    s = s.substring(0, s.length() - 1);
                if (s.indexOf(oldString) >= 0) {
                    s = s.replace(oldString, newString);
                }
                if (oldString2 != null && s.indexOf(oldString2) >= 0) {
                    s = s.replace(oldString2, newString2);
                }
                out.println(s);
            }
            out.println("<!-- Modified by I2P User dir migration script -->");
            System.err.println("Copied file: " + oldFile + " with modifications"); // NOSONAR S106 setup tool output
        }
    }

    /**
     * <p>Recursive copy a file or dir to a dir.
     *
     * @param src file or directory, need not exist
     * @param targetDir the directory to copy to, will be created if it doesn't exist
     * @return true for success OR if src does not exist
     */
    private static boolean copy(File src, File targetDir) {
        if (!src.exists())
            return true;
        if (!targetDir.exists()) {
            if (!targetDir.mkdir()) {
                System.err.println("FAILED copy " + src.getPath()); // NOSONAR S106 setup tool output
                return false;
            }
            System.err.println("Created directory: " + targetDir.getPath()); // NOSONAR S106 setup tool output
        }
        // SecureDirectory is a File so this works for non-directories too
        File targetFile = new SecureDirectory(targetDir, src.getName());
        if (!src.isDirectory())
            return copyFile(src, targetFile);
        File[] children = src.listFiles();
        if (children == null) {
            System.err.println("FAILED copy " + src.getPath()); // NOSONAR S106 setup tool output
            return false;
        }
        // make it here so even empty dirs get copied
        if (!targetFile.exists()) {
            if (!targetFile.mkdir()) {
                System.err.println("FAILED copy " + src.getPath()); // NOSONAR S106 setup tool output
                return false;
            }
            System.err.println("Created file: " + targetFile.getPath()); // NOSONAR S106 setup tool output
        }
        boolean rv = true;
        for (int i = 0; i < children.length; i++) {
            rv &= copy(children[i], targetFile);
        }
        return rv;
    }

    /**
     * <p>Copy a file with secure permissions.
     *
     * @param src not a directory, must exist
     * @param dst not a directory, will be overwritten if existing, will be mode 600
     *            (best effort; on non-POSIX filesystems such as Windows only the
     *            read-only attribute is affected)
     * @return true if it was copied successfully
     */
    static boolean copyFile(File src, File dst) {
        if (!src.exists()) return false;
        boolean rv = true;

        try (BufferedInputStream in = new BufferedInputStream(new FileInputStream(src));
             BufferedOutputStream out = new BufferedOutputStream(new SecureFileOutputStream(dst))) {
            DataHelper.copy(in, out);
            System.err.println("Copied file: " + src.getPath()); // NOSONAR S106 setup tool output
        } catch (IOException ioe) {
            System.err.println("FAILED copy " + src.getPath() + ": " + ioe); // NOSONAR S106 setup tool output
            rv = false;
        }
        if (rv)
            dst.setLastModified(src.lastModified()); // NOSONAR false positive S899
        return rv;
    }

    /**
     * <p>Recursive touch all files in a dir to a given time.
     *
     * @param target the directory or file to touch, must exist
     * @param time the modification time in milliseconds since the epoch
     * @since 0.8.13
     */
    private static void touchRecursive(File target, long time) {
        if (!target.exists())
            return;
        if (target.isFile()) {
            target.setLastModified(time); // NOSONAR false positive S899
            return;
        }
        if (!target.isDirectory())
            return;
        File[] children = target.listFiles();
        if (children == null)
            return;
        for (int i = 0; i < children.length; i++) {
            touchRecursive(children[i], time);
        }
    }

}
