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
 * Where the context puts its private keys. The key files used to be loose in the
 * data directory, mixed in with the config files and the netDb; they are in a
 * directory of their own now, and both ways of choosing it - the
 * {@code i2p.dir.keys} property and the default under the router dir - have to
 * hold, because the migration and the test harnesses set the property explicitly.
 *
 * <p>All fixtures are built under a temporary folder, never the source tree.
 *
 * @since 0.9.72+
 */
public class KeyDirTest {

    /**
     * Runs the key-directory cases; it holds no state.
     */
    public KeyDirTest() {}

    /**
     * Holds the directory used as the config dir.
     */
    @Rule
    public TemporaryFolder _tmp = new TemporaryFolder();

    /**
     * With nothing configured, the key dir is a PrivateKeys/ under the router dir,
     * the router dir is still the config dir, and the directory exists before any
     * key is written - the context creates it at construction.
     */
    @Test
    public void keyDirIsADirectoryOfItsOwn() {
        Properties props = new Properties();
        props.setProperty("i2p.dir.config", _tmp.getRoot().getAbsolutePath());
        I2PAppContext ctx = new I2PAppContext(props);
        assertEquals("the key dir must be <router dir>/PrivateKeys",
                     new File(_tmp.getRoot(), I2PAppContext.KEYS_DIR_NAME), ctx.getKeyDir());
        assertEquals("the router dir must not move with the key dir",
                     _tmp.getRoot(), ctx.getRouterDir());
        assertTrue("the key dir must exist before anything writes into it",
                   ctx.getKeyDir().isDirectory());
        assertFalse("the key dir must not be the data dir",
                    ctx.getKeyDir().equals(ctx.getConfigDir()));
    }

    /**
     * The property still wins over the default, which is what a packager or a
     * test harness that keeps keys elsewhere relies on.
     */
    @Test
    public void configuredKeyDirWins() {
        File elsewhere = new File(_tmp.getRoot(), "elsewhere");
        Properties props = new Properties();
        props.setProperty("i2p.dir.config", _tmp.getRoot().getAbsolutePath());
        props.setProperty("i2p.dir.keys", elsewhere.getAbsolutePath());
        I2PAppContext ctx = new I2PAppContext(props);
        assertEquals(elsewhere, ctx.getKeyDir());
        assertTrue("a configured key dir must be created", elsewhere.isDirectory());
        assertFalse("the default must not be created alongside a configured one",
                    new File(_tmp.getRoot(), I2PAppContext.KEYS_DIR_NAME).exists());
    }
}
