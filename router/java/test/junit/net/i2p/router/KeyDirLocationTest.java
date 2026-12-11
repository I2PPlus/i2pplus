package net.i2p.router;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertArrayEquals;
import static org.junit.Assert.assertTrue;

import java.io.File;
import java.io.IOException;
import java.util.Arrays;
import java.util.List;
import java.util.Properties;

import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

import net.i2p.I2PAppContext;
import net.i2p.router.startup.CreateRouterInfoJob;

/**
 * <p>Where the router keeps its own key material. The router's key file stays in the
 * router directory, since the router reads it before anything else is open; the
 * keystores and the backups of replaced and deleted destinations are under the key
 * directory. Rebuilding the router identity has to remove the key file from both
 * places it may be - the router directory it is written to today, and the key
 * directory an intermediate build moved it to - and keep one copy of the identity
 * being replaced.
 *
 * <p>All fixtures are built under a temporary folder, never the source tree.
 *
 * @since 0.9.72+
 */
public class KeyDirLocationTest {

    /**
     * <p>Runs the key-location cases; it holds no state.
     */
    public KeyDirLocationTest() {}

    /**
     * <p>Stands in for the data directory.
     */
    @Rule
    public TemporaryFolder _tmp = new TemporaryFolder();

    /**
     * <p>A context whose config, router and key directories are under the temporary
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
     * <p>The keystores are a directory under the key directory, and a bare keystore
     * name resolves there while an absolute path is used exactly as given.
     */
    @Test
    public void keystoresAreUnderTheKeyDir() {
        I2PAppContext ctx = context();
        assertEquals(new File(_tmp.getRoot(), "PrivateKeys/keystore"), ctx.getKeystoreDir());
        assertEquals(new File(_tmp.getRoot(), "PrivateKeys/keystore/console.ks"),
                     ctx.keystoreFile("console.ks"));
        assertEquals(new File("/opt/tls/i2cp.ks"), ctx.keystoreFile("/opt/tls/i2cp.ks"));
    }

    /**
     * <p>A keystore still sitting in the data directory's keystore directory, from
     * before the key directory existed, is found there, so an install whose
     * migration has not run yet keeps its HTTPS console working.
     *
     * @throws IOException when a fixture file cannot be created
     */
    @Test
    public void anUnmigratedKeystoreIsStillFound() throws IOException {
        I2PAppContext ctx = context();
        File legacy = new File(_tmp.getRoot(), "keystore/console.ks");
        assertTrue("the fixture must create the directory", legacy.getParentFile().mkdirs());
        assertTrue("the fixture must create the unmigrated keystore", legacy.createNewFile());
        assertEquals(legacy, ctx.keystoreFile("console.ks"));
    }

    /**
     * <p>The router's own identity files are read from the identity directory, and a
     * rebuild removes them there - and any loose copy, so a half-finished pass cannot
     * leave half an identity behind.
     */
    @Test
    public void routerIdentityIsInItsOwnDir() {
        I2PAppContext ctx = context();
        File dir = ctx.getIdentityDir();
        File keys = new File(dir, CreateRouterInfoJob.KEYS2_FILENAME);
        assertEquals(keys, CreateRouterInfoJob.keysFile(ctx));
        List<File> files = Router.rebuildFiles(ctx);
        assertTrue("the router key file must be removed", files.contains(keys));
        assertTrue("the router info must still be removed",
                   files.contains(new File(dir, CreateRouterInfoJob.INFO_FILENAME)));
        assertTrue("a loose key file must be removed as well",
                   files.contains(new File(_tmp.getRoot(),
                                           CreateRouterInfoJob.KEYS2_FILENAME)));
    }

