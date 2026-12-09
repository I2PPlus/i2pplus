package net.i2p.router.startup;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertTrue;

import java.io.File;
import java.io.IOException;
import java.util.Properties;

import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

import net.i2p.I2PAppContext;

/**
 * Where the router's own key file is read and written. It stays in the router
 * directory beside <code>router.info</code>, because the router reads it before
 * anything else is in place, while every other private key file lives under the
 * key directory. A build between the key directory's introduction and this one
 * moved it, so the resolver still finds it there, and the three jobs that touch
 * the file - create, load and rebuild - all go through that one resolver, so they
 * cannot disagree about which of the two files is the router's identity.
 *
 * <p>All fixtures are built under a temporary folder, never the source tree.
 *
 * @since 0.9.72+
 */
public class RouterKeysFileTest {

    /**
     * Runs the key-file cases; it holds no state.
     */
    public RouterKeysFileTest() {}

    /**
     * Stands in for the data directory.
     */
    @Rule
    public TemporaryFolder _tmp = new TemporaryFolder();

    /**
     * A context whose config, router and key directories are under the temporary
     * folder.
     *
     * @return a context with its directories under the scratch folder
     */
    private I2PAppContext context() {
        Properties props = new Properties();
        props.setProperty("i2p.dir.config", _tmp.getRoot().getAbsolutePath());
        props.setProperty("loggerConfigLocation",
                          new File(_tmp.getRoot(), "no-logger.config").getPath());
        return new I2PAppContext(props);
    }

    /**
     * With nothing on disk, the router directory is chosen - that is where a fresh
     * router writes its identity, beside the router info the same job writes.
     */
    @Test
    public void newRouterKeysGoToTheRouterDir() {
        I2PAppContext ctx = context();
        assertEquals(new File(_tmp.getRoot(), CreateRouterInfoJob.KEYS2_FILENAME),
                     CreateRouterInfoJob.keysFile(ctx));
    }

    /**
     * The file in the data directory is the one read, which is where every install
     * keeps it.
     *
     * @throws IOException when a fixture file cannot be created
     */
    @Test
    public void existingRouterKeysAreFoundWhereTheyAre() throws IOException {
        I2PAppContext ctx = context();
        File active = new File(_tmp.getRoot(), CreateRouterInfoJob.KEYS2_FILENAME);
        assertTrue("the fixture must create the key file", active.createNewFile());
        assertEquals(active, CreateRouterInfoJob.keysFile(ctx));
    }

    /**
     * A key file an earlier build moved into the key directory is used from there,
     * but only while the router directory has none - the file beside the router info
     * is the router's identity, and it wins when both are present.
     *
     * @throws IOException when a fixture file cannot be created
     */
    @Test
    public void aMovedKeyFileIsUsedUntilTheRouterDirHasOne() throws IOException {
        I2PAppContext ctx = context();
        File moved = new File(ctx.getKeyDir(), CreateRouterInfoJob.KEYS2_FILENAME);
        assertTrue("the fixture must create the moved key file", moved.createNewFile());
        assertEquals(moved, CreateRouterInfoJob.keysFile(ctx));
        File active = new File(_tmp.getRoot(), CreateRouterInfoJob.KEYS2_FILENAME);
        assertTrue("the fixture must create the router-dir copy too", active.createNewFile());
        assertEquals("the router directory wins", active, CreateRouterInfoJob.keysFile(ctx));
    }
}
