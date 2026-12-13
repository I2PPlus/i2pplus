package net.i2p.router.web.helpers;

import java.io.IOException;
import java.text.Collator;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.EnumSet;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.TreeMap;
import net.i2p.crypto.EncType;
import net.i2p.crypto.SigType;
import net.i2p.data.DataHelper;
import net.i2p.router.sybil.Analysis;
import net.i2p.router.web.CSSHelper;
import net.i2p.router.web.FormHandler;
import net.i2p.router.web.Messages;
import net.i2p.util.SystemVersion;

/**
 * <p>Helper for network database page rendering and form processing.
 * Handles router information searches, filtering, and display operations.
 * Integrates with {@link NetDbRenderer} and SybilRenderer for output generation.
 * Extends FormHandler for form submission handling since 0.9.38.
 *
 * @since 0.9.33
 */
public class NetDbHelper extends FormHandler {

    /**
     * <p>Create the helper; all state arrives per request through the form handlers.
     */
    public NetDbHelper() {}

    /** <p>Router hash prefix to filter on. */
    private String _routerPrefix;
    /** <p>Version string to filter on. */
    private String _version;
    /** <p>Country code to filter on. */
    private String _country;
    /** <p>Family name to filter on. */
    private String _family;
    /** <p>Capability string to filter on. */
    private String _caps;
    /** <p>IP address to filter on. */
    private String _ip;
    /** <p>Sybil classification to filter on. */
    private String _sybil;
    /** <p>MTU value to filter on. */
    private String _mtu;
    /** <p>SSU capability string to filter on. */
    private String _ssucaps;
    /** <p>IPv6 flag to filter on. */
    private String _ipv6;
    /** <p>Transport name to filter on. */
    private String _transport;
    /** <p>Hostname to filter on. */
    private String _hostname;
    /** <p>Column name to sort by. */
    private String _sort;
    /** <p>Nonzero to show the full summary view. */
    private int _full;
    /** <p>Port number to filter on. */
    private int _port;
    /** <p>Cost value to filter on. */
    private int _cost;
    /** <p>Page number being displayed. */
    private int _page;
    /** <p>Display mode of the peer list. */
    private int _mode;
    /** <p>Nonzero to filter on high ports. */
    private int _highPort;
    /** <p>Intro key count to filter on. */
    private int _icount;
    /** <p>Publication date to filter on. */
    private long _date;
    /** <p>Rows shown per page. */
    private int _limit = DEFAULT_LIMIT;
    /** <p>True to include lease sets in the search. */
    private boolean _lease;
    /** <p>True to show client-capable routers only. */
    private boolean _clientOnly;
    /** <p>True for extra search logging. */
    private boolean _debug;
    /** <p>Signature type to filter on. */
    private SigType _type;
    /** <p>Encryption type to filter on. */
    private EncType _etype;
    /** <p>True when the POST values parsed cleanly. */
    private boolean _postOK;
    /** <p>Default rows shown per page. */
    private static final int DEFAULT_LIMIT = SystemVersion.isSlow() ? 100 : 200;
    /**
     * <p>Whether the router is a floodfill router.
     * @return true if this router is a floodfill
     * @since 0.9.33
     */
    public boolean isFloodfill() {return _context.netDb().floodfillEnabled();}

    /** <p>Column titles of the netdb peer list. */
    private static final String[] titles =
                                          {_x("Summary"),                       // 0  -
                                           _x("Local Router"),                  // 1  - r=.
                                           _x("Router Lookup"),                 // 2  -
                                           _x("All Routers"),                   // 3  - f=2
                                           _x("All Routers"),                   // 4  - f=1 (debug)
                                           _x("LeaseSets"),                     // 5  - l=1
                                           _x("LeaseSets"),                     // 6  - l=2 (debug)
                                           _x("LeaseSets"),                     // 7  - l=3
                                           _x("Advanced Lookup"),               // 8  - f=4
                                           _x("LeaseSet Lookup"),               // 9  -
                                           _x("All Routers (Client NetDb)"),    // 10 - f=5
                                           _x("All Routers (Client NetDb)"),    // 11 - f=6 (debug)
                                           _x("Sybil Analysis"),                // 12 - f=3
                                          };

