package net.i2p.router.web.helpers;

import java.io.IOException;
import java.io.StringWriter;

import net.i2p.router.web.HelperBase;
import net.i2p.util.Log;

/**
 * <p>Helper for transit tunnel summary page rendering and form processing.
 * The context is supplied by the base class, so there is nothing to do here.
 * @since 0.9.33
 */
public class TransitSummaryHelper extends HelperBase {
    /**
     * <p>Nothing to initialize; the router context arrives with the base class.
     */
    public TransitSummaryHelper() { /* nop */ }

    /**
     * <p>Render the transit summary page body. The markup goes straight to the
     * response writer when the helper has one, otherwise it is returned for
     * the caller to place. A rendering failure is logged, not thrown, and
     * yields an empty string.
     *
     * @return the transit summary, or an empty string on failure
     */
    public String getTransitSummary() {
        TunnelRenderer renderer = new TunnelRenderer(_context);
        try {
            if (_out != null) {
                renderer.renderTransitSummary(_out);
                return "";
            } else {
                StringWriter sw = new StringWriter(32*1024);
                renderer.renderTransitSummary(sw);
                return sw.toString();
            }
        } catch (IOException ioe) {
            _log.error("Error rendering transit summary", ioe);
            return "";
        }
    }

    /**
     * <p>Render a single named element for the contentonly fragment mode of the
     * transit-summary page.
     *
     * @param id the element id
     * @since 0.9.70+
     */
    public void renderFragment(String id) {
        TunnelRenderer renderer = new TunnelRenderer(_context);
        try {
            if (_out != null) {
                renderer.renderTransitSummaryFragment(_out, id);
            }
        } catch (IOException ioe) {
            _log.error("Error rendering transit summary fragment for " + id, ioe);
        }
    }
}
