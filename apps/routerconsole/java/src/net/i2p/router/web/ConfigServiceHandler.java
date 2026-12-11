package net.i2p.router.web;

import java.awt.SystemTray;
import java.io.File;
import java.io.IOException;
import java.util.List;
import java.util.Properties;
import net.i2p.I2PAppContext;
import net.i2p.app.ClientApp;
import net.i2p.app.ClientAppManager;
import net.i2p.app.ClientAppState;
import net.i2p.apps.systray.UrlLauncher;
import net.i2p.router.Router;
import net.i2p.router.RouterContext;
import net.i2p.router.startup.ClientAppConfig;
import net.i2p.util.Log;
import net.i2p.util.SystemVersion;
import net.i2p.util.VersionComparator;
import org.tanukisoftware.wrapper.WrapperManager;
import net.i2p.desktopgui.Main;
import net.i2p.i2ptunnel.TunnelControllerGroup;

/**
 * <p>Handler to deal with form submissions from the service config form and act
 * upon the values.
 */
public class ConfigServiceHandler extends FormHandler {

    /** <p>Listener for the wrapper service commands. */
    private static WrapperListener wrapperListener;

    /** <p>Wrapper version with the listener API. */
    private static final String LISTENER_AVAILABLE = "3.2.0";
    /** <p>Wrapper version with the properties command. */
    private static final String PROPERTIES_AVAILABLE = "3.2.0";
    /** <p>Wrapper version with the location command. */
    private static final String LOCATION_AVAILABLE = "3.3.7";

    /** <p>Creates a handler; the container calls it with no arguments before each submission. */
    public ConfigServiceHandler() {}

    /**
     * <p>Register two shutdown hooks, one to rekey and/or tell the wrapper we are stopping,
     * and a final one to tell the wrapper we are stopped.
     *
     * @param code the exit code
     * @param rekey true to kill the router's keys on shutdown
     * @since 0.8.8
     */
    private void registerWrapperNotifier(int code, boolean rekey) {
        registerWrapperNotifier(_context, code, rekey);
    }

    /**
     * <p>Register two shutdown hooks, one to rekey and/or tell the wrapper we are stopping,
     * and a final one to tell the wrapper we are stopped.
     *
     * @param ctx the router context
     * @param code the exit code
     * @param rekey whether to rekey
     * @since 0.8.8
     */
    public static void registerWrapperNotifier(RouterContext ctx, int code, boolean rekey) {
        Runnable task = new UpdateWrapperOrRekeyTask(rekey, ctx.hasWrapper());
        ctx.addShutdownTask(task);
        if (ctx.hasWrapper()) {
            task = new FinalWrapperTask(code);
            ctx.addFinalShutdownTask(task);
        }
    }

    /**
     * <p>Rekey and/or tell the wrapper we are stopping.
     */
    private static class UpdateWrapperOrRekeyTask implements Runnable {
        /** <p>True to change the router identity as well. */
        private final boolean _rekey;
        /** <p>True to tell the wrapper service as well. */
        private final boolean _tellWrapper;
        /** <p>Logger for the restart task. */
        private final Log _log;
        /** <p>Hash code identifying this task class. */
        private static final int HASHCODE = -123999871;
        /** <p>Time allowed for the restart to finish, longer on ARM. */
        private static final int WAIT = SystemVersion.isARM() ? 4*60*1000 : 2*60*1000;

        /**
         * <p>Builds the restart task.
         *
         * @param rekey true to change the router identity as well
         * @param tellWrapper true to tell the wrapper service as well
         */
        public UpdateWrapperOrRekeyTask(boolean rekey, boolean tellWrapper) {
            _rekey = rekey;
            _tellWrapper = tellWrapper;
            _log = ContextHelper.getContext(null).logManager().getLog(UpdateWrapperOrRekeyTask.class);
        }

        public void run() {
            try {
                if (_rekey)
                    ContextHelper.getContext(null).router().killKeys();
                if (_tellWrapper) {
                    int wait = WAIT;
                    String wv = System.getProperty("wrapper.version");
                    if (wv != null && VersionComparator.comp(wv, PROPERTIES_AVAILABLE) >= 0) {
                        try {
                            Properties props = WrapperManager.getProperties();
                            String tmout = props.getProperty("wrapper.jvm_exit.timeout");
                            if (tmout != null) {
                                try {
                                    int cwait = Integer.parseInt(tmout) * 1000;
                                    if (cwait > wait) {wait = cwait;}
                                } catch (NumberFormatException nfe) { /* ignored */ }
                            }
                        } catch (Throwable t) { /* ignored */ }
                    }
                    WrapperManager.signalStopping(wait);
                }
            } catch (Throwable t) {_log.error("Error updating/wrapping/rekeying", t);}
        }

