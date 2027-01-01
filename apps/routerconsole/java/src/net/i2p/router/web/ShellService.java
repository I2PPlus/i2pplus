/*
 * I2P - An anonymous, secure, and fully-distributed communication network.
 *
 * ShellService.java
 * 2021 The I2P Project
 * http://www.geti2p.net
 * This code is public domain.
 */

package net.i2p.router.web;

import java.io.File;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.regex.Pattern;
import net.i2p.I2PAppContext;
import net.i2p.app.ClientApp;
import net.i2p.app.ClientAppManager;
import net.i2p.app.ClientAppState;
import net.i2p.util.Log;
import net.i2p.util.SystemVersion;

/**
 * <p>Alternative to ShellCommand for plugins based on ProcessBuilder, which
 * manages
 * a process and keeps track of it's state by maintaining a Process object.
 * <p>
 * Keeps track of the process, and reports start/stop status correctly
 * on configplugins. When running a ShellService from a {@code clients.config} file,
 * the user MUST pass -shellservice.name in the args field in {@code clients.config}
 * to override the plugin name. The name passed to -shellservice.name should
 * be unique to avoid causing issues.
 * (https://i2pgit.org/i2p-hackers/i2p.i2p/-/merge_requests/39#note_4234)
 * -shellservice.displayName is optional and configures the name of the plugin
 * which is shown on the console. In most cases, the -shellservice.name must be
 * the same as the plugin name in order for the $PLUGIN field in {@code clients.config}
 * to match the expected value. If this is not the case, i.e.
 * (-shellservice.name != plugin.name), you must not use $PLUGIN in your
 * {@code clients.config} file.
 * <p>
 * The recommended way to use this tool is to manage a single forked
 * app/process,
 * with a single ShellService, in a single plugin.
 * <p>
 * When you are writing your {@code clients.config} file, please take note that $PLUGIN
 * will be derived from the `shellservice.name` field in the config file args.
 * <p>
 * Works on Windows, OSX, and Linux.
 *
 * @since 1.6.0/0.9.52, moved from net.i2p.app in 0.9.53
 */
public class ShellService implements ClientApp {
    /** <p>Option naming the service internally. */
    private static final String NAME_OPTION = "-shellservice.name";
    /** <p>Option naming the service for display. */
    private static final String DISPLAY_NAME_OPTION = "-shellservice.displayname";
    /** <p>Directory the command is looked up in. */
    private static final String PLUGIN_DIR = "plugins";
    /** <p>Splits a command line argument on the equals sign. */
    private static final Pattern EQUALS_SPLIT = Pattern.compile("=");
    /** <p>The name a shell service takes when its argument list gives none. */
    private static final String DEFAULT_NAME = "unnamedClient";

    /** <p>Logger for the shell service. */
    private final Log _log;
    /** <p>Builder launching the external command. */
    private final ProcessBuilder _pb;
    /** <p>The app context. */
    private final I2PAppContext _context;
    /** <p>The manager notified of the state changes. */
    private final ClientAppManager _cmgr;
    /** <p>The command line being run. */
    private final String _commandPath;
    /** <p>File the command's errors are written to. */
    private final File _errorLog;
    /** <p>File the command's output is written to. */
    private final File _outputLog;

    /** <p>Current state of the service. */
    private ClientAppState _state = ClientAppState.UNINITIALIZED;

    /** <p>Internal name of the service. */
    private volatile String name = DEFAULT_NAME;
    /** <p>Name of the service shown in the console. */
    private volatile String displayName = DEFAULT_NAME;

    /** <p>The running process, while started. */
    private Process _p;