    /** <p>Column link targets of the netdb peer list. */
    private static final String[] links =
                                           {"",                                  // 0
                                            "?show=local",                       // 1
                                            "",                                  // 2
                                            "?show=all",                         // 3
                                            "?show=all_debug",                   // 4
                                            "?show=ls_remote",                   // 5
                                            "?show=ls_debug",                    // 6
                                            "?show=ls_local",                    // 7
                                            "?show=lookup",                      // 8
                                            "",                                  // 9
                                            "?show=client",                      // 10
                                            "?show=client_debug",                // 11
                                            "?show=sybils",                      // 12
                                           };


    /**
     * <p>Set the router hash prefix for lookup.
     * @param r the router hash prefix
     */
    public void setRouter(String r) {
        if (r != null && !r.isEmpty()) {_routerPrefix = DataHelper.stripHTML(r.trim());} // XSS
    }

    /**
     * <p>Set the router version filter.
     * @param v the version string
     * @since 0.9.21
     */
    public void setVersion(String v) {
        if (v != null && !v.isEmpty()) {_version = DataHelper.stripHTML(v.trim());} // XSS
    }

    /**
     * <p>Set the country filter.
     * @param c the country code
     * @since 0.9.21
     */
    public void setCountry(String c) {
        if (c != null && !c.isEmpty()) {_country = DataHelper.stripHTML(c.trim());} // XSS
    }

    /**
     * <p>Set the family filter.
     * @param c the family string
     * @since 0.9.28
     */
    public void setFamily(String c) {
        if (c != null && !c.isEmpty()) {_family = DataHelper.stripHTML(c.trim());} // XSS
    }

    /**
     * <p>Set the capabilities filter.
     * @param c the capabilities string
     * @since 0.9.28
     */
    public void setCaps(String c) {
        if (c != null && !c.isEmpty()) {_caps = DataHelper.stripHTML(c.trim());} // XSS
    }

    /**
     * <p>Set the IP address filter.
     * @param c the IP address
     * @since 0.9.28
     */
    public void setIp(String c) {
        if (c != null && !c.isEmpty()) {_ip = DataHelper.stripHTML(c.trim());} // XSS
    }

    /**
     * <p>Set the Sybil analysis filter.
     * @param c the Sybil analysis target
     * @since 0.9.28
     */
    public void setSybil(String c) {
        if (c != null) {_sybil = DataHelper.stripHTML(c.trim());} // XSS
    }

    /**
     * <p>For form, same as above but with a length check.
     * @param c the Sybil analysis target
     * @since 0.9.28
     */
    public void setSybil2(String c) {
        if (c != null && !c.isEmpty()) {_sybil = DataHelper.stripHTML(c.trim());} // XSS
    }

    /**
     * <p>Set the port filter (single port or range).
     * @param f the port string
     * @since 0.9.28
     */
    public void setPort(String f) {
        if (f == null) {return;}
        try {
            int dash = f.indexOf('-');
            if (dash > 0) {
                _port = Integer.parseInt(f.substring(0, dash).trim());
                _highPort = Integer.parseInt(f.substring(dash + 1).trim());
            } else {_port = Integer.parseInt(f.trim());}
        } catch (NumberFormatException nfe) { /* ignored */ }
    }

    /**
     * <p>Set the signature type filter.
     * @param f the signature type string
     * @since 0.9.28
     */
    public void setType(String f) {
        if (f != null && !f.isEmpty()) {_type = SigType.parseSigType(f);}
    }

    /**
     * <p>Set the encryption type filter.
     * @param f the encryption type string
     * @since 0.9.49
     */
    public void setEtype(String f) {
        if (f != null && !f.isEmpty()) {_etype = EncType.parseEncType(f);}
    }

    /**
     * <p>Set the MTU filter.
     * @param f the MTU string
     * @since 0.9.28
     */
    public void setMtu(String f) {
        if (f != null && !f.isEmpty()) {_mtu = DataHelper.stripHTML(f.trim());} // XSS
    }

    /**
     * <p>Set the IPv6 prefix filter.
     * @param f the IPv6 prefix
     * @since 0.9.28
     */
    public void setIpv6(String f) {
        if (f != null && !f.isEmpty()) {
            _ipv6 = DataHelper.stripHTML(f.trim()); // XSS
            if (!_ipv6.endsWith(":")) {_ipv6 = _ipv6 + ':';}
        }
    }

