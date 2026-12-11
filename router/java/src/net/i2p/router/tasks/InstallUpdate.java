package net.i2p.router.tasks;

import java.io.BufferedInputStream;
import java.io.BufferedReader;
import java.io.File;
import java.io.FileInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.util.HashMap;
import java.util.Locale;
import java.util.Map;
import java.util.Properties;
import net.i2p.router.Router;
import net.i2p.router.RouterContext;
import net.i2p.router.RouterVersion;
import net.i2p.util.FileUtil;
import net.i2p.util.SystemVersion;

/**
 * <p>Automatic I2P router update installer and processor.
 * <p>
 * This class handles the complete update process when an i2pupdate.zip
 * file is present in the router or base directory. It performs a
 * comprehensive update including verification, extraction, cleanup,
 * and restart procedures.
 * <p><strong>Update Process:</strong></p>
 * <ul>
 * <li>Searches for i2pupdate.zip in router dir or base dir</li>
 * <li>Verifies write permissions to target directory</li>
 * <li>Validates ZIP file integrity and structure</li>
 * <li>Updates router configuration with version information</li>
 * <li>Extracts update files to base directory</li>
 * <li>Processes deletelist.txt for obsolete file removal</li>
 * <li>Cleans up native libraries (jbigi, jcpuid)</li>
 * <li>Removes update file and restarts JVM</li>
 * </ul>
 * <p><strong>Error Handling:</strong></p>
 * <ul>
 * <li>Renames failed updates to "BAD-i2pupdate.zip"</li>
 * <li>Summarizes file deletions at end of process</li>
 * <li>Handles permission issues gracefully</li>
 * <li>Performs cleanup even on partial failures</li>
 * </ul>
 * <p><strong>Restart Behavior:</strong></p>
 * <ul>
 * <li>With wrapper: Automatic restart after update</li>
 * <li>Without wrapper: Manual restart required</li>
 * <li>Exit code: Router.EXIT_HARD_RESTART</li>
 * </ul>
 * <p>If no update file is found, performs routine maintenance
 * including native library cleanup and deletion list processing.</p>
 *
 * @since 0.9.20 moved from Router.java
 */
public class InstallUpdate {

    /** <p>Utility class, not intended for instantiation. */
    private InstallUpdate() {}

    /** <p>File listing what the previous update installed. */
    private static final String DELETE_FILE = "deletelist.txt";

    /**
     * <p>The version of the wrapper that started this JVM. The wrapper passes it on
     * the JVM command line itself, so it is set whenever the router runs under
     * the wrapper and absent under runplain.sh, where there is no wrapper to
     * update.
     */
    private static final String WRAPPER_VERSION_PROP = "wrapper.version";

    /**
     * <p>Where an update leaves the wrapper release it staged. The launcher, the
     * native library it loads and the jar it starts belong to the process the
     * router runs under, and a restart from the console re-launches only the JVM,
     * so no update can put them in place while the router is running. The
     * install-wrapper scripts do, once the wrapper is stopped.
     */
    private static final String WRAPPER_STAGED_DIR = "lib/wrapper";

    /** <p>Names the release staged in {@link #WRAPPER_STAGED_DIR}. */
    private static final String WRAPPER_STAGED_VERSION = WRAPPER_STAGED_DIR + "/version.txt";

    /** <p>Name the update gives the unix script, at the install root. */
    private static final String WRAPPER_SCRIPT_UNIX_NAME = "install-wrapper.sh";

    /** <p>Name the update gives the Windows script, at the install root. */
    private static final String WRAPPER_SCRIPT_WINDOWS_NAME = "install-wrapper.ps1";

    /**
     * <p>Installs the staged wrapper files on linux, FreeBSD and macOS. Named for
     * <code>sh</code> so the line also works on an install that extracted the
     * script before its execute bit was set, where it is not runnable on its own.
     */
    private static final String WRAPPER_SCRIPT_UNIX = "sh ./" + WRAPPER_SCRIPT_UNIX_NAME;

    /** <p>Installs the staged wrapper files on Windows. */
    private static final String WRAPPER_SCRIPT_WINDOWS = ".\\" + WRAPPER_SCRIPT_WINDOWS_NAME;