    /**
     * <p>An install whose identity files are still loose in the data directory, because
     * its pass has not run, has those files read and removed, so a rebuild does not
     * leave the old identity behind where the loader would find it again.
     *
     * @throws IOException when a fixture file cannot be created
     */
    @Test
    public void aLooseIdentityFileIsStillRemoved() throws IOException {
        I2PAppContext ctx = context();
        File loose = new File(_tmp.getRoot(), CreateRouterInfoJob.KEYS2_FILENAME);
        assertTrue("the fixture must create the loose key file", loose.createNewFile());
        assertEquals("the loader must read the file where it is", loose,
                     CreateRouterInfoJob.keysFile(ctx));
        assertTrue(Router.rebuildFiles(ctx).contains(loose));
    }

    /**
     * <p>A rebuild keeps one copy of the identity it replaces, in the backup directory
     * under the key directory, and a second rebuild replaces that copy rather than
     * accumulating identities.
     *
     * @throws IOException when a fixture file cannot be created
     */
    @Test
    public void rebuildKeepsOneReplacedIdentity() throws IOException {
        I2PAppContext ctx = context();
        File dir = ctx.getIdentityDir();
        File keys = new File(dir, CreateRouterInfoJob.KEYS2_FILENAME);
        File info = new File(dir, CreateRouterInfoJob.INFO_FILENAME);
        byte[] keyBytes = "the old keys".getBytes("UTF-8");
        byte[] infoBytes = "the old router info".getBytes("UTF-8");
        write(keys, keyBytes);
        write(info, infoBytes);
        List<File> files = Router.rebuildFiles(ctx);
        Router.backupIdentity(ctx, files);
        File backupDir = new File(_tmp.getRoot(),
                                  "PrivateKeys/" + I2PAppContext.IDENTITY_BACKUP_DIR_NAME);
        File[] saved = backupDir.listFiles();
        assertNotNull(saved);
        assertEquals("the identity is two files", 2, saved.length);
        for (File f : saved) {
            if (f.getName().startsWith(CreateRouterInfoJob.KEYS2_FILENAME))
                assertArrayEquals("the key file must be copied whole", keyBytes, read(f));
            else
                assertArrayEquals("the router info must be copied whole", infoBytes, read(f));
        }

        // a second rebuild with a new identity leaves exactly one identity behind
        write(keys, "the newer keys".getBytes("UTF-8"));
        Router.backupIdentity(ctx, Router.rebuildFiles(ctx));
        saved = backupDir.listFiles();
        assertNotNull(saved);
        assertEquals("only the most recently replaced identity is kept", 2, saved.length);
    }

    /**
     * <p>Nothing is backed up when there is no identity to back up.
     */
    @Test
    public void rebuildWithNoIdentityBacksUpNothing() {
        I2PAppContext ctx = context();
        Router.backupIdentity(ctx, Router.rebuildFiles(ctx));
        File dir = new File(_tmp.getRoot(),
                            "PrivateKeys/" + I2PAppContext.IDENTITY_BACKUP_DIR_NAME);
        File[] saved = dir.listFiles();
        assertTrue("an install with no identity yet has nothing to keep",
                   saved == null || saved.length == 0);
    }

    /**
     * <p>Writes a fixture file.
     *
     * @param f the file to write
     * @param bytes the bytes to write
     * @throws IOException when the file cannot be written
     */
    private static void write(File f, byte[] bytes) throws IOException {
        try (java.io.OutputStream out = new java.io.FileOutputStream(f)) {
            out.write(bytes);
        }
    }

    /**
     * <p>Reads a fixture file.
     *
     * @param f the file to read
     * @return the bytes it holds, or a short array if the file changed while reading
     * @throws IOException when the file cannot be read
     */
    private static byte[] read(File f) throws IOException {
        try (java.io.InputStream in = new java.io.FileInputStream(f)) {
            byte[] buf = new byte[(int) f.length()];
            int off = 0;
            while (off < buf.length) {
                int n = in.read(buf, off, buf.length - off);
                if (n < 0) {break;}
                off += n;
            }
            return Arrays.copyOf(buf, off);
        }
    }
}