        /**
         * <p>Make them all look the same since the hooks are stored in a set
         * and we don't want dups.
         * @return whether h code is present
         */
        @Override
        public int hashCode() {return HASHCODE;}

        /**
         * <p>Make them all look the same since the hooks are stored in a set
         * and we don't want dups.
         */
        @Override
        public boolean equals(Object o) {
            return (o != null) && (o instanceof UpdateWrapperOrRekeyTask);
        }
    }

    /**
     * <p>Tell the wrapper we are stopped.
     *
     * @since 0.8.8
     */
    private static class FinalWrapperTask implements Runnable {
        /** <p>Exit code to stop the wrapper with. */
        private final int _exitCode;
        /** <p>Logger for the stop task. */
        private final Log _log;
        /** <p>Hash code identifying this task class. */
        private static final int HASHCODE = 123999871;

        /**
         * <p>Builds the wrapper stop task.
         *
         * @param exitCode the exit code to stop the wrapper with
         */
        public FinalWrapperTask(int exitCode) {
            _exitCode = exitCode;
            _log = ContextHelper.getContext(null).logManager().getLog(FinalWrapperTask.class);
        }

        public void run() {
            try {WrapperManager.signalStopped(_exitCode);}
            catch (Throwable t) {_log.error("Error in final wrapper task", t);}
        }

        /**
         * <p>Make them all look the same since the hooks are stored in a set
         * and we don't want dups.
         * @return whether h code is present
         */
        @Override
        public int hashCode() {return HASHCODE;}

        /**
         * <p>Make them all look the same since the hooks are stored in a set
         * and we don't want dups.
         */
        @Override
        public boolean equals(Object o) {return (o != null) && (o instanceof FinalWrapperTask);}
    }

    /**
     * <p>Register a handler for signals,
     * so we can handle HUP from the wrapper (wrapper 3.2.0 or higher).
     *
     * @param ctx the router context
     * @since 0.8.13
     */
    synchronized static void registerSignalHandler(RouterContext ctx) {
        if (ctx.hasWrapper() && wrapperListener == null) {
            String wv = System.getProperty("wrapper.version");
            if (wv != null && VersionComparator.comp(wv, LISTENER_AVAILABLE) >= 0) {
                try {wrapperListener = new WrapperListener(ctx);}
                catch (Throwable t) { /* ignored */ }
            }
        }
    }

    /**
     * <p>Unregister the handler for signals.
     *
     * @since 0.8.13
     */
    public synchronized static void unregisterSignalHandler() {
        if (wrapperListener != null) {
            wrapperListener.unregister();
            wrapperListener = null;
        }
    }

    /**
     * <p>Should we show the cancel button?
     *
     * @return true if graceful shutdown is in progress
     * @since 0.9.19
     */
    public boolean shouldShowCancelGraceful() {return _context.router().gracefulShutdownInProgress();}

    /**
     * <p>Should we show the systray controls?
     *
     * @return true if the systray should be shown
     * @since 0.9.26
     */
    public boolean shouldShowSystray() {
        try {
            if (!SystemTray.isSupported()) {return false;}
        } catch (Throwable t) {return false;} // java.lang.NoClassDefFoundError: Could not initialize class java.awt.Toolkit

        return !SystemVersion.isService() &&
               !(SystemVersion.isWindows() &&
               _context.hasWrapper() &&
               WrapperManager.isLaunchedAsService());
    }

    /**
     * <p>Is the systray enabled?
     *
     * @return true if the systray is enabled
     * @since 0.9.26
     */
    public boolean isSystrayEnabled() {return RouterConsoleRunner.isSystrayEnabled(_context);}

    /**
     * <p>Get the console URL.
     *
     * @return the full http://host:port URL of the console
     * @since 0.9.33
     */
    public String getConsoleURL() {return _context.portMapper().getConsoleURL();}

