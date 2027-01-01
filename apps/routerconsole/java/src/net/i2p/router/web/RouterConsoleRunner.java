package net.i2p.router.web;

import static net.i2p.app.ClientAppState.*;

import java.awt.GraphicsEnvironment;
import java.io.File;
import java.io.FileFilter;
import java.io.IOException;
import java.io.Serializable;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.EnumSet;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Properties;
import java.util.Set;
import java.util.SortedSet;
import java.util.StringTokenizer;
import java.util.concurrent.LinkedBlockingQueue;
import javax.servlet.DispatcherType;
import javax.servlet.ServletRequest;
import net.i2p.I2PAppContext;
import net.i2p.app.ClientApp;
import net.i2p.app.ClientAppManager;
import net.i2p.app.ClientAppState;
import net.i2p.crypto.KeyStoreUtil;
import net.i2p.data.DataHelper;
import net.i2p.jetty.I2PLogger;
import net.i2p.router.RouterContext;
import net.i2p.router.app.RouterApp;
import net.i2p.router.news.NewsManager;
import net.i2p.router.update.ConsoleUpdateManager;
import net.i2p.servlet.filters.SameSiteCookieFilter;
import net.i2p.util.Addresses;
import net.i2p.util.FileSuffixFilter;
import net.i2p.util.FileUtil;
import net.i2p.util.I2PAppThread;
import net.i2p.util.I2PSSLSocketFactory;
import net.i2p.util.OrderedProperties;
import net.i2p.util.PortMapper;
import net.i2p.util.SecureDirectory;
import net.i2p.util.SystemVersion;
import org.eclipse.jetty.security.ConstraintMapping;
import org.eclipse.jetty.security.ConstraintSecurityHandler;
import org.eclipse.jetty.security.HashLoginService;
import org.eclipse.jetty.security.authentication.DigestAuthenticator;
import org.eclipse.jetty.server.Connector;
import org.eclipse.jetty.server.HttpConfiguration;
import org.eclipse.jetty.server.HttpConnectionFactory;
import org.eclipse.jetty.server.NCSARequestLog;
import org.eclipse.jetty.server.SecureRequestCustomizer;
import org.eclipse.jetty.server.Server;
import org.eclipse.jetty.server.ServerConnector;
import org.eclipse.jetty.server.SslConnectionFactory;
import org.eclipse.jetty.server.UserIdentity;
import org.eclipse.jetty.server.handler.ContextHandlerCollection;
import org.eclipse.jetty.server.handler.DefaultHandler;
import org.eclipse.jetty.server.handler.HandlerCollection;
import org.eclipse.jetty.server.handler.HandlerWrapper;
import org.eclipse.jetty.server.handler.RequestLogHandler;
import org.eclipse.jetty.servlet.FilterHolder;
import org.eclipse.jetty.servlet.ServletHandler;
import org.eclipse.jetty.servlet.ServletHolder;
import net.i2p.util.Log;
import org.eclipse.jetty.util.resource.Resource;
import org.eclipse.jetty.util.security.Constraint;
import org.eclipse.jetty.util.security.Credential;
import org.eclipse.jetty.util.ssl.SslContextFactory;
import org.eclipse.jetty.util.thread.QueuedThreadPool;
import org.eclipse.jetty.util.thread.ScheduledExecutorScheduler;
import org.eclipse.jetty.webapp.WebAppContext;
import org.tanukisoftware.wrapper.WrapperManager;

import java.nio.charset.StandardCharsets;
import net.i2p.desktopgui.Main;
import static net.i2p.util.Log.WARN;
/**
 * <p>Start the router console.
 */
public class RouterConsoleRunner implements RouterApp {

    static {
        // To take effect, must be set before any Jetty classes are loaded
        try {
            org.eclipse.jetty.util.log.Log.setLog(new I2PLogger());
        } catch (Throwable t) {
            System.err.println("I2P Jetty logging class not found -> Logging to the wrapper log");
        }
    }

    /** <p>The router context. */
    private final RouterContext _context;
    /** <p>Manager starting and stopping the app. */
    private final ClientAppManager _mgr;
    /** <p>Logger for the console. */
    private final Log _log;
    /** <p>Helper building the navigation menu. */
    private final NavHelper _navHelper;
    /** <p>Current state of the console app. */
    private volatile ClientAppState _state = UNINITIALIZED;
    /** <p>The Jetty server, null until started. */
    private Server _server;
    /** <p>Shared Jetty timer thread. */
    private static ScheduledExecutorScheduler _jettyTimer;
    /** <p>HTTP port the console listens on. */
    private String _listenPort;
    /** <p>Host addresses the console listens on. */
    private String _listenHost;
    /** <p>HTTPS port the console listens on. */
    private String _sslListenPort;
    /** <p>Host addresses the HTTPS listener uses. */
    private String _sslListenHost;
    /** <p>Directory holding the webapps to deploy. */
    private String _webAppsDir;

    /** <p>File listing the webapps to deploy. */
    private static final String DEFAULT_WEBAPP_CONFIG_FILENAME = "webapps.config";

    /** <p>Jetty authenticator for the console login. */
    private static final DigestAuthenticator authenticator = new DigestAuthenticator();
    static {
        // default changed from 0 (forever) in Jetty 6 to 60*1000 ms in Jetty 7
        // reduced from 7 days to 1 hour for security (reported by bottomlineit.za)
        authenticator.setMaxNonceAge(60*60*1000L);
    }
    /** <p>Name of this client app. */
    private static final String NAME = "console";
    /** <p>Realm name for console authentication. */
    public static final String JETTY_REALM = "i2prouter";
    /** <p>Jetty role required by the protected pages. */
    private static final String JETTY_ROLE = "routerAdmin";
    /** <p>Property name for the console authentication password. */
    public static final String PROP_CONSOLE_PW = "routerconsole.auth." + JETTY_REALM;
    /** <p>Property name for enabling console authentication. */
    public static final String PROP_PW_ENABLE = "routerconsole.auth.enable";
    /** <p>From Jetty Credential.java. */
    private static final String MD5_CREDENTIAL_TYPE = "MD5:";

    /** <p>Name of the root console webapp. */
    public static final String ROUTERCONSOLE = "routerconsole";
    /** <p>Property prefix for webapp enable flags. */
    public static final String PREFIX = "webapps.";
    /** <p>Property suffix for webapp enable flags. */
    public static final String ENABLED = ".startOnLoad";
    /** <p>Property name for the console keystore password. */
    public static final String PROP_KEYSTORE_PASSWORD = "routerconsole.keystorePassword";
    /** <p>Property name for the console SSL key password. */
    public static final String PROP_KEY_PASSWORD = "routerconsole.keyPassword";
    /** <p>Default HTTP listen port for the console. */
    public static final int DEFAULT_LISTEN_PORT = PortMapper.DEFAULT_CONSOLE_PORT;
    /** <p>Default webapps directory. */
    private static final String DEFAULT_WEBAPPS_DIR = "./webapps/";
    /** <p>Text shown for bad console arguments. */
    private static final String USAGE = "Bad RouterConsoleRunner arguments, check clientApp.0.args in your clients.config file! " +
                                        "Usage: [[port host[,host]] [-s sslPort [host[,host]]] [webAppsDir]]";