    /**
     * <p>Set the SSU capabilities filter.
     * @param f the SSU capabilities string
     * @since 0.9.28
     */
    public void setSsucaps(String f) {
        if (f != null && !f.isEmpty()) {_ssucaps = DataHelper.stripHTML(f.trim());} // XSS
    }

    /**
     * <p>Set the transport filter.
     * @param f the transport string
     * @since 0.9.36
     */
    public void setTransport(String f) {
        if (f != null && !f.isEmpty()) {_transport = DataHelper.stripHTML(f).toUpperCase(Locale.US);}
    }

    /**
     * <p>Set the cost filter.
     * @param f the cost string
     * @since 0.9.28
     */
    public void setCost(String f) {
        try {_cost = Integer.parseInt(f);}
        catch (NumberFormatException nfe) { /* ignored */ }
    }

    /**
     * <p>Set the mode filter.
     * @param f the mode string
     * @since 0.9.38
     */
    public void setMode(String f) {
        try {_mode = Integer.parseInt(f);}
        catch (NumberFormatException nfe) { /* ignored */ }
    }

    /**
     * <p>Set the date filter.
     * @param f the date string
     * @since 0.9.38
     */
    public void setDate(String f) {
        try {_date = Long.parseLong(f);}
        catch (NumberFormatException nfe) { /* ignored */ }
    }

    /**
     * <p>Set the full display mode.
     * @param f the mode value
     */
    public void setFull(String f) {
        try {_full = Integer.parseInt(f);}
        catch (NumberFormatException nfe) { /* ignored */ }
    }

    /**
     * <p>Set by show= param (alternative to f=N).
     * Overrides _full if present.
     * @param show the keyword selecting which entries to show, overriding setFull: "all", "all_debug", "sybils", "lookup", "client", "client_debug", "local", "ls_remote", "ls_debug" or "ls_local"; an unrecognized or null value changes nothing
     * @since 0.9.70+
     */
    public void setShow(String show) {
        if (show != null) {
            if ("all".equals(show)) _full = 2;
            else if ("all_debug".equals(show)) _full = 1;
            else if ("sybils".equals(show)) _full = 3;
            else if ("lookup".equals(show)) _full = 4;
            else if ("client".equals(show)) _full = 5;
            else if ("client_debug".equals(show)) _full = 6;
            else if ("local".equals(show)) _routerPrefix = ".";
            else if ("ls_remote".equals(show)) {_lease = true; _debug = false; _clientOnly = false;}
            else if ("ls_debug".equals(show)) {_lease = true; _debug = true; _clientOnly = false;}
            else if ("ls_local".equals(show)) {_clientOnly = true; _lease = false; _debug = false;}
        }
    }

    /**
     * <p>Set the lease display mode.
     * @param l the lease mode value
     */
    public void setLease(String l) {
        _clientOnly = "3".equals(l);
        _debug = "2".equals(l);
        _lease = _debug || "1".equals(l);
    }

    /**
     * <p>Set the leaseset hostname for lookup.
     * @param f the hostname or b32
     * @since 0.9.57
     */
    public void setLeaseset(String f) {
        if (f != null && !f.isEmpty()) {_hostname = DataHelper.stripHTML(f);}
    }

    /**
     * <p>Set the result limit.
     * @param f the limit as a string
     * @since 0.9.36
     */
    public void setLimit(String f) {
        try {
            _limit = Integer.parseInt(f);
            if (_limit <= 0) {_limit = Integer.MAX_VALUE;}
            else if (_limit <= 10) {_limit = 10;}
        } catch (NumberFormatException nfe) { /* ignored */ }
    }

    /**
     * <p>Set the page number.
     * @param f the page as a string
     * @since 0.9.36
     */
    public void setPage(String f) {
        try {
            _page = Integer.parseInt(f) - 1;
            if (_page < 0) {_page = 0;}
        } catch (NumberFormatException nfe) { /* ignored */ }
    }

    /**
     * <p>Set the sort field.
     * @param f the sort field
     * @since 0.9.57
     */
    public void setSort(String f) {_sort = f;}

    /**
     * <p>Set the intro count filter.
     * @param f the intro count string
     * @since 0.9.58
     */
    public void setIntros(String f) {
        try {_icount = Integer.parseInt(f);}
        catch (NumberFormatException nfe) { /* ignored */ }
    }

