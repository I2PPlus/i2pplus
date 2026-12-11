package net.i2p.router.startup;

import java.lang.reflect.Constructor;
import java.lang.reflect.Method;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import net.i2p.I2PAppContext;
import net.i2p.app.ClientApp;
import net.i2p.app.ClientAppManager;
import net.i2p.router.JobImpl;
import net.i2p.router.RouterContext;
import net.i2p.router.app.RouterApp;
import net.i2p.util.I2PThread;
import net.i2p.util.Log;
import net.i2p.util.SimpleTimer2;

/**
 * <p>Run any client applications specified in {@code clients.config}.  If any clientApp
 * contains the config property ".onBoot=true" it'll be launched immediately, otherwise
 * it'll get queued up for starting 2 minutes later.
 */
public class LoadClientAppsJob extends JobImpl {
    /** <p>Logger for the client app loading. */
    private final Log _log;
    /** <p>True once the client apps have been loaded. */
    private static boolean _loaded = false;

    /**
     * <p>Creates the job that loads and starts the configured client apps.
     *
     * @param ctx the router context supplying the client app config and the log
     */
    public LoadClientAppsJob(RouterContext ctx) {
        super(ctx);
        _log = ctx.logManager().getLog(LoadClientAppsJob.class);
    }

    /**
     * <p>Load and start the client applications configured in {@code clients.config}.
     */
    public void runJob() {
        synchronized (LoadClientAppsJob.class) {
            if (_loaded) return;
            _loaded = true;
        }
        RouterContext ctx = getContext();
        List<ClientAppConfig> apps = ClientAppConfig.getClientApps(ctx);
        if (apps.isEmpty()) {
            _log.logAlways(Log.WARN, "Warning - No client apps or router console configured - we are just a router");
            return;
        }
        for(int i = 0; i < apps.size(); i++) {
            ClientAppConfig app = apps.get(i);
            if (app.disabled) {
                if ("net.i2p.router.web.RouterConsoleRunner".equals(app.className)) {
                    String s = "Warning - Router console is disabled. To enable,\n edit the file " +
                               (ClientAppConfig.isSplitConfig(ctx) ? app.configFile : ClientAppConfig.configFile(ctx)) +
                               ",\n change the line \"clientApp." + i + ".startOnLoad=false\"" +
                               " to \"clientApp." + i + ".startOnLoad=true\",\n and restart.";
                    _log.logAlways(Log.WARN, s);
                }
                continue;
            }
            String[] argVal = parseArgs(app.args);
            if (app.delay == 0) {
                // run this guy now
                runClient(app.className, app.clientName, argVal, ctx, _log);
            } else if (app.delay > 0) {
                // wait before firing it up
                DelayedRunClient drc = new DelayedRunClient(ctx.simpleTimer2(), ctx, app.className,
                                                            app.clientName, argVal);
                drc.schedule(app.delay);
            } else {
                WaitForRunningClient wfrc = new WaitForRunningClient(ctx.simpleTimer2(), ctx,
                                                                app.className, app.clientName, argVal);
                wfrc.schedule(1000);
            }
        }
    }

    /**
     * <p>Public for router console only, not for use by others, subject to change.
     */
    public static class DelayedRunClient extends SimpleTimer2.TimedEvent {
        /**
         * <p>The router context used to start the app when this event fires.
         */
        protected final RouterContext _ctx;
        /** <p>Class name of the app to load. */
        private final String _className;
        /** <p>Name of the client from the config. */
        private final String _clientName;
        /** <p>Arguments passed to the app. */
        private final String[] _args;
        /** <p>Logger for the app loading. */
        private final Log _log;
        /** <p>Thread group for the app's threads. */
        private final ThreadGroup _threadGroup; // NOSONAR S3014 ThreadGroup used for thread naming, not pool management
        /** <p>Class loader for the app's classes. */
        private final ClassLoader _cl;

        /**
         * <p>Caller must call schedule() before this event fires.
         *
         * @param pool the timer this event is scheduled on
         * @param enclosingContext the router context handed to the client application
         * @param className the client class to run, which must declare a static main(String[])
         * @param clientName the name given to the client thread, may be null
         * @param args the arguments passed to main(), may be null for none
         */
        public DelayedRunClient(SimpleTimer2 pool, RouterContext enclosingContext, String className,
                                String clientName, String[] args) {
            this(pool, enclosingContext, className, clientName, args, null, null);
        }

        /**
         * <p>Caller must call schedule() before this event fires.
         *
         * @param pool the timer this event is scheduled on
         * @param enclosingContext the router context handed to the client application
         * @param className the client class to run, which must declare a static main(String[])
         * @param clientName the name given to the client thread, may be null
         * @param args the arguments passed to main(), may be null for none
         * @param threadGroup the group the client thread joins, null for the default group
         * @param cl the loader used to resolve the class, null for the system loader
         */
        public DelayedRunClient(SimpleTimer2 pool, RouterContext enclosingContext, String className, String clientName,
                                String[] args, ThreadGroup threadGroup, ClassLoader cl) { // NOSONAR S3014
            super(pool);
            _ctx = enclosingContext;
            _className = className;
            _clientName = clientName;
            _args = args;
            _log = enclosingContext.logManager().getLog(LoadClientAppsJob.class);
            _threadGroup = threadGroup;
            _cl = cl;
        }

