package net.i2p.i2pcontrol;
/*
 * Copyright 2010 hottuna (dev@robertfoss.se)
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 * http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */

import static net.i2p.app.ClientAppState.*;

import java.io.BufferedReader;
import java.io.File;
import java.io.IOException;
import java.io.InputStreamReader;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.util.ArrayList;
import java.util.List;
import net.i2p.app.ClientAppManager;
import net.i2p.app.ClientAppState;
import net.i2p.i2pcontrol.security.KeyStoreProvider;
import net.i2p.i2pcontrol.security.SecurityManager;
import net.i2p.i2pcontrol.servlets.JSONRPC2Servlet;
import net.i2p.i2pcontrol.servlets.configuration.ConfigurationManager;
import net.i2p.router.RouterContext;
import net.i2p.router.app.RouterApp;
import net.i2p.util.Log;
import org.json.simple.DeserializationException;
import org.json.simple.Jsoner;

import java.nio.charset.StandardCharsets;
/**
 * <p>This handles the starting and stopping of a ServerSocket
 * from a single static class so it can be called via clients.config.
 *
 * This class is NOT used for the webapp or the HTTP/HTTPS implementation.
 */
public class SocketController implements RouterApp {
    /** <p>The router context, never null. */
    private final RouterContext _context;
    /** <p>The manager that starts the app. */
    private final ClientAppManager _mgr;
    /** <p>Logger for the control socket. */
    private final Log _log;
    /** <p>Directory of the installed plugins. */
    private final String _pluginDir;
    /** <p>The configuration manager used. */
    private final ConfigurationManager _conf;
    /** <p>The key store provider used. */
    private final KeyStoreProvider _ksp;
    /** <p>The security manager used. */
    private final SecurityManager _secMan;
    /** <p>The listening socket, while running. */
    private ServerSocket _server;
    /** <p>The sockets of the connected clients. */
    private final List<Socket> _listeners;
    /** <p>Current state of the app. */
    private ClientAppState _state = UNINITIALIZED;
    /** <p>Allowed hosts config property */
    static final String PROP_ALLOWED_HOSTS = "i2pcontrol.allowedhosts";
    /** <p>Service name of the control port. */
    private static final String SVC_SKT_I2PCONTROL = "skt_i2pcontrol";
    /** <p>Default control socket port. */
    private static final int DEFAULT_PORT = 7640;

    /** <p>Most of a client's request a row shows - that socket takes whatever the client sends. */
    static final int INPUT_LIMIT = Log.segmentBudget("Input: ");

    /**
     * <p>RouterApp (new way)
     *
     * @param ctx the router context supplying the log manager and config directory
     * @param mgr the client app manager notified of state changes, or null when run outside the client app framework
     * @throws IOException declared by the client app instantiation contract, though this constructor body performs no failing I/O
     */
    public SocketController(RouterContext ctx, ClientAppManager mgr) throws IOException {
        _context = ctx;
        _mgr = mgr;
        _log = _context.logManager().getLog(SocketController.class);
        File pluginDir = new File(_context.getKeystoreDir(), "I2PControl");
        _pluginDir = pluginDir.getAbsolutePath();
        _conf = new ConfigurationManager(_context, pluginDir, true);
        _ksp = new KeyStoreProvider(_pluginDir);
        _secMan = new SecurityManager(_context, _ksp, _conf);
        _listeners = new ArrayList<>(4);
        _state = INITIALIZED;
    }


    /** <p>Start the socket server */
    @Override
    public synchronized void startup() {
        changeState(STARTING);
        try {
            start();
            changeState(RUNNING);
        } catch (Exception e) {
            changeState(START_FAILED, "Failed to start", e);
            _log.error("Unable to start socket server", e);
            stop();
        }
    }

    /** <p>Stop the socket server */
    @Override
    public synchronized void shutdown(String[] args) {
        if (_state == STOPPED)
            return;
        changeState(STOPPING);
        stop();
        changeState(STOPPED);
    }

    /**
     * <p>Current state of the managed client app.
     *
     * @return the state of the app
     */
    @Override
    public synchronized ClientAppState getState() {
        return _state;
    }

    /**
     * <p>Unique name of the client app.
     *
     * @return "I2PControl-Socket"
     */
    @Override
    public String getName() {
        return "I2PControl-Socket";
    }

    /**
     * <p>Display name of the client app.
     *
     * @return "I2PControl-Socket"
     */
    @Override
    public String getDisplayName() {
        return "I2PControl-Socket";
    }

    /////// end ClientApp methods

