package net.i2p.router.web.helpers;

import java.io.IOException;
import java.io.StringWriter;

import net.i2p.router.web.HelperBase;
import net.i2p.util.Log;

/**
 * <p>Helper for tunnel peer count page rendering and form processing.
 * @since 0.9.33
 */
public class TunnelPeerCountHelper extends HelperBase {
    /**
     * <p>Creates a helper for the tunnel peer count page.
     */
    public TunnelPeerCountHelper() { /* nop */ }

    /**
     * <p>Renders the "All Tunnels by Peer" table, or returns it as a string when the
     * helper has no page output stream to write to.
     *
     * @return the tunnel peer count
     */
    public String getTunnelPeerCount() {
        TunnelRenderer renderer = new TunnelRenderer(_context);
        try {
            if (_out != null) {
                renderer.renderPeers(_out);
                return "";
            } else {
                StringWriter sw = new StringWriter(1024*1024);
                renderer.renderPeers(sw);
                return sw.toString();
            }
        } catch (IOException ioe) {
            _log.error("Error rendering tunnel peer count", ioe);
            return "";
        }
    }

    /**
     * <p>Render a single named element for the contentonly fragment mode of the
     * tunnel peer count page.
     *
     * @param id the element id
     * @since 0.9.70+
     */
    public void renderFragment(String id) {
        TunnelRenderer renderer = new TunnelRenderer(_context);
        try {
            if (_out != null) {
                renderer.renderPeerFragment(_out, id);
            }
        } catch (IOException ioe) {
            _log.error("Error rendering tunnel peer count fragment for " + id, ioe);
        }
    }
}
