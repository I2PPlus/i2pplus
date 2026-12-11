package net.i2p.router.startup;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

import java.io.BufferedReader;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStreamReader;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashSet;
import java.util.List;
import java.util.Set;

import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

import java.util.Properties;

import net.i2p.I2PAppContext;
import net.i2p.client.I2PClientFactory;

/**
 * <p>The one-time pass that moves the loose files of a data directory into the
 * directories they belong to. The two decisions that decide what moves are tested
 * here: whether a file is really a private key file, so a <code>.dat</code> file in
 * some other format is never moved; and how a config value that named a moved file
 * has to change, so a key file kept in a location of its own is left alone.
 *
 * <p>All fixtures are built under a temporary folder, never the source tree.
 *
 * @since 0.9.72+
 */
public class DataDirMigrationTest {

    /**
     * <p>Runs the migration cases; it holds no state.
     */
    public DataDirMigrationTest() {}

    /**
     * <p>Stands in for the data directory.
     */
    @Rule
    public TemporaryFolder _tmp = new TemporaryFolder();

    /**
     * <p>The pass runs for an installation that never recorded a layout, and never
     * again once it has recorded the current one.
     */
    @Test
    public void runsOncePerInstallation() {
        assertTrue(DataDirMigration.needed(0));
        assertTrue(DataDirMigration.needed(DataDirMigration.LAYOUT_VERSION - 1));
        assertFalse(DataDirMigration.needed(DataDirMigration.LAYOUT_VERSION));
        assertFalse(DataDirMigration.needed(DataDirMigration.LAYOUT_VERSION + 1));
    }

    /**
     * <p>A file written by the destination-key generator is a private key file.
     *
     * @throws Exception if the key file cannot be generated or written
     */
    @Test
    public void generatedKeyFileIsRecognized() throws Exception {
        File f = keyFile();
        assertTrue(DataDirMigration.isKeyFile(f, I2PClientFactory.createClient()));
    }

    /**
     * <p>A <code>.dat</code> file in another format is not key material, and neither is
     * a file too small to hold keys - the transient session keys file and stray
     * scratch files are the cases this keeps in place.
     *
     * @throws Exception if a fixture cannot be written
     */
    @Test
    public void otherFilesAreNotKeyFiles() throws Exception {
        StringBuilder buf = new StringBuilder(600);
        for (int i = 0; i < 600; i++) {buf.append("not a key file, just text, index ").append(i).append('\n');}
        File text = _tmp.newFile("sessionKeys.dat");
        try (OutputStream out = new FileOutputStream(text)) {
            out.write(buf.toString().getBytes(StandardCharsets.UTF_8));
        }
        assertFalse(DataDirMigration.isKeyFile(text, I2PClientFactory.createClient()));

        File tiny = _tmp.newFile("tiny.dat");
        try (OutputStream out = new FileOutputStream(tiny)) {out.write("short".getBytes(StandardCharsets.UTF_8));}
        assertFalse(DataDirMigration.isKeyFile(tiny, I2PClientFactory.createClient()));

        assertFalse(DataDirMigration.isKeyFile(new File(_tmp.getRoot(), "absent.dat"),
                                              I2PClientFactory.createClient()));
    }

    /**
     * <p>A value that named a moved file by absolute path inside the data directory
     * becomes the bare name the key directory resolves; a value that was already a
     * bare name needs nothing.
     *
     * @throws Exception if the config file cannot be written
     */
    @Test
    public void absolutePathIntoTheDataDirBecomesAName() throws Exception {
        File config = write("63-harry.config",
                            "# a comment that must survive",
                            "name=harry.i2p",
                            "privKeyFile=" + _tmp.getRoot() + "/harry.dat",
                            "spoofedHost=harry.i2p");
        Set<String> moved = new HashSet<>(Collections.singletonList("harry.dat"));
        assertTrue(DataDirMigration.rewriteValues(config, DataDirMigration.KEY_FILE_PROPS, moved, _tmp.getRoot()));
        List<String> lines = read(config);
        assertEquals(Arrays.asList("# a comment that must survive",
                                   "name=harry.i2p",
                                   "privKeyFile=harry.dat",
                                   "spoofedHost=harry.i2p"), lines);
    }

    /**
     * <p>A key file kept outside the data directory is not the migration's to move, so
     * the value that names it is not rewritten either - and a value naming a file
     * that did not move stays as it was.
     *
     * @throws Exception if the config file cannot be written
     */
    @Test
    public void customLocationIsLeftAlone() throws Exception {
        File config = write("64-custom.config",
                            "privKeyFile=/opt/keys/harry.dat",
                            "option.altPrivKeyFile=" + _tmp.getRoot() + "/other.dat");
        Set<String> moved = new HashSet<>(Collections.singletonList("harry.dat"));
        assertFalse("nothing to rewrite",
                    DataDirMigration.rewriteValues(config, DataDirMigration.KEY_FILE_PROPS, moved, _tmp.getRoot()));
        assertEquals(Arrays.asList("privKeyFile=/opt/keys/harry.dat",
                                   "option.altPrivKeyFile=" + _tmp.getRoot() + "/other.dat"), read(config));
    }

