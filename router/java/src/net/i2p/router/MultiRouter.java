package net.i2p.router;

import java.io.File;
import java.io.IOException;
import java.io.PrintStream;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.Properties;
import java.util.Scanner;
import net.i2p.I2PAppContext;
import net.i2p.data.DataHelper;
import net.i2p.data.router.RouterInfo;

/**
 * Fire up multiple routers in the same VM, all with their own RouterContext
 * (and all that entails). In addition, this creates a root I2PAppContext for
 * any objects not booted through one of the RouterContexts. Each of these
 * contexts are configured through a simple properties file (where the name=value
 * contained in them are used for the context's getProperty(name)). <p>
 * <b>Usage:</b><pre>
 * MultiRouter numberRouters
 * </pre>
 * <p>
 * Each routerContext specified is used to boot up a single router. It is HIGHLY
 * recommended that those context files contain a few base env properties: <ul>
 * <li>loggerFilenameOverride=log-router-#.txt</li>
 * <li>{@code router.configLocation}=rN/router.config</li>
 * </ul>
 * (where "rN" is an instance number, such as r0 or r9).
 * <p>
 * Optionally, {@code i2p.vmCommSystem}=true can be enabled.
 * <p>
 * {@code i2p.vmCommSystem}=true tells the router to use an in-VM comm system for sending
 * messages back and forth between routers (see net.i2p.transport.VMCommSystem).
 * <p>
 * However, the default comm system implementation is usually preferred since
 * enabling the VMCommSystem will bypass UDP and TCP, and therefore will not
 * provide a test bed for many important I2P systems.
 * <p>
 * To make the router console work, either run from a directory containing
 * lib/, webapps/, docs/, etc., or point {@code i2p.dir.base} to a directory containing the
 * above.
 * <p>
 * The multirouter waits until all of the routers are shut down (which none will
 * do on their own, so as before, you'll want to kill the proc or ^C it).
 */
public class MultiRouter {

    /**
     * The router list, the default context and the output stream are all static and
     * are set by {@link #main(String[])}, so an instance carries no state.
     */
    public MultiRouter() {}

    /** First port given to the test routers. */
    private static final int BASE_PORT = 5000;

    /** Number of test routers to run. */
    private static int nbrRouters;

    /** Stream for the test output. */
    private static PrintStream out;
    /** The test routers running. */
    private static ArrayList<Router> routers = new ArrayList<>(8);
    /** The default context shared by the test routers. */
    private static I2PAppContext _defaultContext; // NOSONAR S1450: set in main()

    /**
     * Boot the requested number of routers from the given arguments.
     *
     * @param args the command line, whose first element is the number of routers to boot; usage is printed when it is absent or not a positive integer
     */
    public static void main(String[] args) {
        if ( (args == null) || (args.length < 1) ) {
            usage();
            return;
        }
        try (Scanner scan = new Scanner(args[0])) {
            if (!scan.hasNextInt()) {
                usage();
                return;
            }
            nbrRouters = scan.nextInt();
            if (nbrRouters < 0) {
                usage();
                return;
            }
        }

        out = System.out;

        buildClientProps(0);
        _defaultContext = new I2PAppContext(buildRouterProps(0));
        _defaultContext.clock().setOffset(0);

        out.println("RouterConsole for Router 0 is listening on: 127.0.0.1:" + (BASE_PORT-1));

        Runtime.getRuntime().addShutdownHook(new Thread("MRShutdown") {
            @Override
            public void run() {
                out.println("Shutting down in a few moments..");
                for(Router r : routers) {
                    r.shutdown(0);
                }
                try { Thread.sleep(1500); } catch (InterruptedException ie) { Thread.currentThread().interrupt(); }
                Runtime.getRuntime().halt(0);
            }
        });

        for (int i = 0; i < nbrRouters; i++) {
            Router router = new Router(buildRouterProps(i));
            router.setKillVMOnEnd(false);
            routers.add(router);
            out.println("Router " + i + " was created");
            try { Thread.sleep(100); } catch (InterruptedException ie) { Thread.currentThread().interrupt(); }
        }

        for (int i = 0; i < nbrRouters; i++) {
            final Router r = routers.get(i);
            long offset = r.getContext().random().nextLong(Router.CLOCK_FUDGE_FACTOR/2);
            if (r.getContext().random().nextBoolean())
                offset = 0 - offset;
            r.getContext().clock().setOffset(offset, true);

            /* Start the routers in separate threads since it takes some time. */
            (new Thread("Router" + i) {
                  @Override
                  public void run() {
                      r.runRouter();
                  }
            }).start();
            try { Thread.sleep(100); } catch (InterruptedException ie) { Thread.currentThread().interrupt(); }

            out.println("Router " + i + " was started with time offset " + offset);
        }
        out.println("All routers have been started");

        /* Wait for routers to start services and generate keys
         * before doing the internal reseed.
         */
        int waitForRouters = (nbrRouters/10)*1000;
        out.println("Waiting " + waitForRouters/1000 +  " seconds for routers to start" +
                     "before doing the internal reseed");
        try { Thread.sleep(waitForRouters); } catch (InterruptedException ie) { Thread.currentThread().interrupt(); }
        internalReseed();

        waitForCompletion();
    }