    /**
     * <p>Install updates from i2pupdate.zip file if present.
     *
     * @param r the router instance, must have a valid context
     * @since 0.9.20 moved from Router.java
     */
    public static void installUpdates(Router r) {
        RouterContext context = r.getContext();
        File updateFile = new File(context.getRouterDir(), Router.UPDATE_FILE);
        boolean exists = updateFile.exists();
        if (!exists) {
            updateFile = new File(context.getBaseDir(), Router.UPDATE_FILE);
            exists = updateFile.exists();
        }
        if (exists) {
            // do a simple permissions test, if it fails leave the file in place and don't restart
            File test = new File(context.getBaseDir(), "history.txt");
            if ((test.exists() && !test.canWrite()) || (!context.getBaseDir().canWrite())) {
                System.out.println("No write permissions on " + context.getBaseDir() +
                                   " -> Not extracting the update"); // NOSONAR post-update
                return;
            }
            System.out.println("Update file exists: " + updateFile +
                               " -> Installing"); // NOSONAR post-update
            // verify the whole thing first
            boolean ok = FileUtil.verifyZip(updateFile);
            Map<String, String> config = null;
            if (ok) {
                // Built here, before the extract, not where it is saved: reading
                // RouterVersion loads that class, and after the extract the jars on
                // disk are the new ones while this JVM still runs the old classes.
                config = new HashMap<>(4);
                config.put("router.updateLastInstalled", "" + System.currentTimeMillis());
                config.put("router.previousVersion", RouterVersion.VERSION);
                config.put("router.previousFullVersion", RouterVersion.FULL_VERSION);
                ok = FileUtil.extractZip(updateFile, context.getBaseDir());
                if (ok) {
                    // FileUtil and this class are already loaded, so the execute
                    // bit is still settable here, unlike anything not yet loaded.
                    makeWrapperScriptsExecutable(context.getBaseDir());
                }
            }
            if (ok) {
                // Saved only once the archive is on disk. Written before the extract,
                // an update that failed halfway was still recorded as installed with
                // the running version pinned as the previous one, so nothing retried
                // and the console reported a version the router was not running.
                r.saveConfig(config, null);
            }

            // Very important - we have now trashed our jars.
            // After this point, do not use any new I2P classes, or they will fail to load
            // and we will die with NCDFE.
            try {
                if (ok) {
                    // We do this here so we may delete old jars before we restart
                    deleteListedFiles(context);
                    System.out.println("Update installed successfully"); // NOSONAR post-update
                } else {
                    System.out.println("Update failed"); // NOSONAR post-update
                    // we can't leave the file in place or we'll continually restart, so rename it
                    File bad = new File(context.getRouterDir(), "BAD-" + Router.UPDATE_FILE);
                    if (updateFile.renameTo(bad)) {
                        System.out.println("Moved the update file to " +
                                           bad); // NOSONAR post-update
                    } else {
                        System.out.println("Could not rename the update file" +
                                           " to " + bad); // NOSONAR post-update
                    }
                }
                if (ok) {
                    if (!updateFile.delete()) {
                        System.out.println("Unable to delete " + updateFile); // NOSONAR post-update
                        updateFile.deleteOnExit();
                    }
                }
                if (context.hasWrapper())
                    System.out.println("Restarting after the update"); // NOSONAR post-update
                else
                    System.out.println("Exiting after the update -> Restart I2P+ manually" +
                                       " (no service manager)"); // NOSONAR post-update
            } catch (Throwable t) { // NOSONAR catches NoClassDefFoundError
                // hopefully the update file got deleted or we will loop
            }
            System.exit(Router.EXIT_HARD_RESTART);
        } else {
            deleteJbigiFiles(context);
            deleteListedFiles(context);
            reportWrapperUpdate(context);
        }
    }

    /**
     * <p>Say what to do when this install holds a wrapper release that an update
     * staged but could not install itself. Called on every start until the
     * staged files are put in place, so the notice is not a one-line accident in
     * the middle of an update log.
     *
     * @param context provides the base directory holding the staged release
     */
    private static void reportWrapperUpdate(RouterContext context) {
        String running = System.getProperty(WRAPPER_VERSION_PROP);
        if (running == null)
            return;
        String staged = stagedWrapperVersion(new File(context.getBaseDir(), WRAPPER_STAGED_VERSION));
        String notice = wrapperUpdateNotice(staged, running);
        if (notice != null) {
            makeWrapperScriptsExecutable(context.getBaseDir());
            System.out.println(notice); // NOSONAR startup notice, before the log is up
        }
    }

