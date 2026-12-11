package net.i2p;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

import java.io.File;
import java.io.IOException;
import java.util.Properties;

import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

/**
 * <p>Where the context puts the router's own identity - the key file holding its private
 * keys and the published router info built from them. They used to sit loose in the
 * data directory, where an operator had to know two filenames to copy an identity or
 * remove one; they are in a directory of their own now, and both the default and the
 * {@code i2p.dir.identity} property have to hold.
 *
 * <p>All fixtures are built under a temporary folder, never the source tree.
 *
 * @since 0.9.72+
 */
public class IdentityDirTest {

    /**
     * <p>Runs the identity-directory cases; it holds no state.
     */
    public IdentityDirTest() {}

    /**
     * <p>Holds the directory used as the config dir.
     */
    @Rule
    public final TemporaryFolder _tmp = new TemporaryFolder();

    /**
     * <p>With nothing configured, the identity directory is a routerId/ under the router
     * dir, and it exists before anything writes into it - the router-info job writes
     * both files there, and the directory has to be there for it to do it.
     */
    @Test
    public void identityDirIsADirectoryOfItsOwn() {
        I2PAppContext ctx = context(null);
        File dir = new File(_tmp.getRoot(), I2PAppContext.IDENTITY_DIR_NAME);
        assertEquals("the identity dir must be <router dir>/routerId", dir, ctx.getIdentityDir());
        assertTrue("the identity dir must exist before anything writes into it",
                   dir.isDirectory());
        assertEquals("the router dir must not move with the identity dir",
                     _tmp.getRoot(), ctx.getRouterDir());
    }

    /**
     * <p>The directory's name is one thing and the property that moves it another, and
     * neither is the router directory: {@code i2p.dir.router} holds the network
     * database and the profiles, not the identity.
     */
    @Test
    public void theNamesAreDistinct() {
        assertEquals("routerId", I2PAppContext.IDENTITY_DIR_NAME);
        assertEquals("i2p.dir.identity", I2PAppContext.PROP_IDENTITY_DIR);
    }

    /**
     * <p>A configured location wins, which is how a router keeps its identity on a mount
     * only it can reach - and how a test harness points it somewhere harmless.
     *
     * @throws IOException if a scratch folder cannot be created
     */
    @Test
    public void configuredIdentityDirIsUsed() throws IOException {
        File dir = _tmp.newFolder("identity-here");
        Properties props = new Properties();
        props.setProperty(I2PAppContext.PROP_IDENTITY_DIR, dir.getAbsolutePath());
        assertEquals("the configured identity dir must be used", dir,
                     context(props).getIdentityDir());
    }

    /**
     * <p>A bare name resolves in the identity directory, a path is used as given - so an
     * installation that keeps its identity elsewhere stays there - and no name resolves
     * to nothing at all.
     *
     * @throws IOException if a scratch folder cannot be created
     */
    @Test
    public void namesResolveInTheIdentityDir() throws IOException {
        I2PAppContext ctx = context(null);
        File dir = ctx.getIdentityDir();
        assertEquals(new File(dir, "router.keys.dat"), ctx.identityFile("router.keys.dat"));
        assertEquals(new File(dir, "router.info"), ctx.identityFile("router.info"));
        File elsewhere = new File(_tmp.getRoot(), "spool/router.keys.dat");
        assertEquals("a path must be used as given", elsewhere,
                     ctx.identityFile(elsewhere.getPath()));
        assertNull(ctx.identityFile(null));
        assertNull(ctx.identityFile("  "));
    }

    /**
     * <p>The identity directory is not the key directory: the router's own identity is
     * kept apart from the destination keys, so removing one does not destroy the
     * other.
     */
    @Test
    public void identityDirIsNotTheKeyDir() {
        I2PAppContext ctx = context(null);
        assertTrue("the two directories must be different",
                   !ctx.getIdentityDir().equals(ctx.getKeyDir()));
        assertTrue("and neither may be the other's parent",
                   !ctx.getIdentityDir().getPath().startsWith(ctx.getKeyDir().getPath()) &&
                   !ctx.getKeyDir().getPath().startsWith(ctx.getIdentityDir().getPath()));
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