    @Override
    protected void processForm() {
        if (_t("Shutdown gracefully").equals(_action)) {
            if (_context.hasWrapper()) {registerWrapperNotifier(Router.EXIT_GRACEFUL, false);}
            _context.router().shutdownGracefully();
            addFormNotice(_t("Graceful shutdown initiated"), true);
        } else if (_t("Shutdown immediately").equals(_action)) {
            if (_context.hasWrapper()) {registerWrapperNotifier(Router.EXIT_HARD, false);}
            _context.router().shutdown(Router.EXIT_HARD);
            addFormNotice(_t("Shutdown immediately"), true);
        } else if (_t("Cancel graceful shutdown").equals(_action)) {
            _context.router().cancelGracefulShutdown();
            // Also cancel delayed tunnel shutdown if in progress
            TunnelControllerGroup tcg = TunnelControllerGroup.getInstance();
            if (tcg != null) {
                tcg.cancelDelayedShutdown();
            }
            addFormNotice(_t("Graceful shutdown cancelled"), true);
        } else if (_t("Graceful restart").equals(_action)) { // should have wrapper if restart button is visible
            if (_context.hasWrapper()) {
                registerWrapperNotifier(Router.EXIT_GRACEFUL_RESTART, false);
            }
            _context.router().shutdownGracefully(Router.EXIT_GRACEFUL_RESTART);
            addFormNotice(_t("Graceful restart requested"), true);
        } else if (_t("Hard restart").equals(_action)) {
            // should have wrapper if restart button is visible
            if (_context.hasWrapper()) {registerWrapperNotifier(Router.EXIT_HARD_RESTART, false);}
            _context.router().shutdown(Router.EXIT_HARD_RESTART);
            addFormNotice(_t("Hard restart requested"), true);
        } else if (_t("Rekey and Restart").equals(_action)) {
            addFormNotice(_t("Rekeying after graceful restart"), true);
            registerWrapperNotifier(Router.EXIT_GRACEFUL_RESTART, true);
            _context.router().shutdownGracefully(Router.EXIT_GRACEFUL_RESTART);
        } else if (_t("Rekey and Shutdown").equals(_action)) {
            addFormNotice(_t("Rekeying after graceful shutdown"), true);
            registerWrapperNotifier(Router.EXIT_GRACEFUL, true);
            _context.router().shutdownGracefully(Router.EXIT_GRACEFUL);
        } else if (_t("Install I2P service").equals(_action)) {
            enableService();
            addFormNotice(_t("I2P+ Service now enabled on system start"), true);
        } else if (_t("Enable I2P service").equals(_action)) {
            enableService();
            addFormNotice(_t("I2P+ Service now enabled on system start"), true);
        } else if (_t("Disable I2P service").equals(_action)) {
            disableService();
            addFormNotice(_t("I2P+ Service now disabled on system start"), true);
        } else if (_t("Dump threads").equals(_action)) {
            try {WrapperManager.requestThreadDump();}
            catch (Throwable t) {addFormError("Warning: Unable to contact the Service Manager - " + t.getLocalizedMessage());}
            File wlog = wrapperLogFile(_context);
            addFormNotice(_t("Threads dumped to {0}", wlog.getAbsolutePath()));
            boolean deadlock = DeadlockDetector.detect(_context);
            if (deadlock) {
                addFormErrorNoEscape("Deadlock detected!<br><a href=\"/logs\">" +
                                     "Please report using the information on the logs page!</a><br>" +
                                     "After reporting, please restart your router!");
            }
        } else if (_t("Open console on startup").equals(_action)) {
            browseOnStartup(true);
            addFormNotice(_t("Console is to be shown on startup"), true);
        } else if (_t("No console on startup").equals(_action)) {
            browseOnStartup(false);
            addFormNotice(_t("Console is not to be shown on startup"), true);
        } else if (_t("Force garbage collection").equals(_action)) {
            Runtime.getRuntime().gc();
            addFormNotice(_t("Full garbage collection requested"), true);
        } else if (_t("Show systray icon").equals(_action)) {
            changeSystray(true);
        } else if (_t("Hide systray icon").equals(_action)) {
            changeSystray(false);
        }
    }

    /**
     * <p>Does not necessarily exist.
     *
     * @param ctx the I2P app context
     * @return non-null, doesn't necessarily exist
     * @since 0.9.1, public since 0.9.27, moved from LogsHelper in 0.9.33
     */
    public static File wrapperLogFile(I2PAppContext ctx) {
        File f = null;
        if (ctx.hasWrapper()) {
            String wv = System.getProperty("wrapper.version");
            if (wv != null && VersionComparator.comp(wv, LOCATION_AVAILABLE) >= 0) {
                try {f = WrapperManager.getWrapperLogFile();}
                catch (Throwable t) { /* ignored */ }
            }
        }
        if (f == null || !f.exists()) {
            // RouterLaunch puts the location here if no wrapper
            String path = System.getProperty("wrapper.logfile");
            if (path != null) {f = new File(path);}
            else { // look in new and old places
                f = new File(System.getProperty("java.io.tmpdir"), "wrapper.log");
                if (!f.exists()) {f = new File(ctx.getLogDir(), "wrapper.log");}
             }
        }
        return f;
    }

