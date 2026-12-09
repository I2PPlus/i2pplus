package net.i2p.router;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertTrue;

import java.io.File;
import java.io.IOException;
import java.util.List;
import java.util.Properties;

import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

import net.i2p.I2PAppContext;
import net.i2p.router.startup.CreateRouterInfoJob;

/**
 * Where the router keeps its own key material. The four mirrored key files used
 * to be written loose in a keyBackup/ directory in the data directory; they are
 * under the key directory now, beside the router's key file, and rebuilding the
 * router identity has to remove the files from both places - the key directory
 * the router writes to today, and the router directory an install may still be
 * using because the migration has not run yet.
 *
 * <p>All fixtures are built under a temporary folder, never the source tree.
 *
 * @since 0.9.72+
 */
public class KeyDirLocationTest {

    /**
     * Runs the key-location cases; it holds no state.
     */
    public KeyDirLocationTest() {}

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
     * The key mirror is a directory under the key directory, not under the data
     * directory, and its name comes from the config property so an install that
     * chose a name of its own keeps it.
     */
    @Test
    public void keyMirrorIsUnderTheKeyDir() {
        I2PAppContext ctx = context();
        assertEquals(new File(_tmp.getRoot(), "PrivateKeys/router-keys"),
                     KeyManager.keyMirrorDir(ctx));

        Properties props = new Properties();
        props.setProperty("i2p.dir.config", _tmp.getRoot().getAbsolutePath());
        props.setProperty("loggerConfigLocation",
                          new File(_tmp.getRoot(), "no-logger.config").getPath());
        props.setProperty(KeyManager.PROP_KEYDIR, "my-keys");
        I2PAppContext ctx2 = new I2PAppContext(props);
        assertEquals("a configured name must still be honoured",
                     new File(_tmp.getRoot(), "PrivateKeys/my-keys"),
                     KeyManager.keyMirrorDir(ctx2));
    }

    /**
     * A rebuild removes the identity from the key directory, including the four
     * mirrored files, so a fresh identity is not shadowed by the old key material.
     */
    @Test
    public void rebuildCoversTheKeyDir() {
        I2PAppContext ctx = context();
        List<File> files = Router.rebuildFiles(ctx);
        File keys = new File(_tmp.getRoot(), "PrivateKeys/router.keys.dat");
        File mirror = new File(_tmp.getRoot(), "PrivateKeys/router-keys");
        assertTrue(files.contains(keys));
        for (String name : new String[] {KeyManager.KEYFILE_PRIVATE_ENC,
                                         KeyManager.KEYFILE_PUBLIC_ENC,
                                         KeyManager.KEYFILE_PRIVATE_SIGNING,
                                         KeyManager.KEYFILE_PUBLIC_SIGNING})
            assertTrue("the mirror file " + name + " must be removed",
                       files.contains(new File(mirror, name)));
        assertTrue("the router info must still be removed",
                   files.contains(new File(_tmp.getRoot(), CreateRouterInfoJob.INFO_FILENAME)));
    }

    /**
     * An install whose router key file is still in the data directory has that
     * file removed as well, so a rebuild does not leave the old identity behind
     * where the loader would find it again.
     *
     * @throws IOException when a fixture file cannot be created
     */
    @Test
    public void rebuildCoversAnUnmigratedKeyFile() throws IOException {
        I2PAppContext ctx = context();
        File legacy = new File(_tmp.getRoot(), CreateRouterInfoJob.KEYS2_FILENAME);
        assertTrue("the fixture must create the unmigrated key file", legacy.createNewFile());
        assertTrue(Router.rebuildFiles(ctx).contains(legacy));
        assertEquals("the loader must read the file where it is", legacy,
                     CreateRouterInfoJob.keysFile(ctx));
    }
}
