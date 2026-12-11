package net.i2p.router.web.helpers;

import java.io.IOException;
import net.i2p.router.web.HelperBase;
import net.i2p.util.Log;

/**
 * <p>Helper for peer profiles page rendering and form processing.
 * @since 0.9.33
 */
public class ProfilesHelper extends HelperBase {
    /**
     * <p>Starts on tab 0, which lists every profile; {@link #setFull} or setShow() moves the
     * helper to a single tier before anything is rendered.
     */
    public ProfilesHelper() {}

    /** <p>Which version of the page is shown. */
    private int _full;

    /** <p>Heading for each profile row. */
    private static final String[] titles = {
                                            _x("All"),             // 0
                                            _x("Fast"),            // 1
                                            _x("High Capacity"),   // 2
                                            _x("Floodfill"),       // 3
                                            _x("Banned")           // 4
                                           };

    /** <p>Help link for each profile row. */
    private static final String[] links =  {
                                            "",                    // 0
                                            "?show=fast",          // 1
                                            "?show=highcap",       // 2
                                            "?show=floodfill",     // 3
                                            "?show=banned"         // 4
                                           };

    /**
     * <p>Parses the requested tier number, ignoring anything unparsable or out of range.
     *
     * @param f the profile tier to show, 0 for all, clamped to 0-4 when it parses
     */
    public void setFull(String f) {
        if (f != null) {
            try {
                _full = Integer.parseInt(f);
                if (_full < 0 || _full > 4) {_full = 0;}
            } catch (NumberFormatException nfe) { /* ignored */ }
        }
    }

    /**
     * <p>Set by show=fast|highcap|floodfill|banned param (alternative to f=N).
     * Overrides _full if present.
     * @param show the tier name to map to the numeric tier, or null to leave _full alone
     * @since 0.9.70+
     */
    public void setShow(String show) {
        if (show != null) {
            if ("fast".equals(show)) _full = 1;
            else if ("highcap".equals(show)) _full = 2;
            else if ("floodfill".equals(show)) _full = 3;
            else if ("banned".equals(show)) _full = 4;
        }
    }

    /**
     * <p>Render and return the profile summary page.
     *
     * @return empty string, writes directly to _out
     * @since 0.9.1
     */
    public String getSummary() {
        try {renderNavBar();}
        catch (IOException ioe) { /* ignored */ }
        if (_full == 4) getBanlistCompact();
        else getProfileSummary();
        return "";
    }

    /**
     * <p>Renders the profile summary fragment: the per-peer status list in either the
     * full or the compact form, per {@link #_full}.
     *
     * @return empty string, writes directly to _out
     */
    public String getProfileSummary() {
        try {
            ProfileOrganizerRenderer rend = new ProfileOrganizerRenderer(_context.profileOrganizer(), _context);
            rend.renderStatusHTML(_out, _full);
        } catch (IOException ioe) {_log.error("Error rendering profile summary", ioe);}
        return "";
    }

    /**
     * <p>Renders the compact banlist fragment: every blocked router and the reason,
     * in the condensed one-line-per-entry layout.
     *
     * @return empty string, writes directly to _out
     */
    public String getBanlistCompact() {
        try {
            BanlistRenderer rend = new BanlistRenderer(_context);
            rend.renderBanlistCompact(_out);
        } catch (IOException ioe) {_log.error("Rendering the banlist failed", ioe);}
        return "";
    }

    /**
     * <p>Render only the named element for the contentonly fragment mode.
     * Renders nothing for ids the current tab does not own; unknown ids
     * produce an empty response.
     *
     * @param id the element id
     * @throws IOException if an I/O error occurs
     * @since 0.9.70+
     */
    public void renderFragment(String id) throws IOException {
        if (_full == 4) {
            if ("sessionBanlist".equals(id)) {
                try {
                    BanlistRenderer rend = new BanlistRenderer(_context);
                    rend.renderBanlistFragment(_out);
                } catch (IOException ioe) {_log.error("Rendering the banlist fragment failed", ioe);}
            }
            return;
        }
        ProfileOrganizerRenderer rend = new ProfileOrganizerRenderer(_context.profileOrganizer(), _context, true);
        rend.renderFragment(_out, _full, id);
    }

    /**
     * <p>Return the currently selected profiles tab index.
     *
     * @return 0 for the short view, 1 for the full view
     * @since 0.9.1
     */
    private int getTab() {
        return _full;
    }

    /**
     * <p>Render the profiles navigation bar.
     *
     * @throws IOException if writing the rendered bar to the response output fails
     * @since 0.9.1
     */
    private void renderNavBar() throws IOException {
        StringBuilder buf = new StringBuilder(1024);
        buf.append("<div class=confignav id=confignav>");
        int tab = getTab();
        for (int i = 0; i < titles.length; i++) {
            if (i == tab) {buf.append("<span class=tab2>").append(_t(titles[i]));} // we are there
            else { // we are not there, make a link
                buf.append("<span class=tab>").append("<a href=\"profiles")
                   .append(links[i]).append("\">").append(_t(titles[i])).append("</a>");
            }
            buf.append("</span>\n");
        }
        buf.append("</div>\n");
        _out.append(buf);
    }

}