    /** <p>Enables the router as a system service. */
    private void enableService() {
        try {
            execServiceAction("Enable");
            addFormNotice(_t("Enabled I2P+ service autostart at system startup"));
        } catch (IOException ioe) {
            addFormError(_t("Warning: could not set the I2P+ service to autostart") + " - " + ioe.getLocalizedMessage());
        }
    }

    /** <p>Disables the router as a system service. */
    private void disableService() {
        try {
            execServiceAction("Disable");
            addFormNotice(_t("Disabled I2P+ Service autostart at system startup"));
        } catch (IOException ioe) {
            addFormError(_t("Warning: could not set the I2P+ service to manual start") + " - " + ioe.getLocalizedMessage());
        }
    }

    /**
     * <p>Run the consolidated service management script (service.ps1).
     * The legacy EnableI2P+Service.bat / DisableI2P+Service.bat shims were
     * removed; the Enable/Disable actions now live in service.ps1.
     *
     * @param action the action to pass to the script, "Enable" or "Disable"
     * @throws IOException if powershell.exe cannot be started
     * @since 0.9.72+
     */
    private void execServiceAction(String action) throws IOException {
        String baseDir = _context.getProperty("i2p.dir.base");
        if (baseDir != null) {
            ProcessBuilder pb = new ProcessBuilder("powershell.exe",
                                                   "-NoProfile", "-ExecutionPolicy", "Bypass",
                                                   "-File", baseDir + File.separator + "service.ps1",
                                                   "-Action", action);
            pb.start();
        } else {
            addFormError(_t("Warning: could not locate the I2P+ install directory"));
        }
    }

    /**
     * <p>Sets whether the browser opens at startup.
     *
     * @param shouldLaunchBrowser true to open the browser on startup
     */
    private void browseOnStartup(boolean shouldLaunchBrowser) {
        List<ClientAppConfig> clients = ClientAppConfig.getClientApps(_context);
        ClientAppConfig ca = null;
        for (int cur = 0; cur < clients.size(); cur++) {
            ClientAppConfig cac = clients.get(cur);
            if (UrlLauncher.class.getName().equals(cac.className)) {
                ca = cac;
                ca.disabled = !shouldLaunchBrowser;
                break;
            }
        }
        // releases <= 0.6.5 deleted the entry completely
        if (shouldLaunchBrowser && ca == null) {
            String url = _context.portMapper().getConsoleURL();
            ca = new ClientAppConfig(UrlLauncher.class.getName(), "consoleBrowser", url, 5, false);
            clients.add(ca);
        }
        try {
            if (ca != null) {
                if (ClientAppConfig.isSplitConfig(_context)) {
                    ClientAppConfig.writeClientAppConfig(_context, ca);
                } else {
                    ClientAppConfig.writeClientAppConfig(_context, clients);
                }
            }
            addFormNotice(_t("Configuration saved successfully"), true);
        } catch (IOException ioe) {
            addFormError(_t("Error saving the configuration (applied but not saved) - please see the error logs"));
            addFormError(ioe.getLocalizedMessage());
        }
    }

    /**
     * <p>Enable/disable and start/stop systray.
     *
     * @param enable true to start the systray app, false to shut it down
     * @since 0.9.26
     */
    private void changeSystray(boolean enable) {
        ClientAppManager mgr = _context.clientAppManager();
        if (mgr != null) {
            try {
                ClientApp dtg = mgr.getRegisteredApp("desktopgui");
                if (dtg != null) {
                    if (enable) {
                        if (dtg.getState() == ClientAppState.STOPPED) {
                            dtg.startup();
                            addFormNotice(_t("Enabled system tray"), true);
                        }
                    } else {
                        if (dtg.getState() == ClientAppState.RUNNING) {
                            dtg.shutdown(null);
                            addFormNotice(_t("Disabled system tray"), true);
                        }
                    }
                } else if (enable) {
                    // already set to true, GraphicsEnvironment initialized, can't change it now
                    if (Boolean.parseBoolean(System.getProperty("java.awt.headless"))) {
                        addFormError(_t("Restart required to take effect"), true);
                    } else {
                        dtg = new Main(_context, mgr);
                        dtg.startup();
                        addFormNotice(_t("Enabled system tray"), true);
                    }
                }
            } catch (Throwable t) {
                if (enable)
                    addFormError(_t("Failed to start systray") + ": " + t);
                else
                    addFormError(_t("Failed to stop systray") + ": " + t);
            }
        }

        boolean saved = _context.router().saveConfig(RouterConsoleRunner.PROP_DTG_ENABLED, Boolean.toString(enable));
        if (saved) {addFormNotice(_t("Configuration saved successfully"), true);}
        else {addFormError(_t("Error saving the configuration (applied but not saved) - please see the error logs"));}
    }

}
