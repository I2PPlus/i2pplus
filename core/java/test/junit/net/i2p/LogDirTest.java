package net.i2p;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import java.io.File;
import java.util.Properties;

import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

/**
 * <p>Where the context puts its logs. The log directory used to be the router's data
 * directory, so every path that asked the context where logs go still wrote into
 * the same flat directory as the config, the netDb and the peer profiles. It is a
 * directory of its own now, and the two ways of choosing it - the
 * {@code i2p.dir.log} property and the default under the router dir - both have to
 * hold, because the shipped launcher files and the test harnesses set the property
 * explicitly.
 *
 * <p>All fixtures are built under a temporary folder, never the source tree.
 *
 * @since 0.9.72+
 */
public class LogDirTest {

    /**
     * <p>Runs the log-directory cases; it holds no state.
     */
    public LogDirTest() {}

    /**
     * <p>Holds the directory used as the config dir.
     */
    @Rule
    public TemporaryFolder _tmp = new TemporaryFolder();

    /**
     * <p>With nothing configured, the log dir is a logs/ under the router dir, the
     * router dir is still the config dir, and the directory exists before any
     * logging happens - the context creates it at construction.
     */
    @Test
    public void logDirIsADirectoryOfItsOwn() {
        Properties props = new Properties();
        props.setProperty("i2p.dir.config", _tmp.getRoot().getAbsolutePath());
        I2PAppContext ctx = new I2PAppContext(props);
        assertEquals("the log dir must be <router dir>/logs",
                     new File(_tmp.getRoot(), "logs"), ctx.getLogDir());
        assertEquals("the router dir must not move with the log dir",
                     _tmp.getRoot(), ctx.getRouterDir());
        assertTrue("the log dir must exist before anything logs into it",
                   ctx.getLogDir().isDirectory());
    }

    /**
     * <p>The property still wins over the default, which is what the launcher scripts,
     * {@code MultiRouter} and the module test harnesses rely on.
     */
    @Test
    public void configuredLogDirWins() {
        File elsewhere = new File(_tmp.getRoot(), "elsewhere");
        Properties props = new Properties();
        props.setProperty("i2p.dir.config", _tmp.getRoot().getAbsolutePath());
        props.setProperty("i2p.dir.log", elsewhere.getAbsolutePath());
        I2PAppContext ctx = new I2PAppContext(props);
        assertEquals(elsewhere, ctx.getLogDir());
        assertTrue("a configured log dir must be created", elsewhere.isDirectory());
        assertFalse("the default must not be created alongside a configured one",
                    new File(_tmp.getRoot(), "logs").exists());
    }
}
