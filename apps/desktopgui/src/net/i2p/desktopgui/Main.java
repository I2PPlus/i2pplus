package net.i2p.desktopgui;

/**
 * <p>Main.java - Entry point for the I2P Desktop GUI application.
 */

import static net.i2p.app.ClientAppState.*;

import java.awt.Image;
import java.awt.SystemTray;
import java.awt.Toolkit;
import java.io.File;
import java.lang.reflect.Method;
import java.net.URL;
import javax.swing.SwingUtilities;
import net.i2p.I2PAppContext;
import net.i2p.app.ClientAppManager;
import net.i2p.app.ClientAppState;
import net.i2p.app.NotificationService;
import net.i2p.router.RouterContext;
import net.i2p.router.app.RouterApp;
import net.i2p.util.I2PProperties.I2PPropertyCallback;
import net.i2p.util.Log;
import net.i2p.util.SystemVersion;
import net.i2p.util.Translate;

/**
 * <p>Main entry point for the I2P Desktop GUI application.
 * Implements RouterApp and NotificationService to provide system tray functionality
 * with full router context access for comprehensive I2P management.
 */
public class Main implements RouterApp, NotificationService {

    /** <p>The app context, always present. */
    private final I2PAppContext _appContext;
    /** <p>The router context, null when running without a router. */
    private final RouterContext _context;
    /** <p>Starts and stops the client apps. */
    private final ClientAppManager _mgr;
    /** <p>Logger for this class. */
    private final Log log;
    /** <p>The state the GUI is currently showing. */
    private ClientAppState _state = UNINITIALIZED;
    /** <p>The system tray icon, null before startup. */
    private TrayManager _trayManager;
    /**
     * <p>Property to enable or disable the desktop GUI.
     */
    public static final String PROP_ENABLE = "desktopgui.enabled";
    /** <p>Property selecting the Swing implementation over AWT. */
    private static final String PROP_SWING = "desktopgui.swing";

    /**
     * <p>Construct the GUI bound to a running router, so it registers with the
     * given client app manager and gets the router's context directly.
     *
     * @param ctx router context supplying the global app context and logging
     * @param mgr ClientAppManager this GUI registers with, null when launched standalone
     * @since 0.9.26
     */
    public Main(RouterContext ctx, ClientAppManager mgr) {
        _appContext = _context = ctx;
        _mgr = mgr;
        log = _appContext.logManager().getLog(Main.class);
        _state = INITIALIZED;
    }

    /**
     * <p>Construct the GUI from the global app context alone, for standalone
     * launch outside a running router. The router context is left null when
     * the global context is not a router context, and no client app manager is
     * available to register with.
     *
     * @since 0.9.26
     */
    public Main() {
        _appContext = I2PAppContext.getGlobalContext();
        if (_appContext.isRouterContext()) {
            _context = (RouterContext) _appContext;
        } else {
            _context = null;
        }
        _mgr = null;
        log = _appContext.logManager().getLog(Main.class);
        _state = INITIALIZED;
    }

    /**
     * <p>Start the tray icon code (loads tray icon in the tray area).
     *
     * @throws Exception on startup error, including systray not supported
     */
    private synchronized void startUp() throws Exception {
        final TrayManager trayManager;
        boolean useSwingDefault = !(SystemVersion.isWindows() || SystemVersion.isMac());
        boolean useSwing = _appContext.getProperty(PROP_SWING, useSwingDefault);
        if (_context != null)
            trayManager = new InternalTrayManager(_context, this, useSwing);
        else
            trayManager = new ExternalTrayManager(_appContext, useSwing);
        trayManager.startManager();
        _trayManager = trayManager;
        changeState(RUNNING);
        if (_mgr != null)
            _mgr.register(this);

        if (_context != null) {
            _context.addPropertyCallback(new I2PPropertyCallback() {
                @Override
                public void propertyChanged(String arg0, String arg1) {
                    if(arg0.equals(Translate.PROP_LANG)) {
                        trayManager.languageChanged();
                    }
                }
            });
        }
    }

    /**
     * <p>Main entry point for the I2P Desktop GUI application.
     *
     * @param args command line arguments (unused)
     */
    public static void main(String[] args) {
        // early check so we can bail out when started via CLI
        if (!SystemTray.isSupported()) {
            // log not available yet; create one from global context
            I2PAppContext ctx = I2PAppContext.getGlobalContext();
            ctx.logManager().getLog(Main.class).error("SystemTray not supported");
            return;
        }

        Main main = new Main();
        main.beginStartup();
    }

    /**
     * <p>Main method launching the application.
     */
    private void beginStartup() {
        changeState(STARTING);
        String headless = System.getProperty("java.awt.headless");
        boolean isHeadless = Boolean.parseBoolean(headless);
        if (isHeadless) {
            if (log.shouldWarn())
                log.warn("Headless environment: not starting desktopgui!");
            changeState(START_FAILED, "Headless environment: not starting desktopgui!", null);
            return;
        }
        if (SystemVersion.isMac())
            setMacTrayIcon();

        // TODO process args with getopt if needed

        if (_context == null)
            launchForeverLoop();
        //We'll be doing GUI work, so let's stay in the event dispatcher thread.
        SwingUtilities.invokeLater(new Runnable() {

            @Override
            public void run() {
                try {
                    startUp();
                } catch(Exception e) {
                    log.error("Failed while running desktopgui!", e);
                    changeState(START_FAILED, "Failed while running desktopgui!", e);
                }

            }

        });

    }