    /**
     * <p>A bare name that matches a moved file is already correct - the key directory
     * supplies the directory - so the file is not rewritten for it.
     *
     * @throws Exception if the config file cannot be written
     */
    @Test
    public void bareNameNeedsNoRewrite() throws Exception {
        File config = write("65-bare.config", "privKeyFile=harry.dat");
        Set<String> moved = new HashSet<>(Collections.singletonList("harry.dat"));
        assertFalse(DataDirMigration.rewriteValues(config, DataDirMigration.KEY_FILE_PROPS, moved, _tmp.getRoot()));
        assertEquals(Collections.singletonList("privKeyFile=harry.dat"), read(config));
    }

    /**
     * <p>The config files the pass rewrites are the <code>*.config</code> files in the
     * data directory and in each <code>*.config.d</code> directory beside it - not
     * the addressbook's text configs, and not a directory that merely ends in the
     * right suffix.
     *
     * @throws Exception if the fixtures cannot be created
     */
    @Test
    public void configFilesAreFound() throws Exception {
        _tmp.newFile("i2ptunnel.config");
        File dir = _tmp.newFolder("i2ptunnel.config.d");
        writeBytes(new File(dir, "63-harry.config"), "x=y");
        writeBytes(new File(dir, "notes.txt"), "x=y");
        _tmp.newFolder("backup.config.d");
        _tmp.newFile("addressbook.config.txt");
        List<File> found = DataDirMigration.configFiles(_tmp.getRoot());
        List<String> names = new ArrayList<>(found.size());
        for (File f : found) {names.add(f.getName());}
        assertEquals(2, found.size());
        assertTrue(names.contains("i2ptunnel.config"));
        assertTrue(names.contains("63-harry.config"));
    }