    /** <p>Handler thread counts, adjusted for connectors and acceptors in {@link #startConsole()}. */
    private static final int MIN_THREADS = 0;
    /** <p>Handler thread counts, adjusted for connectors and acceptors in startConsole(). */
    private static final int MAX_THREADS = 48;

    /** <p>Idle time before Jetty closes a connection. */
    private static final int MAX_IDLE_TIME = 30*1000;
    /** <p>Name of the console's app thread. */
    private static final String THREAD_NAME = "Console";
    /** <p>Property name for the desktop GUI enable flag. */
    public static final String PROP_DTG_ENABLED = "desktopgui.enabled";
    /** <p>Property name for hosts allowed to access the console. */
    static final String PROP_ALLOWED_HOSTS = "routerconsole.allowedHosts";
    /**
     * <p>Accepts every .war file in the webapps directory except {@code routerconsole.war},
     * which is the root context rather than a plugin webapp.
     * @since 0.9.34
     */
    static final FileFilter WAR_FILTER = new WarFilenameFilter();

    /**
     * <p>Construct and start the console, parsing command-line arguments.
     * Usage:
     * <pre>
     *  non-SSL:
     *  RouterConsoleRunner
     *  RouterConsoleRunner 7657
     *  RouterConsoleRunner 7657 127.0.0.1
     *  RouterConsoleRunner 7657 127.0.0.1,::1
     *  RouterConsoleRunner 7657 127.0.0.1,::1 ./webapps/.
     *
     * SSL:
     *  RouterConsoleRunner -s 7657
     *  RouterConsoleRunner -s 7657 127.0.0.1
     *  RouterConsoleRunner -s 7657 127.0.0.1,::1
     *  RouterConsoleRunner -s 7657 127.0.0.1,::1 ./webapps/
     *
     * If using both, non-SSL must be first:
     *  RouterConsoleRunner 7657 127.0.0.1 -s 7667
     *  RouterConsoleRunner 7657 127.0.0.1 -s 7667 127.0.0.1
     *  RouterConsoleRunner 7657 127.0.0.1,::1 -s 7667 127.0.0.1,::1
     *  RouterConsoleRunner 7657 127.0.0.1,::1 -s 7667 127.0.0.1,::1 ./webapps/
     * </pre>
     *
     * @param ctx the router context
     * @param mgr the client app manager to register with, or null for a standalone run
     * @param args second arg may be a comma-separated list of bind addresses,
     * for example ::1,127.0.0.1
     * On XP, the other order (127.0.0.1,::1) fails the IPV6 bind,
     * because 127.0.0.1 will bind ::1 also. But even though it's bound
     * to both, we can't connect to [::1]:7657 for some reason.
     * So the wise choice is ::1,127.0.0.1
     */
    public RouterConsoleRunner(RouterContext ctx, ClientAppManager mgr, String[] args) {
        _context = ctx;
        _mgr = mgr;
        _log = ctx.logManager().getLog(RouterConsoleRunner.class);
        _navHelper = new NavHelper();
        if (args.length == 0) {
            // _listenHost and _webAppsDir are defaulted below
            _listenPort = Integer.toString(DEFAULT_LISTEN_PORT);
        } else {
            boolean ssl = false;
            for (int i = 0; i < args.length; i++) {
                if (args[i].equals("-s"))
                    ssl = true;
                else if ((!ssl) && _listenPort == null)
                    _listenPort = args[i];
                else if ((!ssl) && _listenHost == null)
                    _listenHost = args[i];
                else if (ssl && _sslListenPort == null)
                    _sslListenPort = args[i];
                else if (ssl && _sslListenHost == null)
                    _sslListenHost = args[i];
                else if (_webAppsDir == null)
                    _webAppsDir = args[i];
                else {
                    System.err.println(USAGE);
                    throw new IllegalArgumentException(USAGE);
                }
            }
        }
        if (_listenHost == null)
           _listenHost = PortMapper.DEFAULT_HOST;
        if (_sslListenHost == null)
           _sslListenHost = _listenHost;
        if (_webAppsDir == null)
           _webAppsDir = DEFAULT_WEBAPPS_DIR;
        // _listenPort and _sslListenPort are not defaulted, if one or the other is null, do not enable
        if (_listenPort == null && _sslListenPort == null) {
            System.err.println(USAGE);
            throw new IllegalArgumentException(USAGE);
        }
        _state = INITIALIZED;
    }

    /**
     * <p>Start the console against the first running router context.
     *
     * @param args the console options, in the order documented on the constructor
     */
    public static void main(String[] args) {
        List<RouterContext> contexts = RouterContext.listContexts();
        if (contexts == null || contexts.isEmpty())
            throw new IllegalStateException("no router context");
        RouterConsoleRunner runner = new RouterConsoleRunner(contexts.get(0), null, args);
        runner.startup();
    }


    /**
     * <p>Start the console web server.
     *
     * @since 0.9.4
     */
    @Override
    public synchronized void startup() {
        changeState(STARTING);
        checkJavaVersion();
        startTrayApp();
        startConsole();
        new DeadlockDetector(_context);
    }

    /**
     * <p>Stop the console web server.
     *
     * @since 0.9.4
     */
    @Override
    public synchronized void shutdown(String[] args) {
        if (_state == STOPPED)
            return;
        // this unregisters us with the ClientAppManager
        changeState(STOPPING);
        if (PluginStarter.pluginsEnabled(_context))
            (new I2PAppThread(new PluginStopper(_context, _server), "PlugStopper")).start();
        stopAllWebApps();
        try {
            _server.stop();
        } catch (Exception ie) {
            _log.error("Error stopping server", ie);
        }
        _mgr.unregister(_navHelper);
        PortMapper portMapper = _context.portMapper();
        portMapper.unregister(PortMapper.SVC_CONSOLE);
        portMapper.unregister(PortMapper.SVC_HTTPS_CONSOLE);
        synchronized(RouterConsoleRunner.class) {
            if (_jettyTimer != null) {
                try {
                    _jettyTimer.stop();
                } catch (Exception e) {
                    _log.error("Error stopping Jetty timer", e);
                }
                _jettyTimer = null;
            }
        }
        changeState(STOPPED);
    }

    /**
     * <p>Current console state.
     *
     * @since 0.9.4
     */
    @Override
    public ClientAppState getState() {
        return _state;
    }

    /**
     * <p>The console's internal name.
     *
     * @since 0.9.4
     */
    @Override
    public String getName() {
        return NAME;
    }

    /**
     * <p>The console's display name.
     *
     * @since 0.9.4
     */
    @Override
    public String getDisplayName() {
        return "Router Console";
    }

    /////// end ClientApp methods

