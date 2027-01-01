package net.i2p.router.web;

import static net.i2p.update.UpdateType.*;

import javax.servlet.http.HttpSession;

import net.i2p.app.ClientAppManager;
import net.i2p.router.RouterContext;
import net.i2p.router.update.ConsoleUpdateManager;
import net.i2p.update.UpdateManager;
import net.i2p.update.UpdateType;
import net.i2p.util.Log;

/**
 * <p>Handles the request to update the router by firing one or more {@link net.i2p.util.EepGet} calls
 * to download the latest signed update file and display the status to anyone who asks.</p>
 * <p>After the download completes the signed update file is verified with {@link net.i2p.crypto.TrustedUpdate},
 * and if it's authentic the payload of the signed update file is unpacked and the router is restarted to
 * complete the update process.</p>
 * <p>This is like a FormHandler but we don't extend it, as we don't have the message area, etc.</p>
 */
public class UpdateHandler {
    /**
     * <p>Router context backing this handler's update pages.
     */
    protected RouterContext _context;
    /**
     * <p>Log scoped to this handler's class.
     */
    protected Log _log;
    /** <p>What the form asked for. */
    private String _action;
    /** <p>Nonce proving the form came from this router. */
    private String _nonce;
    /** <p>Session the update is being checked on. */
    private HttpSession _session;

    /**
     * <p>For form validation.
     *
     * @param session the console HTTP session the nonce is validated against
     * @since 0.9.69
     */
    public void storeSession(HttpSession session) { _session = session; }

    /**
     * <p>Binds the router context taken from the servlet context.
     */
    public UpdateHandler() {this(ContextHelper.getContext(null));}

    /**
     * <p>Binds the given router context and takes its log from it.
     *
     * @param ctx router context whose log manager backs this handler
     */
    public UpdateHandler(RouterContext ctx) {
        _context = ctx;
        _log = ctx.logManager().getLog(UpdateHandler.class);
    }

    /**
     * <p>Fetch the update manager that the update pages write to, without starting it.
     *
     * @param ctx router context whose client app manager holds the update manager
     * @return null if not found
     * @since 0.9.12
     */
    public static ConsoleUpdateManager updateManager(RouterContext ctx) {
        ClientAppManager cmgr = ctx.clientAppManager();
        if (cmgr == null) {return null;}
        return (ConsoleUpdateManager) cmgr.getRegisteredApp(UpdateManager.APP_NAME);
    }

    /**
     * <p>Configure this bean to query a particular router context.
     *
     * @param contextId beginning few characters of the routerHash, or null to pick
     * the first one we come across.
     */
    public void setContextId(String contextId) {
        try {
            _context = ContextHelper.getContext(contextId);
            _log = _context.logManager().getLog(UpdateHandler.class);
        } catch (Throwable t) {_log.error("Error updating", t);}
    }

    /**
     * <p>These two can be set in either order, so call {@link #checkUpdateAction()} twice.
     *
     * @param val the update action name submitted by the form
     */
    public void setUpdateAction(String val) {
        _action = val;
        checkUpdateAction();
    }

    /**
     * <p>Records the submitted nonce and re-checks the pending action.
     *
     * @param nonce the nonce submitted by the form, checked against the issued one
     */
    public void setUpdateNonce(String nonce) {
        _nonce = nonce;
        checkUpdateAction();
    }

    /**
     * <p>Alias for setUpdateNonce for session-based nonce support.
     *
     * @param nonce the nonce submitted by the form, checked against the session
     * @since 0.9.69
     */
    public void setConsoleNonce(String nonce) {
        _nonce = nonce;
        checkUpdateAction();
    }

    /**
     * <p>These two can be set in either order, so call checkUpdateAction() twice
     * {@link #storeSession(HttpSession)} MUST be called first.
     */
    private void checkUpdateAction() {
        if (_action == null || _nonce == null) {return;}

        // Try session-based validation first
        if (_session != null && CSSHelper.validateNonce(_session, _nonce)) {
            if (_action.contains("Unsigned")) {update(ROUTER_UNSIGNED);}
            else if (_action.contains("DevSU3")) {update(ROUTER_DEV_SU3);}
            else if (ConfigUpdateHandler.USE_SU3_UPDATE) {update(ROUTER_SIGNED_SU3);}
            return;
        }

        // Fallback: check System properties for backward compatibility
        if (_nonce.equals(System.getProperty("net.i2p.router.web.UpdateHandler.nonce")) ||
            _nonce.equals(System.getProperty("net.i2p.router.web.UpdateHandler.noncePrev"))) {
            if (_action.contains("Unsigned")) {update(ROUTER_UNSIGNED);}
            else if (_action.contains("DevSU3")) {update(ROUTER_DEV_SU3);}
            else if (ConfigUpdateHandler.USE_SU3_UPDATE) {update(ROUTER_SIGNED_SU3);}
        }
    }

    /**
     * <p>Starts an update of the given kind.
     *
     * @param type what to update
     */
    private void update(UpdateType type) {
        ConsoleUpdateManager mgr = updateManager(_context);
        if (mgr == null) {return;}
        if (mgr.isUpdateInProgress(ROUTER_SIGNED) || mgr.isUpdateInProgress(ROUTER_UNSIGNED) ||
            mgr.isUpdateInProgress(ROUTER_SIGNED_SU3) || mgr.isUpdateInProgress(ROUTER_DEV_SU3)) {
            if (_log.shouldWarn())
                _log.warn("Router update is already running");
            return;
        }
        mgr.update(type);
    }

}
