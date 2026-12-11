/*
 * I2P - An anonymous, secure, and fully-distributed communication network.
 *
 * UrlLauncher.java
 * 2004 The I2P Project
 * http://www.i2p.net
 * This code is public domain.
 */

package net.i2p.apps.systray;

import static net.i2p.app.ClientAppState.*;

import java.io.IOException;
import java.net.InetSocketAddress;
import java.net.MalformedURLException;
import java.net.Socket;
import java.net.SocketAddress;
import java.net.URI;
import java.net.URISyntaxException;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Locale;
import java.util.Scanner;
import net.i2p.I2PAppContext;
import net.i2p.app.*;
import net.i2p.util.I2PAppThread;
import net.i2p.util.Log;
import net.i2p.util.ShellCommand;
import net.i2p.util.SystemVersion;

/**
 * <p>A quick and simple multi-platform URL launcher. It attempts to launch the
 * default browser for the host platform first, then popular third-party
 * browsers if that was not successful.</p>
 * <p>Handles Galeon, Internet Explorer, Falkon, Konqueror, Links, Lynx, Mozilla, Mozilla
 * Firefox, Netscape, Opera, and Safari.</p>
 */
public class UrlLauncher implements ClientApp {

    /** <p>Helper running the browser command. */
    private final ShellCommand _shellCommand;
    /** <p>Current state of the launcher. */
    private volatile ClientAppState _state;
    /** <p>The app context. */
    private final I2PAppContext _context;
    /** <p>The manager notified of the state changes. */
    private final ClientAppManager _mgr;
    /** <p>The command line arguments given. */
    private final String[] _args;
    /** <p>Logger for the URL launcher. */
    private final Log _log;

    /** <p>Time between the console readiness checks. */
    private static final int WAIT_TIME = 5*1000;
    /** <p>Longest wait for the console to come up. */
    private static final int MAX_WAIT_TIME = 5*60*1000;
    /** <p>Most readiness checks before giving up. */
    private static final int MAX_TRIES = 99;
    /** <p>Name the launcher registers with the manager. */
    private static final String REGISTERED_NAME = "UrlLauncher";
    /** <p>Config key of the browser command. */
    private static final String PROP_BROWSER = "routerconsole.browser";
    /** <p>True when running as a system service. */
    private static final boolean IS_SERVICE = SystemVersion.isService();

    /**
     * <p>Browsers to try IN-ORDER.
     */
    private static final String[] BROWSERS = {
            // This debian script tries everything in $BROWSER, then gnome-www-browser and x-www-browser
            // if X is running and www-browser otherwise. Those point to the user's preferred
            // browser using the update-alternatives system.
            "sensible-browser",
            // another one that opens a preferred browser
            "xdg-open",
            // Try x-www-browser directly
            "x-www-browser",
            // general graphical browsers
            "defaultbrowser",  // puppy linux
            "firefox",
            "opera -newpage",
            "falkon",
            "chromium-browser",
            "microsoft-edge",
            "mozilla",
            "netscape",
            "konqueror",
            "galeon",
            // Text Mode Browsers only below here
            "www-browser",
            "links",
            "lynx"
    };

    /**
     * <p>ClientApp constructor used from {@code clients.config}.
     *
     * @param context the router context supplying the console URL used when args is empty
     * @param mgr null OK
     * @param args URL in args[0] or null args for router console
     * @since 0.9.18
     */
    public UrlLauncher(I2PAppContext context, ClientAppManager mgr, String[] args) {
        _state = UNINITIALIZED;
        _context = context;
        _log = _context.logManager().getLog(UrlLauncher.class);
        _mgr = mgr;
        if (args == null || args.length <= 0)
            args = new String[] { context.portMapper().getConsoleURL() };
        _args = args;
        _shellCommand = new ShellCommand();
        _state = INITIALIZED;
    }

