package net.i2p;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import java.io.File;
import java.io.IOException;
import java.util.Properties;

import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

/**
 * <p>Where the context puts its process files - the wrapper's pid and status files and
 * the router's own <code>router.ping</code>. They used to sit loose in the data
 * directory beside the configuration; they are in a directory of their own now, and
 * the launcher script names that same directory, so both the default and the
 * {@code i2p.dir.pid} property have to hold.
 *
 * <p>All fixtures are built under a temporary folder, never the source tree.
 *
 * @since 0.9.72+
 */
public class PidDirTest {

    /**
     * <p>Runs the process-file directory cases; it holds no state.
     */
    public PidDirTest() {}

    /**
     * <p>Holds the directory used as the config dir.
     */
    @Rule
    public TemporaryFolder _tmp = new TemporaryFolder();

    /**
     * <p>With nothing configured, the pid dir is a run/ under the router dir, and it
     * exists before anything writes into it - the context creates it at construction,
     * because the wrapper writes its pid file before the router has done anything
     * else.
     */
    @Test
    public void pidDirIsADirectoryOfItsOwn() {
        I2PAppContext ctx = context(null);
        File dir = new File(_tmp.getRoot(), I2PAppContext.RUN_DIR_NAME);
        assertEquals("the pid dir must be <router dir>/run", dir, ctx.getPIDDir());
        assertTrue("the pid dir must exist before anything writes into it", dir.isDirectory());
        assertEquals("the router dir must not move with the pid dir",
                     _tmp.getRoot(), ctx.getRouterDir());
        assertFalse("the pid dir must not be the data dir",
                    ctx.getPIDDir().equals(ctx.getConfigDir()));
    }

    /**
     * <p>A configured location wins, which is how an operator keeps the process files
     * somewhere the wrapper can still reach them - and how a test harness points them
     * somewhere harmless.
     *
     * @throws IOException if a scratch folder cannot be created
     */
    @Test
    public void configuredPidDirIsUsed() throws IOException {
        File dir = _tmp.newFolder("process-here");
        Properties props = new Properties();
        props.setProperty(I2PAppContext.PROP_PID_DIR, dir.getAbsolutePath());
        assertEquals("the configured pid dir must be used", dir, context(props).getPIDDir());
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