    /**
     * <p>Records the new app state and notifies the app manager.
     *
     * @param state the state to move to
     */
    private synchronized void changeState(ClientAppState state) {
        _state = state;
        if (_mgr != null)
            _mgr.notify(this, state, null, null);
    }

    /**
     * <p>The Jetty server backing the console.
     *
     * @return the server, may be null or stopped
     */
    synchronized Server getConsoleServer() {
        return _server;
    }

    /**
     * <p>To get to Jetty.
     * Warning, this will NOT work during shutdown, because
     * changeState(STOPPING) will unregister us first.
     *
     * @param ctx the context whose registered console instance to look up
     * @return may be null or stopped perhaps
     * @since 0.9.38
     */
    static Server getConsoleServer(I2PAppContext ctx) {
        ClientApp app = ctx.clientAppManager().getRegisteredApp(NAME);
        return (app != null) ? ((RouterConsoleRunner)app).getConsoleServer() : null;
    }


    /**
     * <p>The Tomcat release the Jasper jars we ship are built from, as shown on the
     * router information page. Jetty reports its own version at run time, but the
     * Jasper jars are merged out of the checked-in apache-tomcat tree by
     * apps/jetty/build.xml, which discards the upstream manifest, so nothing at
     * run time knows the number. It is the same pin the build reads from
     * build.xml's tomcat.ver and gradle.properties' tomcatVersion, and
     * tools/scripts/update-tomcat.sh rewrites all four together;
     * JasperVersionTest fails if they ever disagree.
     */
    public static final String TOMCAT_VERSION = "9.0.125";

    /**
     * <p>The version string of the Jetty server library the console runs on.
     * @return the Jetty version, as reported by Jetty itself
     * @since 0.8.13, moved from LogsHelper in 0.9.33
     */
    public static String jettyVersion() {
        return Server.getVersion();
    }

    /**
     * <p>Package private for ConfigServiceHandler.
     * @param context the context to read the desktopgui.enabled property from
     * @return true if the desktop GUI tray icon is enabled, false if not or on a headless box
     * @since 0.9.48 pulled out of startTrayApp
     */
    static boolean isSystrayEnabled(I2PAppContext context) {
        return context.getProperty(PROP_DTG_ENABLED, false);
    }

    /** <p>Starts the system tray icon if enabled. */
    private void startTrayApp() {
        // if no permissions, don't even try
        // isLaunchedAsService() always returns true on Linux
        if (GraphicsEnvironment.isHeadless() || SystemVersion.isLinuxService() ||
            (SystemVersion.isWindows() && _context.hasWrapper() && WrapperManager.isLaunchedAsService())) {
            // required true for jrobin to work
            System.setProperty("java.awt.headless", "true");
            return;
        }
        try {
            if (isSystrayEnabled(_context)) {
                System.setProperty("java.awt.headless", "false");
                Main dtg = new Main(_context, _mgr);
                dtg.startup();
            } else {
                // required true for jrobin to work
                System.setProperty("java.awt.headless", "true");
            }
        } catch (Throwable t) {
            _log.error("Error starting tray app", t);
        }
    }

    /**
     * <p>Warn if the JVM is too old.
     *
     * @since 0.9.17
     */
    private void checkJavaVersion() {
        boolean noJava8 = !SystemVersion.isJava8();
        boolean openARM = SystemVersion.isARM() && SystemVersion.isOpenJDK() && !SystemVersion.isJava9();
        boolean isZero = SystemVersion.isZeroVM();
        if (noJava8 || openARM || isZero) {
            String s = "Java version: " + System.getProperty("java.version") +
                       " OS: " + System.getProperty("os.name") + ' ' +
                       System.getProperty("os.arch") + ' ' +
                       System.getProperty("os.version");
            Log log = _context.logManager().getLog(RouterConsoleRunner.class);
            log.logAlways(WARN, s);
            if (_log.shouldWarn())
                _log.warn(s);
            if (noJava8) {
                s = "Java 8 or higher is required, please upgrade Java";
                log.logAlways(WARN, s);
                if (_log.shouldWarn())
                    _log.warn(s);
            }
            if (openARM) {
                s = "OpenJDK 8 is not recommended for ARM. Use OpenJDK 9 (or higher) or Oracle Java 8 (or higher)";
                log.logAlways(WARN, s);
                if (_log.shouldWarn())
                    _log.warn(s);
            }
            if (isZero) {
                s = "OpenJDK Zero is a very slow interpreter-only JVM. Not recommended for use with I2P. Please use a faster JVM if possible.";
                log.logAlways(WARN, s);
                if (_log.shouldWarn())
                    _log.warn(s);
            }
        }
    }