        /**
         * <p>Run the configured client application.
         */
        public void timeReached() {
            runClient(_className, _clientName, _args, _ctx, _log, _threadGroup, _cl);
        }
    }

    /** <p>Job waiting for the netdb before loading a client. */
    private static class WaitForRunningClient extends DelayedRunClient {
        /**
         * <p>Builds the netdb wait job.
         *
         * @param pool the timer to reschedule on
         * @param enclosingContext the router context
         * @param className the class name of the app to load
         * @param clientName the name of the client app to wait for
         * @param args the arguments for the app
         */
        WaitForRunningClient(SimpleTimer2 pool, RouterContext enclosingContext, String className, String clientName,
                             String[] args) {
            super(pool, enclosingContext, className, clientName, args, null, null);
        }

        /**
         * <p>Wait for the router to be running, then run the configured client application.
         */
        public void timeReached() {
            if (!_ctx.router().isRunning()) {
                 reschedule(1000);
                 return;
            }
            super.timeReached();
        }
    }

    /**
     * <p>Parse arg string into an array of args.
     * Spaces or tabs separate args.
     * Args may be single- or double-quoted if they contain spaces or tabs.
     * There is no provision for escaping quotes.
     * A quoted string may not contain a quote of any kind.
     *
     * @param args may be null
     * @return non-null, 0-length if args is null
     */
    public static String[] parseArgs(String args) {
        List<String> argList = new ArrayList<>(4);
        if (args != null) {
            StringBuilder buf = new StringBuilder(32);
            boolean isQuoted = false;
            for (int i = 0; i < args.length(); i++) {
                char c = args.charAt(i);
                switch (c) {
                    case '\'':
                    case '"':
                        if (isQuoted) {
                            String str = buf.toString().trim();
                            if (!str.isEmpty())
                                argList.add(str);
                            buf.setLength(0);
                        }
                        isQuoted = !isQuoted;
                        break;
                    case ' ':
                    case '\t':
                        // whitespace - if we're in a quoted section, keep this as part of the quote,
                        // otherwise use it as a delim
                        if (isQuoted) {
                            buf.append(c);
                        } else {
                            String str = buf.toString().trim();
                            if (!str.isEmpty())
                                argList.add(str);
                            buf.setLength(0);
                        }
                        break;
                    default:
                        buf.append(c);
                        break;
                }
            }
            if (buf.length() > 0) {
                String str = buf.toString().trim();
                if (!str.isEmpty())
                    argList.add(str);
            }
        }
        String[] rv = new String[argList.size()];
        for (int i = 0; i < argList.size(); i++) {
            rv[i] = argList.get(i);
        }
        return rv;
    }

    /**
     * <p>Use to test if the class is present,
     * to propagate an error back to the user,
     * since {@link #runClient} runs in a separate thread.
     *
     * @param className the client class to check for
     * @param cl can be null
     * @throws ClassNotFoundException if the loader cannot resolve the class, so the console reports it
     * @since 0.7.13
     */
    public static void testClient(String className, ClassLoader cl) throws ClassNotFoundException {
        if (cl == null)
            cl = ClassLoader.getSystemClassLoader();
        Class.forName(className, false, cl);
    }

    /**
     * <p>Run client in this thread.
     * Used for plugin sub-clients only. Does not register with the ClientAppManager.
     *
     * @param className the client class to run, which must declare a static main(String[])
     * @param clientName can be null
     * @param args can be null
     * @param log the log the client application writes its startup messages to
     * @throws Exception just about anything, caller would be wise to catch Throwable
     * @since 0.7.13
     */
    public static void runClientInline(String className, String clientName, String[] args, Log log) throws Exception {
        runClientInline(className, clientName, args, log, null);
    }

    /**
     * <p>Run client in this thread.
     * Used for plugin sub-clients only. Does not register with the ClientAppManager.
     *
     * @param className the client class to run, which must declare a static main(String[])
     * @param clientName can be null
     * @param args can be null
     * @param log the log the client application writes its startup messages to
     * @param cl can be null
     * @throws Exception just about anything, caller would be wise to catch Throwable
     * @since 0.7.14
     */
    public static void runClientInline(String className, String clientName, String[] args,
                                       Log log, ClassLoader cl) throws Exception {
        if (log.shouldInfo())
            log.info("Loading up the client application " + clientName + ": " + className + " " + Arrays.toString(args));
        if (args == null)
            args = new String[0];
        Class<?> cls = Class.forName(className, true, cl);
        Method method = cls.getMethod("main", String[].class);
        method.invoke(cls, new Object[] { args }); // NOSONAR S3878
    }

    /**
     * <p>Run client in a new thread.
     *
     * @param className the client class to run, which must declare a static main(String[])
     * @param clientName can be null
     * @param args can be null
     * @param ctx the router context passed through to the client application
     * @param log the log the client application writes its startup messages to
     */
    public static void runClient(String className, String clientName, String[] args, RouterContext ctx, Log log) {
        runClient(className, clientName, args, ctx, log, null, null);
    }

