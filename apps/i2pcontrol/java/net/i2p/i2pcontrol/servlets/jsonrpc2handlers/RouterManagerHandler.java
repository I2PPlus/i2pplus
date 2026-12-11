package net.i2p.i2pcontrol.servlets.jsonrpc2handlers;

import com.thetransactioncompany.jsonrpc2.JSONRPC2Error;
import com.thetransactioncompany.jsonrpc2.JSONRPC2Request;
import com.thetransactioncompany.jsonrpc2.JSONRPC2Response;
import com.thetransactioncompany.jsonrpc2.server.MessageContext;
import com.thetransactioncompany.jsonrpc2.server.RequestHandler;
import java.util.HashMap;
import java.util.Map;
import net.i2p.I2PAppContext;
import net.i2p.app.ClientAppManager;
import net.i2p.router.Router;
import net.i2p.router.RouterContext;
import net.i2p.router.networkdb.reseed.ReseedChecker;
import net.i2p.update.UpdateManager;
import net.i2p.update.UpdateType;
import net.i2p.util.Log;
import org.tanukisoftware.wrapper.WrapperManager;

/*
 * Copyright 2011 hottuna (dev@robertfoss.se)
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

/**
 * <p>JSON-RPC2 handler for the RouterManager method.
 * Controls router operations including shutdown, restart, graceful shutdown, graceful restart, reseeding, and update management.
 */
public class RouterManagerHandler implements RequestHandler {
    /** <p>Logger for this class. */
    private static final Log _log = new Log(RouterManagerHandler.class);
    /** <p>Reads the request's arguments. */
    private final JSONRPC2Helper _helper;
    /** <p>The router being managed. */
    private final RouterContext _context;

    /** <p>How long the shutdown may drain, in ms. */
    private final static int SHUTDOWN_WAIT = 1500;


    /**
     * <p>Retains the router context and response helper used to serve the requests.
     *
     * @param ctx the router context whose services the managed operations act on
     * @param helper the JSON-RPC2 helper used to build responses and check authentication
     */
    public RouterManagerHandler(RouterContext ctx, JSONRPC2Helper helper) {
        _helper = helper;
        _context = ctx;
    }

    /**
     * <p>Method names this handler services.
     *
     * @return method names handled by this handler
     */
    @Override
    public String[] handledRequests() {
        return new String[] { "RouterManager" };
    }

    /** <p>Process a RouterManager request */
    @Override
    public JSONRPC2Response process(JSONRPC2Request req, MessageContext ctx) {
        if (req.getMethod().equals("RouterManager")) {
            return process(req);
        } else {
            // Method name not supported
            return new JSONRPC2Response(JSONRPC2Error.METHOD_NOT_FOUND,
                                        req.getID());
        }
    }