    /**
     * <p>Gives the two scripts an update stages the execute bit that extracting a
     * zip drops, so the operator can run the one the notice names rather than
     * having to know to start it with an interpreter. It also covers an install
     * that extracted the scripts under an older release, since this runs on every
     * start that still has a wrapper waiting to be installed.
     *
     * @param baseDir the install the update was extracted into
     * @since 0.9.72+
     */
    static void makeWrapperScriptsExecutable(File baseDir) {
        FileUtil.setExecutable(new File(baseDir, WRAPPER_SCRIPT_UNIX_NAME));
        FileUtil.setExecutable(new File(baseDir, WRAPPER_SCRIPT_WINDOWS_NAME));
    }

    /**
     * <p>Read the wrapper release an update staged, or null when this install holds
     * no staged release.
     *
     * @param versionFile the version.txt inside the staged lib/wrapper directory
     * @return the release it names, such as 3.7.4, or null if there is none to read
     */
    static String stagedWrapperVersion(File versionFile) {
        if (!versionFile.isFile())
            return null;
        Properties props = new Properties();
        try (InputStream in = new BufferedInputStream(new FileInputStream(versionFile))) {
            props.load(in);
        } catch (IOException ioe) {
            return null;
        }
        String version = props.getProperty("WRAPPER_VERSION");
        return version != null ? version.trim() : null;
    }

    /**
     * <p>The line to print when the staged release is newer than the wrapper that
     * started this JVM, or null when there is nothing to report. Split out of the
     * startup path so the comparison and the wording are testable without an
     * install directory.
     *
     * @param staged the release staged under lib/wrapper, or null if none
     * @param running the version of the wrapper running this JVM, or null if it
     *                is not running under a wrapper at all
     * @return the message to print, or null if nothing is waiting to be installed
     */
    static String wrapperUpdateNotice(String staged, String running) {
        if (staged == null || running == null || compareVersions(staged, running) <= 0)
            return null;
        String script = SystemVersion.isWindows() ? WRAPPER_SCRIPT_WINDOWS : WRAPPER_SCRIPT_UNIX;
        return "New wrapper release staged -> Run " + script +
               "\n* Staged: " + staged + " * Running: " + running;
    }

    /**
     * <p>Compare two dotted numeric versions, the form the wrapper and the updater
     * both use. A field missing on one side counts as zero, so 3.7 equals 3.7.0,
     * and a field that is not a plain number compares as zero.
     *
     * @param one the first version, such as 3.7.4
     * @param two the second version
     * @return negative if one is older, zero if they are the same release, positive if newer
     */
    static int compareVersions(String one, String two) {
        String[] a = one.split("\\.");
        String[] b = two.split("\\.");
        for (int i = 0; i < Math.max(a.length, b.length); i++) {
            int x = i < a.length ? versionField(a[i]) : 0;
            int y = i < b.length ? versionField(b[i]) : 0;
            if (x != y)
                return x < y ? -1 : 1;
        }
        return 0;
    }

    /**
     * <p>One dotted field of a version as a number, zero if it is not a plain number.
     *
     * @param field one component of a version, such as the 7 of 3.7.4
     * @return its value, or zero if it does not parse
     */
    private static int versionField(String field) {
        try {
            return Integer.parseInt(field);
        } catch (NumberFormatException nfe) {
            return 0;
        }
    }

