package net.i2p;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

import java.io.File;
import java.io.IOException;
import java.util.Properties;

import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

/**
 * <p>Where the context puts its regenerable caches and what the news fetcher leaves
 * behind. Both used to be loose in the data directory, among the config files; each
 * is in a directory of its own now, and each file is named by a name rather than a
 * path, so the directory decides where it lives. The cache resolver also has to keep
 * finding a file an un-migrated install still has loose in the data directory, while
 * the feed resolver deliberately does not - the feed files were never loose, they
 * were under <code>docs/</code>, and the layout pass moves them.
 *
 * <p>All fixtures are built under a temporary folder, never the source tree.
 *
 * @since 0.9.72+
 */
public class CacheDirTest {

    /**
     * <p>Runs the cache and feed directory cases; it holds no state.
     */
    public CacheDirTest() {}

    /**
     * <p>Holds the directory used as the config dir.
     */
    @Rule
    public TemporaryFolder _tmp = new TemporaryFolder();

    /**
     * <p>With nothing configured, the cache dir is a cache/ under the router dir, and it
     * is created when something first asks for it rather than at construction - only
     * a router doing reverse lookups, drawing graphs or blocking HTTP clients needs
     * it.
     */
    @Test
    public void cacheDirIsCreatedOnDemand() {
        I2PAppContext ctx = context(null);
        File dir = new File(_tmp.getRoot(), I2PAppContext.CACHE_DIR_NAME);
        assertFalse("the cache dir must not exist until it is asked for", dir.exists());
        assertEquals("the cache dir must be <router dir>/cache", dir, ctx.getCacheDir());
        assertTrue("asking for it must create it", dir.isDirectory());
        assertEquals("the router dir must not move with the cache dir",
                     _tmp.getRoot(), ctx.getRouterDir());
    }

    /**
     * <p>The feed dir is a feed/ under the router dir, created on first call, and it is
     * not the same directory as the cache - the fetched blocklist is enforced, not
     * recomputed.
     */
    @Test
    public void feedDirIsCreatedOnDemand() {
        I2PAppContext ctx = context(null);
        File dir = new File(_tmp.getRoot(), I2PAppContext.FEED_DIR_NAME);
        assertFalse("the feed dir must not exist until it is asked for", dir.exists());
        assertEquals("the feed dir must be <router dir>/feed", dir, ctx.getFeedDir());
        assertTrue("asking for it must create it", dir.isDirectory());
        assertFalse("the feed dir must not be the cache dir",
                    ctx.getFeedDir().equals(ctx.getCacheDir()));
    }

    /**
     * <p>A configured location wins over the default, which is how an operator keeps the
     * caches on another filesystem, and how the test harnesses point them somewhere
     * harmless.
     *
     * @throws IOException if a scratch folder cannot be created
     */
    @Test
    public void configuredDirectoriesAreUsed() throws IOException {
        File cache = _tmp.newFolder("caches-here");
        File feed = _tmp.newFolder("feeds-here");
        Properties props = new Properties();
        props.setProperty(I2PAppContext.PROP_CACHE_DIR, cache.getAbsolutePath());
        props.setProperty(I2PAppContext.PROP_FEED_DIR, feed.getAbsolutePath());
        props.setProperty("loggerConfigLocation",
                          new File(_tmp.getRoot(), "no-logger.config").getPath());
        I2PAppContext ctx = new I2PAppContext(props);
        assertEquals("the configured cache dir must be used", cache, ctx.getCacheDir());
        assertEquals("the configured feed dir must be used", feed, ctx.getFeedDir());
    }

    /**
     * <p>A cache file named by a bare name resolves in the cache directory, which is
     * where the writers put them now.
     */
    @Test
    public void cacheFilesResolveByName() {
        I2PAppContext ctx = context(null);
        assertEquals(new File(_tmp.getRoot(), "cache/rdnscache.txt"),
                     ctx.cacheFile("rdnscache.txt"));
        assertEquals(new File(_tmp.getRoot(), "cache/router.blindcache.dat"),
                     ctx.cacheFile("router.blindcache.dat"));
    }

    /**
     * <p>A cache file an un-migrated install still has loose in the data directory keeps
     * resolving where it is, so a router does not start its reverse lookups or its
     * build records from an empty cache before the layout pass has run.
     *
     * @throws IOException if a fixture file cannot be created
     */
    @Test
    public void aLooseCacheFileIsFoundWhereItIs() throws IOException {
        I2PAppContext ctx = context(null);
        File loose = new File(_tmp.getRoot(), "rdnscache.txt");
        assertTrue("the fixture must create the loose cache file", loose.createNewFile());
        assertEquals(loose, ctx.cacheFile("rdnscache.txt"));
        File inCache = new File(ctx.getCacheDir(), "rdnscache.txt");
        assertTrue("the cache copy must be creatable", inCache.createNewFile());
        assertEquals("once the cache copy exists it wins", inCache, ctx.cacheFile("rdnscache.txt"));
    }

    /**
     * <p>A feed file resolves in the feed directory, and a value that carries a path of
     * its own is used as given. There is no fallback to the data directory: the feed
     * files sat under <code>docs/</code>, and the layout pass moves them.
     */
    @Test
    public void feedFilesResolveByName() {
        I2PAppContext ctx = context(null);
        assertEquals(new File(_tmp.getRoot(), "feed/news.xml"), ctx.feedFile("news.xml"));
        assertEquals(new File(_tmp.getRoot(), "feed/blocklist.txt"),
                     ctx.feedFile("blocklist.txt"));
        assertEquals(new File("/srv/feed/news.xml"), ctx.feedFile("/srv/feed/news.xml"));
    }

    /**
     * <p>Neither resolver invents a location for a name that is not there.
     */
    @Test
    public void noNameMeansNoFile() {
        I2PAppContext ctx = context(null);
        assertNull(ctx.cacheFile(null));
        assertNull(ctx.cacheFile("  "));
        assertNull(ctx.feedFile(null));
        assertNull(ctx.feedFile(""));
    }

    /**
     * <p>A context whose data directory is the temporary folder, with the logger pointed
     * at a file that does not exist so no log is written next to the fixtures.
     *
     * @param extra additional properties, may be null
     * @return a context over the scratch folder, for a fixture that needs no more
     */
    private I2PAppContext context(Properties extra) {
        Properties props = extra != null ? extra : new Properties();
        props.setProperty("i2p.dir.config", _tmp.getRoot().getAbsolutePath());
        props.setProperty("loggerConfigLocation",
                          new File(_tmp.getRoot(), "no-logger.config").getPath());
        return new I2PAppContext(props);
    }
}