    /**
     * <p>Runs the requested router management action.
     *
     * @param req the request to answer
     * @return the reply to send
     */
    private JSONRPC2Response process(JSONRPC2Request req) {
        JSONRPC2Error err = _helper.validateParams(null, req);
        if (err != null)
            return new JSONRPC2Response(err, req.getID());

        if (_context == null) {
            return new JSONRPC2Response(new JSONRPC2Error(
                                            JSONRPC2Error.INTERNAL_ERROR.getCode(),
                                            "RouterContext was not initialized. Query failed"),
                                        req.getID());
        }
        Map<String, Object> inParams = req.getNamedParams();
        final Map<String, Object> outParams = new HashMap<>(4);

        if (inParams.containsKey("Shutdown")) {
            outParams.put("Shutdown", null);
            (new Thread("I2PCtrlShut") {
                // so the response is sent before the router goes down
                @Override
                public void run() {
                    try {
                        Thread.sleep(SHUTDOWN_WAIT);
                    } catch (InterruptedException e) { /* ignored */ }
                    _context.addShutdownTask(new UpdateWrapperManagerTask(Router.EXIT_HARD));
                    _context.router().shutdown(Router.EXIT_HARD);
                }
            }).start();
            return new JSONRPC2Response(outParams, req.getID());
        }

        if (inParams.containsKey("Restart")) {
            outParams.put("Restart", null);
            (new Thread("I2PCtrlRstr") {
                // so the response is sent before the router goes down
                @Override
                public void run() {
                    try {
                        Thread.sleep(SHUTDOWN_WAIT);
                    } catch (InterruptedException e) { /* ignored */ }
                    _context.addShutdownTask(new UpdateWrapperManagerTask(Router.EXIT_HARD_RESTART));
                    _context.router().shutdown(Router.EXIT_HARD_RESTART);
                }
            }).start();
            return new JSONRPC2Response(outParams, req.getID());
        }

        if (inParams.containsKey("ShutdownGraceful")) {
            outParams.put("ShutdownGraceful", null);
            (new Thread("I2PCtrlGrace") {
                // so the response is sent before the router goes down
                @Override
                public void run() {
                    try {
                        Thread.sleep(SHUTDOWN_WAIT);
                    } catch (InterruptedException e) { /* ignored */ }
                    _context.addShutdownTask(new UpdateWrapperManagerTask(Router.EXIT_GRACEFUL));
                    _context.router().shutdownGracefully();
                }
            }).start();
            return new JSONRPC2Response(outParams, req.getID());
        }

        if (inParams.containsKey("RestartGraceful")) {
            outParams.put("RestartGraceful", null);
            (new Thread("I2PCtrlGRst") {
                // so the response is sent before the router goes down
                @Override
                public void run() {
                    try {
                        Thread.sleep(SHUTDOWN_WAIT);
                    } catch (InterruptedException e) { /* ignored */ }
                    _context.addShutdownTask(new UpdateWrapperManagerTask(Router.EXIT_GRACEFUL_RESTART));
                    _context.router().shutdownGracefully(Router.EXIT_GRACEFUL_RESTART);
                }
            }).start();
            return new JSONRPC2Response(outParams, req.getID());
        }

        if (inParams.containsKey("Reseed")) {
            outParams.put("Reseed", null);
            (new Thread("I2PCtrlResd") {
                // started, not joined, so the reply is not delayed by the reseed
                @Override
                public void run() {
                    ReseedChecker reseeder = new ReseedChecker(_context);
                    reseeder.requestReseed();
                }
            }).start();
            return new JSONRPC2Response(outParams, req.getID());
        }

        if (inParams.containsKey("FindUpdates")) {
            Thread t = new Thread("I2PCtrlFind") {
                // joined below, so the result is in outParams before we reply
                @Override
                public void run() {
                    ClientAppManager clmgr = I2PAppContext.getCurrentContext().clientAppManager();
                    if (clmgr == null) {
                        outParams.put("FindUpdates", "ClientAppManager is null");
                        return;
                    }
                    UpdateManager upmgr = (UpdateManager) clmgr.getRegisteredApp(UpdateManager.APP_NAME);
                    if (upmgr == null) {
                        outParams.put("FindUpdates", "UpdateManager is null");
                        return;
                    }
                    boolean updateIsAvailable = upmgr.checkAvailable(UpdateType.ROUTER_SIGNED) != null;
                    outParams.put("FindUpdates", updateIsAvailable);
                }
            };
            t.start();
            try {
                t.join();
            } catch (InterruptedException e) { /* ignored */ }
            return new JSONRPC2Response(outParams, req.getID());
        }

        if (inParams.containsKey("Update")) {
            Thread t = new Thread("I2PCtrlUpd") {
                // joined below, so the result is in outParams before we reply
                @Override
                public void run() {
                    ClientAppManager clmgr = I2PAppContext.getCurrentContext().clientAppManager();
                    if (clmgr == null) {
                        outParams.put("Update", "ClientAppManager is null");
                        return;
                    }
                    UpdateManager upmgr = (UpdateManager) clmgr.getRegisteredApp(UpdateManager.APP_NAME);
                    if (upmgr == null) {
                        outParams.put("Update", "UpdateManager is null");
                        return;
                    }
                    boolean updateStarted = upmgr.update(UpdateType.ROUTER_SIGNED);
                    if (!updateStarted) {
                        outParams.put("Update", "Update not started");
                        return;
                    }
                    boolean isUpdating = upmgr.isUpdateInProgress(UpdateType.ROUTER_SIGNED);
                    while (isUpdating) {
                        try {
                            Thread.sleep(100);
                        } catch (InterruptedException e) {
                            Thread.currentThread().interrupt();
                            break;
                        }
                        isUpdating = upmgr.isUpdateInProgress(UpdateType.ROUTER_SIGNED);
                    }
                    outParams.put("Update", upmgr.getStatus());
                }
            };
            t.start();
            try {
                t.join();
            } catch (InterruptedException e) { /* ignored */ }
            return new JSONRPC2Response(outParams, req.getID());
        }

        return new JSONRPC2Response(outParams, req.getID());
    }

    /** <p>Task to update the wrapper manager with a specific exit code */
    public static class UpdateWrapperManagerTask implements Runnable {
        /** <p>Exit code to use when the router stops. */
        private int _exitCode;
        /**
         * <p>Holds the exit code to report to the wrapper manager when run.
         *
         * @param exitCode the status the wrapper manager should see on the next restart
         */
        public UpdateWrapperManagerTask(int exitCode) {
            _exitCode = exitCode;
        }
        /**
         * <p>Tell the wrapper the router has stopped, so it restarts it.
         */
        public void run() {
            try {
                WrapperManager.signalStopped(_exitCode);
            } catch (Throwable t) {
                _log.log(Log.WARN, "Failed to signal stopped to wrapper", t);
            }
        }
    }
}
