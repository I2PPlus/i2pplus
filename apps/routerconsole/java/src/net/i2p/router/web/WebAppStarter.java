package net.i2p.router.web;

import java.io.File;
import java.io.IOException;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import net.i2p.I2PAppContext;
import net.i2p.router.RouterContext;
import net.i2p.util.FileUtil;
import net.i2p.util.Log;
import net.i2p.util.PortMapper;
import net.i2p.util.SecureDirectory;
import org.eclipse.jetty.server.Handler;
import org.eclipse.jetty.server.Server;
import org.eclipse.jetty.server.handler.ContextHandler;
import org.eclipse.jetty.server.handler.ContextHandlerCollection;
import org.eclipse.jetty.webapp.WebAppContext;

/**
 * <p>Add, start or stop a webapp.
 * Add to the webapp classpath if specified in {@code webapps.config}.
 * <p>
 * Sadly, setting Class-Path in MANIFEST.MF doesn't work for jetty wars.
 * See WebAppConfiguration for more information.
 * but let's just do it in {@code webapps.config}.
 * <p>
 * No, wac.addClassPath() does not work.
 *
 * @since 0.7.12
 */
public class WebAppStarter {

    /** <p>All methods are static; the ctor exists only for javadoc. */
    public WebAppStarter() {}

    /** <p>The webapp file times, by name. */
    private static final Map<String, Long> warModTimes = new ConcurrentHashMap<>();
    /** <p>Init parameters for webapps. */
    static final Map<String, String> INIT_PARAMS = new HashMap<>(4);
    /** <p>Plugin name parameter. */
    static final String PARAM_PLUGIN_NAME = "net.i2p.router.web.WebAppStarter.PLUGIN_NAME";

    /** <p>Class checked for annotation support. */
    private static final String CLASS_ANNOT = "org.eclipse.jetty.annotations.AnnotationConfiguration";
    /** <p>Class checked for lifecycle callbacks, from jetty-plus.jar. */
    private static final String CLASS_ANNOT2 = "org.eclipse.jetty.plus.annotation.LifeCycleCallback";
    /** <p>Class checked for asm support, from asm.jar. */
    private static final String CLASS_ANNOT3 = "org.objectweb.asm.Type";
    /** <p>Class checked for the run as annotation, from the annotations api jar. */
    private static final String CLASS_ANNOT4 = "javax.annotation.security.RunAs";

    /** <p>Class checked for the webxml configuration. */
    private static final String CLASS_CONFIG = "org.eclipse.jetty.webapp.JettyWebXmlConfiguration";

    /** <p>True when the annotation classes are present. */
    private static final boolean HAS_ANNOTATION_CLASSES;
    /** <p>The names of the built-in webapps. */
    private static final Set<String> BUILTINS = new HashSet<>(8);

    /** <p>The log for the webapp starter. */
    private static Log _log;
    static {
        try { _log = ContextHelper.getContext(null).logManager().getLog(WebAppStarter.class); } catch (Throwable t) { /* no context during static init; _log stays null and the class continues without logging */ }
        // see DefaultServlet javadocs
        String pfx = "org.eclipse.jetty.servlet.Default.";
        // this enables javascript to be cached as immutable
        INIT_PARAMS.put(pfx + "cacheControl", "private, max-age=2628000, immutable");
        INIT_PARAMS.put(pfx + "dirAllowed", "false");
        INIT_PARAMS.put(pfx + "etags", "true");

        boolean found = false;
        try {
            Class<?> cls = Class.forName(CLASS_ANNOT, false, ClassLoader.getSystemClassLoader());
            cls = Class.forName(CLASS_ANNOT2, false, ClassLoader.getSystemClassLoader());
            cls = Class.forName(CLASS_ANNOT3, false, ClassLoader.getSystemClassLoader());
            cls = Class.forName(CLASS_ANNOT4, false, ClassLoader.getSystemClassLoader());
            found = true;
        } catch (ClassNotFoundException e) {
            // Expected if annotation classes are not available
        } catch (Exception e) {
            // _log is null when the context itself could not be created above
            if (_log != null) { _log.error("Error checking annotation classes", e); }
        }
        HAS_ANNOTATION_CLASSES = found;

        // don't scan these wars
        BUILTINS.addAll(Arrays.asList(new String[] {"i2psnark", "i2ptunnel", "imagegen", "jsonrpc",
                                                     "routerconsole", "susidns", "susimail"} ));
    }