    /**
     * <p>Remove extracted libjbigi.so and libjcpuid.so files if we have a newer jbigi.jar,
     * so the new ones will be extracted.
     * We do this after the restart, not after the extract, because it's safer, and
     * because people may upgrade their jbigi.jar file manually.
     * <p>
     * Copied from NativeBigInteger, which we can't access here or the
     * libs will get loaded.
     *
     * @param context provides the lib directory holding jbigi.jar and the base
     *                directory holding the extracted native libraries
     */
    private static void deleteJbigiFiles(RouterContext context) {
        boolean isX86 = SystemVersion.isX86();
        String osName = System.getProperty("os.name").toLowerCase(Locale.US);
        boolean isWin = SystemVersion.isWindows();
        boolean isMac = SystemVersion.isMac();
        boolean goodOS = isWin || isMac || osName.contains("linux") || osName.contains("freebsd");

        File jbigiJar = new File(context.getLibDir(), "jbigi.jar");
        if (goodOS && jbigiJar.exists()) {
            String libPrefix = (isWin ? "" : "lib");
            String libSuffix;
            if (isWin) {
                libSuffix = ".dll";
            } else if (isMac) {
                libSuffix = ".jnilib";
            } else {
                libSuffix = ".so";
            }

            if (isX86) {
                deleteNativeLib(jbigiJar, new File(context.getBaseDir(), libPrefix + "jcpuid" + libSuffix));
            }
            if (isX86 || SystemVersion.isARM()) {
                deleteNativeLib(jbigiJar, new File(context.getBaseDir(), libPrefix + "jbigi" + libSuffix));
            }
        }
    }

    /**
     * <p>Delete a native library if the jbigi.jar is newer.
     * Copies to .bak first, then deletes.
     *
     * @param jbigiJar the jar whose modification time is compared with the library's
     * @param lib the native library file to back up and delete
     */
    private static void deleteNativeLib(File jbigiJar, File lib) {
        if (lib.canWrite() && jbigiJar.lastModified() > lib.lastModified()) {
            String path = lib.getAbsolutePath();
            if (FileUtil.copy(path, path + ".bak", true, true)) {
                if (lib.delete()) {
                    System.out.println("New jbigi.jar detected -> Moved the native library" +
                                       "\n* Old copy: " + path + ".bak"); // NOSONAR post-update
                } else {
                    System.out.println("New jbigi.jar detected -> Could not delete " +
                                       lib.getName()); // NOSONAR post-update
                }
            }
        }
    }

    /**
     * <p>Delete all files listed in the delete file.
     * Format: One file name per line, comment lines start with '#'.
     * All file names must be relative to $I2P, absolute file names not allowed.
     * Summarizes deletions at the end.
     * Use no new I2P classes here so it may be called after zip extraction.
     *
     * @param context provides the base directory holding the delete file
     * @since 0.8.12
     */
    private static void deleteListedFiles(RouterContext context) {
        File deleteFile = new File(context.getBaseDir(), DELETE_FILE);
        if (!deleteFile.exists())
            return;
        int deleted = 0;
        int failed = 0;
        // this is similar to FileUtil.readTextFile() but we can't use any I2P classes here
        try (BufferedInputStream fis = new BufferedInputStream(new FileInputStream(deleteFile));
             BufferedReader in = new BufferedReader(new InputStreamReader(fis, StandardCharsets.UTF_8))) {
            String line;
            while ( (line = in.readLine()) != null) {
                String fl = line.trim();
                if (fl.isEmpty() || fl.startsWith("#")) continue;
                if (fl.contains("..")) continue;
                if (fl.startsWith("/") || fl.startsWith("\\")) continue;
                File df = new File(context.getBaseDir(), fl);
                if (!df.exists()) continue;
                boolean ok;
                if (df.isDirectory()) {
                    ok = deleteDir(df);
                } else {
                    ok = df.delete();
                }
                if (ok) {
                    deleted++;
                } else {
                    failed++;
                }
            }
        } catch (IOException ioe) { /* ignored */ }
        deleteFile.delete();
        if (deleted > 0 || failed > 0) {
            StringBuilder sb = new StringBuilder("Update file deletions -> Deleted: ");
            sb.append(deleted);
            if (failed > 0) {
                sb.append(" * Failed: ").append(failed);
            }
            System.out.println(sb.toString()); // NOSONAR post-update
        }
    }

    /**
     * <p>Recursive directory delete.
     *
     * @param dir the directory to delete along with everything inside it
     * @return true if the directory was deleted
     */
    private static boolean deleteDir(File dir) {
        File[] files = dir.listFiles();
        if (files != null) {
            for (File f : files) {
                if (f.isDirectory()) {
                    deleteDir(f);
                } else {
                    f.delete(); // NOSONAR false positive S899
                }
            }
        }
        return dir.delete();
    }
}