    /**
     * <p>The whole pass on a data directory laid out the way an installation that
     * predates the split directories has it: keys, key backups, the event log, the
     * ban log and the addressbook log all loose. Everything ends up under the key
     * directory or the log directory, the config values that named them by absolute
     * path are rewritten to names, and a file that is not key material stays where
     * it is.
     *
     * @throws Exception if a fixture cannot be created
     */
    @Test
    public void wholePassMovesTheLooseFiles() throws Exception {
        File data = _tmp.getRoot();
        I2PAppContext ctx = context(data);

        keyFile();
        String filler = new String(new char[300]).replace('\0', 'x');
        File notKeys = write("sessionKeys.dat", "transient session keys, not a key file", filler);
        File keyBackup = _tmp.newFolder("keyBackup");
        writeBytes(new File(keyBackup, "privateEncryption.key"), "key");
        _tmp.newFolder("i2ptunnel-keyBackup");
        File keystore = _tmp.newFolder("keystore");
        writeBytes(new File(keystore, "console.ks"), "ks");
        writeBytes(new File(data, "router.keys.dat"), "router keys");
        writeBytes(new File(data, "router.info"), "the published router info");
        write("eventlog.txt", "1234 STARTED 0.9.71");
        _tmp.newFolder("sessionbans");
        File filter = _tmp.newFolder("filter");
        writeBytes(new File(filter, "webserver.txt"), "180/60 default",
                   "1/60 record " + data + "/accesslogs/visitors.txt",
                   "deny file " + data + "/filter/enemies.txt");
        File accesslogs = _tmp.newFolder("accesslogs");
        writeBytes(new File(accesslogs, "visitors.txt"), "someb32.b32.i2p");
        _tmp.newFolder("sybil-analysis");
        write("rdnscache.txt", "1.2.3.4=host.example");
        write("router.blindcache.dat", "blind build records");
        write("http_blocklist.txt", "/adm/", "/.env");
        write("http_blocklist_clients.txt", "someb32.b32.i2p");
        File rrd = _tmp.newFolder("rrd");
        writeBytes(new File(rrd, "router.graph.rrd"), "rrd");
        _tmp.newFolder("docs", "feed", "news");
        _tmp.newFolder("docs", "feed", "blocklist");
        write("docs/news.xml", "<rss/>");
        write("docs/feed/news/news-abc.xml.gz", "a fetched entry");
        write("docs/feed/blocklist/blocklist.txt", "# 2026-01-01T00:00:00Z");
        write("i2p.pid", "12345");
        write("i2p.status", "STARTED");
        write("i2p.java.status", "STARTED");
        write("i2p.anchor", "1");
        write("i2p.command", "restart");
        write("router.ping", "1234567890");
        write("routerjvm.pid", "23456");
        File ab = _tmp.newFolder("addressbook");
        write("addressbook/log.txt", "addressbook log line");
        File abConfig = write("addressbook/config.txt", "log=log.txt", "sub=1",
                              "router_addressbook=../hosts.txt", "master_addressbook=../userhosts.txt",
                              "private_addressbook=../privatehosts.txt",
                              "published_addressbook=../eepsite/docroot/hosts.txt");
        write("addressbook.log", "lifecycle lines an older build wrote");
        write("hosts.txt", "harry.i2p=dest");
        write("userhosts.txt", "user.i2p=dest");
        write("privatehosts.txt", "private.i2p=dest");
        write("hostsdb.blockfile", "blockfile");
        File tunnel = write("i2ptunnel.config", "name=harry.i2p", "privKeyFile=" + data + "/harry.dat",
                            "filterDefinition=" + data + "/filter/webserver.txt");

        assertTrue(DataDirMigration.migrate(ctx));

        assertTrue("the key file must be in the destination key directory",
                   new File(ctx.getDestinationsDir(), "harry.dat").isFile());
        assertFalse("the data directory must not keep a second copy", new File(data, "harry.dat").exists());
        assertTrue("a file that is not key material must stay put", notKeys.isFile());
        assertFalse("the redundant router key mirror must be removed", keyBackup.exists());
        assertTrue("the destination-key backups must move under the key directory",
                   new File(ctx.getKeyDir(), "destinations-backup").isDirectory());
        assertTrue("the keystores must move under the key directory",
                   new File(ctx.getKeyDir(), "keystore/console.ks").isFile());
        assertTrue("the router's own key file must be in the identity directory",
                   new File(ctx.getIdentityDir(), "router.keys.dat").isFile());
        assertFalse("and must not stay loose in the data directory",
                    new File(data, "router.keys.dat").exists());
        assertTrue("the router info must be in the identity directory beside it",
                   new File(ctx.getIdentityDir(), "router.info").isFile());
        assertFalse("and must not stay loose either",
                    new File(data, "router.info").exists());
        assertTrue("the event log must be in the log directory",
                   new File(ctx.getLogDir(), "eventlog.txt").isFile());
        assertTrue("the ban log must be in the log directory",
                   new File(ctx.getLogDir(), "sessionbans").isDirectory());
        assertTrue("the tunnel filters must be in the log directory",
                   new File(ctx.getLogDir(), "filter").isDirectory());
        assertTrue("the destinations the filters recorded must be in the log directory",
                   new File(ctx.getLogDir(), "accesslogs").isDirectory());
        assertTrue("the sybil analysis output must be in the log directory",
                   new File(ctx.getLogDir(), "sybil-analysis").isDirectory());
        assertTrue("the addressbook log must be in the log directory",
                   new File(ctx.getLogDir(), "addressbook.log").isFile());
        assertFalse("the older build's lifecycle log must not be left loose",
                    new File(data, "addressbook.log").exists());
        assertEquals("the addressbook config must name its log and its books by name",
                     Arrays.asList("log=addressbook.log", "sub=1", "router_addressbook=hosts.txt",
                                   "master_addressbook=userhosts.txt",
                                   "private_addressbook=privatehosts.txt",
                                   "published_addressbook=../eepsite/docroot/hosts.txt"),
                     read(abConfig));
        for (String name : DataDirMigration.ADDRESSBOOK_FILES) {
            assertTrue("the addressbook file must be in the addressbook directory: " + name,
                       new File(ab, name).isFile());
            assertFalse("and must not stay loose in the data directory: " + name,
                        new File(data, name).exists());
        }
        for (String name : DataDirMigration.CACHE_FILES) {
            assertTrue("the cache file must be in the cache directory: " + name,
                       new File(ctx.getCacheDir(), name).isFile());
            assertFalse("and must not stay loose in the data directory: " + name,
                        new File(data, name).exists());
        }
        assertTrue("the graphs' databases must be in the cache directory",
                   new File(ctx.getCacheDir(), "rrd/router.graph.rrd").isFile());
        assertTrue("the news feed must be in the feed directory",
                   new File(ctx.getFeedDir(), "news.xml").isFile());
        assertTrue("the fetched blocklist must be in the feed directory",
                   new File(ctx.getFeedDir(), "blocklist.txt").isFile());
        assertTrue("the fetched news entries must be under the cache directory",
                   new File(ctx.getCacheDir(), "news/news-abc.xml.gz").isFile());
        assertFalse("the data directory must not keep a docs/ it no longer uses",
                    new File(data, "docs").exists());
        for (String name : DataDirMigration.RUN_FILES) {
            assertTrue("the process file must be in the run directory: " + name,
                       new File(ctx.getPIDDir(), name).isFile());
            assertFalse("and must not stay loose in the data directory: " + name,
                        new File(data, name).exists());
        }
        for (String[] pair : DataDirMigration.HTTPBLOCK_FILES) {
            File moved = new File(ctx.getHttpblockDir(), pair[1]);
            if (!moved.isFile()) {continue;}
            assertTrue("the blocklist file must be in the blocklist directory: " + pair[1],
                       moved.isFile());
            assertFalse("and must not stay under its old name: " + pair[0],
                        new File(data, pair[0]).exists());
        }
        assertEquals("the tunnel config must name the key file by name, not by old path",
                     Arrays.asList("name=harry.i2p", "privKeyFile=harry.dat",
                                   "filterDefinition=" + new File(new File(ctx.getLogDir(), "filter"),
                                                                  "webserver.txt").getPath()),
                     read(tunnel));
        assertEquals("the definition file must name the files where they now live",
                     Arrays.asList("180/60 default",
                                   "1/60 record " + new File(new File(ctx.getLogDir(), "accesslogs"),
                                                             "visitors.txt").getPath(),
                                   "deny file " + new File(new File(ctx.getLogDir(), "filter"),
                                                           "enemies.txt").getPath()),
                     read(new File(new File(ctx.getLogDir(), "filter"), "webserver.txt")));
    }

