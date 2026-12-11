package net.i2p.i2ptunnel;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

import java.io.File;
import java.io.IOException;
import java.util.Properties;

import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

import net.i2p.I2PAppContext;

/**
 * <p>Where a tunnel's private key file is found. The key files used to be loose in
 * the data directory, named by a bare <code>privKeyFile=</code> value; they are in
 * a directory of their own now, and the same bare name has to keep working in both
 * places, because an install is upgraded in place and the migration may not have
 * run yet. A value that names its own directory - a key file kept outside the data
 * directory altogether - is used exactly as given.
 *
 * <p>All fixtures are built under a temporary folder, never the source tree.
 *
 * @since 0.9.72+
 */
public class KeyFileLocationTest {

    /**
     * <p>Runs the resolution cases; it holds no state.
     */
    public KeyFileLocationTest() {}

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
     * <p>A name with no file on disk yet resolves into the destination key directory,
     * which is where a newly created tunnel's key file is written.
     */
    @Test
    public void newKeyFileGoesToTheKeyDir() {
        I2PAppContext ctx = context();
        assertEquals(new File(_tmp.getRoot(), "PrivateKeys/destinations/harry.dat"),
                     TunnelController.filenameToFile(ctx, "harry.dat"));
    }

    /**
     * <p>A name whose file is still in the data directory keeps resolving there, so a
     * tunnel configured before the key directory existed still finds its existing
     * destination key.
     *
     * @throws IOException when a fixture file cannot be created
     */
    @Test
    public void existingKeyFileIsFoundWhereItIs() throws IOException {
        I2PAppContext ctx = context();
        File old = new File(_tmp.getRoot(), "harry.dat");
        assertTrue("the fixture must create the data-dir key file", old.createNewFile());
        assertEquals(old, TunnelController.filenameToFile(ctx, "harry.dat"));
    }

    /**
     * <p>Once the file has been migrated, the key directory wins - and when copies
     * exist in both places, the migrated one is used.
     *
     * @throws IOException when a fixture file cannot be created
     */
    @Test
    public void migratedKeyFileWins() throws IOException {
        I2PAppContext ctx = context();
        File migrated = new File(ctx.getKeyDir(), "harry.dat");
        assertTrue("the fixture must create the migrated key file", migrated.createNewFile());
        assertEquals(migrated, TunnelController.filenameToFile(ctx, "harry.dat"));
        File old = new File(_tmp.getRoot(), "harry.dat");
        assertTrue("the fixture must create the stale copy too", old.createNewFile());
        assertEquals(migrated, TunnelController.filenameToFile(ctx, "harry.dat"));
    }

    /**
     * <p>An absolute value is used as given - the case of a key file deliberately kept
     * outside the data directory, which the migration leaves alone.
     */
    @Test
    public void absolutePathIsUsedAsGiven() {
        I2PAppContext ctx = context();
        File abs = new File(_tmp.getRoot(), "elsewhere/custom-privKeys.dat");
        assertEquals(abs, TunnelController.filenameToFile(ctx, abs.getPath()));
    }

    /**
     * <p>No name, no file.
     */
    @Test
    public void nullAndBlankResolveToNothing() {
        I2PAppContext ctx = context();
        assertNull(TunnelController.filenameToFile(ctx, null));
        assertNull(TunnelController.filenameToFile(ctx, "   "));
    }

    /**
     * <p>The destination-key backups live under the key directory, in one directory
     * the console and the controller both use, and apart from the keys of the
     * destinations still running.
     */
    @Test
    public void backupsAreUnderTheKeyDir() {
        I2PAppContext ctx = context();
        assertEquals(new File(_tmp.getRoot(), "PrivateKeys/destinations-backup"),
                     TunnelController.keyBackupDir(ctx));
    }
}
