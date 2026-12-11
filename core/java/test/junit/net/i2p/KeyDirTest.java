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
 * <p>Where the context puts its private keys. The key files used to be loose in the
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
     * <p>Runs the key-directory cases; it holds no state.
     */
    public KeyDirTest() {}

    /**
     * <p>Holds the directory used as the config dir.
     */
    @Rule
    public TemporaryFolder _tmp = new TemporaryFolder();

    /**
     * <p>With nothing configured, the key dir is a PrivateKeys/ under the router dir,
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
     * <p>The property still wins over the default, which is what a packager or a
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

    /**
     * <p>The keystores are a directory of their own under the key directory, made on
     * first use and not at construction - only a router with an HTTPS console, a
     * certificate-authenticating tunnel or a family needs them.
     */
    @Test
    public void keystoreDirIsUnderTheKeyDir() {
        Properties props = new Properties();
        props.setProperty("i2p.dir.config", _tmp.getRoot().getAbsolutePath());
        I2PAppContext ctx = new I2PAppContext(props);
        File dir = new File(_tmp.getRoot(), "PrivateKeys/keystore");
        assertFalse("the keystore dir must not exist until it is asked for", dir.exists());
        assertEquals("the keystore dir must be under the key dir",
                     dir, ctx.getKeystoreDir());
        assertTrue("the keystore dir must exist once asked for", dir.isDirectory());
    }

    /**
     * <p>A keystore named by a config value is a name in the keystore directory, a
     * value with path data in it is used exactly as given, and a keystore still in
     * the data directory's keystore directory is found there, so an install whose
     * migration has not run keeps its TLS endpoints working.
     *
     * @throws IOException when a fixture file cannot be created
     */
    @Test
    public void keystoreNamesResolveInTheKeystoreDir() throws IOException {
        Properties props = new Properties();
        props.setProperty("i2p.dir.config", _tmp.getRoot().getAbsolutePath());
        I2PAppContext ctx = new I2PAppContext(props);
        assertEquals(new File(_tmp.getRoot(), "PrivateKeys/keystore/console.ks"),
                     ctx.keystoreFile("console.ks"));
        assertEquals("an absolute path must be used as given",
                     new File("/opt/tls/console.ks"),
                     ctx.keystoreFile("/opt/tls/console.ks"));
        File legacy = new File(_tmp.getRoot(), "keystore/i2cp.ks");
        File legacyDir = legacy.getParentFile();
        assertTrue("the fixture must create the legacy directory",
                   legacyDir.isDirectory() || legacyDir.mkdirs());
        assertTrue("the fixture must create the legacy keystore", legacy.createNewFile());
        assertEquals("a keystore left in the data directory must still be found",
                     legacy, ctx.keystoreFile("i2cp.ks"));
        assertNull("no name means no keystore", ctx.keystoreFile(null));
    }
}