    /**
     * <p>Constructor from SysTray.
     *
     * @since 0.9.18
     */
    public UrlLauncher() {
        _state = UNINITIALIZED;
        _context = I2PAppContext.getGlobalContext();
        _log = _context.logManager().getLog(UrlLauncher.class);
        _mgr = null;
        _args = null;
        _shellCommand = new ShellCommand();
        _state = INITIALIZED;
    }

    /**
     * <p>Prevent bad user experience by waiting for the server to be there
     * before launching the browser.
     *
     * @param urlString the URL to probe, host and port are used for the socket
     * @return true once the socket connects, false if the retries run out or
     *         the URL cannot be parsed
     */
    private static boolean waitForServer(String urlString) {
        URI url;
        try {
            url = new URI(urlString);
        } catch (URISyntaxException e) {
            return false;
        }
        String host = url.getHost();
        int port = url.getPort();
        if (port <= 0) {
            port = "https".equals(url.getScheme()) ? 443 : 80;
        }
        SocketAddress sa;
        try {
            sa = new InetSocketAddress(host, port);
        } catch (IllegalArgumentException iae) {
            return false;
        }
        long done = System.currentTimeMillis() + MAX_WAIT_TIME;
        for (int i = 0; i < MAX_TRIES; i++) {
            try {
                Socket test = null;
                try {
                    test = new Socket();
                    // this will usually fail right away if it's going to fail since it's local
                    test.connect(sa, WAIT_TIME);
                    // it worked
                } finally {
                    if (test != null) try { test.close(); } catch (IOException ioe) { /* ignored */ }
                }
                // Jetty 6 seems to start the Connector before the
                // webapp is completely ready
                try {
                   Thread.sleep((long) 2*1000);
                } catch (InterruptedException ie) { /* ignored */ }
                return true;
            } catch (IOException e) { /* ignored */ }
            if (System.currentTimeMillis() > done)
                break;
            try {
                Thread.sleep(WAIT_TIME);
            } catch (InterruptedException ie) { /* ignored */ }
        }
        return false;
    }

    /**
     * <p>Obtains the default browser for the Windows platform, which by now should
     * be Edgium in the worst-case scenario but in case it isn't, we can use this
     * function to figure it out. It can find:
     * <ol>
     * <li>The current user's HTTPS default browser if they configured it to be
     * non-default</li>
     * <li>The current user's HTTP default browser if they configured it to be
     * non-default</li>
     * <li>Edgium if it's available</li>
     * <li>iexplore if it's not</li>
     * </ol>
     * and it will return the first one we find in exactly that order.
     *
     * Adapted from:
     * https://stackoverflow.com/questions/15852885/me...
     *
     * @param url containing full scheme, i.e. http://127.0.0.1:7657
     * @return path to command[0] and target URL[1] to the default browser ready for execution, non-null
     */
    private String getDefaultWindowsBrowser(String url) {
        String defaultBrowser;
        String key;
        if (url.startsWith("https://")){
            // User-Configured HTTPS Browser
            key = "HKEY_CURRENT_USER\\SOFTWARE\\Microsoft\\Windows\\Shell\\Associations\\URLAssociations\\https\\UserChoice";
        } else {
            // User-Configure HTTP Browser
            key = "HKEY_CURRENT_USER\\SOFTWARE\\Microsoft\\Windows\\Shell\\Associations\\URLAssociations\\http\\UserChoice";
        }
        defaultBrowser = getDefaultOutOfRegistry(key);
        if (defaultBrowser != null)
            return defaultBrowser;
        // MSEdge on pretty much everything after Windows 7
        key = "HKEY_CLASSES_ROOT\\MSEdgeHTM\\shell\\open\\command";
        defaultBrowser = getDefaultOutOfRegistry(key);
        if (defaultBrowser != null)
            return defaultBrowser;
        // iexplore usually, depends on the Windows, sometimes Edge
        key = "HKEY_CLASSES_ROOT\\http\\shell\\open\\command";
        defaultBrowser = getDefaultOutOfRegistry(key);
        if (defaultBrowser != null)
            return defaultBrowser;
        return "C:\\Program Files\\Internet Explorer\\iexplore.exe";
    }