    /**
     * <p>An installation that has already run the cache round holds the blocked-client
     * list under the cache directory, where that round's build wrote it. It moves to
     * the blocklist directory under the name the tunnels now use.
     *
     * @throws Exception if a fixture cannot be created
     */
    @Test
    public void blocklistsMoveFromTheCacheRoundToo() throws Exception {
        File data = _tmp.getRoot();
        File cache = _tmp.newFolder(I2PAppContext.CACHE_DIR_NAME);
        writeBytes(new File(cache, "http_blocklist_clients.txt"), "someb32.b32.i2p");
        write("http_blocklist.txt", "/adm/");
        I2PAppContext ctx = context(data);
        assertTrue(DataDirMigration.migrate(ctx));
        assertTrue("the client list must reach the blocklist directory by its new name",
                   new File(ctx.getHttpblockDir(), "blockedclients.txt").isFile());
        assertFalse("and must not stay under the cache directory",
                    new File(cache, "http_blocklist_clients.txt").exists());
        assertTrue("the patterns must reach the blocklist directory by their new name",
                   new File(ctx.getHttpblockDir(), "httpblocklist.txt").isFile());
    }

    /**
     * <p>A path that points outside this data directory is a file the operator put
     * somewhere else: it is not rewritten, and neither is the value that names it.
     *
     * @throws Exception if a fixture cannot be created
     */
    @Test
    public void pathsOutsideTheDataDirStayPut() throws Exception {
        File data = _tmp.getRoot();
        I2PAppContext ctx = context(data);
        File filter = _tmp.newFolder("filter");
        File definition = new File(filter, "webserver.txt");
        writeBytes(definition, "deny file /opt/i2p/filter/enemies.txt",
                   "1/60 record /home/other/.i2p/accesslogs/visitors.txt");
        File tunnel = write("i2ptunnel.config", "filterDefinition=" + data + "/filter/webserver.txt");

        assertTrue(DataDirMigration.migrate(ctx));

        assertEquals("paths into other directories must be left alone",
                     Arrays.asList("deny file /opt/i2p/filter/enemies.txt",
                                   "1/60 record /home/other/.i2p/accesslogs/visitors.txt"),
                     read(new File(new File(ctx.getLogDir(), "filter"), "webserver.txt")));
        assertEquals("the config must follow the definition file it names",
                     Arrays.asList("filterDefinition=" +
                                   new File(new File(ctx.getLogDir(), "filter"), "webserver.txt").getPath()),
                     read(tunnel));
    }

    /**
     * <p>A cache or feed path written into a config file follows the file it names, so a
     * value that pointed at the data directory points at the directory the file is in
     * now.
     *
     * @throws Exception if a fixture cannot be created
     */
    @Test
    public void pathsIntoTheCacheAndFeedMoveToo() throws Exception {
        File data = _tmp.getRoot();
        I2PAppContext ctx = context(data);
        write("rdnscache.txt", "1.2.3.4=host.example");
        _tmp.newFolder("rrd");
        _tmp.newFolder("docs", "feed", "news");
        write("docs/news.xml", "<rss/>");
        write("docs/feed/news/news-abc.xml.gz", "a fetched entry");
        File config = write("i2psnark.config", "graphfile=" + data + "/rrd/router.graph.rrd",
                            "cachefile=" + data + "/rdnscache.txt",
                            "newsfile=" + data + "/docs/news.xml",
                            "archive=" + data + "/docs/feed/news/news-abc.xml.gz");

        assertTrue(DataDirMigration.migrate(ctx));

        assertEquals("every path must follow the file it names",
                     Arrays.asList("graphfile=" + new File(ctx.getCacheDir(), "rrd/router.graph.rrd").getPath(),
                                   "cachefile=" + new File(ctx.getCacheDir(), "rdnscache.txt").getPath(),
                                   "newsfile=" + new File(ctx.getFeedDir(), "news.xml").getPath(),
                                   "archive=" + new File(ctx.getCacheDir(), "news/news-abc.xml.gz").getPath()),
                     read(config));
    }

