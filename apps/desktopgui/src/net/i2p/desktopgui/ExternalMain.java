package net.i2p.desktopgui;

import java.awt.Image;
import java.awt.SystemTray;
import java.awt.Toolkit;
import java.io.File;
import java.lang.reflect.Method;
import java.net.URL;
import javax.swing.SwingUtilities;
import net.i2p.I2PAppContext;
import net.i2p.app.ClientApp;
import net.i2p.app.ClientAppManager;
import net.i2p.app.ClientAppState;
import net.i2p.app.NotificationService;
import net.i2p.util.Log;
import net.i2p.util.SystemVersion;

/**
 * <p>Simplified main class for App Context only, requiring only {@code i2p.jar}.
 * Provides basic system tray functionality without {@code router.jar} dependency.
 * Uses ExternalTrayManager for limited I2P management capabilities.
 *
 * @since 0.9.54
 */
public class ExternalMain implements ClientApp, NotificationService {

    /** <p>The application context. */
    private final I2PAppContext _appContext;
    /** <p>Runs the client apps the tray shows. */
    private final ClientAppManager _mgr;
    /** <p>Logger for this class. */
    private final Log log;
    /** <p>The tray icon and its menu. */
    private TrayManager _trayManager;

    /** <p>Property asking for the Swing tray instead of the native one. */
    private static final String PROP_SWING = "desktopgui.swing";

    /**
     * <p>Create a new ExternalMain with the specified context and manager.
     *
     * @param ctx the I2P application context
     * @param mgr the client application manager
     * @param args command line arguments (unused)
     */
    public ExternalMain(I2PAppContext ctx, ClientAppManager mgr, String[] args) {
        _appContext = ctx;
        _mgr = mgr;
        log = _appContext.logManager().getLog(ExternalMain.class);
    }

    /**
     * <p>Create a new ExternalMain using the global context.
     */
    public ExternalMain() {
        _appContext = I2PAppContext.getGlobalContext();
        _mgr = _appContext.clientAppManager();
        log = _appContext.logManager().getLog(ExternalMain.class);
    }

    /**
     * <p>Main entry point for the external desktop GUI application.
     *
     * @param args command line arguments (unused)
     */
    public static void main(String[] args) {
        // early check so we can bail out when started via CLI
        if (!SystemTray.isSupported()) {
            I2PAppContext ctx = I2PAppContext.getGlobalContext();
            ctx.logManager().getLog(ExternalMain.class).error("SystemTray not supported");
            return;
        }
        ExternalMain main = new ExternalMain();
        main.beginStartup();
    }

    /**
     * <p>Start the tray icon code (loads tray icon in the tray area).
     *
     * @throws Exception on startup error, including systray not supported
     */
    private synchronized void startUp() throws Exception {
        boolean useSwingDefault = !(SystemVersion.isWindows() || SystemVersion.isMac());
        boolean useSwing = _appContext.getProperty(PROP_SWING, useSwingDefault);
        _trayManager = new ExternalTrayManager(_appContext, useSwing);
        _trayManager.startManager();
        if (_mgr != null)
            _mgr.register(this);
    }

    /**
     * <p>Main method launching the application.
     */
    private void beginStartup() {
        String headless = System.getProperty("java.awt.headless");
        boolean isHeadless = Boolean.parseBoolean(headless);
        if (isHeadless) {
            if (log.shouldWarn())
                log.warn("Headless environment: not starting desktopgui!");
            return;
        }
        if (SystemVersion.isMac())
            setMacTrayIcon();
        launchForeverLoop();

        // We'll be doing GUI work, so let's stay in the event dispatcher thread.
        SwingUtilities.invokeLater(new Runnable() {
            @Override
            public void run() {
                try {
                    startUp();
                } catch(Exception e) {
                    log.error("Failed while running desktopgui!", e);
                }

            }

        });
    }

    /**
     * <p>Unless we do this, when we start DesktopGUI we get a Java coffee cup
     * in the tray. The icon is set by reflection, so there is no compile or
     * runtime dependency on the macOS-only eawt classes; every failure is
     * logged and otherwise ignored, since this is cosmetic.
     *
     * This is the canonical documentation of the macOS integration:
     * {@link Main} has a copy of this method. The dock menu, dock icon
     * bounce and application Quit handling are not supported, and no code
     * for them exists.
     *
     * Based on code from https://gist.github.com/bchapuis/1562406 , no apparent license.
     * See also https://stackoverflow.com/questions/6006173/how-do-you-change-the-dock-icon-of-a-java-program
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
     * @param source ignored; the tray message takes no source
     * @param category ignored; the tray message takes no category
     * @param priority the Log.WARN-style level mapped to the tray message type
     * @param title for the popup, translated
     * @param message the popup body text, translated
     * @param path ignored; the tray popup takes no icon path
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

    @Override
    public synchronized void startup() {
        beginStartup();
    }

    @Override
    public synchronized void shutdown(String[] args) {
        if (_trayManager != null)
            _trayManager.stopManager();
    }

    @Override
    public ClientAppState getState() {
        return ClientAppState.INITIALIZED;
    }

    @Override
    public String getName() {
        return "desktopgui";
    }

    @Override
    public String getDisplayName() {
        return "Desktop GUI";
    }

    /////// end ClientApp methods
}
