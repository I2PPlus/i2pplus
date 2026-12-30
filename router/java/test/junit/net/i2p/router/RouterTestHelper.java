package net.i2p.router;

import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import java.io.File;
import java.util.Properties;

import net.i2p.data.Hash;

import org.junit.Assume;

/**
 * <p>Shared utility for router tests that may need a RouterContext.
 * Uses an existing context if available (e.g. router already running),
 * otherwise creates a lightweight one with dummy sub-systems and a
 * mocked Router so router()-dependent code paths work deterministically.
 * Skips tests if neither is possible.
 */
public class RouterTestHelper {

    /**
     * <p>Not called - every entry point of this helper is static.
     */
    public RouterTestHelper() {
    }

    /**
     * <p>A context to run a test against: the running router's own context if this
     * JVM has one, otherwise a freshly built lightweight one.
     * <p>
     * Only an initialized context is reused. A test that needs nothing but a clock or a stat
     * manager builds a bare {@code new RouterContext(null)} and never calls initAll(), and
     * that context stays in the JVM's list, so a later class asking for "a context" was handed
     * one with no netDb and failed with a null-pointer in RouterContext.netDb() - in a class
     * that has no netDb of its own. Measured: 5 such failures over one 30-class batch, every
     * one of them green when its class ran alone.
     *
     * @return the context, null if a new one could not be created
     */
    public static RouterContext getContext() {
        for (RouterContext ctx : RouterContext.listContexts()) {
            if (ctx.isRouterContext() && ctx.isInitialized()) {
                return ctx;
            }
        }
        return newContext();
    }

    /**
     * <p>A brand-new context with dummy sub-systems and a mocked Router,
     * never reusing an existing one. Use when a test needs an isolated
     * StatManager so other tests' rate data cannot leak in.
     *
     * @return the new context, or null if creation failed
     */
    public static RouterContext newContext() {
        return newContext(true);
    }

    /**
     * <p>A brand-new context, with either the dummy netDb or the real one. A client
     * sub-NetDb takes its peer selector from the context's own netDb, so a test
     * that builds one needs {@code dummyNetDb} false.
     *
     * @param dummyNetDb true for the lightweight dummy netDb, false for the real
     *                   floodfill facade
     * @return the new context, or null if creation failed
     */
    public static RouterContext newContext(boolean dummyNetDb) {
        try {
            Properties props = new Properties();
            props.setProperty("i2p.dummyClientFacade", "true");
            props.setProperty("i2p.dummyNetDb", String.valueOf(dummyNetDb));
            props.setProperty("i2p.dummyPeerManager", "true");
            props.setProperty("i2p.dummyTunnelManager", "true");
            props.setProperty("i2p.vmCommSystem", "true");
            // Keep every data file the context writes (autotune.config,
            // sessionbans/, netDb/, peerProfiles/, ...) out of the workspace -
            // dataDir() is under the system temp directory.
            String dataDir = dataDir().getAbsolutePath();
            props.setProperty("i2p.dir.base", dataDir);
            props.setProperty("i2p.dir.config", dataDir);
            props.setProperty("i2p.dir.router", dataDir);
            props.setProperty("i2p.dir.keys", dataDir);
            props.setProperty("i2p.dir.log", dataDir);
            props.setProperty("i2p.dir.temp", dataDir);
            props.setProperty("i2p.dir.pid", dataDir);
            props.setProperty("i2p.dir.app", dataDir);
            RouterContext ctx = new RouterContext(mockRouter(), props);
            ctx.initAll();
            return ctx;
        } catch (Exception e) {
            return null;
        }
    }

    /**
     * <p>The directory test runs put their router data files in: the scratch I2P
     * base the JVM was started with, {@code i2p.dir.base}, which the ant junit
     * target points under the system temp directory, or the same location under
     * the temp directory when a test is run from an IDE or a main method with no
     * such property. Nothing a test writes may land in the workspace.
     *
     * @return an absolute directory, created if it does not exist
     */
    public static File dataDir() {
        String base = System.getProperty("i2p.dir.base");
        if (base == null) {
            base = System.getProperty("java.io.tmpdir") + File.separator + "test-i2p" +
                   File.separator + "router" + File.separator + "base";
        }
        File dir = new File(base);
        dir.mkdirs();
        return dir.getAbsoluteFile();
    }

    /**
     * <p>An absolute {@code router.config} path under {@link #dataDir()}. A Router
     * constructed without a config location defaults to the relative name
     * {@code router.config} and writes it into the current working directory,
     * which for a test run is the source tree, so anything that builds one must
     * pass this instead.
     *
     * @return an absolute config file path, outside the workspace
     */
    public static String routerConfig() {
        return new File(dataDir(), "router.config").getAbsolutePath();
    }

    /**
     * <p>A mocked Router that answers the router-state queries the
     * subsystems and tests rely on without a live router instance.
     *
     * @return a mock answering the uptime, router-hash and tunnel-share queries
     *         with fixed values, never null
     */
    private static Router mockRouter() {
        Router router = mock(Router.class);
        // past the startup-grace window used by Tuner/JobQueueScaler
        when(router.getUptime()).thenReturn(10 * 60 * 1000L);
        when(router.getRouterHash()).thenReturn(Hash.create(new byte[Hash.HASH_LENGTH]));
        when(router.getSharePercentage()).thenReturn(0.9d);
        return router;
    }

    /**
     * <p>Skips the calling test when no context can be created, so a test that
     * needs one can start by calling this.
     */
    static void assumeContext() {
        Assume.assumeTrue("No RouterContext available", getContext() != null);
    }
}