    /**
     * <p>The <code>docs/</code> directory the feed files came out of is removed only when
     * it is empty - an operator's own file under it keeps the directory it sits in.
     *
     * @throws Exception if a fixture cannot be created
     */
    @Test
    public void aDocsDirectoryHoldingOtherFilesStays() throws Exception {
        File data = _tmp.getRoot();
        I2PAppContext ctx = context(data);
        _tmp.newFolder("docs", "feed", "blocklist");
        write("docs/news.xml", "<rss/>");
        write("docs/feed/blocklist/blocklist.txt", "# 2026-01-01T00:00:00Z");
        write("docs/notes.txt", "an operator's own file");

        assertTrue(DataDirMigration.migrate(ctx));

        assertTrue("the news feed must still move", new File(ctx.getFeedDir(), "news.xml").isFile());
        assertTrue("the fetched blocklist must still move",
                   new File(ctx.getFeedDir(), "blocklist.txt").isFile());
        assertTrue("the operator's own file must keep its directory",
                   new File(data, "docs/notes.txt").isFile());
        assertFalse("the feed subdirectories left empty must go",
                    new File(data, "docs/feed").exists());
    }

    /**
     * <p>The pass runs once: once the layout version is recorded - the caller writes
     * it to the router config after the pass returns - a second call does nothing,
     * so the data directory is not rescanned on every startup.
     *
     * @throws Exception if a fixture cannot be created
     */
    @Test
    public void secondRunDoesNothing() throws Exception {
        I2PAppContext ctx = context(_tmp.getRoot());
        keyFile();
        assertTrue(DataDirMigration.migrate(ctx));
        File moved = new File(ctx.getDestinationsDir(), "harry.dat");
        assertTrue(moved.isFile());
        Properties recorded = new Properties();
        recorded.setProperty(DataDirMigration.PROP_LAYOUT, Integer.toString(DataDirMigration.LAYOUT_VERSION));
        assertFalse(DataDirMigration.migrate(context(_tmp.getRoot(), recorded)));
        assertTrue("the moved file must stay where the first pass put it", moved.isFile());
    }

    /**
     * <p>A context whose data, key and log directories are the given folder and the
     * directories the context creates under it.
     *
     * @param data the folder to use as the data directory
     * @return a context over that folder
     */
    private I2PAppContext context(File data) {
        return context(data, new Properties());
    }

    /**
     * <p>A context whose data, key and log directories are the given folder and the
     * directories the context creates under it, with extra properties merged in.
     *
     * @param data the folder to use as the data directory
     * @param extra additional properties for the context
     * @return a context over that folder
     */
    private I2PAppContext context(File data, Properties extra) {
        Properties props = new Properties();
        props.setProperty("i2p.dir.config", data.getAbsolutePath());
        props.setProperty("loggerConfigLocation", new File(data, "no-logger.config").getPath());
        props.putAll(extra);
        return new I2PAppContext(props);
    }

    /**
     * <p>Writes a destination key file in the scratch folder.
     *
     * @return the key file, holding a freshly generated destination
     * @throws Exception if the destination cannot be generated or written
     */
    private File keyFile() throws Exception {
        File f = _tmp.newFile("harry.dat");
        try (OutputStream out = new FileOutputStream(f)) {
            I2PClientFactory.createClient().createDestination(out);
        }
        assertTrue(f.length() > 128);
        return f;
    }

    /**
     * <p>Writes a file with the given lines, for a fixture that only needs content.
     *
     * @param f the file to write
     * @param lines the lines to write, joined with line terminators
     * @throws IOException if the file cannot be written
     */
    private void writeBytes(File f, String... lines) throws IOException {
        StringBuilder buf = new StringBuilder(64);
        for (String line : lines) {buf.append(line).append('\n');}
        try (OutputStream out = new FileOutputStream(f)) {
            out.write(buf.toString().getBytes(StandardCharsets.UTF_8));
        }
    }

    /**
     * <p>A build between the key directory's introduction and this one moved the
     * router's own key file into it. The pass takes it out of the key directory and
     * into the identity directory, where the router info is - the two are one
     * identity, and a copy of one without the other is not an identity.
     *
     * @throws Exception if a fixture cannot be created
     */
    @Test
    public void aMovedRouterKeyFileJoinsTheIdentity() throws Exception {
        File data = _tmp.getRoot();
        I2PAppContext ctx = context(data);
        File moved = new File(ctx.getKeyDir(), "router.keys.dat");
        moved.getParentFile().mkdirs();
        writeBytes(moved, "router keys");
        writeBytes(new File(data, "router.info"), "the published router info");

        assertTrue(DataDirMigration.migrate(ctx));

        assertTrue("the key file must be in the identity directory",
                   new File(ctx.getIdentityDir(), "router.keys.dat").isFile());
        assertFalse("and must not be left in the key directory", moved.exists());
        assertTrue("and the router info must be beside it",
                   new File(ctx.getIdentityDir(), "router.info").isFile());
    }