    /**
     * <p>
     * Creates a ShellService from command-line args, validating the executable and setting up log files.
     *
     * @param context the application context supplying the log manager
     * @param listener the client app manager to notify of this app's state changes
     * @param args the command line arguments: the executable path first, then the
     *             arguments to pass to that executable
     */
    public ShellService(I2PAppContext context, ClientAppManager listener, String[] args) {
        _context = context;
        _cmgr = listener;
        _log = context.logManager().getLog(ShellService.class);

        ShellArgs parsed = trimArgs(args, _log);
        name = parsed.name;
        displayName = parsed.displayName;

        if (_log.shouldDebug()) {
            _log.debug("ShellService: Process: " + parsed.procArgs.toString());
            _log.debug("ShellService: Name: " + this.getName() + ", DisplayName: " + this.getDisplayName());
        }

        if (parsed.procArgs.isEmpty()) {
            if (_log.shouldError())
                _log.error("Shell service names no command -> Not started * Name: " + name +
                           "\n* Args: " + Arrays.toString(args));
            throw new IllegalArgumentException("ShellService: no command in args " + Arrays.toString(args));
        }

        _commandPath = parsed.procArgs.get(0);

        File exe = new File(_commandPath);
        if (!exe.exists()) {
            if (_log.shouldError())
                _log.error("Command does not exist -> Not started" +
                           "\n* Command: " + _commandPath);
            throw new RuntimeException("Command does not exist: " + _commandPath);
        }
        if (!exe.canExecute()) {
            if (_log.shouldWarn())
                _log.warn("Command is not executable -> Marking it executable" +
                          "\n* Command: " + _commandPath);
            exe.setExecutable(true);
        }

        _pb = new ProcessBuilder(parsed.procArgs);

        if (_log.shouldDebug())
            _log.debug("ShellService: ProcessBuilder: " + _pb.command().toString() + " is built");

        String tmp_name = this.getName();
        File pluginDir = new File(_context.getConfigDir(), PLUGIN_DIR + '/' + tmp_name);
        if (!pluginDir.exists()){
            pluginDir = new File(_context.getConfigDir(), PLUGIN_DIR + '/' + tmp_name+"-"+SystemVersion.getOS()+"-"+SystemVersion.getArch());
            if (!pluginDir.exists()) {
                pluginDir = new File(_context.getConfigDir(), PLUGIN_DIR + '/' + tmp_name+"-"+SystemVersion.getOS());
                if (!pluginDir.exists()) {
                    throw new RuntimeException("Plugin directory does not exist: " + pluginDir.getAbsolutePath());
                } else {
                    this.name = tmp_name+"-"+SystemVersion.getOS();
                    if (_log.shouldDebug())
                        _log.debug("ShellService: Plugin name revised to match directory: " + this.getName());
                }
            } else {
                this.name = tmp_name+"-"+SystemVersion.getOS()+"-"+SystemVersion.getArch();
                if (_log.shouldDebug())
                    _log.debug("ShellService: Plugin name revised to match directory: " + this.getName());
            }
        }

        _errorLog = new File(pluginDir, "error.log");
        _outputLog = new File(pluginDir, "output.log");
        _pb.redirectOutput(_outputLog);
        _pb.redirectError(_errorLog);
        if (_log.shouldDebug())
            _log.debug("ShellService: Logs: " + _errorLog.getAbsolutePath() + ", " + _outputLog.getAbsolutePath());

        _pb.directory(pluginDir);
        if (_log.shouldDebug())
            _log.debug("ShellService: ProcessBuilder: " + _pb.directory() + " is set");
        changeState(ClientAppState.INITIALIZED, "ShellService: " + getName() + " setup and initialized");
    }

    /**
     * <p>Extract the app process arguments, filtering out -shellservice options.
     *
     * <p>An option sitting in the last position has no value to take, so it is logged
     * and dropped rather than read off the end of the array, and a list that ends up
     * holding no command is reported by the caller with the arguments that produced
     * it — not as an index exception from a plugin's constructor.
     *
     * @param args raw command-line arguments
     * @param log logger for a dropped option, may be null
     * @return the parsed command, name and display name, never null
     */
    static ShellArgs trimArgs(String[] args, Log log) {
        ArrayList<String> newargs = new ArrayList<>();
        String name = DEFAULT_NAME;
        String displayName = null;
        for (int i = 0; i < args.length; i++) {
            if (args[i].startsWith(NAME_OPTION)) {
                if (args[i].contains("=")) {
                    name = EQUALS_SPLIT.split(args[i])[1];
                } else if (i + 1 < args.length) {
                    name = args[++i];
                } else if (log != null) {
                    if (log.shouldWarn())
                        log.warn("Shell service option has no value -> Ignored * Option: " + args[i]);
                }
            } else if (args[i].startsWith(DISPLAY_NAME_OPTION)) {
                if (args[i].contains("=")) {
                    displayName = EQUALS_SPLIT.split(args[i])[1];
                } else if (i + 1 < args.length) {
                    displayName = args[++i];
                } else if (log != null) {
                    if (log.shouldWarn())
                        log.warn("Shell service option has no value -> Ignored * Option: " + args[i]);
                }
            } else {
                if (log != null && log.shouldDebug())
                    log.debug("Adding arg: " + args[i]);
                newargs.add(args[i]);
            }
        }
        if (displayName == null)
            displayName = name;
        return new ShellArgs(newargs, name, displayName);
    }

    /**
     * <p>What one shell-service argument list resolves to: the command and its
     * arguments, and the two display options. Built by {@link #trimArgs(String[], Log)}
     * as a separate type so the parsing is testable without a context, a plugin
     * directory or a process.
     *
     * @since 0.9.72+
     */
    static class ShellArgs {
        /** <p>The command first, then its arguments; empty when the list held only options. */
        final List<String> procArgs;
        /** <p>The internal name, {@code unnamedClient} when the list gave none. */
        final String name;
        /** <p>The name shown in the console, falling back to {@link #name}. */
        final String displayName;

        /**
         * <p>One parsed argument list.
         *
         * @param procArgs the command and its arguments, never null
         * @param name the internal name, never null
         * @param displayName the display name, never null
         */
        ShellArgs(List<String> procArgs, String name, String displayName) {
            this.procArgs = procArgs;
            this.name = name;
            this.displayName = displayName;
        }
    }