    /** Reseeds the test routers in the background. */
    private static void internalReseed() {

        HashSet<RouterInfo> riSet = new HashSet<>();
        for(Router r : routers) {
    		riSet.addAll(r.getContext().netDb().getRouters());
        }
        for(Router r : routers) {
            for(RouterInfo ri : riSet){
    			r.getContext().netDb().publish(ri);
            }
        }
        out.println(riSet.size() + " RouterInfos were reseeded");
    }

    /**
     * Writes the router config file for one test router.
     *
     * @param id the router number
     * @return the properties written
     */
    private static Properties buildRouterProps(int id) {
        Properties props = getRouterProps(id);
        File f = new File(props.getProperty("router.configLocation"));
        if (!f.exists()) {
            f.getParentFile().mkdirs();
            try {
                DataHelper.storeProps(props, f);
            } catch (IOException e) {
                e.printStackTrace();
            }
        }
        return props;
    }

    /**
     * Reads the router config file for one test router.
     *
     * @param id the router number
     * @return the properties read
     */
    private static Properties getRouterProps(int id) {
        Properties props = new Properties();

        props.setProperty("router.profileDir", "/peerProfiles");
        props.setProperty("router.sessionKeys.location", "/sessionKeys.dat");
        props.setProperty("router.info.location", "/router.info");
        props.setProperty("router.keys.location", "/router.keys");
        props.setProperty("router.networkDatabase.dbDir", "/netDb");
        props.setProperty("router.tunnelPoolFile", "/tunnelPool.dat");
        props.setProperty("router.clientConfigFile", getBaseDir(id) + "/clients.config");
        props.setProperty("router.configLocation", getBaseDir(id) + "/router.config");
        props.setProperty("router.pingFile", getBaseDir(id) + "/router.ping");
        props.setProperty("router.rejectStartupTime", "0");
        props.setProperty("router.reseedDisable", "true");
        props.setProperty("i2p.dir.app", getBaseDir(id));

        /* If MultiRouter is not run from a dir containing lib/, webapps/, docs/, etc.
         * point i2p.dir.base to a directory containing the above.
         */
        //props.setProperty("i2p.dir.base", getBaseDir(id));
        props.setProperty("i2p.dir.config", getBaseDir(id));
        props.setProperty("i2p.dir.keys", getBaseDir(id) + "/" + I2PAppContext.KEYS_DIR_NAME);
        props.setProperty("i2p.dir.log", getBaseDir(id) + "/logs");
        props.setProperty("i2p.dir.router", getBaseDir(id));
        props.setProperty("i2p.dir.pid", getBaseDir(id));
        //props.setProperty("i2p.vmCommSystem", "true");
        props.setProperty("i2np.ntcp.hostname", "127.0.0.1");
        props.setProperty("i2np.udp.host", "127.0.0.1");
        props.setProperty("i2np.ntcp.port", BASE_PORT + id + "");
        props.setProperty("i2np.udp.port", BASE_PORT + id + "");
        props.setProperty("i2np.allowLocal", "true");
        props.setProperty("i2np.udp.internalPort", BASE_PORT + id + "");
        props.setProperty("i2cp.port", Integer.toString((BASE_PORT + nbrRouters + id)));

        return props;
    }

    /**
     * Writes the client config file for one test router.
     *
     * @param id the router number
     * @return the properties written
     */
    private static Properties buildClientProps(int id) {
        Properties rProps = getRouterProps(id);
        Properties props = getClientProps();
        File f = new File(rProps.getProperty("router.clientConfigFile"));
        if (!f.exists()) {
            f.getParentFile().mkdirs();
            try {
                DataHelper.storeProps(props, f);
            } catch (IOException e) {
                e.printStackTrace();
            }
        }
        return props;
    }

    /**
     * Reads the client config file.
     *
     * @return the properties read
     */
    private static Properties getClientProps() {
        Properties props = new Properties();

        props.setProperty("clientApp.0.args", (BASE_PORT-1) + " 127.0.0.1 ./webapps");
        props.setProperty("clientApp.0.main", "net.i2p.router.web.RouterConsoleRunner");
        props.setProperty("clientApp.0.name", "webconsole");
        props.setProperty("clientApp.0.onBoot", "true");
        props.setProperty("clientApp.1.args", "i2ptunnel.config");
        props.setProperty("clientApp.1.main", "net.i2p.i2ptunnel.TunnelControllerGroup");
        props.setProperty("clientApp.1.name", "tunnels");
        props.setProperty("clientApp.1.delay", "6");

        return props;
    }

    /**
     * The data directory for one test router.
     *
     * @param id the router number
     * @return the directory path
     */
    private static String getBaseDir(int id) {
        File f = new File(".");
        return f.getAbsoluteFile().getParentFile().toString() + "/multirouter/"+ Integer.toString(id);
    }

    /** Waits for all the test routers to exit. */
    private static void waitForCompletion() {
        while (true) {
            int alive = 0;
            for (int i = 0; i < routers.size(); i++) {
                Router r = routers.get(i);
                if (!r.isAlive()) {
                    out.println("Router " + i + " is dead");
                } else {
                    alive++;
                }
            }
            if (alive > 0) {
                try { Thread.sleep(30*1000L); } catch (InterruptedException ie) { Thread.currentThread().interrupt(); }
            } else {
                break;
            }
        }
        out.println("All routers shut down");
    }

    /** Prints the command line usage. */
    private static void usage() {
        System.err.println("Usage: MultiRouter nbr_routers"); // NOSONAR CLI tool
        System.err.println("       Where nbr_routers > 0"); // NOSONAR CLI tool
    }
}