    /**
     * <p>Handler tree:
     * <pre>
     * Server
     *     HandlerCollection
     *         HostCheckHandler
     *             ContextHandlerCollection
     *                 LocaleWebAppHandler (routerconsole)
     *                     SessionHandler
     *                     SecurityHandler
     *                     ServletHandler
     *                         servlets...
     *                 WebAppContext (i2psnark, i2ptunnel, imagegen,
     *                                susidns, susimail, and each plugin with a .war)
     *         DefaultHandler
     *         RequestLogHandler (opt)
     * </pre>
     */
    public void startConsole() {
        File workDir = new SecureDirectory(_context.getTempDir(), "jetty-work");
        boolean workDirRemoved = FileUtil.rmdir(workDir, false);
        if (!workDirRemoved)
            _log.error("Unable to remove Jetty temporary work directory");
        boolean workDirCreated = workDir.mkdirs();
        if (!workDirCreated)
            _log.error("Unable to create Jetty temporary work directory");

        // so Jetty can find WebAppConfiguration
        System.setProperty("jetty.class.path", (new File(_context.getLibDir(), "routerconsole.jar")).getPath());
        LinkedBlockingQueue<Runnable> lbq = new LinkedBlockingQueue<>(4*MAX_THREADS);
        // min and max threads will be reset below
        QueuedThreadPool qtp = new QueuedThreadPool(MAX_THREADS, MIN_THREADS, MAX_IDLE_TIME, lbq);
        qtp.setName(THREAD_NAME);
        qtp.setDaemon(true);
        _server = new Server(qtp);
        HandlerCollection hColl = new HandlerCollection();
        ContextHandlerCollection chColl = new ContextHandlerCollection();
        HostCheckHandler chCollWrapper = new HostCheckHandler(_context);
        chCollWrapper.setHandler(chColl);
        // Outside everything below it, so the static files and error pages that never
        // reach a page template carry the console's headers too.
        SecurityHeadersHandler secHandler = new SecurityHeadersHandler(_context);
        secHandler.setHandler(hColl);
        _server.setHandler(secHandler);
        hColl.addHandler(chCollWrapper);
        hColl.addHandler(new DefaultHandler());

        String log = _context.getProperty("routerconsole.log");
        if (log != null) {
            File logFile = new File(log);
            if (!logFile.isAbsolute())
                logFile = new File(_context.getLogDir(), logFile.getName());
            try {
                RequestLogHandler rhl = new RequestLogHandler();
                rhl.setRequestLog(new NCSARequestLog(logFile.getAbsolutePath()));
                hColl.addHandler(rhl);
            } catch (Exception ioe) {
                _log.error("Unable to create Jetty log", ioe);
            }
        }
        Properties props = webAppProperties();

        // Get an absolute path with a trailing slash for the webapps dir
        // We assume relative to the base install dir for backward compatibility
        File app = new File(_webAppsDir);
        if (!app.isAbsolute()) {
            app = new File(_context.getBaseDir(), _webAppsDir);
            try {
                _webAppsDir = app.getCanonicalPath();
            } catch (IOException ioe) { /* ignored */ }
        }
        if (!_webAppsDir.endsWith("/"))
            _webAppsDir += '/';

        Set<String> listenHosts = new HashSet<>(8);
        HandlerWrapper rootWebApp = null;
        ServletHandler rootServletHandler = null;
        List<Connector> connectors = new ArrayList<>(4);
        try {
            SortedSet<String> addresses = Addresses.getAllAddresses();
            boolean hasIPV4 = addresses.contains("0.0.0.0");
            boolean hasIPV6 = addresses.contains("0:0:0:0:0:0:0:0");

            // add standard listeners
            int boundAddresses = addListeners(connectors, listenHosts, hasIPV4, hasIPV6);

            // add SSL listeners
            boundAddresses += addSSLListeners(connectors, listenHosts, hasIPV4, hasIPV6);

            if (boundAddresses <= 0) {
                _log.error("Unable to bind the Router Console to any address on port " + _listenPort +
                           (_sslListenPort != null ? (" or SSL port " + _sslListenPort) : ""));
                return;
            }
            // Threads created on demand up to max. No baseline pre-allocation.
            qtp.setMinThreads(MIN_THREADS);
            qtp.setMaxThreads(MAX_THREADS + (2 * boundAddresses));

            File tmpdir = new SecureDirectory(workDir, ROUTERCONSOLE + "-" +
                                                       (_listenPort != null ? _listenPort : _sslListenPort));
            tmpdir.mkdir();
            rootServletHandler = new ServletHandler();
            rootWebApp = new LocaleWebAppHandler(_context,
                                                  "/", _webAppsDir + ROUTERCONSOLE + ".war",
                                                 tmpdir, rootServletHandler);
            try {
                // Force the Jetty JSP initializer to load, or the jsps die NPE because
                // JspFactory.getDefaultContext() returns null without it (we don't bundle
                // the Jetty annotations jar and scanner; the NPE is only with the Tomcat
                // 8 jsp impl, not the Jetty one).
                // see https://bz.apache.org/bugzilla/show_bug.cgi?id=39804 and apps/jetty/build.xml
                Class.forName("org.eclipse.jetty.apache.jsp.JettyJasperInitializer");
            } catch (ClassNotFoundException cnfe) {
                if (_log.shouldWarn())
                    _log.warn("JettyJasperInitializer not found");
            }
            WebAppContext wac = (WebAppContext)(rootWebApp.getHandler());
            initialize(_context, wac);
            WebAppStarter.setWebAppConfiguration(wac, false);
            chColl.addHandler(rootWebApp);

        } catch (Exception ioe) {
            _log.error("Error starting console", ioe);
        }

        // fix up the allowed hosts set (see HostCheckHandler)
        fixUpListenHosts(listenHosts, chCollWrapper);

        // https://bugs.eclipse.org/bugs/show_bug.cgi?id=364936
        // WARN:oejw.WebAppContext:Failed startup of context o.e.j.w.WebAppContext{/,jar:file:/.../webapps/routerconsole.war!/},/.../webapps/routerconsole.war
        // java.lang.IllegalStateException: zip file closed
        Resource.setDefaultUseCaches(false);
        startConnectors(connectors);

        List<String> notStarted = startWebApps(chColl, props);
        if (rootServletHandler != null && !notStarted.isEmpty()) {
            mapNotStartedWebApps(rootServletHandler, notStarted);
        }

        startBackgroundServices();
    }

    /**
     * <p>Add the HTTP listeners for the configured hosts, testing each bind before
     * the connector is added, and register the console service with the port mapper.
     *
     * @param connectors the list to add the created connectors to
     * @param listenHosts collects the hosts successfully bound
     * @param hasIPV4 whether IPv4 is available
     * @param hasIPV6 whether IPv6 is available
     * @return the number of hosts bound
     * @since 0.9.70+
     */
    private int addListeners(List<Connector> connectors, Set<String> listenHosts, boolean hasIPV4, boolean hasIPV6) {
        int boundAddresses = 0;
        int lport = 0;
        if (_listenPort != null) {
            try {
                lport = Integer.parseInt(_listenPort);
            } catch (NumberFormatException nfe) { /* ignored */ }
            if (lport <= 0)
                _log.error("Bad RouterConsole port " + _listenPort);
        }
        if (lport > 0) {
            List<String> hosts = new ArrayList<>(2);
            StringTokenizer tok = new StringTokenizer(_listenHost, " ,");
            while (tok.hasMoreTokens()) {
                String host = tok.nextToken().trim();
                try {
                    // Test before we add the connector, because Jetty won't start if any of the
                    // connectors are bad
                    if ((!hasIPV6) && Addresses.isIPv6Address(host))
                        throw new IOException("IPv6 addresses unsupported");
                    if ((!hasIPV4) && Addresses.isIPv4Address(host))
                        throw new IOException("IPv4 addresses unsupported");
                    ServerSocket testSock = null;
                    try {
                        // do what SelectChannelConnector.open() does: on Windows a plain
                        // bind passed while Jetty still failed, possibly due to %scope_id
                        // https://issues.apache.org/jira/browse/ZOOKEEPER-667
                        testSock = new ServerSocket();
                        InetSocketAddress isa = new InetSocketAddress(host, 0);
                        testSock.bind(isa);
                    } finally {
                        if (testSock != null) try { testSock.close(); } catch (IOException ioe) { /* ignored */ }
                    }
                    HttpConfiguration httpConfig = new HttpConfiguration();
                    // The Jetty version in the Server header names the build this router
                    // runs, on a console reachable from any page the user has open.
                    // Nothing in the console reads it back.
                    httpConfig.setSendServerVersion(false);
                    // number of acceptors, (default) number of selectors
                    ServerConnector lsnr = new ServerConnector(_server, 1, 0,
                                                               new HttpConnectionFactory(httpConfig)) {
                        @Override
                        public String toString() {
                            return ":" + getPort();
                        }
                    };
                    lsnr.setHost(host);
                    lsnr.setPort(lport);
                    lsnr.setIdleTimeout((long) 90*1000);  // default 10 sec
                    connectors.add(lsnr);
                    boundAddresses++;
                    hosts.add(host);
                } catch (Exception ioe) {
                    _log.error("Unable to bind the Router Console to " + host + " port " + _listenPort, ioe);
                    if (_log.shouldWarn())
                        _log.warn("You may ignore this warning if the console is still available at http://localhost:" + _listenPort);
                }
            }
            if (hosts.isEmpty()) {
                _context.portMapper().register(PortMapper.SVC_CONSOLE, lport);
            } else {
                // put IPv4 first
                Collections.sort(hosts, new HostComparator());
                _context.portMapper().register(PortMapper.SVC_CONSOLE, hosts.get(0), lport);
                // note that we could still fail in connector.start() below
                listenHosts.addAll(hosts);
            }
        }
        return boundAddresses;
    }

