package net.i2p;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

import java.io.File;
import java.io.IOException;
import java.util.Properties;

import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

/**
 * <p>Where the context puts the HTTP server tunnels' blocklists - the URL patterns the
 * operator writes and the destinations the tunnels have blocked. They used to sit
 * loose in the data directory under names that said nothing about what they were;
 * they are in a directory of their own now, and both the default and the
 * {@code i2p.dir.httpblock} property have to hold.
 *
 * <p>All fixtures are built under a temporary folder, never the source tree.
 *
 * @since 0.9.72+
 */
public class HttpBlockDirTest {

    /**
     * <p>Runs the blocklist-directory cases; it holds no state.
     */
    public HttpBlockDirTest() {}

    /**
     * <p>Holds the directory used as the config dir.
     */
    @Rule
    public final TemporaryFolder _tmp = new TemporaryFolder();

    /**
     * <p>With nothing configured, the blocklist directory is an httpblock/ under the
     * router dir, and it exists before anything writes into it - the tunnels create
     * the client list, and the directory has to be there for them to do it.
     */
    @Test
    public void blocklistDirIsADirectoryOfItsOwn() {
        I2PAppContext ctx = context(null);
        File dir = new File(_tmp.getRoot(), I2PAppContext.HTTPBLOCK_DIR_NAME);
        assertEquals("the blocklist dir must be <router dir>/httpblock", dir,
                     ctx.getHttpblockDir());
        assertTrue("the blocklist dir must exist before anything writes into it",
                   dir.isDirectory());
        assertEquals("the router dir must not move with the blocklist dir",
                     _tmp.getRoot(), ctx.getRouterDir());
    }

    /**
     * <p>A configured location wins, which is how an operator keeps the patterns beside
     * the site they belong to - and how a test harness points them somewhere
     * harmless.
     *
     * @throws IOException if a scratch folder cannot be created
     */
    @Test
    public void configuredBlocklistDirIsUsed() throws IOException {
        File dir = _tmp.newFolder("blocks-here");
        Properties props = new Properties();
        props.setProperty(I2PAppContext.PROP_HTTPBLOCK_DIR, dir.getAbsolutePath());
        assertEquals("the configured blocklist dir must be used", dir,
                     context(props).getHttpblockDir());
    }

    /**
     * <p>A bare name resolves in the blocklist directory, a path is used as given - so
     * a file kept under version control somewhere else stays there - and no name
     * resolves to nothing at all.
     *
     * @throws IOException if a scratch folder cannot be created
     */
    @Test
    public void namesResolveInTheBlocklistDir() throws IOException {
        I2PAppContext ctx = context(null);
        File dir = ctx.getHttpblockDir();
        assertEquals(new File(dir, "httpblocklist.txt"), ctx.httpblockFile("httpblocklist.txt"));
        assertEquals(new File(dir, "blockedclients.txt"), ctx.httpblockFile("blockedclients.txt"));
        File elsewhere = new File(_tmp.getRoot(), "site/httpblocklist.txt");
        assertEquals("a path must be used as given", elsewhere,
                     ctx.httpblockFile(elsewhere.getPath()));
        assertNull(ctx.httpblockFile(null));
        assertNull(ctx.httpblockFile("  "));
        assertNotNull("a name with path data but no leading slash is still a name",
                      ctx.httpblockFile("site/httpblocklist.txt"));
    }

    /**
     * <p>A context whose data directory is the temporary folder, with the logger pointed
     * at a file that does not exist so no log is written next to the fixtures.
     *
     * @param extra additional properties, may be null
     * @return a context over the scratch folder
     */
    private I2PAppContext context(Properties extra) {
        Properties props = extra != null ? extra : new Properties();
        props.setProperty("i2p.dir.config", _tmp.getRoot().getAbsolutePath());
        props.setProperty("loggerConfigLocation",
                          new File(_tmp.getRoot(), "no-logger.config").getPath());
        return new I2PAppContext(props);
    }
}