    /**
     * <p>Obtains a value matching a key contained in the windows registry at a path
     * represented by hkeyquery.
     *
     * @param hkeyquery registry entry to ask for.
     * @param key key to retrieve value from
     * @return either a registry "Default" value or null if one does not exist/is empty
     */
    private String registryQuery(String hkeyquery, String key) {
        try {
            // Get registry where we find the default browser
            String[] cmd = {"REG", "QUERY", hkeyquery};
            Process process = Runtime.getRuntime().exec(cmd);
            try (Scanner kb = new Scanner(process.getInputStream(), StandardCharsets.UTF_8.name())) {
                while (kb.hasNextLine()) {
                    String line = kb.nextLine().trim();
                    if (line.startsWith(key)) {
                        String[] splitLine = line.split("  ");
                        String finalValue = splitLine[splitLine.length - 1].trim();
                        if (!finalValue.isEmpty()) {
                            return finalValue;
                        }
                    }
                }
            } finally {
                process.destroy();
            }
        } catch (Exception e) {
            if (_log.shouldError())
                _log.error(hkeyquery, e);
        }
        return null;
    }

    /**
     * <p>If following a query back to the Default value doesn't work, what we
     * have is a "ProgID", registered under \HKEY_CLASSES_ROOT\%ProgId% with a
     * \shell\open\command entry whose value contains the command it needs.
     * Takes a registry query in the same format as getDefaultOutOfRegistry
     * but follows the ProgID instead of the default entry.
     *
     * @param hkeyquery the registry query in the same format as
     *                  getDefaultOutOfRegistry, whose ProgID entry is followed
     * @return the command required to run the application referenced in hkeyquery, or null
     */
    private String followUserConfiguredBrowserToCommand(String hkeyquery) {
        String progIdValue = registryQuery(hkeyquery,"ProgId");
        return followProgIdToCommand(progIdValue);
    }

    /**
     * <p>Cross-references a progId obtained by followUserConfiguredBrowserToCommand against
     * HKEY_CLASSES_ROOT\%ProgId%\shell\open\command, which holds the value of the command
     * which we need to run to launch the default browser.
     *
     * @param progid the ProgID obtained by
     *               followUserConfiguredBrowserToCommand, interpolated into the
     *               registry path
     * @return the command required to run the application referenced in hkeyquery, or null
     */
    private String followProgIdToCommand(String progid) {
        String hkeyquery = "HKEY_CLASSES_ROOT\\"+progid+"\\shell\\open\\command";
        String finalValue = registryQuery(hkeyquery, "(Default)");
        if (finalValue != null && !finalValue.isEmpty()) {
            return finalValue;
        }
        return null;
    }

    /**
     * <p>Obtains a default browsing command out of the Windows registry.
     *
     * @param hkeyquery registry entry to ask for.
     * @return either a registry "Default" value or null if one does not exist/is empty
     */
    private String getDefaultOutOfRegistry(String hkeyquery) {
        String defaultValue = registryQuery(hkeyquery, "Default");
        if (defaultValue != null && !defaultValue.isEmpty()) {
            return defaultValue;
        } else {
            defaultValue = followUserConfiguredBrowserToCommand(hkeyquery);
            if (defaultValue != null && !defaultValue.isEmpty()) {
                return defaultValue;
            }
        }
        return null;
    }