    /**
     * <p>The whole identity moves as a set: the key file, the router info, and the
     * old-format key file of an installation old enough to still have one. A custom
     * identity directory is where they land, so an operator who moves the directory
     * before the first start of the new build gets one identity, in one place.
     *
     * @throws Exception if a fixture cannot be created
     */
    @Test
    public void theIdentityMovesAsOneSet() throws Exception {
        File data = _tmp.getRoot();
        Properties props = new Properties();
        props.setProperty(I2PAppContext.PROP_IDENTITY_DIR,
                          new File(_tmp.getRoot(), "identity-here").getAbsolutePath());
        I2PAppContext ctx = context(data, props);
        writeBytes(new File(data, "router.keys.dat"), "router keys");
        writeBytes(new File(data, "router.info"), "the published router info");
        writeBytes(new File(data, "router.keys"), "the old-format key file");

        assertTrue(DataDirMigration.migrate(ctx));

        File dir = ctx.getIdentityDir();
        for (String name : DataDirMigration.IDENTITY_FILES) {
            assertTrue("the identity file must be in the identity directory: " + name,
                       new File(dir, name).isFile());
            assertFalse("and must not stay loose in the data directory: " + name,
                        new File(data, name).exists());
        }
    }

    /**
     * <p>The pid file a launcher wrote for this start is live: the script reads it to
     * stop or verify the service, and moving it out from under a running wrapper is
     * what makes a restart report a service that never came up. So when the loose
     * file names the wrapper that started this JVM it stays where it is, and the run
     * directory's copies - of a start that has stopped - are the stale ones. The
     * router writes its own ping file into the run directory whatever the script
     * says, so that one still moves.
     *
     * @throws Exception if a fixture cannot be created
     */
    @Test
    public void aLivePidFileIsNeverMoved() throws Exception {
        File data = _tmp.getRoot();
        I2PAppContext ctx = context(data);
        write("i2p.pid", "1827648");
        write("i2p.status", "STARTED");
        write("i2p.java.status", "STARTED");
        write("router.ping", "1750000000000");
        // what an earlier start left in the run directory
        writeBytes(new File(ctx.getPIDDir(), "i2p.pid"), "1826190");
        writeBytes(new File(ctx.getPIDDir(), "i2p.status"), "STARTED");
        System.setProperty("wrapper.pid", "1827648");
        try {
            // the ping file moved, the two stale copies removed
            assertEquals(3, DataDirMigration.reconcile(ctx));
        } finally {
            System.clearProperty("wrapper.pid");
        }
        assertEquals("the live pid file must stay where the script reads it",
                     Arrays.asList("1827648"), read(new File(data, "i2p.pid")));
        assertFalse("the stale run-directory pid must not be kept beside it",
                    new File(ctx.getPIDDir(), "i2p.pid").exists());
        assertTrue("the live status files must stay beside it",
                   new File(data, "i2p.status").isFile() &&
                   new File(data, "i2p.java.status").isFile());
        assertFalse(new File(ctx.getPIDDir(), "i2p.status").exists());
        assertTrue("the router writes its own ping file into the run directory",
                   new File(ctx.getPIDDir(), "router.ping").isFile());
        assertFalse(new File(data, "router.ping").exists());
    }

    /**
     * <p>A start whose launcher wrote the process files in the data directory, followed
     * by a start whose launcher writes them in the run directory: the loose files are
     * leftovers then, and the run directory holds the live ones. The loose copies are
     * removed rather than moved over them.
     *
     * @throws Exception if a fixture cannot be created
     */
    @Test
    public void aLooseCopyIsRemovedWhenTheRunDirCopyIsLive() throws Exception {
        File data = _tmp.getRoot();
        I2PAppContext ctx = context(data);
        write("i2p.pid", "1826190");
        writeBytes(new File(ctx.getPIDDir(), "i2p.pid"), "1827648");
        System.setProperty("wrapper.pid", "1827648");
        try {
            assertEquals(1, DataDirMigration.reconcile(ctx));
        } finally {
            System.clearProperty("wrapper.pid");
        }
        assertFalse("the leftover must not stay beside the live file",
                    new File(data, "i2p.pid").exists());
        assertEquals("the live file must keep its contents",
                     Arrays.asList("1827648"), read(new File(ctx.getPIDDir(), "i2p.pid")));
    }