    /**
     * <p>Add the HTTPS listeners for the configured hosts, creating the self-signed
     * keystore if needed and testing each bind before the connector is added,
     * and register the HTTPS console service with the port mapper.
     *
     * @param connectors the list to add the created connectors to
     * @param listenHosts collects the hosts successfully bound
     * @param hasIPV4 whether IPv4 is available
     * @param hasIPV6 whether IPv6 is available
     * @return the number of hosts bound
     * @since 0.9.70+
     */
    private int addSSLListeners(List<Connector> connectors, Set<String> listenHosts, boolean hasIPV4, boolean hasIPV6) {
        int boundAddresses = 0;
        int sslPort = 0;
        if (_sslListenPort != null) {
            try {
                sslPort = Integer.parseInt(_sslListenPort);
            } catch (NumberFormatException nfe) { /* ignored */ }
            if (sslPort <= 0)
                _log.error("Bad RouterConsole SSL port " + _sslListenPort);
        }
        if (sslPort > 0) {
            File keyStore = _context.keystoreFile("console.ks");
            // Put the list of hosts together early, so we can put it in the selfsigned cert.
            StringTokenizer tok = new StringTokenizer(_sslListenHost, " ,");
            Set<String> altNames = new HashSet<>(4);
            while (tok.hasMoreTokens()) {
                String s = tok.nextToken().trim();
                if (!s.equals("0.0.0.0") && !s.equals("::") &&
                    !s.equals("0:0:0:0:0:0:0:0"))
                    altNames.add(s);
            }
            String allowed = _context.getProperty(PROP_ALLOWED_HOSTS);
            if (allowed != null) {
                tok = new StringTokenizer(allowed, " ,");
                while (tok.hasMoreTokens()) {
                    altNames.add(tok.nextToken().trim());
                }
            }
            if (verifyKeyStore(keyStore, altNames)) {
                // the keystore path and password
                SslContextFactory sslFactory = new SslContextFactory(keyStore.getAbsolutePath());
                sslFactory.setKeyStorePassword(_context.getProperty(PROP_KEYSTORE_PASSWORD, KeyStoreUtil.DEFAULT_KEYSTORE_PASSWORD));
                // the X.509 cert password (if not present, verifyKeyStore() returned false)
                sslFactory.setKeyManagerPassword(_context.getProperty(PROP_KEY_PASSWORD, "thisWontWork"));
                sslFactory.addExcludeProtocols(I2PSSLSocketFactory.EXCLUDE_PROTOCOLS.toArray(
                                               new String[I2PSSLSocketFactory.EXCLUDE_PROTOCOLS.size()]));
                sslFactory.addExcludeCipherSuites(I2PSSLSocketFactory.EXCLUDE_CIPHERS.toArray(
                                                  new String[I2PSSLSocketFactory.EXCLUDE_CIPHERS.size()]));
                List<String> hosts = new ArrayList<>(2);
                tok = new StringTokenizer(_sslListenHost, " ,");
                while (tok.hasMoreTokens()) {
                    String host = tok.nextToken().trim();
                    // doing it this way means we don't have to escape an IPv6 host with []
                    try {
                        // Test before we add the connector, because Jetty won't start if any of the
                        // connectors are bad
                        if ((!hasIPV6) && Addresses.isIPv6Address(host))
                            throw new IOException("IPv6 addresses unsupported");
                        if ((!hasIPV4) && Addresses.isIPv4Address(host))
                            throw new IOException("IPv4 addresses unsupported");
                        ServerSocket testSock = null;
                        try {
                            // see addListeners()
                            testSock = new ServerSocket();
                            InetSocketAddress isa = new InetSocketAddress(host, 0);
                            testSock.bind(isa);
                        } finally {
                            if (testSock != null) try { testSock.close(); } catch (IOException ioe) { /* ignored */ }
                        }
                        HttpConfiguration httpConfig = new HttpConfiguration();
                        // as in addListeners() - no Jetty version in the Server header
                        httpConfig.setSendServerVersion(false);
                        httpConfig.setSecureScheme("https");
                        httpConfig.setSecurePort(sslPort);
                        httpConfig.addCustomizer(new SecureRequestCustomizer());
                        // number of acceptors, (default) number of selectors
                        ServerConnector ssll = new ServerConnector(_server, 1, 0,
                                                                   new SslConnectionFactory(sslFactory, "http/1.1"),
                                                                   new HttpConnectionFactory(httpConfig)) {
                            @Override
                            public String toString() {
                                return ":" + getPort();
                            }
                        };
                        ssll.setHost(host);
                        ssll.setPort(sslPort);
                        ssll.setIdleTimeout((long) 90*1000);  // default 10 sec
                        connectors.add(ssll);
                        boundAddresses++;
                        hosts.add(host);
                    } catch (Exception e) {
                        _log.error("Unable to bind the Router Console to " + host + " port " + sslPort + " for SSL", e);
                        if (SystemVersion.isGNU() && _log.shouldWarn())
                            _log.warn("Probably because GNU classpath does not support Sun keystores");
                        if (_log.shouldWarn())
                            _log.warn("You may ignore this warning if the console is still available at https://localhost:" + sslPort);
                    }
                }
                if (hosts.isEmpty()) {
                    _context.portMapper().register(PortMapper.SVC_HTTPS_CONSOLE, sslPort);
                } else {
                    // put IPv4 first
                    Collections.sort(hosts, new HostComparator());
                    _context.portMapper().register(PortMapper.SVC_HTTPS_CONSOLE, hosts.get(0), sslPort);
                    // note that we could still fail in connector.start() below
                    listenHosts.addAll(hosts);
                }
            }
            // No row for the false case: both false paths of verifyKeyStore() write
            // one that names the reason - the key password is unset, or the keystore
            // could not be created - and this one restated the same fallback a second
            // later, so a single condition filled two rows of the log.
        }
        return boundAddresses;
    }

    /**
     * <p>Expand the listen-host set with the local addresses and the allowed-hosts
     * property, and hand it to the host check handler.
     *
     * @param listenHosts the addresses the console bound to, not modified
     * @param chCollWrapper the handler that rejects requests with an unexpected Host header
     */
    private void fixUpListenHosts(Set<String> listenHosts, HostCheckHandler chCollWrapper) {
        String allowed = _context.getProperty(PROP_ALLOWED_HOSTS);
        chCollWrapper.setListenHosts(HostCheckHandler.listenHosts(listenHosts, allowed));
        // Naming hosts is the operator asking for the rebinding check, so from there
        // on a request that names no host is refused too - an HTTP/1.0 request with
        // no Host header used to reach the admin pages of a router that refused every
        // other foreign Host.
        chCollWrapper.setHostRequired(HostCheckHandler.hostRequired(allowed));
    }

