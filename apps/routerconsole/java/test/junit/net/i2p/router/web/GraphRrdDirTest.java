package net.i2p.router.web;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import java.io.File;
import java.io.IOException;
import java.util.Properties;

import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

import net.i2p.I2PAppContext;

/**
 * <p>Where the graphs' round-robin databases are looked for. The writer put them under
 * the cache directory while the two sweeps - the one deleting the databases of rates
 * no longer configured, the one deleting them all when the graphs are turned off -
 * still looked under the router directory, so neither ever found a file and the
 * databases outlived both settings. All three sites resolve the directory through one
 * helper now.
 *
 * <p>All fixtures are built under a temporary folder, never the source tree.
 *
 * @since 0.9.72+
 */
public class GraphRrdDirTest {

    /**
     * <p>Runs the database-directory cases; it holds no state.
     */
    public GraphRrdDirTest() {}

    /** <p>A data directory to build contexts over. */
    @Rule
    public final TemporaryFolder _tmp = new TemporaryFolder();

    /**
     * <p>The databases are under the cache directory, not loose under the router
     * directory where the sweeps used to look.
     */
    @Test
    public void databasesAreUnderTheCacheDir() {
        I2PAppContext ctx = context(null);
        File dir = GraphListener.rrdDir(ctx);
        assertEquals(new File(ctx.getCacheDir(), GraphListener.RRD_DIR), dir);
        assertFalse("the router-dir location the sweeps used is not the one written to",
                    dir.equals(new File(ctx.getRouterDir(), GraphListener.RRD_DIR)));
    }

    /**
     * <p>A configured cache directory moves the databases with it, so the sweeps follow
     * an operator who puts the regenerable files on their own filesystem.
     *
     * @throws IOException if a scratch folder cannot be created
     */
    @Test
    public void aConfiguredCacheDirMovesThem() throws IOException {
        File cache = _tmp.newFolder("graphs-here");
        Properties props = new Properties();
        props.setProperty(I2PAppContext.PROP_CACHE_DIR, cache.getAbsolutePath());
        I2PAppContext ctx = context(props);
        assertEquals(new File(cache, GraphListener.RRD_DIR), GraphListener.rrdDir(ctx));
    }

    /**
     * <p>The cache directory exists before the first database is written: the writer
     * creates the directory only when its file is missing, and the sweeps list it
     * without creating it, so a directory that is not there reads as "nothing to
     * delete".
     */
    @Test
    public void cacheDirExistsBeforeTheFirstDatabase() {
        I2PAppContext ctx = context(null);
        assertTrue("the cache directory must exist for the sweeps to list it",
                   ctx.getCacheDir().isDirectory());
    }

    /**
     * <p>A context over the scratch folder, with the logger pointed at a file that does
     * not exist so no log is written next to the fixtures.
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
