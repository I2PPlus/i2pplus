package net.i2p.router.startup;
/*
 * free (adj.): unencumbered; not under the control of others
 * Released into the public domain
 * with no warranty of any kind, either expressed or implied.
 */

import java.io.File;
import java.io.IOException;
import java.util.List;
import net.i2p.router.RouterContext;
import net.i2p.util.FileUtil;
import net.i2p.util.Log;
import net.i2p.util.VersionComparator;

/**
 * <p>Second migration, as of 2.9.0.
 * <p>
 * Migrate all the jetty*.xml files to change
 * Ref id= to Ref refid= because dup ids is a fatal error.
 * Also migrate the old configure.dtd to configure_9_3.dtd.
 * Reference: https://github.com/jetty/jetty.project/issues/12881
 * </p>
 * <p>
 * First migration, as of 0.9.30:
 * <p>
 * Migrate the {@code clients.config} and jetty.xml files
 * from Jetty 5/6 to Jetty 7/8.
 * Also migrate jetty.xml from Jetty 7/8 to Jetty 9.
 * <p>
 * For each client for class org.mortbay.jetty.Server:
 * <pre>
 *  Let $D be the dir that jetty.xml is in (usually ~/.i2p/eepsite)
 *  Saves $D/jetty.xml to $D/jetty6.xml
 *  Copies $I2P/eepsite-jetty7/jetty.xml to $D/jetty.xml, edited for $D
 *  Copies $I2P/eepsite-jetty7/jetty-ssl.xml to $D/jetty-ssl.xml, edited for $D
 *  Copies $I2P/eepsite-jetty7/jetty-rewrite.xml to $D/jetty-rewrite.xml
 *  Copies $I2P/eepsite-jetty7/context/base-context.xml to $D/jetty.xml, edited for $D
 *  Copies $I2P/eepsite-jetty7/context/cgi-context.xml to $D/jetty.xml, edited for $D
 *  Copies $I2P/eepsite-jetty7/etc/* to $D/etc
 *  Changes main class in clients.config
 * </pre>
 * Copies {@code clients.config} to {@code clients.config.jetty6};
 * Saves new {@code clients.config}.
 * <p>
 * Does NOT preserve port number, thread counts, etc. in the migration to 7/8.
 * DOES preserve everything in the migration to 9.
 */
abstract class MigrateJetty {
    /** <p>Not called, the migration class is never instantiated. */
    private MigrateJetty() {}

    /** <p>True once the migration was checked. */
    private static boolean _wasChecked;
    /** <p>True if the latest Jetty is installed. */
    private static boolean _hasLatestJetty;

    /** <p>Class present only in the old Jetty 6. */
    private static final String OLD_CLASS = "org.mortbay.jetty.Server";
    /** <p>Main class present only in the old Jetty 6. */
    private static final String OLD_CLASS_6 = "org.mortbay.start.Main";
    /** <p>Class of the current Jetty launcher. */
    private static final String NEW_CLASS = "net.i2p.jetty.JettyStart";
    /** <p>Class testing that the new Jetty works. */
    private static final String TEST_CLASS = "org.eclipse.jetty.server.Server";
    /** <p>Suffix of the Jetty 6 config backups. */
    private static final String BACKUP_SUFFIX = ".jetty6";
    /** <p>Suffix of the Jetty 8 config backups. */
    private static final String BACKUP_SUFFIX_8 = ".jetty8";
    /** <p>Suffix of the Jetty 9 config backups. */
    private static final String BACKUP_SUFFIX_9 = ".jetty9-id";
    /** <p>Config key marking the Jetty 9 migration done. */
    private static final String PROP_JETTY9_MIGRATED = "router.startup.jetty9.migrated";
    /** <p>Config key marking the second migration done. */
    private static final String PROP_JETTY9_MIGRATED_2 = "router.startup.jetty-ids.migrated";