    /**
     * <p>Run client in a new thread.
     *
     * @param className the client class to run, which must declare a static main(String[])
     * @param clientName can be null
     * @param args can be null
     * @param ctx the router context passed through to the client application
     * @param log the log the client application writes its startup messages to
     * @param threadGroup can be null
     * @param cl can be null
     * @since 0.7.13
     */
    public static void runClient(String className, String clientName, String[] args, RouterContext ctx, Log log,
                                 ThreadGroup threadGroup, ClassLoader cl) { // NOSONAR S3014
        if (log.shouldInfo())
            log.info("Loading up the client application " + clientName + ": " + className + " " + Arrays.toString(args));
        I2PThread t;
        if (threadGroup != null)
            t = new I2PThread(threadGroup, new RunApp(className, clientName, args, ctx, log, cl));
        else
            t = new I2PThread(new RunApp(className, clientName, args, ctx, log, cl));
        if (clientName == null)
            clientName = className + " client";
        t.setName(clientName);
        t.setDaemon(true);
        if (cl != null)
            t.setContextClassLoader(cl);
        t.start();
    }

    /** <p>Runner that loads and starts one client app. */
    private static final class RunApp implements Runnable {
        /** <p>Class name of the app to run. */
        private final String _className;
        /** <p>Name of the app for the logs. */
        private final String _appName;
        /** <p>Arguments passed to the app. */
        private final String[] _args;
        /** <p>The router context. */
        private final RouterContext _ctx;
        /** <p>Logger for the app loading. */
        private final Log _log;
        /** <p>Class loader for the app's classes. */
        private final ClassLoader _cl;

        /**
         * <p>Creates the runnable that loads and starts one client application class.
         *
         * @param className the class name of the app to run
         * @param appName the name of the app for the logs
         * @param args the arguments passed to the app
         * @param ctx the router context
         * @param log the logger for the app loading
         * @param cl the class loader for the app's classes, null for the default
         */
        public RunApp(String className, String appName, String[] args, RouterContext ctx, Log log, ClassLoader cl) {
            _className = className;
            _appName = appName;
            if (args == null)
                _args = new String[0];
            else
                _args = args;
            _ctx = ctx;
            _log = log;
            if (cl == null)
                _cl = ClassLoader.getSystemClassLoader();
            else
                _cl = cl;
        }

        /**
         * <p>Load and start the client application.
         */
        public void run() {
            boolean ok = false;
            try {
                Class<?> cls = Class.forName(_className, true, _cl);
                if (isRouterApp(cls)) {
                    Constructor<?> con = cls.getConstructor(RouterContext.class, ClientAppManager.class, String[].class);
                    RouterAppManager mgr = _ctx.routerAppManager();
                    Object[] conArgs = new Object[] {_ctx, _ctx.clientAppManager(), _args};
                    RouterApp app = (RouterApp) con.newInstance(conArgs);
                    ok = mgr.addAndStart(app, _args);
                } else if (isClientApp(cls)) {
                    Constructor<?> con = cls.getConstructor(I2PAppContext.class, ClientAppManager.class, String[].class);
                    RouterAppManager mgr = _ctx.routerAppManager();
                    Object[] conArgs = new Object[] {_ctx, _ctx.clientAppManager(), _args};
                    ClientApp app = (ClientApp) con.newInstance(conArgs);
                    ok = mgr.addAndStart(app, _args);
                } else {
                    Method method = cls.getMethod("main", String[].class);
                    method.invoke(cls, new Object[] { _args }); // NOSONAR S3878
                    ok = true;
                }
            } catch (Exception t) {
                _log.log(Log.CRIT, "Error starting up the client class " + _className, t);
            }
            if (ok) {
                if (_log.shouldInfo())
                    _log.info("Done running client application " + _appName);
            } else {
                _log.log(Log.CRIT, "Error starting up the client class " + _className);
            }
        }

        /**
         * <p>Checks whether the class is a router app.
         *
         * @param cls the class to check
         * @return true if it is a router app
         */
        private static boolean isRouterApp(Class<?> cls) {
            return isInterface(cls, RouterApp.class);
        }

        /**
         * <p>Checks whether the class is a client app.
         *
         * @param cls the class to check
         * @return true if it is a client app
         */
        private static boolean isClientApp(Class<?> cls) {
            return isInterface(cls, ClientApp.class);
        }

        /**
         * <p>Checks whether the class implements an interface.
         *
         * @param cls the class to check
         * @param intfc the interface to look for
         * @return true if the interface is implemented
         */
        private static boolean isInterface(Class<?> cls, Class<?> intfc) {
            try {
                Class<?>[] intfcs = cls.getInterfaces();
                for (int i = 0; i < intfcs.length; i++) {
                    if (intfcs[i] == intfc)
                        return true;
                }
            } catch (Exception t) { /* ignored */ }
            return false;
        }
    }

    /**
     * <p>Name of this job.
     *
     * @return the name this job is listed under in the job queue
     */
    public String getName() { return "Load Client Applications"; }

}