    /**
     * <p>Adds and starts.
     * Prior to 0.9.28, was not guaranteed to throw on failure.
     * Not for {@code routerconsole.war}, it's started in RouterConsoleRunner.
     * Not for plugins, use 5-arg method.
     * <p>
     * As of 0.9.34, the appName will be registered with the PortMapper.
     *
     * @param ctx router context supplying the temp dir, logging and PortMapper
     * @param server the running console webapp collection to add the context to
     * @param appName context path and registered service name, e.g. "i2psnark"
     * @param warPath path to the war file
     * @throws Exception just about anything, caller would be wise to catch Throwable
     * @since 0.9.33
     */
    public static void startWebApp(RouterContext ctx, ContextHandlerCollection server,
                            String appName, String warPath) throws Exception {
        startWebApp(ctx, server, appName, warPath, null);
    }

    /**
     * <p>Adds and starts.
     * Not for {@code routerconsole.war}, it's started in RouterConsoleRunner.
     * <p>
     * The appName will be registered with the PortMapper.
     *
     * @param ctx router context supplying the temp dir, logging and PortMapper
     * @param server the running console webapp collection to add the context to
     * @param appName context path and registered service name, e.g. "i2psnark"
     * @param warPath path to the war file
     * @param pluginName may be null, will look for console/webapps.config in that plugin
     * @throws Exception just about anything, caller would be wise to catch Throwable
     * @since 0.9.53 added pluginName param
     */
    public static void startWebApp(RouterContext ctx, ContextHandlerCollection server,
                                   String appName, String warPath, String pluginName) throws Exception {
         File tmpdir = new SecureDirectory(ctx.getTempDir(), "jetty-work-" + appName + ctx.random().nextInt());
         WebAppContext wac = addWebApp(ctx, server, appName, warPath, tmpdir);
         LocaleWebAppHandler.setInitParams(wac, INIT_PARAMS);
         // save plugin name so WebAppConfiguration can find it
         if (pluginName != null)
             wac.setInitParameter(PARAM_PLUGIN_NAME, pluginName);
         // default false, set to true so we get good logging,
         // and the caller will know it failed
         wac.setThrowUnavailableOnStartupException(true);
         wac.start();
         // Doesn't have to be right, just for presence indication
         int port = ctx.portMapper().getPort(PortMapper.SVC_CONSOLE, PortMapper.DEFAULT_CONSOLE_PORT);
         String host = ctx.portMapper().getActualHost(PortMapper.SVC_CONSOLE, "127.0.0.1");
         ctx.portMapper().register(appName, host, port);
    }

    /**
     * <p>Add but don't start
     * This is used only by {@link RouterConsoleRunner}, which adds all the webapps first
     * and then starts all at once.
     *
     * @param ctx router context supplying the temp dir, logging and PortMapper
     * @param server the running console webapp collection to add the context to
     * @param appName context path, e.g. "i2psnark"
     * @param warPath path to the war file, replaced by a fresh temp copy if the war was modified
     * @param tmpdir jetty work directory for this context, created if it does not exist
     * @return the added but unstarted context
     * @throws IOException if the war is missing or cannot be copied for reloading
     */
    static WebAppContext addWebApp(RouterContext ctx, ContextHandlerCollection server,
                                   String appName, String warPath, File tmpdir) throws IOException {

        // Jetty will happily load one context on top of another without stopping
        // the first one, so we remove any previous one here
        try {
            stopWebApp(ctx, appName);
        } catch (Throwable t) { /* ignored */ }

        // To avoid ZipErrors from JarURLConnetion caching,
        // (used by Jetty JarResource and JarFileResource)
        // copy the war to a new directory if it is newer than the one we loaded originally.
        // Yes, URLConnection has a setDefaultUseCaches() method, but it's hard to get to
        // because it's non-static and the class is abstract, and we don't really want to
        // set the default to false for everything.
        long newmod = (new File(warPath)).lastModified();
        if (newmod <= 0)
            throw new IOException("Web app " + warPath + " does not exist");
        Long oldmod = warModTimes.get(warPath);
        if (oldmod == null) {
            warModTimes.put(warPath, Long.valueOf(newmod));
        } else if (oldmod.longValue() < newmod) {
            // copy war to temporary directory
            File warTmpDir = new SecureDirectory(ctx.getTempDir(), "war-copy-" + appName + ctx.random().nextInt());
            warTmpDir.mkdir();
            String tmpPath = (new File(warTmpDir, appName + ".war")).getAbsolutePath();
            if (!FileUtil.copy(warPath, tmpPath, true))
                throw new IOException("Web app failed copy from " + warPath + " to " + tmpPath);
            warPath = tmpPath;
        }

        WebAppContext wac = new WebAppContext(warPath, "/"+ appName);
        tmpdir.mkdir();
        wac.setTempDirectory(tmpdir);
        // all the JSPs are precompiled, no need to extract
        // UNLESS it's a plugin and we want to scan it for annotations.
        // We do not use Servlet 3.0 for any built-in wars.
        // Jetty bug - annotation scanning fails unless we extract the war:
        // org.eclipse.jetty.server.Server: Skipping scan on invalid file jar:file:/home/.../i2p/webapps/routerconsole.war!/WEB-INF/classes/net/i2p/router/web/servlets/CodedIconRendererServlet.class
        // See AnnotationParser.isValidClassFileName()
        // Server must be at DEBUG level to see what's happening
        boolean scanAnnotations = HAS_ANNOTATION_CLASSES && !BUILTINS.contains(appName);
        wac.setExtractWAR(scanAnnotations);

        // this does the passwords...
        RouterConsoleRunner.initialize(ctx, wac);
        setWebAppConfiguration(wac, scanAnnotations);
        server.addHandler(wac);
        server.mapContexts();
        return wac;
    }