    /**
     * <p>Changes the app state with no result or error.
     *
     * @param state the new state of the client app
     */
    private void changeState(ClientAppState state) {
        changeState(state, null, null);
    }

    /**
     * <p>Changes the app state and notifies listeners.
     *
     * @param state the new state
     * @param msg the message for the listeners
     * @param e the exception, null if none
     */
    private synchronized void changeState(ClientAppState state, String msg, Exception e) {
        _state = state;
        if (_mgr != null)
            _mgr.notify(this, state, msg, e);
        if (_context == null) {
            if (msg != null)
                _log.log(Log.WARN, state + ": " + msg);
            if (e != null)
                _log.log(Log.WARN, "Error in state change", e);
        }
    }

    /**
     * <p>Opens the control socket and accepts clients.
     *
     * @throws Exception if the socket cannot be opened
     */
    private synchronized void start() throws Exception {
        _context.logManager().getLog(JSONRPC2Servlet.class).setMinimumPriority(Log.DEBUG);
        _server = buildServer();
        _context.portMapper().register(SVC_SKT_I2PCONTROL,
                                       _conf.getConf("i2pcontrol.listen.address", "127.0.0.1"),
                                       _conf.getConf("i2pcontrol.listen.port", DEFAULT_PORT));
    }

    /**
     * <p>Builds a new server. Used for changing ports during operation and such.
     *
     * Does NOT start the server. Must call {@link #start()} on the returned server.
     *
     * @return Server - A new server built from current configuration.
     * @throws IOException if the configured listen address cannot be resolved, the configured port is
     *                     already bound, or the configuration file cannot be written back
     */
    public ServerSocket buildServer() throws IOException {
        String address = _conf.getConf("i2pcontrol.listen.address", "127.0.0.1");
        int port = _conf.getConf("i2pcontrol.listen.port", DEFAULT_PORT);
        ServerSocket server = new ServerSocket(port, 0, InetAddress.getByName(address));
        _conf.writeConfFile();
        return server;
    }

    /**
     * <p>Renders what a client sent for a log row, cut to the columns one
     * continuation line carries. This socket accepts whatever the client writes
     * and the handler only discards it, so an unbounded rendering spends the log
     * page on a request that was never going to be handled.
     * <p>
     * Package-visible and static so the bound can be tested without a router.
     *
     * @param o the deserialized request, never null
     * @return its rendering, at most {@link #INPUT_LIMIT} characters, marked with
     *         {@code ...} when it was cut
     * @since 0.9.72+
     */
    static String boundedInput(Object o) {
        return Log.bounded(String.valueOf(o), INPUT_LIMIT);
    }

    /** <p>Handles one connected client. */
    private class Handler implements Runnable {
        /** <p>The client's socket. */
        private final Socket s;

        /**
         * <p>Wraps one accepted socket, whose stream this handler drains.
         *
         * @param skt the client's socket
         */
        public Handler(Socket skt) { s = skt; }

        /**
         * <p>Reads and discards input from the socket until it closes, then deregisters it.
         */
        @Override
        public void run() {
            try (BufferedReader reader = new BufferedReader(new InputStreamReader(s.getInputStream(), StandardCharsets.UTF_8))) {
                while (true) {
                    Object o = Jsoner.deserialize(reader);
                    _log.log(Log.WARN, Log.packRow("Unhandled JSON input -> Discarded",
                                                   "Input: " + boundedInput(o)));
                }
            } catch (DeserializationException pe) {
                _log.error("i2pcontrol handler", pe);
                return;
            } catch (IOException ioe) {
                _log.error("i2pcontrol handler", ioe);
                return;
            } finally {
                synchronized (SocketController.this) {
                    _listeners.remove(s);
                }
                try { s.close(); } catch (IOException ioe) { /* ignored */ }
            }
        }
    }

    /**
     * <p>Stop it
     */
    private synchronized void stopServer() {
        try {
            if (_server != null) {
                _context.portMapper().unregister(SVC_SKT_I2PCONTROL);
                try {
                    _server.close();
                } catch (IOException ioe) { /* ignored */ }
                for (Socket listener : _listeners) {
                    try {
                        listener.close();
                    } catch (IOException ioe) { /* ignored */ }
                }
                _listeners.clear();
            }
        } catch (Exception e) {
            _log.error("Stopping server", e);
        }
    }

    /** <p>Closes the control socket and the clients. */
    private synchronized void stop() {
        _conf.writeConfFile();
        _secMan.stopTimedEvents();
        stopServer();
    }
}