    /**
     * <p>Discovers the operating system the installer is running under and tries
     * to launch the given URL using the default browser for that platform; if
     * unsuccessful, an attempt is made to launch the URL using the most common
     * browsers.
     *
     * As of 0.9.46, fails immediately if JVM is a Windows or Linux Service.
     *
     * BLOCKING. This repeatedly probes the server port at the given url
     * until it is apparently ready.
     *
     * @param  url The URL to open.
     * @return     <code>true</code> if the operation was successful, otherwise
     *             <code>false</code>.
     */
    public boolean openUrl(String url) {
        if (IS_SERVICE)
            return false;
        if (_log.shouldDebug()) _log.debug("Waiting for Router Console initialization before launching browser...");
        waitForServer(url);        if (validateUrlFormat(url)) {
            String cbrowser = _context.getProperty(PROP_BROWSER);
            if (cbrowser != null) {
                return openUrl(url, cbrowser);
            }
            if (SystemVersion.isMac()) {
                String osName = System.getProperty("os.name");
                if (osName.toLowerCase(Locale.US).startsWith("mac os x")) {
                    String[] args = new String[] { "open", url };
                    if (_log.shouldDebug()) _log.debug("Execute: " + Arrays.toString(args));
                    if (_shellCommand.executeSilentAndWaitTimed(args, 5))
                        return true;
                } else {
                    return false;
                }
                String[] args = new String[] { "iexplore", url };
                if (_log.shouldDebug()) _log.debug("Execute: " + Arrays.toString(args));
                if (_shellCommand.executeSilentAndWaitTimed(args, 5))
                    return true;
            } else if (SystemVersion.isWindows()) {
                String[] browserString  = new String[] { "C:\\Program Files\\Internet Explorer\\iexplore.exe", "-nohome", url };
                String line = getDefaultWindowsBrowser(url);
                String[] aarg = parseArgs(line, url);
                if (aarg.length > 0) {
                    browserString = aarg;
                }
                if (_log.shouldDebug()) _log.debug("Execute: " + Arrays.toString(browserString));
                if (_shellCommand.executeSilentAndWaitTimed(browserString, 5))
                    return true;
                if (_log.shouldInfo()) _log.info("Failed: " + Arrays.toString(browserString));
            } else {
                // fall through
            }
            String[] args = new String[2];
            args[1] = url;
            for (int i = 0; i < BROWSERS.length; i++) {
                args[0] = BROWSERS[i];
                if (_log.shouldDebug()) _log.debug("Execute: " + Arrays.toString(args));
                if (_shellCommand.executeSilentAndWaitTimed(args, 5))
                    return true;
                if (_log.shouldInfo()) _log.info("Failed: " + Arrays.toString(args));
            }
        }
        return false;
    }

    /**
     * <p>Opens the given URL with the given browser.
     * As of 0.9.38, the browser parameter will be parsed into arguments
     * separated by spaces or tabs.
     * %1, if present, will be replaced with the url.
     * Arguments may be surrounded by single or double quotes if
     * they contain spaces or tabs.
     * There is no mechanism to escape quotes or other chars with backslashes.
     *
     * BLOCKING. However, this does NOT probe the server port to see if it is ready.
     *
     * @param  url     The URL to open.
     * @param  browser The browser to use. See above for quoting rules.
     * @return         <code>true</code> if the operation was successful,
     *                 otherwise <code>false</code>.
     */
    public boolean openUrl(String url, String browser) {
        if (IS_SERVICE)
            return false;
        waitForServer(url);
        if (validateUrlFormat(url)) {
            String[] args = parseArgs(browser, url);
            if (args.length > 0) {
                if (_log.shouldDebug()) _log.debug("Execute: " + Arrays.toString(args));
                if (_shellCommand.executeSilentAndWaitTimed(args, 5))
                    return true;
            }
        }
        return false;
    }

