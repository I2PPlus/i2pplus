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

import java.io.File;
import java.util.HashSet;
import java.util.Set;
import java.util.StringTokenizer;
import net.i2p.I2PAppContext;
import net.i2p.app.ClientAppManager;
import net.i2p.app.ClientAppState;
import net.i2p.i2pcontrol.security.KeyStoreProvider;
import net.i2p.i2pcontrol.security.SecurityManager;
import net.i2p.i2pcontrol.servlets.JSONRPC2Servlet;
import net.i2p.i2pcontrol.servlets.configuration.ConfigurationManager;
import net.i2p.router.RouterContext;
import net.i2p.router.app.RouterApp;
import net.i2p.util.I2PSSLSocketFactory;
import net.i2p.util.Log;
import net.i2p.util.ThreadNames;
import org.eclipse.jetty.server.Connector;
import org.eclipse.jetty.server.HttpConfiguration;
import org.eclipse.jetty.server.HttpConnectionFactory;
import org.eclipse.jetty.server.SecureRequestCustomizer;
import org.eclipse.jetty.server.Server;
import org.eclipse.jetty.server.ServerConnector;
import org.eclipse.jetty.server.SslConnectionFactory;
import org.eclipse.jetty.servlet.ServletHandler;
import org.eclipse.jetty.servlet.ServletHolder;
import org.eclipse.jetty.util.ssl.SslContextFactory;

/**
 * <p>This handles the starting and stopping of Jetty
 * from a single static class so it can be called via clients.config.
 *
 * This makes installation of a new eepsite a turnkey operation.
 *
 * This class is NOT used for the webapp or the bare ServerSocket implementation.
 */
public class I2PControlController implements RouterApp {
    /** <p>The app context, never null. */
    private final I2PAppContext _appContext;
    /** <p>The router context, null when run standalone in an app context. */
    private final RouterContext _context;
    /** <p>The manager that starts the apps. */
    private final ClientAppManager _mgr;
    /** <p>Logger for the I2PControl server. */
    private final Log _log;
    /** <p>Directory holding the plugin configs. */
    private final String _pluginDir;
    /** <p>The configuration manager. */
    private final ConfigurationManager _conf;
    /** <p>Provider of the TLS key store. */
    private final KeyStoreProvider _ksp;
    /** <p>The jetty security manager. */
    private final SecurityManager _secMan;
    /** <p>The embedded jetty server. */
    private final Server _server;
    /** <p>Current state of the app. */
    private ClientAppState _state = UNINITIALIZED;
    /** <p>Allowed hosts config property */
    static final String PROP_ALLOWED_HOSTS = "i2pcontrol.allowedhosts";
    /** <p>Port mapper name of the HTTPS service. */
    private static final String SVC_HTTPS_I2PCONTROL = "https_i2pcontrol";
    /** <p>Default HTTPS port of the API. */
    private static final int DEFAULT_PORT = 7650;

    /**
     * <p>RouterApp (new way)
     *
     * @param ctx the router context, also adopted as the application context
     * @param mgr the client app manager to register this service with
     */
    public I2PControlController(RouterContext ctx, ClientAppManager mgr) {
        _appContext = _context = ctx;
        _mgr = mgr;
        _log = _appContext.logManager().getLog(I2PControlController.class);
        File pluginDir = new File(_context.getAppDir(), "plugins/I2PControl");
        _pluginDir = pluginDir.getAbsolutePath();
        _conf = new ConfigurationManager(_appContext, pluginDir, true);
        _ksp = new KeyStoreProvider(_pluginDir);
        _secMan = new SecurityManager(_appContext, _ksp, _conf);
        _server = buildServer();
        _state = INITIALIZED;
    }

    /** <p>Start the Jetty server */
    @Override
    public synchronized void startup() {
        changeState(STARTING);
        try {
            start();
            changeState(RUNNING);
        } catch (Exception e) {
            changeState(START_FAILED, "Failed to start", e);
            _log.error("Unable to start jetty server", e);
            stop();
        }
    }

    /** <p>Stop the Jetty server */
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
     * @return the current state of this app
     */
    @Override
    public synchronized ClientAppState getState() {
        return _state;
    }

    /**
     * <p>Unique name of the client app.
     *
     * @return "I2PControl"
     */
    @Override
    public String getName() {
        return "I2PControl";
    }

    /**
     * <p>Display name of the client app.
     *
     * @return "I2PControl"
     */
    @Override
    public String getDisplayName() {
        return "I2PControl";
    }

    /**
     * <p>Change the app state and notify the update manager.
     *
     * @param state the new state of the app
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
     * <p>Starts the jetty server.
     *
     * @throws Exception if the server cannot be started
     */
    private synchronized void start() throws Exception {
        _appContext.logManager().getLog(JSONRPC2Servlet.class).setMinimumPriority(Log.DEBUG);
        _server.start();
        _context.portMapper().register(SVC_HTTPS_I2PCONTROL,
                                       _conf.getConf("i2pcontrol.listen.address", "127.0.0.1"),
                                       _conf.getConf("i2pcontrol.listen.port", DEFAULT_PORT));
    }