    /**
     * <p>Set the client page.
     * @param f the page value
     */
    public void setClientPage(String f) {
        try { /* ignored */ }
        catch(Exception e) { /* ignored */ }
    }

    /**
     * <p>Get a session-bound nonce for forms in this page.
     * @return the nonce to embed in this page's forms
     * @since 0.9.38
     */
    private String getNonce() {
        return CSSHelper.getNonce(_session);
    }

    /**
     * <p>Now we're a FormHandler.
     * @since 0.9.38
     */
    protected void processForm() {
        _postOK = "Start Scan".equals(_action) || "Review".equals(_action);
        if ("Save".equals(_action)) {
            try {
                Map<String, String> toSave = new HashMap<>(4);
                String newTime = getJettyString("runFrequency");
                if (newTime != null) {
                    long ntime = Long.parseLong(newTime) * 60*60*1000;
                    toSave.put(Analysis.PROP_FREQUENCY, Long.toString(ntime));
                }
                String thresh = getJettyString("threshold");
                if (thresh != null && !thresh.isEmpty()) {
                    float val = Math.max(Float.parseFloat(thresh), Analysis.MIN_BLOCK_POINTS);
                    toSave.put(Analysis.PROP_THRESHOLD, Float.toString(val));
                }
                String days = getJettyString("days");
                if (days != null && !days.isEmpty()) {
                    long val = 24*60*60*1000L * Integer.parseInt(days);
                    toSave.put(Analysis.PROP_BLOCKTIME, Long.toString(val));
                }
                String age = getJettyString("deleteAge");
                if (age != null && !age.isEmpty()) {
                    long val = 24*60*60*1000L * Integer.parseInt(age);
                    toSave.put(Analysis.PROP_REMOVETIME, Long.toString(val));
                }
                String enable = getJettyString("block");
                toSave.put(Analysis.PROP_BLOCK, Boolean.toString(enable != null));
                String nonff = getJettyString("nonff");
                toSave.put(Analysis.PROP_NONFF, Boolean.toString(nonff != null));
                if (_context.router().saveConfig(toSave, null)) {
                    addFormNotice(_t("Configuration saved successfully."), true);
                } else {
                    addFormError(_t("Error saving the configuration (applied but not saved) - please see the error logs"), true);
                }
                // The analysis is only registered with a running router's client app
                // manager, so the console's context can be handed null here.
                Analysis analysis = Analysis.getInstance(_context);
                if (analysis != null) {
                    analysis.schedule();
                }
            } catch (NumberFormatException nfe) {addFormError(_t("Bad value supplied, please check and try again."), true);}
        }
    }

    /**
     * <p>Render the floodfill-filtered netdb summary; storeWriter() must be called previously.
     *
     * @return the netdb summary HTML
     */
    public String getFloodfillNetDbSummary() {return getNetDbSummary();}

    /**
     * <p>Render the full netdb summary; storeWriter() must be called previously.
     *
     * @return the net db summary
     */
    public String getNetDbSummary() {
        NetDbRenderer renderer = new NetDbRenderer(_context);
        boolean isSearchResult = _routerPrefix != null || _version != null || _country != null ||
                                 _family != null || _caps != null || _ip != null || _sybil != null ||
                                 _port != 0 || _type != null || _mtu != null || _ipv6 != null ||
                                 _ssucaps != null || _transport != null || _cost != 0 || _etype != null ||
                                 _icount > 0;
        boolean renderCompactSearch = isSearchResult || getTab() == 0;
        try {
            if (renderCompactSearch) {renderCompactLookupForm();}
            if (isSearchResult) {
                renderer.renderRouterInfoHTML(_out, _limit, _page,
                                              _routerPrefix, _version, _country,
                                              _family, _caps, _ip, _sybil, _port, _highPort, _type, _etype,
                                              _mtu, _ipv6, _ssucaps, _transport, _cost, _icount);
            } else if (_lease) {renderer.renderLeaseSetHTML(_out, _debug, null);}
            else if (_hostname != null) {renderer.renderLeaseSet(_out, _hostname, true);}
            else if (_full == 3) {
                if (_mode == 12 && !_postOK) {_mode = 0;}
                else if ((_mode == 13 || _mode == 16) && !_postOK) {_mode = 14;}
                (new SybilRenderer(_context)).getNetDbSummary(_out, getNonce(), _mode, _date);
            } else if (_full == 4) {renderLookupForm();}
            else if (_full == 5) {renderer.renderStatusHTML(_out, _limit, _page, _full);}
            else if (_full == 6) {renderer.renderStatusHTML(_out, _limit, _page, _full);}
            else if (_clientOnly) {renderer.renderLocalLeaseSetList(_out);} else {
                if (_full == 0 && _sort != null) {_full = 3;}
                renderer.renderStatusHTML(_out, _limit, _page, _full);
            }
        } catch (IOException ioe) {_log.error("Error rendering netdb summary", ioe);}
        return "";
    }