    /**
     * <p>Parse args into arguments
     * separated by spaces or tabs.
     * %1, if present, will be replaced with the url,
     * otherwise it will be added as the last argument.
     * Arguments may be surrounded by single or double quotes if
     * they contain spaces or tabs.
     * There is no mechanism to escape quotes or other chars with backslashes.
     * Adapted from i2ptunnel SSLHelper.
     *
     * @param args the command line template to parse, non-null
     * @param url the URL substituted for %1, or appended if no %1 is present
     * @return the parsed argument array with the URL substituted
     * @since 0.9.38
     */
    private static String[] parseArgs(String args, String url) {
        List<String> argList = new ArrayList<>(4);
        StringBuilder buf = new StringBuilder(32);
        boolean isQuoted = false;
        for (int j = 0; j < args.length(); j++) {
            char c = args.charAt(j);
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
        if (argList.isEmpty())
            return new String[] {};
        boolean foundpct = false;
        // replace %1 with the url
        for (int i = 0; i < argList.size(); i++) {
            String arg = argList.get(i);
            if (arg.contains("%1")) {
                argList.set(i, arg.replace("%1", url));
                foundpct = true;
            }
        }
        // add url if no %1
        if (!foundpct)
            argList.add(url);
        return argList.toArray(new String[argList.size()]);
    }

    /**
     * <p>Checks whether a URL is safe to open.
     *
     * @param urlString the URL to check
     * @return true if the format is acceptable
     */
    private static boolean validateUrlFormat(String urlString) {
         try {
            // just to check validity
            new URI(urlString);
        } catch (URISyntaxException e) {
            return false;
        }
        return true;
    }

    /**
     * <p>ClientApp interface
     * As of 0.9.46, stops immediately if JVM is a Windows or Linux Service.
     *
     * @since 0.9.18
     */
    @Override
    public void startup() {
        if (IS_SERVICE) {
            // not START_FAILED so manager doesn't log CRIT
            changeState(STOPPED);
            return;
        }
        String url = _args[0];
        if (!validateUrlFormat(url)) {
            changeState(START_FAILED, new MalformedURLException("Bad url: " + url));
            return;
        }
        changeState(STARTING);
        Thread t = new I2PAppThread(new Runner(), "UrlLauncher", true);
        t.start();
    }

    /** <p>Thread waiting for the console then opening it. */
    private class Runner implements Runnable {
        /** <p>Opens a URL in the user's browser. */
        private Runner() {}
        @Override
        public void run() {
            changeState(RUNNING);
            String url = _args[0];
            openUrl(url);
            changeState(STOPPED);
        }
    }

    /**
     * <p>ClientApp interface.
     * @return the tracked application state
     * @since 0.9.18
     */
    @Override
    public ClientAppState getState() {
        return _state;
    }

    /**
     * <p>ClientApp interface.
     * @return the name this application registers with the router, always {@code UrlLauncher}
     * @since 0.9.18
     */
    @Override
    public String getName() {
        return REGISTERED_NAME;
    }

    /**
     * <p>ClientApp interface.
     * @return the display name
     * @since 0.9.18
     */
    @Override
    public String getDisplayName() {
        return REGISTERED_NAME + " \"" + _args[0] + '"';
    }

    /**
     * <p>React to a client app state change.
     *
     * @param state the new client app state
     * @since 0.9.18
     */
    private void changeState(ClientAppState state) {
        changeState(state, null);
    }

    /**
     * <p>React to a state change with an error.
     *
     * @param state the new client app state
     * @param e the error that caused the change, null if none
     * @since 0.9.18
     */
    private synchronized void changeState(ClientAppState state, Exception e) {
        _state = state;
        if (_mgr != null)
            _mgr.notify(this, state, null, e);
    }

    /**
     * <p>ClientApp interface.
     * @since 0.9.18
     */
    @Override
    public void shutdown(String[] args) {
        // doesn't really do anything
        changeState(STOPPED);
    }

    /**
     * <p>Obsolete, now uses ClientApp interface.
     * @param args URL(s) to open
     */
    public static void main(String[] args) {
        UrlLauncher launcher = new UrlLauncher();
        if (args.length > 0)
            launcher.openUrl(args[0]);
        else
            launcher.openUrl(I2PAppContext.getGlobalContext().portMapper().getConsoleURL());
    }
}