    /**
     * <p>Choose the Jetty configuration classes, adding annotation scanning only when asked.
     * WebAppConfiguration is always added last so the console passwords are read.
     *
     * @param wac the context to configure
     * @param scanAnnotations Should we check for Servlet 3.0 annotations?
     *                        The war MUST be set to extract (due to Jetty bug),
     *                        and annotation classes MUST be available
     */
    static void setWebAppConfiguration(WebAppContext wac, boolean scanAnnotations) {
        // see WebAppConfiguration for info
        String[] classNames = wac.getConfigurationClasses();
        // In Jetty 9, it doesn't set the defaults if we've already added one, but the
        // defaults aren't set yet when we call the above. So we have to get the defaults.
        // Without the default configuration, the web.xml isn't read, and the webapp
        // won't respond to any requests, even though it appears to be running.
        // See WebAppContext.loadConfigurations() in source
        if (classNames.length == 0)
            classNames = wac.getDefaultConfigurationClasses();
        List<String> newClassNames = new ArrayList<>(Arrays.asList(classNames));
        for (String name : newClassNames) {
             // fix for Jetty 9.4 ticket #2385
             wac.prependServerClass("-" + name);
        }
        // https://www.eclipse.org/jetty/documentation/current/using-annotations.html
        // https://www.eclipse.org/jetty/documentation/9.4.x/using-annotations-embedded.html
        if (scanAnnotations) {
            if (!newClassNames.contains(CLASS_ANNOT)) {
                int idx = newClassNames.indexOf(CLASS_CONFIG);
                if (idx >= 0)
                    newClassNames.add(idx, CLASS_ANNOT);
                else
                    newClassNames.add(CLASS_ANNOT);
            }
        }
        newClassNames.add(WebAppConfiguration.class.getName());
        wac.setConfigurationClasses(newClassNames.toArray(new String[newClassNames.size()]));
    }

    /**
     * <p>Stop it and remove the context.
     * Throws just about anything, caller would be wise to catch Throwable
     * <p>
     * Warning, this will NOT work during shutdown, because
     * the console is already unregistered.
     *
     * @param ctx router context supplying the PortMapper
     * @param appName context path, e.g. "i2psnark"
     * @since 0.9.33
     */
    public static void stopWebApp(RouterContext ctx, String appName) {
        ContextHandler wac = getWebApp(ctx, appName);
        if (wac == null)
            return;
        ctx.portMapper().unregister(appName);
        try {
            // not graceful is default in Jetty 6?
            wac.stop();
        } catch (Exception ie) { /* ignored */ }
        ContextHandlerCollection server = getConsoleServer(ctx);
        if (server == null)
            return;
        try {
            server.removeHandler(wac);
            server.mapContexts();
        } catch (IllegalStateException ise) { /* ignored */ }
    }