    /**
     * <p>A router started without the service wrapper has no <code>wrapper.pid</code>
     * property, so its loose process files are leftovers like any other and move into
     * the run directory.
     *
     * @throws Exception if a fixture cannot be created
     */
    @Test
    public void filesFromAStartWithoutTheWrapperMove() throws Exception {
        File data = _tmp.getRoot();
        I2PAppContext ctx = context(data);
        write("i2p.pid", "1826190");
        write("i2p.status", "STOPPED");
        assertNull("a start without the wrapper has no pid to compare against",
                   DataDirMigration.readPid(new File(data, "no-such.pid")));

        assertEquals(2, DataDirMigration.reconcile(ctx));

        for (String name : new String[] {"i2p.pid", "i2p.status"}) {
            assertTrue("the process file must be in the run directory: " + name,
                       new File(ctx.getPIDDir(), name).isFile());
            assertFalse("and must not stay loose: " + name, new File(data, name).exists());
        }
    }

    /**
     * <p>The service wrapper holds its own log open and rotates it, so a loose
     * <code>wrapper.log</code> stays where a running wrapper is writing it. Moving it
     * mid-run splits one log across two files: the half the wrapper still has open in
     * the log directory, and a new file at the old path.
     *
     * @throws Exception if a fixture cannot be created
     */
    @Test
    public void aLiveWrapperLogIsNotMoved() throws Exception {
        File data = _tmp.getRoot();
        I2PAppContext ctx = context(data);
        write("i2p.pid", "1827648");
        write("wrapper.log", "the running wrapper's log");
        write("wrapper.log.1", "its rotation");
        write("eventlog.txt", "the router's own event log");
        System.setProperty("wrapper.pid", "1827648");
        try {
            assertTrue(DataDirMigration.migrate(ctx));
        } finally {
            System.clearProperty("wrapper.pid");
        }
        assertTrue("the log the wrapper holds open must stay put",
                   new File(data, "wrapper.log").isFile());
        assertTrue("and so must its rotations", new File(data, "wrapper.log.1").isFile());
        assertTrue("the router's own log moves",
                   new File(ctx.getLogDir(), "eventlog.txt").isFile());
    }

    /**
     * <p>An older launcher script is pointed at the run and logs directories. Everything
     * else in it stays exactly as it is: the script carries the account the service runs
     * as, the install and data directory paths and the JVM options, and none of those
     * belong to the router.
     */
    @Test
    public void anOlderLauncherScriptIsPointedAtTheNewDirectories() {
        List<String> lines = new ArrayList<>(Arrays.asList("#!/bin/sh",
                                                           "I2P=\"/opt/i2p\"",
                                                           "RUN_AS_USER=webuser",
                                                           "PIDDIR=\"$I2P_CONFIG_DIR\"",
                                                           "LOGDIR=\"$I2P_CONFIG_DIR\"",
                                                           "WRAPPER_CMD=\"$I2P/i2psvc\""));

        assertEquals(2, DataDirMigration.patchLauncher(lines, "i2p"));

        assertEquals(Arrays.asList("#!/bin/sh", "I2P=\"/opt/i2p\"", "RUN_AS_USER=webuser",
                                   "PIDDIR=\"$I2P_CONFIG_DIR/run\"",
                                   "LOGDIR=\"$I2P_CONFIG_DIR/logs\"",
                                   "WRAPPER_CMD=\"$I2P/i2psvc\""), lines);
    }

    /**
     * <p>The service account is filled in only where the script still holds the shipped
     * default. A user who set it by hand keeps their choice - they may run the router
     * under another account on purpose - and an install running as root names no account,
     * since that is what the commented line already means.
     */
    @Test
    public void theServiceAccountIsFilledInOnlyWhenNothingIsSet() {
        List<String> shipped = new ArrayList<>(Arrays.asList("#!/bin/sh", "#RUN_AS_USER="));
        assertEquals(1, DataDirMigration.patchLauncher(shipped, "i2p"));
        assertEquals(Arrays.asList("#!/bin/sh", "RUN_AS_USER=i2p"), shipped);

        List<String> chosen = new ArrayList<>(Arrays.asList("#!/bin/sh", "RUN_AS_USER=webuser"));
        assertEquals(0, DataDirMigration.patchLauncher(chosen, "i2p"));
        assertEquals(Arrays.asList("#!/bin/sh", "RUN_AS_USER=webuser"), chosen);

        List<String> asRoot = new ArrayList<>(Arrays.asList("#!/bin/sh", "#RUN_AS_USER="));
        assertEquals(0, DataDirMigration.patchLauncher(asRoot, "root"));
        assertEquals(Arrays.asList("#!/bin/sh", "#RUN_AS_USER="), asRoot);
    }