    /**
     * <p>Start the server, then add and start each connector one at a time so a
     * failing bind does not take down the console.
     *
     * @param connectors the connectors to add, started in list order
     */
    private void startConnectors(List<Connector> connectors) {
        try {
            // start does a mapContexts()
            _server.start();
        } catch (Throwable me) {
            // NoClassDefFoundError from a webapp is a Throwable, not an Exception
            _log.error("Error starting the Router Console server", me);
        }

        if (_server.isRunning()) {
            boolean error = false;
            for (Connector conn : connectors) {
                try {
                    _server.addConnector(conn);
                    // start after adding so it gets the right thread pool
                    conn.start();
                } catch (Throwable me) {
                    try {
                        _server.removeConnector(conn);
                    } catch (Throwable t) {
                        // ERROR keeps the trace: a connector that will not come off the
                        // server afterwards is a fault, not a port already in use.
                        _log.error("Removing the connector after a failed start failed", t);
                    }
                    // No trace at WARN: the frames are Jetty's connector start, and the
                    // connector and the exception's words say what a reader needs.
                    if (_log.shouldWarn())
                        _log.warn("Starting a console listener failed -> Trying the next one" +
                                  "\n* Connector: " + conn + Log.errorWords(me));
                    error = true;
                }
            }
            if (error) {
                String port = (_listenPort != null) ? _listenPort : ((_sslListenPort != null) ? _sslListenPort : Integer.toString(DEFAULT_LISTEN_PORT));
                if (_log.shouldWarn())
                    _log.warn("Error starting one or more listeners of the Router Console server.\n" +
                              "If your console is still accessible at http://127.0.0.1:" + port + "/,\n" +
                              "this may be a problem only with binding to the IPV6 address ::1.\n" +
                              "If so, you may ignore this error, or remove the\n" +
                              "\"::1,\" in the \"clientApp.0.args\" line of the clients.config file.");
            }
        }
    }

    /**
     * <p>Start the other webapps in the webapps directory once the server is up,
     * since Jetty starts the connector before the router console is ready;
     * this makes startup faster and keeps one bad webapp from breaking the console.
     * Enable-property rewrites are persisted here.
     *
     * @param chColl the context collection to add the webapps to
     * @param props the webapp properties, updated with the enable rewrites
     * @return the names of the webapps that were not started
     * @since 0.9.70+
     */
    private List<String> startWebApps(ContextHandlerCollection chColl, Properties props) {
        List<String> notStarted = new ArrayList<>();
        boolean rewrite = props.isEmpty();
        if (rewrite) {
            props.setProperty(PREFIX + ROUTERCONSOLE + ENABLED, "true");
        }
        if (_server.isRunning()) {
            if (_mgr != null)
                _mgr.register(_navHelper);
            File dir = new File(_webAppsDir);
            File[] files = dir.listFiles(WAR_FILTER);
            if (files != null) {
                for (int i = 0; i < files.length; i++) {
                    String appName = files[i].getName();
                    appName = appName.substring(0, appName.lastIndexOf(".war"));
                    String enabled = props.getProperty(PREFIX + appName + ENABLED);
                    if (appName.equals("addressbook")) {
                        // addressbook.war is now empty, thread is started by SusiDNS
                        if (enabled != null) {
                            props.remove(PREFIX + "addressbook" + ENABLED);
                            rewrite = true;
                        }
                    } else if (appName.equals("jsonrpc") && enabled == null) {
                        // jsonrpc (i2pcontrol) webapp default is false
                        props.setProperty(PREFIX + "jsonrpc" + ENABLED, "false");
                        rewrite = true;
                    } else if (! "false".equals(enabled)) {
                        try {
                            String path = files[i].getCanonicalPath();
                            WebAppStarter.startWebApp(_context, chColl, appName, path);
                            if (enabled == null) {
                                // do this so configclients.jsp knows about all apps from reading the config
                                props.setProperty(PREFIX + appName + ENABLED, "true");
                                rewrite = true;
                            }
                        } catch (Throwable t) {
                            _log.error("Failed to start " + appName, t);
                            notStarted.add(appName);
                        }
                    } else {
                        notStarted.add(appName);
                    }
                }
                changeState(RUNNING);
                if (_mgr != null) {
                    _mgr.register(this);
                }
            }
        } else {
            _log.error("Router Console did not start, not starting webapps");
            changeState(START_FAILED);
        }

        if (rewrite)
            storeWebAppProperties(_context, props);
        return notStarted;
    }

    /**
     * <p>Map each not-started webapp to the no-webapp error page.
     *
     * @param rootServletHandler the root servlet handler to add the mappings to
     * @param notStarted the names of the webapps that did not start
     */
    private void mapNotStartedWebApps(ServletHandler rootServletHandler, List<String> notStarted) {
        ServletHolder noWebApp = rootServletHandler.getServlet("net.i2p.router.web.jsp.nowebapp_jsp");
        for (int i = 0; i < notStarted.size(); i++) {
            // a fresh mapping per webapp, since a mapping is removed when its webapp starts
            try {
                if (noWebApp != null) {
                    String path = '/' + notStarted.get(i);
                    // LocaleWebAppsHandler adds a .jsp
                    rootServletHandler.addServletWithMapping(noWebApp, path + ".jsp");
                    rootServletHandler.addServletWithMapping(noWebApp, path + "/*");
                } else {
                    if (_log.shouldWarn())
                        _log.warn("Mapping a not-started webapp -> nowebapp.jsp not found" +
                                 " * Webapp: " + notStarted.get(i));
                }
            } catch (Throwable me) {
                _log.error("Error mapping not-started webapp", me);
            }
        }
    }

    /**
     * <p>Start the graph generator, update manager, news manager, and plugin
     * starter threads, and register the shutdown and signal handlers.
     */
    private void startBackgroundServices() {
        Thread t = new I2PAppThread(new GraphGenerator(_context), "GraphGen", true);
        t.setPriority(Thread.NORM_PRIORITY - 1);
        t.start();

        ConsoleUpdateManager um = new ConsoleUpdateManager(_context, _mgr, null);
        um.start();
        NewsManager nm = new NewsManager(_context, _mgr, null);
        nm.startup();

        if (PluginStarter.pluginsEnabled(_context)) {
            t = new I2PAppThread(new PluginStarter(_context), "PlugStarter", true);
            t.setPriority(Thread.NORM_PRIORITY - 1);
            t.start();
        }
        // stat summarizer registers its own hook
        // RouterAppManager registers its own hook
        if (_mgr == null)
            _context.addShutdownTask(new ServerShutdown());
        ConfigServiceHandler.registerSignalHandler(_context);
    }