    /**
     * <p>Unless we do this, when we start DesktopGUI we get a Java coffee cup
     * in the tray.
     *
     * Same implementation as {@link ExternalMain}, which carries the
     * canonical macOS notes.
     *
     * @since 0.9.33
     */
    @SuppressWarnings("unchecked")
    private void setMacTrayIcon() {
        File f = new File(_appContext.getBaseDir(), "docs/themes/console/images/itoopie_sm.png");
        if (!f.exists())
            return;
        try {
            Class util = Class.forName("com.apple.eawt.Application");
            Method getApplication = util.getMethod("getApplication", new Class[0]);
            Object application = getApplication.invoke(util);
            Class[] params = new Class[1];
            params[0] = Image.class;
            Method setDockIconImage = util.getMethod("setDockIconImage", params);
            URL url = f.toURI().toURL();
            Image image = Toolkit.getDefaultToolkit().getImage(url);
            setDockIconImage.invoke(application, image);
        } catch (Exception e) {
            if (log.shouldWarn())
                log.warn("Setting the OSX Dock icon failed" + Log.errorWords(e));
        }
    }

    /**
     * <p>Avoids the app terminating because no Window is opened anymore.
     * More info: <a href="https://docs.oracle.com/en/java/javase/17/docs/api/java.desktop/java/awt/doc-files/AWTThreadIssues.html#Autoshutdown">AWT Thread Issues</a>
     */
    private static void launchForeverLoop() {
       Runnable r = new Runnable() {
            public void run() {
                try {
                    Object o = new Object();
                    synchronized (o) {
                        o.wait();
                    }
                } catch (InterruptedException ie) { /* ignored */ }
            }
        };
        Thread t = new Thread(r, "DeskGUISpin");
        t.setDaemon(false);
        t.start();
    }

    /////// NotificationService methods

    /**
     * <p>Send a notification to the user.
     *
     * @param source ignored, the tray implementation does not use it
     * @param category ignored, the tray implementation does not use it
     * @param priority passed to TrayManager.displayMessage as the notice level
     * @param title for the popup, translated
     * @param message translated, shown as the body of the tray balloon
     * @param path icon path handed to the tray, may be null
     * @return 0, or -1 on failure
     */
    @Override
    public int notify(String source, String category, int priority, String title, String message, String path) {
        TrayManager tm = _trayManager;
        if (tm == null)
            return -1;
        return tm.displayMessage(priority, title, message, path);
    }

    /**
     * <p>Cancel a notification if possible.
     * Unsupported.
     *
     * @return false always
     */
    @Override
    public boolean cancel(int id) {
        return false;
    }

    /**
     * <p>Update the text of a notification if possible.
     * Unsupported.
     *
     * @return false always
     */
    @Override
    public boolean update(int id, String title, String message, String path) {
        return false;
    }

    /////// ClientApp methods

    /**
     * <p>Start the router.
     *
     * @since 0.9.26
     */
    @Override
    public synchronized void startup() {
        beginStartup();
    }

    /**
     * <p>Stop the router.
     *
     * @since 0.9.26
     */
    @Override
    public synchronized void shutdown(String[] args) {
        if (_state == STOPPED)
            return;
        changeState(STOPPING);
        if (_trayManager != null)
            _trayManager.stopManager();
        changeState(STOPPED);
    }

    /**
     * <p>Current router state.
     *
     * @since 0.9.26
     */
    public synchronized ClientAppState getState() {
        return _state;
    }

    /**
     * <p>Name of the managed app.
     *
     * @since 0.9.26
     */
    public String getName() {
        return "desktopgui";
    }

    /**
     * <p>Display name of the managed app.
     *
     * @since 0.9.26
     */
    public String getDisplayName() {
        return "Desktop GUI";
    }

    /////// end ClientApp methods

    /**
     * <p>Update the tray on a router state change.
     *
     * @param state the new client state to show in the tray
     * @since 0.9.26
     */
    private void changeState(ClientAppState state) {
        changeState(state, null, null);
    }

    /**
     * <p>Update the tray with a state change message.
     *
     * @param state the new client state, recorded and passed to the tray manager
     * @param msg an optional message describing the change, null if none
     * @param e an optional exception to log with the change, null if none
     * @since 0.9.26
     */
    private synchronized void changeState(ClientAppState state, String msg, Exception e) {
        _state = state;
        if (_mgr != null)
            _mgr.notify(this, state, msg, e);
        if (_context == null) {
            if (msg != null)
                log.log(Log.WARN, state + ": " + msg);
            if (e != null)
                log.log(Log.WARN, "Error in state change", e);
        }
    }
}