    /**
     * <p>Changes the app state and notifies listeners.
     *
     * @param newState the new state
     * @param message the message for the listeners
     * @param ex the exception, null if none
     */
    private synchronized void changeState(ClientAppState newState, String message, Exception ex) {
        if (_state != newState) {
            _state = newState;
            _cmgr.notify(this, newState, message, ex);
        }
    }

    /**
     * <p>Changes the app state and notifies listeners.
     *
     * @param newState the new state
     * @param message the message for the listeners
     */
    private synchronized void changeState(ClientAppState newState, String message) {
        changeState(newState, message, null);
    }

    /**
     * <p>Determine if a ShellService corresponding to the wrapped application
     * has been started yet. If it hasn't, attempt to start the process and
     * notify the router that it has been started.
     */
    @Override
    public synchronized void startup() throws Throwable {
        File exe = new File(_commandPath);
        if (!exe.exists()) {
            if (_log.shouldError())
                _log.error("Command does not exist -> Not started" +
                           "\n* Command: " + _commandPath);
            throw new RuntimeException("Command does not exist: " + _commandPath);
        }
        if (!exe.canExecute()) {
            if (_log.shouldWarn())
                _log.warn("Command is not executable -> Marking it executable" +
                          "\n* Command: " + _commandPath);
            exe.setExecutable(true);
        }
        if (getName().equals("unnamedClient")) {
            if (_log.shouldWarn())
                _log.warn("Service has no name -> Not started");
            return;
        }
        changeState(ClientAppState.STARTING, "ShellService: " + getName() + " starting");
        boolean start = isProcessStopped();
        if (start) {
            _p = _pb.start();
            if (!_p.isAlive() && _log.shouldError())
                _log.error("ShellService process died -> Command: " + _pb.command()
                           + " * Exit value: " + _p.exitValue());
            if (_log.shouldDebug())
                _log.debug("ShellService: Started " + getName() + "process");
        }
        if (_p.isAlive())
            changeState(ClientAppState.RUNNING, "ShellService: " + getName() + " started");
        boolean reg = _cmgr.register(this);
        if (reg) {
            if (_log.shouldDebug())
                _log.debug("ShellService: " + getName() + " registered with the router");
        } else {
            if (_log.shouldWarn())
                _log.warn("Cannot register with the router -> Not started" +
                          "\n* Service: " + getName());
            _cmgr.unregister(this);
            _cmgr.register(this);
        }
        return;
    }

    /**
     * <p>Determine if the process running or not.
     *
     * @return {@code true} if the Process is NOT running, {@code false} if the
     *         Process is
     *         running
     */
    public boolean isProcessStopped() {
        return !isProcessRunning();
    }

    /**
     * <p>Determine if the process running or not.
     *
     * @return {@code true} if the Process is running, {@code false} if the Process
     *         is
     *         not running
     */
    public boolean isProcessRunning() {
        if (_p == null)
            return false;
        if (_log.shouldDebug())
            _log.debug("ShellService: Checking process status " + getName() + _p.isAlive());
        return _p.isAlive();
    }

    /**
     * <p>Shut down the process by calling {@code Process.destroy()}.
     *
     * @param args generally null but could be stopArgs from {@code clients.config}
     */
    @Override
    public synchronized void shutdown(String[] args) throws Throwable {
        if (getName().equals("unnamedClient")) {
            if (_log.shouldWarn())
                _log.warn("Service has no name -> Not shutting down");
            return;
        }
        changeState(ClientAppState.STOPPING, "ShellService: " + getName() + " stopping");
        if (_p != null) {
            if (_log.shouldDebug())
                _log.debug("ShellService: Stopping -> Destroying the process started with ShellService " + getName());
            _p.destroy();
        }
        changeState(ClientAppState.STOPPED, "ShellService: " + getName() + " stopped");
        _cmgr.unregister(this);
    }

    /**
     * <p>Query the state of managed process and determine if it is running
     * or not. Convert to corresponding ClientAppState and return the correct
     * value.
     *
     * @return non-null
     */
    @Override
    public ClientAppState getState() {
        if (!isProcessRunning()) {
            if (_log.shouldDebug())
                _log.debug("ShellService: Process is not running " + getName());
            changeState(ClientAppState.STOPPED, "ShellService: " + getName() + " stopped");
            _cmgr.unregister(this);
        }
        return _state;
    }

    /**
     * <p>The generic name of the ClientApp, used for registration,
     * e.g. "console". Do not translate. Has a special use in the context of
     * ShellService, must match the plugin name.
     *
     * @return non-null
     */
    @Override
    public String getName() {
        return name;
    }

    /**
     * <p>The display name of the ClientApp, used in user interfaces.
     * The app must translate.
     *
     * @return non-null
     */
    @Override
    public String getDisplayName() {
        return displayName;
    }

}