    /**
     * <p>Check the console keystore, creating one with a self-signed keypair if needed.
     *
     * @param ks the keystore file to check
     * @param altNames the Subject Alternative Names if a new keystore is created, may be null
     * @return true if the keystore exists with a password or was created successfully
     * @since 0.8.3
     */
    private boolean verifyKeyStore(File ks, Set<String> altNames) {
        if (ks.exists()) {
            String ksPW = _context.getProperty(PROP_KEYSTORE_PASSWORD, KeyStoreUtil.DEFAULT_KEYSTORE_PASSWORD);
            KeyStoreUtil.logCertExpiration(ks, ksPW, 180*24*60*60*1000L);
            boolean rv = _context.getProperty(PROP_KEY_PASSWORD) != null;
            if (!rv && _log.shouldWarn())
                _log.warn("Router Console SSL key password not set -> SSL unavailable, falling back to HTTP" +
                          "\n* Parameter: " + PROP_KEY_PASSWORD +
                          "\n* Keystore: " + FileUtil.displayPath(ks));
            return rv;
        }
        return createKeyStore(ks, altNames);
    }

    /**
     * <p>Create a new keystore with a keypair in it.
     *
     * @param ks the keystore file to create
     * @param altNames the Subject Alternative Names for the new certificate, may be null
     * @return true if the keystore was created
     * @since 0.8.3
     */
    private boolean createKeyStore(File ks, Set<String> altNames) {
        // make a random 48 character password (30 * 8 / 5)
        String keyPassword = KeyStoreUtil.randomString();
        String cname = "localhost";
        boolean success = KeyStoreUtil.createKeys(ks, "console", cname, altNames, "Console", keyPassword);
        if (success) {
            success = ks.exists();
            if (success) {
                try {
                    Map<String, String> changes = new HashMap<>();
                    changes.put(PROP_KEYSTORE_PASSWORD, KeyStoreUtil.DEFAULT_KEYSTORE_PASSWORD);
                    changes.put(PROP_KEY_PASSWORD, keyPassword);
                    _context.router().saveConfig(changes, null);
                } catch (Exception e) { /* class cast exception */ }
                // export cert, fails silently
                File dir = new SecureDirectory(_context.getConfigDir(), "certificates");
                dir.mkdir();
                dir = new SecureDirectory(dir, "console");
                dir.mkdir();
                File certFile = new File(dir, "console.local.crt");
                KeyStoreUtil.exportCert(ks, KeyStoreUtil.DEFAULT_KEYSTORE_PASSWORD, "console", certFile);
            }
        }
        if (success) {
            if (_log.shouldWarn())
                _log.warn("Created a self-signed certificate for localhost -> Expect browser trust warnings" +
                          "\n* Keystore: " + FileUtil.displayPath(ks) +
                          " * The key is generated randomly, not tied to the router identity");
        } else {
            if (_log.shouldError())
                _log.error("Cannot create the console SSL keystore -> HTTPS console may not start" +
                           "\n* Create it with the Sun/Oracle keytool, then set " + PROP_KEYSTORE_PASSWORD +
                           " and " + PROP_KEY_PASSWORD + " in " +
                           FileUtil.displayPath(new File(_context.getConfigDir(), "router.config")));
        }
        return success;
    }

    /**
     * <p>Set up basic security constraints for the webapp.
     * Add all users and passwords.
     *
     * @param ctx the router context, supplying the config directory and password store
     * @param context the Jetty webapp context the constraints are attached to
     */
    static void initialize(RouterContext ctx, WebAppContext context) {
        ConstraintSecurityHandler sec = new ConstraintSecurityHandler();
        List<ConstraintMapping> constraints = new ArrayList<>(4);
        ConsolePasswordManager mgr = new ConsolePasswordManager(ctx);
        boolean enable = ctx.getBooleanProperty(PROP_PW_ENABLE);
        if (enable) {
            Map<String, String> userpw = mgr.getMD5(PROP_CONSOLE_PW);
            if (userpw.isEmpty()) {
                ctx.router().saveConfig(PROP_PW_ENABLE, "false");
            } else {
                HashLoginService realm = new CustomHashLoginService(JETTY_REALM, context.getContextPath(),
                                                                    ctx.logManager().getLog(RouterConsoleRunner.class));
                sec.setLoginService(realm);
                sec.setAuthenticator(authenticator);
                String[] role = new String[] {JETTY_ROLE};
                for (Map.Entry<String, String> e : userpw.entrySet()) {
                    String user = e.getKey();
                    String pw = e.getValue();
                    Credential cred = Credential.getCredential(MD5_CREDENTIAL_TYPE + pw);
                    realm.putUser(user, cred, role);
                    Constraint constraint = new Constraint(user, JETTY_ROLE);
                    constraint.setAuthenticate(true);
                    ConstraintMapping cm = new ConstraintMapping();
                    cm.setConstraint(constraint);
                    cm.setPathSpec("/");
                    constraints.add(cm);
                    // Jetty does auth checking only with ISO-8859-1, so register the
                    // same user in other encodings too; browsers differ (Chrome sends
                    // UTF-8, Firefox nothing).
                    // see https://bugzilla.mozilla.org/show_bug.cgi?id=41489,
                    // RFC 7616/7617 and PasswordManager.md5Hex()
                    byte[] b1 = DataHelper.getUTF8(user);
                    byte[] b2 = DataHelper.getASCII(user);
                    if (!DataHelper.eq(b1, b2)) {
                        // each char truncated to 8 bytes
                        String user2 = new String(b2, StandardCharsets.ISO_8859_1);
                        realm.putUser(user2, cred, role);
                        constraint = new Constraint(user2, JETTY_ROLE);
                        constraint.setAuthenticate(true);
                        cm = new ConstraintMapping();
                        cm.setConstraint(constraint);
                        cm.setPathSpec("/");
                        constraints.add(cm);

                        // each UTF-8 byte as a char
                        // this is what chrome does
                        String user3 = new String(b1, StandardCharsets.ISO_8859_1);
                        realm.putUser(user3, cred, role);
                        constraint = new Constraint(user3, JETTY_ROLE);
                        constraint.setAuthenticate(true);
                        cm = new ConstraintMapping();
                        cm.setConstraint(constraint);
                        cm.setPathSpec("/");
                        constraints.add(cm);
                    }
                }
            }
        }

        // Force a '403 Forbidden' response for TRACE and OPTIONS;
        // the LocaleWebAppHandler would otherwise return '405 Method Not Allowed'

        Constraint sc = new Constraint();
        sc.setName("No trace");
        ConstraintMapping cm = new ConstraintMapping();
        cm.setMethod("TRACE");
        cm.setConstraint(sc);
        cm.setPathSpec("/");
        constraints.add(cm);

        sc = new Constraint();
        sc.setName("No options");
        cm = new ConstraintMapping();
        cm.setMethod("OPTIONS");
        cm.setConstraint(sc);
        cm.setPathSpec("/");
        constraints.add(cm);

        ConstraintMapping[] cmarr = constraints.toArray(new ConstraintMapping[constraints.size()]);
        sec.setConstraintMappings(cmarr);

        context.setSecurityHandler(sec);

        // No, we can't share the ConstraintSecurityHandler across all webapps
        // But we can force all webapps to use a single Timer thread
        // see HashSessionManager javadoc
        synchronized(RouterConsoleRunner.class) {
            if (_jettyTimer == null || !_jettyTimer.isRunning()) {
                if (_jettyTimer != null) {
                    try { _jettyTimer.stop(); } catch (Exception e) { /* ignore */ }
                }
                _jettyTimer = new ScheduledExecutorScheduler("ConsoleSessionClean", true);
                try {
                    _jettyTimer.start();
                } catch (Exception e) {
                    Log ilog = ctx.logManager().getLog(RouterConsoleRunner.class);
                    if (ilog.shouldWarn())
                        ilog.warn("ScheduledExecutorScheduler start failed", e);
                }
            }
            context.getServletContext().setAttribute("org.eclipse.jetty.server.session.timer", _jettyTimer);
        }
        // Session cookie hardening
        context.getServletContext().getSessionCookieConfig().setHttpOnly(true);
        // And SameSite on every cookie the webapp sends, the session cookie the
        // container mints itself included. Added here rather than in each war's
        // descriptor so a plugin that declares no filter of its own is covered too.
        context.addFilter(new FilterHolder(SameSiteCookieFilter.class), "/*",
                          EnumSet.allOf(DispatcherType.class));
        // Support large forms for multi-tunnel admin
        context.getServletContext().setAttribute("org.eclipse.jetty.server.Request.maxFormContentSize", 1000000);
        context.getServletContext().setAttribute("org.eclipse.jetty.server.Request.maxFormKeys", 10000);
    }