    /**
     * <p>Render a single named element for the contentonly fragment mode of the
     * netdb page. Only the remote and local leasesets listings are currently
     * fragmentable.
     *
     * @param id the element id to render
     * @since 0.9.70+
     */
    public void renderFragment(String id) {
        NetDbRenderer renderer = new NetDbRenderer(_context);
        try {
            if ("lsWrapper".equals(id) && _lease) {
                renderer.renderLeaseSetListFragment(_out, _debug);
            } else if ("lsWrapper".equals(id) && _clientOnly) {
                renderer.renderLocalLeaseSetList(_out);
            }
        } catch (IOException e) { _log.error("Error rendering netdb fragment " + id, e);}
    }

    /**
     * <p>Return the currently selected NetDb tab index.
     *
     * @return the index into the navigation bar's title and link arrays for
     *         the tab this request belongs to, or 0 if it belongs to none
     * @since 0.9.1
     */
    private int getTab() {
        if (_debug) {return 6;}
        if (_lease) {return 5;}
        if (".".equals(_routerPrefix)) {return 1;}
        if (_routerPrefix != null || _version != null || _country != null ||
            _family != null || _caps != null || _ip != null || _sybil != null ||
            _port != 0 || _type != null || _mtu != null || _ipv6 != null ||
            _ssucaps != null || _transport != null || _cost != 0 || _etype != null) {
            return 2;
        }
        if (_full == 2) {return 3;}
        if (_full == 1) {return 4;}
        if (_clientOnly) {return 7;}
        if (_full == 4) {return 8;}
        if (_hostname != null) {return 9;}
        if (_full == 5) {return 10;}
        if (_full == 6) {return 11;}
        if (_full == 3) {return 12;}
        return 0;
    }

    /**
     * <p>Render the NetDb navigation bar.
     *
     * @return the navigation bar HTML
     * @since 0.9.1
     */
    private String renderNavBar() {
        StringBuilder buf = new StringBuilder(1024);
        buf.append("<div class=confignav id=confignav>");
        int tab = getTab();
        for (int i = 0; i < titles.length; i++) {
            if (i == 1) {buf.append("<span class=tab><a href=/netdbmap>").append(_t("Router Map")).append("</a></span>\n");}
            if (i == 2 && tab != 2) {continue;} // can't nav to lookup
            if (i == 9 && tab != 9) {continue;} // can't nav to lookup
            if (i == 4) {continue;} // show compact mode for all routers
            if (i == 5 || i == 6) {continue;} // hide standard Leasesets tab in normal/adv. mode,
            if (i == 10 || i == 11 || _context.netDb().getKnownRouters() == 0) {continue;}
            if (i == tab || (i == 3 && tab == 4) || (i == 7 && (tab == 5 || tab == 6))) {buf.append("<span class=tab2>").append(_t(titles[i]));} // we are there
            else { // we are not there, make a link
                buf.append("<span class=tab>").append("<a href=\"netdb")
                   .append(links[i]).append("\">").append(_t(titles[i])).append("</a>");
            }
            buf.append("</span>\n");
        }
        buf.append("</div>\n");
        //_out.append(buf);
        //_out.flush();
        return buf.toString();
    }

    /**
     * <p>Get the navigation bar HTML.
     *
     * @return the nav bar HTML
     * @since 0.9.68+
     */
    public String getNavBarHtml() {
        return renderNavBar();
    }