    /**
     * <p>Stop it and remove the context.
     * Throws just about anything, caller would be wise to catch Throwable.
     * @param ctx router context supplying the PortMapper
     * @param s the Jetty server holding the console contexts, so this also works
     * during shutdown after the console has been unregistered
     * @param appName context path, e.g. "i2psnark"
     * @since 0.9.41
     */
    static void stopWebApp(RouterContext ctx, Server s, String appName) {
        ContextHandlerCollection server = getConsoleServer(s);
        if (server == null)
            return;
        ContextHandler wac = getWebApp(server, appName);
        if (wac == null)
            return;
        ctx.portMapper().unregister(appName);
        try {
            // not graceful is default in Jetty 6?
            wac.stop();
        } catch (Exception ie) { /* ignored */ }
        try {
            server.removeHandler(wac);
            server.mapContexts();
        } catch (IllegalStateException ise) { /* ignored */ }
    }

    /**
     * <p>Determine if a webapp is running.
     * Warning, this will NOT work during shutdown, because
     * the console is already unregistered.
     * <p>
     * As of 0.9.34, the appName will be registered with the PortMapper,
     * and {@link net.i2p.util.PortMapper#isRegistered} will be more efficient than this.
     *
     * @param ctx router context used to locate the console server
     * @param appName context path, e.g. "i2psnark"
     * @return whether web app running
     * @since 0.9.33
     */
    public static boolean isWebAppRunning(I2PAppContext ctx, String appName) {
        ContextHandler wac = getWebApp(ctx, appName);
        if (wac == null)
            return false;
        return wac.isStarted();
    }

    /**
     * <p>Determine if a webapp is running.
     * @param s the Jetty server holding the console contexts
     * @param appName context path, e.g. "i2psnark"
     * @return true if the context exists and has been started
     * @since 0.9.41
     */
    static boolean isWebAppRunning(Server s, String appName) {
        ContextHandler wac = getWebApp(s, appName);
        if (wac == null)
            return false;
        return wac.isStarted();
    }

    /**
     * <p>Warning, this will NOT work during shutdown, because
     * the console is already unregistered.
     *
     * @param ctx router context used to locate the console server
     * @param appName context path, e.g. "i2psnark"
     * @return the context, or null if the console server or the webapp is not found
     */
    static ContextHandler getWebApp(I2PAppContext ctx, String appName) {
        ContextHandlerCollection server = getConsoleServer(ctx);
        if (server == null)
            return null;
        return getWebApp(server, appName);
    }

    /**
     * <p>Find a webapp by name.
     * @param s the Jetty server holding the console contexts
     * @param appName context path, e.g. "i2psnark"
     * @return the context, or null if the console server or the webapp is not found
     * @since 0.9.41
     */
    static ContextHandler getWebApp(Server s, String appName) {
        ContextHandlerCollection server = getConsoleServer(s);
        if (server == null)
            return null;
        return getWebApp(server, appName);
    }

    /**
     * <p>The handler for the named webapp, if deployed.
     *
     * @param server the handler collection holding the deployed web apps
     * @param appName the web app name, matched against the context path /appName
     * @return the web app
     * @since 0.9.41
     */
    private static ContextHandler getWebApp(ContextHandlerCollection server, String appName) {
        Handler[] handlers = server.getHandlers();
        if (handlers == null)
            return null;
        String path = '/'+ appName;
        for (int i = 0; i < handlers.length; i++) {
            if (!(handlers[i] instanceof ContextHandler))
                continue;
            ContextHandler ch = (ContextHandler) handlers[i];
            if (path.equals(ch.getContextPath()))
                return ch;
        }
        return null;
    }

    /**
     * <p>See comments in ConfigClientsHandler
     * <p>
     * Warning, this will NOT work during shutdown, because
     * the console is already unregistered.
     *
     * @param ctx router context used to locate the console server
     * @return the console server
     * @since 0.9.33
     */
    public static ContextHandlerCollection getConsoleServer(I2PAppContext ctx) {
        Server s = RouterConsoleRunner.getConsoleServer(ctx);
        if (s == null)
            return null;
        return getConsoleServer(s);
    }

    /**
     * <p>The console's handler collection.
     *
     * @param s the console server to search for the handler collection
     * @return the console server
     * @since 0.9.41
     */
    private static ContextHandlerCollection getConsoleServer(Server s) {
        Handler h = s.getChildHandlerByClass(ContextHandlerCollection.class);
        if (h == null)
            return null;
        return (ContextHandlerCollection) h;
    }
}