    /**
     * <p>For logging authentication failures.
     * @since 0.9.28
     */
    private static class CustomHashLoginService extends HashLoginService {
        /** <p>Logger for the login service. */
        private final Log _log;

        /**
         * <p>Builds the console login service.
         *
         * @param realm the authentication realm
         * @param webapp the webapp name used for the config
         * @param log the logger to use
         */
        public CustomHashLoginService(String realm, String webapp, Log log) {
            super(realm);
            _log = log;
        }

        @Override
        public UserIdentity login(String username, Object credentials, ServletRequest request) {
            UserIdentity rv = super.login(username, credentials, request);
            if (rv == null) {
                _log.logAlways(WARN, "Router Console authentication failed from " + request.getRemoteAddr());
            }
            return rv;
        }
    }

    /**
     * <p>Stops the web server when the router shuts down.
     *
     * @since 0.8.8
     */
    private class ServerShutdown implements Runnable {
        /** <p>Stops the console's server. */
        private ServerShutdown() {}
        @Override
        public void run() {
            shutdown(null);
        }
    }

    /**
     * <p>Loads the webapps config file.
     *
     * @return the properties read, empty if missing
     */
    private Properties webAppProperties() {
        return webAppProperties(_context.getConfigDir().getAbsolutePath());
    }

    /**
     * <p>Webapp enable properties from the router config directory.
     *
     * @param ctx the context whose config directory holds the webapp config file
     * @return the webapp enable properties, empty if the file does not exist yet
     * @since 0.9.4
     */
    public static Properties webAppProperties(I2PAppContext ctx) {
        return webAppProperties(ctx.getConfigDir().getAbsolutePath());
    }

    /**
     * <p>Webapp enable properties from the given directory.
     *
     * @param dir the directory holding the webapp config file
     * @return the webapp enable properties, empty if the file does not exist or cannot be read
     */
    public static Properties webAppProperties(String dir) {
        Properties rv = new OrderedProperties();
        String webappConfigFile = DEFAULT_WEBAPP_CONFIG_FILENAME;
        File cfgFile = new File(dir, webappConfigFile);

        try {
            DataHelper.loadProps(rv, cfgFile);
        } catch (IOException ioe) {
            /* no webapp config file yet (first run); return the empty defaults */
        }

        return rv;
    }

    /**
     * <p>Persist the webapp enable properties to the config directory.
     * A config directory that cannot be written is logged and otherwise ignored,
     * so the flags are simply re-derived on the next start.
     *
     * @param ctx the router context, supplying the config directory to write to
     * @param props the webapp enable properties to store
     */
    public static void storeWebAppProperties(RouterContext ctx, Properties props) {
        String webappConfigFile = DEFAULT_WEBAPP_CONFIG_FILENAME;
        File cfgFile = new File(ctx.getConfigDir(), webappConfigFile);

        try {
            DataHelper.storeProps(props, cfgFile);
        } catch (IOException ioe) {
            /* config dir not writable; webapp enable flags are re-derived on the next start */
        }
    }

    /**
     * <p>Stops all but the root webapp ({@code routerconsole.war})
     * In Jetty 9, stopping the server doesn't stop the non-root webapps,
     * so we must do it here.
     * There should be a better way to do this, possibly by
     * making the webapps "managed".
     * @since 0.9.30
     */
    private void stopAllWebApps() {
        Log log = _context.logManager().getLog(RouterConsoleRunner.class);
        if (log.shouldWarn())
            log.warn("Stop all webapps");
        Properties props = webAppProperties(_context);
        Set<String> keys = props.stringPropertyNames();
        for (String name : keys) {
            if (name.startsWith(PREFIX) && name.endsWith(ENABLED)) {
                String app = name.substring(PREFIX.length(), name.lastIndexOf(ENABLED));
                if (ROUTERCONSOLE.equals(app))
                    continue;
                if (_context.portMapper().isRegistered(app)) {
                    if (log.shouldWarn())
                        log.warn("Stopping " + app);
                    try {
                        WebAppStarter.stopWebApp(_context, _server, app);
                    } catch (Throwable t) { log.error("Error stopping webapp " + app, t); }
                } else {
                    if (log.shouldInfo())
                        log.info("Not stopping " + app + " -> Not running");
                }
            }
        }
    }

    /** <p>Filter selecting the war files to deploy. */
    private static class WarFilenameFilter extends FileSuffixFilter {
        /** <p>File name of the router console war. */
        private static final String RCWAR = ROUTERCONSOLE + ".war";

        /** <p>Matches files ending in .war. */
        public WarFilenameFilter() { super(".war"); }

        @Override
        public boolean accept(File file) {
            return super.accept(file) && !file.getName().equals(RCWAR);
        }
    }

    /**
     * <p>Put IPv4 first.
     * @since 0.9.24
     */
    private static class HostComparator implements Comparator<String>, Serializable {
        /** <p>Orders console host names. */
        private HostComparator() {}
        @Override
        public int compare(String l, String r) {
            boolean l4 = l.contains(".");
            boolean r4 = r.contains(".");
            if (l4 && !r4)
                return -1;
            if (r4 && !l4)
                return 1;
            return l.compareTo(r);
        }
    }
}
