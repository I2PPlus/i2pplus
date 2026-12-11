package net.i2p.router.web.helpers;

import java.io.IOException;
import java.io.StringWriter;

import net.i2p.router.web.HelperBase;
import net.i2p.util.Log;

/**
 * <p>Helper for tunnel status page rendering and form processing.
 * Provides tunnel summary information, status display, and configuration
 * guidance for I2P tunnel management.
 *
 * @since 0.9.33
 */
public class TunnelHelper extends HelperBase {
    /**
     * <p>Create the helper; the superclass constructor sets up the request context.
     */
    public TunnelHelper() { /* nop */ }

    /**
     * <p>Write the tunnel status and guide HTML into the response.
     *
     * @return the rendered tunnel status and guide, or an empty string when the
     *         rendering failed
     */
    public String getTunnelSummary() {
        TunnelRenderer renderer = new TunnelRenderer(_context);
        try {
            if (_out != null) {
                renderer.renderStatusHTML(_out);
                renderer.renderGuide(_out);
                return "";
            } else {
                StringWriter sw = new StringWriter(32*1024);
                renderer.renderStatusHTML(sw);
                renderer.renderGuide(sw);
                return sw.toString();
            }
        } catch (IOException ioe) {
            _log.error("Error rendering tunnel summary", ioe);
            return "";
        }
    }

    /**
     * <p>Report whether the console is in advanced mode.
     *
     * @return the value of the {@code routerconsole.advanced} property, which enables the
     * extra pages the full console shows
     */
    @Override
    public boolean isAdvanced() {
        return _context.getBooleanProperty(HelperBase.PROP_ADVANCED);
    }

    /**
     * <p>Render a single named element for the contentonly fragment mode of the
     * local tunnels page.
     *
     * @param id the element id
     * @since 0.9.70+
     */
    public void renderFragment(String id) {
        TunnelRenderer renderer = new TunnelRenderer(_context);
        try {
            if (_out != null) {
                renderer.renderTunnelFragment(_out, id);
            }
        } catch (IOException ioe) {
            _log.error("Error rendering tunnel fragment for " + id, ioe);
        }
    }
}
