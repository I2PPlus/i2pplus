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
 * Where the router's own key file is read and written. It is private key
 * material, so a new install keeps it in the key directory, while an install
 * upgraded in place still has it in the data directory and must keep booting
 * with the identity it already has. The three jobs that touch the file - create,
 * load and rebuild - all go through one resolver, so they cannot disagree about
 * which of the two files is the router's identity.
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
     * With nothing on disk, the key directory is chosen - that is where a fresh
     * router writes its identity.
     */
    @Test
    public void newRouterKeysGoToTheKeyDir() {
        I2PAppContext ctx = context();
        assertEquals(new File(_tmp.getRoot(), "PrivateKeys/router.keys.dat"),
                     CreateRouterInfoJob.keysFile(ctx));
    }

    /**
     * An existing file in the data directory is found there, so an upgraded
     * install boots with its existing identity before the migration runs.
     *
     * @throws IOException when a fixture file cannot be created
     */
    @Test
    public void existingRouterKeysAreFoundWhereTheyAre() throws IOException {
        I2PAppContext ctx = context();
        File legacy = new File(_tmp.getRoot(), CreateRouterInfoJob.KEYS2_FILENAME);
        assertTrue("the fixture must create the data-dir key file", legacy.createNewFile());
        assertEquals(legacy, CreateRouterInfoJob.keysFile(ctx));
    }

    /**
     * Once the file has been moved, the key directory wins, and it wins even when
     * a stale copy is left in the data directory - the migrated file is the
     * router's identity.
     *
     * @throws IOException when a fixture file cannot be created
     */
    @Test
    public void migratedRouterKeysWin() throws IOException {
        I2PAppContext ctx = context();
        File migrated = new File(ctx.getKeyDir(), CreateRouterInfoJob.KEYS2_FILENAME);
        assertTrue("the fixture must create the migrated key file", migrated.createNewFile());
        assertEquals(migrated, CreateRouterInfoJob.keysFile(ctx));
        File legacy = new File(_tmp.getRoot(), CreateRouterInfoJob.KEYS2_FILENAME);
        assertTrue("the fixture must create the stale copy too", legacy.createNewFile());
        assertEquals(migrated, CreateRouterInfoJob.keysFile(ctx));
    }
}