    /**
     * <p>A script that already names the subdirectories needs nothing, and neither does
     * one whose directories someone chose: a path that is not the shipped default is a
     * decision, not an old value waiting to be updated.
     */
    @Test
    public void aChosenDirectoryIsLeftAlone() {
        List<String> done = Arrays.asList("PIDDIR=\"$I2P_CONFIG_DIR/run\"",
                                          "LOGDIR=\"$I2P_CONFIG_DIR/logs\"");
        assertEquals(0, DataDirMigration.patchLauncher(done, "i2p"));

        List<String> custom = Arrays.asList("PIDDIR=\"/srv/i2p/run\"",
                                            "LOGDIR=\"$I2PTEMP\"",
                                            "RUN_AS_USER=");
        assertEquals(0, DataDirMigration.patchLauncher(custom, "i2p"));
    }

    /**
     * <p>The patched script keeps the mode it had. A launcher that loses its execute bit
     * does not start the service at all, and a script the operator gave a mode of their
     * own keeps it.
     *
     * @throws Exception if a fixture cannot be created
     */
    @Test
    public void theScriptKeepsItsMode() throws Exception {
        File script = _tmp.newFile("i2prouter");
        writeBytes(script, "#!/bin/sh", "PIDDIR=\"$I2P_CONFIG_DIR\"");
        assertTrue("the fixture must be runnable", script.setExecutable(true, false));
        List<String> lines = DataDirMigration.readLines(script);
        assertEquals(1, DataDirMigration.patchLauncher(lines, null));

        assertTrue(DataDirMigration.writeScript(script, lines));

        assertEquals(Arrays.asList("#!/bin/sh", "PIDDIR=\"$I2P_CONFIG_DIR/run\""),
                     DataDirMigration.readLines(script));
        assertTrue("a launcher that lost its execute bit cannot start the service",
                   script.canExecute());
        assertFalse("the temporary file must not be left beside it",
                    new File(_tmp.getRoot(), "i2prouter.new").exists());
    }

    /**
     * <p>The reconciliation rewrites the script of the install it was started from, so an
     * upgraded installation converges on the layout without the operator hunting for a
     * file to edit.
     *
     * @throws Exception if a fixture cannot be created
     */
    @Test
    public void theScriptInTheInstallIsRewritten() throws Exception {
        File base = _tmp.newFolder("install");
        Properties props = new Properties();
        props.setProperty(I2PAppContext.PROP_BASE_DIR, base.getAbsolutePath());
        I2PAppContext ctx = context(_tmp.getRoot(), props);
        writeBytes(new File(base, "i2prouter"), "#!/bin/sh", "PIDDIR=\"$I2P_CONFIG_DIR\"",
                   "LOGDIR=\"$I2P_CONFIG_DIR\"");

        DataDirMigration.reconcile(ctx);

        assertEquals(Arrays.asList("#!/bin/sh", "PIDDIR=\"$I2P_CONFIG_DIR/run\"",
                                   "LOGDIR=\"$I2P_CONFIG_DIR/logs\""),
                     DataDirMigration.readLines(new File(base, "i2prouter")));
    }

    /**
     * <p>The old key mirror is removed only when it holds what the router wrote there.
     * A directory of that name holding anything else belongs to the operator and
     * stays.
     *
     * @throws Exception if a fixture cannot be created
     */
    @Test
    public void aKeyMirrorHoldingOtherFilesStays() throws Exception {
        File data = _tmp.getRoot();
        I2PAppContext ctx = context(data);
        File mirror = _tmp.newFolder("keyBackup");
        writeBytes(new File(mirror, "privateEncryption.key"), "key");
        writeBytes(new File(mirror, "notes.txt"), "written by hand");

        DataDirMigration.migrate(ctx);

        assertTrue("a directory the router did not write must stay", mirror.isDirectory());
        assertTrue("with its files", new File(mirror, "notes.txt").isFile());
    }

    /**
     * <p>Writes a config file with the given lines.
     *
     * @param name the file name
     * @param lines the lines to write
     * @return the file written
     * @throws Exception if the file cannot be written
     */
    private File write(String name, String... lines) throws Exception {
        File f = _tmp.newFile(name);
        StringBuilder buf = new StringBuilder(128);
        for (String line : lines) {buf.append(line).append('\n');}
        try (OutputStream out = new FileOutputStream(f)) {
            out.write(buf.toString().getBytes(StandardCharsets.UTF_8));
        }
        return f;
    }

    /**
     * <p>Reads a file back as lines, for comparing a rewrite against what should have
     * changed.
     *
     * @param f the file to read
     * @return its lines, without terminators
     * @throws Exception if the file cannot be read
     */
    private List<String> read(File f) throws Exception {
        List<String> rv = new ArrayList<>();
        try (BufferedReader r = new BufferedReader(
                 new InputStreamReader(new FileInputStream(f), StandardCharsets.UTF_8))) {
            String line;
            while ((line = r.readLine()) != null) {rv.add(line);}
        }
        return rv;
    }
}
