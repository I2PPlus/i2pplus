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
 * <p>Where the router's own identity files are read and written. They are the key file
 * and the router info built from it, and both live in the identity directory, so that
 * directory is the thing an operator copies to move the identity or removes to force a
 * new one. A file still loose in the router directory is found there as well, since a
 * router that has not run the startup pass yet must not quietly build itself a second
 * identity; and the three jobs that touch the files - create, load and rebuild - all
 * go through these resolvers, so they cannot disagree about which file is the
 * router's identity.
 *
 * <p>All fixtures are built under a temporary folder, never the source tree.
 *
 * @since 0.9.72+
 */
public class RouterKeysFileTest {

    /**
     * <p>Runs the identity-file cases; it holds no state.
     */
    public RouterKeysFileTest() {}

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
        return context(null);
    }

    /**
     * <p>A context under the temporary folder, with extra properties.
     *
     * @param extra additional properties, may be null
     * @return a context with its directories under the scratch folder
     */
    private I2PAppContext context(Properties extra) {
        Properties props = extra != null ? extra : new Properties();
        props.setProperty("i2p.dir.config", _tmp.getRoot().getAbsolutePath());
        props.setProperty("loggerConfigLocation",
                          new File(_tmp.getRoot(), "no-logger.config").getPath());
        return new I2PAppContext(props);
    }

    /**
     * <p>With nothing on disk, the identity directory is chosen - that is where a fresh
     * router writes both of its identity files, and it exists before they are written.
     */
    @Test
    public void newIdentityFilesGoToTheIdentityDir() {
        I2PAppContext ctx = context();
        File dir = ctx.getIdentityDir();
        assertTrue("the identity directory must exist before the router writes into it",
                   dir.isDirectory());
        assertEquals(new File(dir, CreateRouterInfoJob.KEYS2_FILENAME),
                     CreateRouterInfoJob.keysFile(ctx));
        assertEquals(new File(dir, CreateRouterInfoJob.INFO_FILENAME),
                     CreateRouterInfoJob.infoFile(ctx));
    }

    /**
     * <p>The two files resolve in the same directory, which is what makes the directory a
     * copyable unit: a copy of one is a copy of both.
     */
    @Test
    public void bothFilesResolveInTheSameDir() {
        I2PAppContext ctx = context();
        assertEquals(CreateRouterInfoJob.keysFile(ctx).getParentFile(),
                     CreateRouterInfoJob.infoFile(ctx).getParentFile());
    }

    /**
     * <p>The file in the identity directory is the one read, which is where every install
     * that has run the pass keeps it.
     *
     * @throws IOException when a fixture file cannot be created
     */
    @Test
    public void existingIdentityFilesAreFoundThere() throws IOException {
        I2PAppContext ctx = context();
        File active = new File(ctx.getIdentityDir(), CreateRouterInfoJob.KEYS2_FILENAME);
        assertTrue("the fixture must create the key file", active.createNewFile());
        assertEquals(active, CreateRouterInfoJob.keysFile(ctx));
    }

    /**
     * <p>A key file still loose in the router directory - an installation whose pass has
     * not run - is read there, so the router keeps its identity instead of building a
     * new one.
     *
     * @throws IOException when a fixture file cannot be created
     */
    @Test
    public void aLooseIdentityFileIsStillFound() throws IOException {
        I2PAppContext ctx = context();
        File loose = new File(ctx.getRouterDir(), CreateRouterInfoJob.KEYS2_FILENAME);
        assertTrue("the fixture must create the loose key file", loose.createNewFile());
        assertEquals(loose, CreateRouterInfoJob.keysFile(ctx));
    }

    /**
     * <p>Once the identity directory has a file, the loose one is not read: the identity
     * directory wins when both are present, so a half-finished pass resolves to the
     * directory the operator copies.
     *
     * @throws IOException when a fixture file cannot be created
     */
    @Test
    public void theIdentityDirWinsOverALooseFile() throws IOException {
        I2PAppContext ctx = context();
        File active = new File(ctx.getIdentityDir(), CreateRouterInfoJob.KEYS2_FILENAME);
        assertTrue("the fixture must create the identity-dir key file",
                   active.createNewFile());
        File loose = new File(ctx.getRouterDir(), CreateRouterInfoJob.KEYS2_FILENAME);
        assertTrue("the fixture must create the loose copy too", loose.createNewFile());
        assertEquals("the identity directory wins", active,
                     CreateRouterInfoJob.keysFile(ctx));
    }

    /**
     * <p>A configured identity directory is used, which is how a router keeps its identity
     * on a mount only it can reach.
     *
     * @throws IOException when a scratch folder cannot be created
     */
    @Test
    public void aConfiguredIdentityDirIsUsed() throws IOException {
        File dir = _tmp.newFolder("identity-here");
        Properties props = new Properties();
        props.setProperty(I2PAppContext.PROP_IDENTITY_DIR, dir.getAbsolutePath());
        I2PAppContext ctx = context(props);
        assertEquals("the configured identity directory must be used", dir,
                     ctx.getIdentityDir());
        assertEquals(new File(dir, CreateRouterInfoJob.KEYS2_FILENAME),
                     CreateRouterInfoJob.keysFile(ctx));
    }
}