    /**
     * <p>For each entry in apps, if the main class is an old Jetty class,
     * migrate it to the new Jetty class, and update the Jetty config files.
     *
     * @param ctx router context used to read app configs and save migration flags
     * @param apps installed client apps whose main class and config may be rewritten
     */
    public static void migrate(RouterContext ctx, List<ClientAppConfig> apps) {
        Log log = ctx.logManager().getLog(MigrateJetty.class);
        if (ctx.getBooleanProperty(PROP_JETTY9_MIGRATED_2)) {return;}
        String installed = ctx.getProperty("router.firstVersion");
        if (installed != null && VersionComparator.comp(installed, "2.9.0") >= 0) {
            ctx.router().saveConfig(PROP_JETTY9_MIGRATED_2, "true");
            return;
        }
        boolean migrated1 = ctx.getBooleanProperty(PROP_JETTY9_MIGRATED);
        if (!migrated1 && installed != null && VersionComparator.comp(installed, "0.9.30") >= 0) {
            ctx.router().saveConfig(PROP_JETTY9_MIGRATED, "true");
            migrated1 = true;
        }
        boolean migration2success = false;
        for (int i = 0; i < apps.size(); i++) {
            ClientAppConfig app = apps.get(i);
            String client;
            String backupSuffix;
            if (migrated1) {
                if (app.className.equals(NEW_CLASS)) {
                    client = "client application " + i + " [" + app.clientName +
                             "] to fix DTDs and duplicate ids";
                    backupSuffix = BACKUP_SUFFIX_9;
                } else {
                    continue;
                }
            } else {
                if (app.className.equals(NEW_CLASS)) {
                    client = "client application " + i + " [" + app.clientName +
                             "] from Jetty 7/8 to Jetty 9";
                    backupSuffix = BACKUP_SUFFIX_8;
                } else if (app.className.equals(OLD_CLASS) || app.className.equals(OLD_CLASS_6)) {
                    client = "client application " + i + " [" + app.clientName +
                             "] from Jetty 5/6 " + app.className +
                             " to Jetty 9 " + NEW_CLASS;
                    backupSuffix = BACKUP_SUFFIX;
                } else {
                    continue;
                }
            }
            if (!hasLatestJetty()) {
                if (log.shouldWarn())
                    log.warn("WARNING: Jetty 7 unavailable, cannot migrate " + client);
                continue;
            }
            if (app.args == null)
                continue;
            // remove quotes
            String[] args = LoadClientAppsJob.parseArgs(app.args);
            if (args.length == 0)
                continue;
            if (!migrated1) {
                // migration from 0.9.29 or earlier (2017-02-27) straight to 2.9.0 or later
                if (log.shouldWarn())
                    log.warn("WARNING: Unable to migrate " + client +
                                       ", delete client or uninstall and reinstall I2P+");
                app.disabled = true;
                continue;
            }
            if (log.shouldWarn())
                log.warn("Migrating " + client);
            // migration 2 below here
            // Note that JettyStart automatically copies and adds jetty-gzip.xml
            // to the command line, not in the arg list here,
            // but it does not contain anything we need to fix.
            for (String xml : args) {
                if (!xml.endsWith(".xml"))
                    continue;
                File xmlFile = new File(xml);
                if (!xmlFile.isAbsolute())
                    xmlFile = new File(ctx.getAppDir(), xml);
                if (!xmlFile.exists()) {
                    if (log.shouldWarn())
                        log.warn("WARNING: XML file " + xmlFile + " not found, cannot migrate " + client);
                    continue;
                }
                boolean ok = backupFile(xmlFile, backupSuffix);
                if (!ok) {
                    if (log.shouldWarn())
                        log.warn("WARNING: Failed to backup up XML file " + xmlFile + ", cannot migrate " + client);
                    continue;
                }
                File tmpFile = new File(xmlFile + ".tmp");
                try {
                    WorkingDir.migrateFileXML(xmlFile, tmpFile,
                                              "<Ref id=", "<Ref refid=",
                                              "/jetty/configure.dtd", "/jetty/configure_9_3.dtd");
                    ok = FileUtil.rename(tmpFile, xmlFile);
                    if (!ok)
                        throw new IOException();
                } catch (IOException ioe) {
                    if (log.shouldWarn())
                        log.warn("WARNING: Failed to migrate XML file " + xmlFile +
                                           ", cannot migrate " + client);
                    continue;
                }
                migration2success = true;
            }
            if (log.shouldWarn())
                log.warn("Migrated " + client);
        }
        if (migration2success)
            ctx.router().saveConfig(PROP_JETTY9_MIGRATED_2, "true");
    }

    /**
     * <p>Whether the latest Jetty (7/8/9) is available.
     *
     * @return true if the Jetty client test class loads
     */
    private static boolean hasLatestJetty() {
        if (!_wasChecked) {
            try {
                LoadClientAppsJob.testClient(TEST_CLASS, null);
                _hasLatestJetty = true;
            } catch (ClassNotFoundException cnfe) { /* ignored */ }
            _wasChecked = true;
        }
        return _hasLatestJetty;
    }

    /**
     * <p>Backup a file with given suffix.
     *
     * @param from the file to back up
     * @param suffix appended to the original name for the backup copy
     * @return true if the copy succeeded, or if there was nothing to copy; false
     *         if the copy failed
     */
    private static boolean backupFile(File from, String suffix) {
        if (!from.exists())
            return true;
        File to = new File(from.getAbsolutePath() + suffix);
        if (to.exists())
            to = new File(to.getAbsolutePath() + "." + System.currentTimeMillis());
        boolean rv = WorkingDir.copyFile(from, to);
        if (rv)
            System.err.println("Backed up file " + from + " to " + to); // NOSONAR migration code
        else
            System.err.println("Failed to back up file " + from +
                               " to " + to); // NOSONAR migration code
        return rv;
    }
}
