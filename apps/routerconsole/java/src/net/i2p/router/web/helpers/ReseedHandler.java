package net.i2p.router.web.helpers;

import javax.servlet.http.HttpSession;

import net.i2p.router.RouterContext;
import net.i2p.router.web.CSSHelper;
import net.i2p.router.web.ContextHelper;
import net.i2p.router.web.HelperBase;

/**
 * <p>Handler to deal with reseed requests.
 */
public class ReseedHandler extends HelperBase {
    /** <p>The session the reseed request arrives on. */
    private HttpSession _session;

    /**
     * <p>Uses the current console router context.
     */
    public ReseedHandler() {
        this(ContextHelper.getContext(null));
    }
    /**
     * <p>Binds the handler to the router context owning the reseed checker.
     *
     * @param ctx the router context whose reseed checker this handler triggers
     */
    public ReseedHandler(RouterContext ctx) {
        _context = ctx;
    }

    /**
     * <p>For form validation.
     *
     * @param session the console session holding the nonce to validate later
     * @since 0.9.69
     */
    public void storeSession(HttpSession session) { _session = session; }

    /**
     * <p>StoreSession MUST be called first.
     *
     * @param nonce the submitted nonce, matched against the session and then the
     * system property; a null value is ignored
     * @since 0.9.69
     */
    public void setReseedNonce(String nonce) {
        if (nonce == null) return;

        // Try session-based validation first
        if (_session != null && CSSHelper.validateNonce(_session, nonce)) {
            requestReseed();
            return;
        }

        // Fallback: check System properties for backward compatibility
        if (nonce.equals(System.getProperty("net.i2p.router.web.ReseedHandler.nonce")) ||
            nonce.equals(System.getProperty("net.i2p.router.web.ReseedHandler.noncePrev"))) {
            requestReseed();
        }
    }

    /** <p>Starts a reseed when the form asks for one. */
    private void requestReseed() {
        _context.netDb().reseedChecker().requestReseed();
    }
}