    /**
     * <p>Builds the default SSL connector from the current configuration.
     * The connector is neither added to a server nor started here; only
     * {@link #buildServer} does that.
     * @param server the server the connector is created for, may be null
     * @return the new connector
     */
    private Connector buildDefaultListener(Server server) {
        return buildSslListener(server, _conf.getConf("i2pcontrol.listen.address", "127.0.0.1"),
                                _conf.getConf("i2pcontrol.listen.port", DEFAULT_PORT));
    }


    /**
     * <p>Builds a new server. Used for changing ports during operation and such.
     *
     * Does NOT start the server. Must call {@link #start()} on the returned server.
     *
     * @return Server - A new server built from current configuration.
     */
    public Server buildServer() {
        Server server = new Server();
        Connector ssl = buildDefaultListener(server);
        server.addConnector(ssl);

        ServletHandler sh = new ServletHandler();
        sh.addServletWithMapping(new ServletHolder(new JSONRPC2Servlet(_context, _secMan)), "/");
        HostCheckHandler hch = new HostCheckHandler(_appContext);
        Set<String> listenHosts = new HashSet<>(8);
        // fix up the allowed hosts set (see HostCheckHandler)
        // empty set says all are valid
        String address = _conf.getConf("i2pcontrol.listen.address", "127.0.0.1");
        if (!(address.equals("0.0.0.0") ||
              address.equals("::") ||
              address.equals("0:0:0:0:0:0:0:0"))) {
            listenHosts.add("localhost");
            listenHosts.add("127.0.0.1");
            listenHosts.add("::1");
            listenHosts.add("0:0:0:0:0:0:0:1");
            String allowed = _conf.getConf(PROP_ALLOWED_HOSTS, "");
            if (!allowed.isEmpty()) {
                StringTokenizer tok = new StringTokenizer(allowed, " ,");
                while (tok.hasMoreTokens()) {
                    listenHosts.add(tok.nextToken());
                }
            }
        }
        hch.setListenHosts(listenHosts);
        hch.setHandler(sh);
        server.getServer().setHandler(hch);

        _conf.writeConfFile();
        return server;
    }


    /**
     * <p>
     * Creates a SSLListener with all the default options. The listener will use all the default options.
     *
     * @param server the server to add the connector to, may be null
     * @param address - The address the listener will listen to.
     * @param port - The port the listener will listen to.
     * @return - Newly created listener
     */
    private Connector buildSslListener(Server server, String address, int port) {
        int listeners = 0;
        if (server != null) {
            listeners = server.getConnectors().length;
        }

        // the keystore path and password
        SslContextFactory sslFactory = new SslContextFactory(_ksp.getKeyStoreLocation());
        sslFactory.setKeyStorePassword(KeyStoreProvider.DEFAULT_KEYSTORE_PASSWORD);
        // the X.509 cert password (if not present, verifyKeyStore() returned false)
        sslFactory.setKeyManagerPassword(KeyStoreProvider.getCertificatePassword());
        sslFactory.addExcludeProtocols(I2PSSLSocketFactory.EXCLUDE_PROTOCOLS.toArray(
                                       new String[I2PSSLSocketFactory.EXCLUDE_PROTOCOLS.size()]));
        sslFactory.addExcludeCipherSuites(I2PSSLSocketFactory.EXCLUDE_CIPHERS.toArray(
                                          new String[I2PSSLSocketFactory.EXCLUDE_CIPHERS.size()]));

        HttpConfiguration httpConfig = new HttpConfiguration();
        httpConfig.setSecureScheme("https");
        httpConfig.setSecurePort(port);
        httpConfig.addCustomizer(new SecureRequestCustomizer());
        // number of acceptors, (default) number of selectors
        ServerConnector ssl = new ServerConnector(server, 1, 0,
                                                  new SslConnectionFactory(sslFactory, "http/1.1"),
                                                  new HttpConnectionFactory(httpConfig));
        ssl.setHost(address);
        ssl.setPort(port);
        ssl.setIdleTimeout((long) 90*1000);  // default 10 sec
        // all with same name will use the same thread pool
        ssl.setName("I2PControl");

        ssl.setName("SSLListnr" + ThreadNames.seq(++listeners));

        return ssl;
    }


    /**
     * <p>Stop it
     */
    private synchronized void stopServer() {
        try {
            if (_server != null) {
                _appContext.portMapper().unregister(SVC_HTTPS_I2PCONTROL);
                _server.stop();
                for (Connector listener : _server.getConnectors()) {
                    listener.stop();
                }
                _server.destroy();
            }
        } catch (Exception e) {
            _log.error("Stopping server", e);
        }
    }

    /** <p>Stops the jetty server. */
    private synchronized void stop() {
        _conf.writeConfFile();
        _secMan.stopTimedEvents();
        stopServer();
    }

    /**
     * <p>Report the directory the plugin subsystem was started with, where each
     * plugin's own configuration and data are kept.
     *
     * @return plugin directory path
     */
    public String getPluginDir() {
        return _pluginDir;
    }
}