    /**
     * <p>Render the NetDb search/lookup form.
     *
     * @throws IOException if writing to the console output fails
     * @since 0.9.28
     */
    private void renderLookupForm() throws IOException {
        StringBuilder buf = new StringBuilder(16*1024);
        buf.append("<form action=/netdb method=GET id=netdbSearch>\n<input type=hidden name=nonce value=")
           .append(getNonce())
           .append(">\n<table id=netdblookup><tr><th colspan=4>")
           .append(_t("Network Database Search"))
           .append("</th></tr>\n<tr><td><b>")
           .append(_t("Capabilities"))
           .append("</b></td><td><input type=text name=caps title=\"")
           .append(_t("e.g. f or XOfR"))
           .append("\"></td>\n<td><b>")
           .append(_t("Cost"))
           .append("</b></td><td><input type=text name=cost></td></tr>\n<tr><td><b>")
           .append(_t("Country"))
           .append("</b></td><td><select name=\"c\"><option value=\"\" selected></option>");
        Map<String, String> sorted = new TreeMap<>(Collator.getInstance());
        for (Map.Entry<String, String> e : _context.commSystem().getCountries().entrySet()) {
            String tr = Messages.getString(e.getValue(), _context, Messages.COUNTRY_BUNDLE_NAME);
            sorted.put(tr, e.getKey());
        }
        for (Map.Entry<String, String> e : sorted.entrySet()) {
            buf.append("<option value=\"").append(e.getValue()).append("\">").append(e.getKey()).append("</option>\n");
        }
        buf.append("</select></td>")
           .append("<td><b>").append(_t("Country Codes")).append("</b></td><td><input type=text name=cc title=\"e.g. cn hk\"></td></tr>\n")
           .append("<tr><td><b>").append(_t("Hash Prefix")).append("</b></td><td><input type=text name=r></td>\n")
           .append("<td><b>").append(_t("IP Address")).append("</b></td><td><input type=text name=ip ")
           .append("title=\"").append(_t("IPv4 or IPv6, /24,/16,/8 suffixes optional for IPv4, prefix ok for IPv6")).append("\"></td></tr>\n")
           .append("<tr><td><b>").append(_t("Hostname or b32")).append("</b></td><td><input type=text name=ls></td>\n")
           .append("<td><b>").append(_t("Router Family")).append("</b></td><td><input type=text name=fam></td></tr>\n")
           .append("<tr><td><b>").append(_t("IPv6 Prefix")).append("</b></td><td><input type=text name=ipv6></td>\n")
           .append("<td><b>MTU</b></td><td><input type=text name=mtu></td></tr>\n")
           .append("<tr><td><b>").append(_t("Single port or range")).append("</b></td><td><input type=text name=port></td>\n")
           .append("<td><b>").append(_t("Signature Type")).append("</b></td><td><select name=type><option value=\"\" selected></option>");
        for (SigType type : EnumSet.allOf(SigType.class)) {
            buf.append("<option value=\"").append(type).append("\">").append(type).append("</option>\n");
        }
        buf.append("</select></td></tr>\n")
           .append("<tr><td><b>").append(_t("SSU Capabilities")).append("</b></td><td><input type=text name=ssucaps></td>\n")
           .append("<td><b>").append(_t("Encryption Type")).append("</b></td><td><select name=etype><option value=\"\" selected></option>");
        for (EncType type : EnumSet.allOf(EncType.class)) {
            buf.append("<option value=\"").append(type).append("\">").append(type).append("</option>\n");
        }
        buf.append("</select>");
        buf.append("<tr><td><b>").append(_t("Router Version")).append("</b></td><td><input type=text name=v></td>\n")
           .append("<td><b>").append(_t("Transport")).append("</b></td><td><select name=tr><option value=\"\" selected>")
           .append("<option value=NTCP2>NTCP2</option>\n")
           .append("<option value=\"NTCP2_0\">NTCP2+MLKEM (any)</option>\n")
           .append("<option value=\"NTCP2_3\">NTCP2+MLKEM512</option>\n")
           .append("<option value=\"NTCP2_4\">NTCP2+MLKEM768</option>\n")
           .append("<option value=\"NTCP2_5\">NTCP2+MLKEM1024</option>\n")
           .append("<option value=SSU>SSU</option>\n")
           .append("<option value=SSU2>SSU2</option>\n")
           .append("</select></td></tr>\n")
           .append("<tr><td colspan=4 class=subheading><b>").append(_t("Add Sybil analysis (must pick at least one above)")).append("</b></td></tr>\n")
           .append("<tr id=sybilSearch><td><b>").append(_t("Sybil close to")).append("</b></td><td colspan=3><input type=text name=sybil2 ")
           .append("title=\"").append(_t("Router hash, destination hash, b32, or from address book")).append("\">&nbsp;")
           .append("<label for=closetorouter><b>").append(_t("or Sybil close to this router")).append("</b></label>")
           .append("<input type=checkbox class=optbox value=1 name=sybil id=closetorouter></td></tr>\n")
           .append("<tr><td colspan=4 class=optionsave><button type=submit class=search value=Lookup>")
           .append(_t("Lookup")).append("</button></td></tr>\n")
           .append("</table>\n</form>\n");
        _out.append(buf);
    }

    /**
     * <p>Creates a simplified search form: a select element listing all original
     * fields as options with grouped signature, encryption and transport
     * types, a single text input for the search value, and a submit button.
     * Includes tooltips and option groups for signatures, encryption types
     * and transport.
     * @throws IOException on write error
     */
    private void renderCompactLookupForm() throws IOException {
        StringBuilder buf = new StringBuilder(8192);
        buf.append("<div id=compactLookup hidden>\n<form action=/netdb method=GET id=netdbSearchCompact>\n")
           .append("<input type=hidden name=nonce value=").append(getNonce()).append(">\n")
           .append("<table id=netdblookup>\n")
           .append("<tr><td><select name=\"field\" title=\"").append(_t("Select the field to search on")).append("\">\n");

        // Regular fields map (excluding enum and transport types)
        class FieldInfo {
            final String label;
            final String tooltip;
            FieldInfo(String label, String tooltip) {
                this.label = label;
                this.tooltip = tooltip;
            }
        }
        Map<String, FieldInfo> regularFields = new LinkedHashMap<>();
        regularFields.put("caps", new FieldInfo(_t("Capabilities"), _t("e.g. f or XOfR")));
        regularFields.put("cost", new FieldInfo(_t("Cost"), ""));
        regularFields.put("c", new FieldInfo(_t("Country"), ""));
        regularFields.put("cc", new FieldInfo(_t("Country Codes"), _t("e.g. cn hk")));
        regularFields.put("r", new FieldInfo(_t("Hash Prefix"), ""));
        regularFields.put("ip", new FieldInfo(_t("IP Address"), _t("IPv4 or IPv6, /24,/16,/8 suffixes optional for IPv4, prefix ok for IPv6")));
        regularFields.put("ls", new FieldInfo(_t("Hostname or b32"), ""));
        regularFields.put("fam", new FieldInfo(_t("Router Family"), ""));
        regularFields.put("ipv6", new FieldInfo(_t("IPv6 Prefix"), ""));
        regularFields.put("mtu", new FieldInfo(_t("MTU"), ""));
        regularFields.put("port", new FieldInfo(_t("Single port or range"), ""));
        regularFields.put("ssucaps", new FieldInfo(_t("SSU Capabilities"), ""));
        regularFields.put("v", new FieldInfo(_t("Router Version"), ""));

        // Sort regularFields by label alphabetically
        List<Map.Entry<String, FieldInfo>> sortedEntries = new ArrayList<>(regularFields.entrySet());
        sortedEntries.sort(Comparator.comparing(e -> e.getValue().label));

        // Append sorted options
        for (Map.Entry<String, FieldInfo> e : sortedEntries) {
            buf.append("<option value=\"").append(e.getKey()).append("\"");
            if (!e.getValue().tooltip.isEmpty()) {
                buf.append(" title=\"").append(e.getValue().tooltip).append("\"");
            }
            buf.append(">").append(e.getValue().label).append("</option>\n");
        }

        // Add enum param keys only, no enum values here, user enters value in text input
        buf.append("<option value=\"type\">").append(_t("Signature Type")).append("</option>\n");
        buf.append("<option value=\"etype\">").append(_t("Encryption Type")).append("</option>\n");
        buf.append("<option value=\"tr\">").append(_t("Transport")).append("</option>\n");

        buf.append("</select></td>\n")
           .append("<td><input type=\"text\" name=\"query\" title=\"").append(_t("Enter search value here")).append("\"></td>\n")
           .append("<td><button type=\"submit\" class=search value=\"Lookup\">").append(_t("Lookup")).append("</button></td>\n")
           .append("</tr>\n</table>\n</form>\n</div>\n")
           .append("<noscript><style>#compactLookup{display:none!important}</style></noscript>\n");

        _out.append(buf);
    }

}
