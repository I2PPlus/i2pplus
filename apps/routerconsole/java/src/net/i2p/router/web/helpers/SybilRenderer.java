package net.i2p.router.web.helpers;

import static net.i2p.router.sybil.Util.biLog2;

import java.io.File;
import java.io.IOException;
import java.io.Serializable;
import java.io.Writer;
import java.math.BigInteger;
import java.text.Collator;
import java.text.DateFormat;
import java.text.DecimalFormat;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Collections;
import java.util.Comparator;
import java.util.Date;
import java.util.HashMap;
import java.util.Iterator;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import net.i2p.data.DataHelper;
import net.i2p.data.Hash;
import net.i2p.data.LeaseSet;
import net.i2p.data.router.RouterAddress;
import net.i2p.data.router.RouterInfo;
import net.i2p.data.router.RouterKeyGenerator;
import net.i2p.kademlia.XORComparator;
import net.i2p.router.RouterContext;
import net.i2p.router.peermanager.DBHistory;
import net.i2p.router.peermanager.PeerProfile;
import net.i2p.router.sybil.Analysis;
import net.i2p.router.sybil.Pair;
import net.i2p.router.sybil.PersistSybil;
import net.i2p.router.sybil.Points;
import net.i2p.router.tunnel.pool.TunnelPool;
import net.i2p.router.util.HashDistance;
import net.i2p.router.web.HelperBase;
import net.i2p.router.web.Messages;
import net.i2p.util.ConvertToHash;
import net.i2p.util.Log;
import net.i2p.util.Translate;

/**
 * <p>Renders Sybil attack analysis and detection information for debugging.
 * Displays router relationships, clustering analysis, and potential attack patterns.
 * Provides visualization of network topology and security metrics.
 * Adapted from {@link NetDbRenderer}; may become periodic router monitor.
 *
 * @since 0.9.24
 */
public class SybilRenderer {

    /** <p>The router context. */
    private final RouterContext _context;
    /** <p>Logger for the sybil page. */
    private final Log _log;
    /** <p>Formatter for numbers with two decimals. */
    private static final DecimalFormat TWO_DECIMALS = new DecimalFormat("#0.00");
    /**
     * <p>Formats a number with two decimals.
     *
     * @param val the number to format
     * @return the formatted text
     */
    private static String fmt(double val) { synchronized (TWO_DECIMALS) { return TWO_DECIMALS.format(val); } }

    /** <p>Maximum pairs counted per router. */
    private static final int PAIRMAX = Analysis.PAIRMAX;
    /** <p>Maximum points counted per router. */
    private static final int MAX = Analysis.MAX;
    /** <p>Minimum closeness counted as a match. */
    private static final double MIN_CLOSE = Analysis.MIN_CLOSE;
    /** <p>Minimum points shown on the page. */
    private static final double MIN_DISPLAY_POINTS = 20.0;
    /** <p>Hour ranges offered on the page. */
    private static final int[] HOURS = { 1, 3, 6, 12, 24, 7*24, 30*24, 0 };
    /** <p>Day ranges offered on the page. */
    private static final int[] DAYS = { 2, 7, 30, 90, 365, 0 };

    /**
     * <p>Renders the Sybil analysis tables for the console.
     *
     * @param ctx the router context supplying the analysis data and logging
     */
    public SybilRenderer(RouterContext ctx) {
        _context = ctx;
        _log = ctx.logManager().getLog(SybilRenderer.class);
    }

    /**
     * <p>Entry point.
     *
     * @param out the writer receiving the rendered HTML
     * @param nonce the CSP nonce the emitted markup references
     * @param mode what tab to show
     * @param date only for mode = 12
     * @return the net db summary
     * @throws IOException if the HTML cannot be written to the output
     */
    public String getNetDbSummary(Writer out, String nonce, int mode, long date) throws IOException {
        renderRouterInfoHTML(out, nonce, mode, date);
        return "";
    }

    /** <p>Orders router hashes by sybil points. */
    private static class PointsComparator implements Comparator<Hash>, Serializable {
         /** <p>The points, by router hash. */
         private final transient Map<Hash, Points> _points;

         /**
          * <p>Orders hashes by sybil score, most points first.
          *
          * @param points the points to compare by, by router hash
          */
         public PointsComparator(Map<Hash, Points> points) {
             _points = points;
         }
          /**
           * <p>Orders two hashes by their points, highest score first.
           */
          @Override
          public int compare(Hash l, Hash r) {
              // reverse
              return _points.get(r).compareTo(_points.get(l));
        }
    }

    /**
     * <p>Reverse points, then forward by text.
     * @since 0.9.38
     */
    private static class ReasonComparator implements Comparator<String>, Serializable {
          /** <p>Orders the sybil reasons by weight. */
          private ReasonComparator() {}

          /**
           * <p>Orders two reason strings by their point count.
           */
          @Override
          public int compare(String l, String r) {
             int lc = l.indexOf(':');
             int rc = r.indexOf(':');
             if (lc <= 0 || rc <= 0)
                 return 0;
             double ld;
             double rd;
             try {
                 ld = Double.parseDouble(l.substring(0, lc));
                 rd = Double.parseDouble(r.substring(0, rc));
             } catch (NumberFormatException nfe) {
                 return 0;
             }
             int rv = Double.compare(rd, ld);
             if (rv != 0)
                 return rv;
             return l.compareTo(r);
        }
    }

    /**
     * <p>The whole thing.
     *
     * @param out the writer receiving the rendered HTML
     * @param nonce the CSP nonce the emitted markup references
     * @param mode what tab to show
     * @param date only for mode = 12
     * @throws IOException if the HTML cannot be written to the output
     */
    private void renderRouterInfoHTML(Writer out, String nonce, int mode, long date) throws IOException {
        Hash us = _context.routerHash();
        Analysis analysis = Analysis.getInstance(_context);
        if (analysis == null) {
            // No client app manager, so no analysis was ever registered - a context
            // that is not a running router. Say so rather than failing the page.
            out.write("<h3 class=sybils>" + _t("Sybil analysis is not running") + "</h3>\n");
            return;
        }
        List<RouterInfo> ris = null;
        if (mode != 0 && (mode < 12 || mode == 17 || mode == 18)) {
            if (mode >= 2 && (mode <= 6 || mode == 17 || mode == 18)) {
                // review all routers for family and IP analysis
                ris = analysis.getAllRouters(us);
            } else {
                ris = analysis.getFloodfills(us);
            }
            if (ris.isEmpty()) {
                out.write("<h3 class=sybils>" + _t("No known routers") + "</h3>\n");
                return;
            }
        }

        StringBuilder buf = new StringBuilder(4*1024);
        PersistSybil PS = new PersistSybil(_context);
        PS.getBlocklistFile();
        File blocklistFile = PS.getBlocklistFile();
        boolean blocklistFileExists = blocklistFile.exists();
        buf.append("<div id=sybilnav>\n<ul>\n")
                   .append("<li id=reviewStored><a href=\"netdb?f=3\">")
                   .append(_t("Review stored analysis"))
                   .append("</a></li>\n")
                   .append("<li id=runNew><a href=\"netdb?f=3&amp;m=14\">")
                   .append(_t("Run new analysis"))
                   .append("</a></li>\n").append("<li id=configurePeriodic><a href=\"netdb?f=3&amp;m=15\">")
                   .append(_t("Configure periodic analysis"))
.append("</a></li>\n").append("<li id=banlisted><a href=\"/profiles?show=banned\">")
.append(_t("Review session bans"))
                   .append("</a></li>\n");
        if (blocklistFileExists) {
            buf.append("<li id=purgeBans><a href=\"netdb?f=3&amp;m=100\">")
               .append(_t("Delete Sybil Blocklist"))
               .append("</a></li>\n");
        }
        buf.append("<li id=floodfillSummary><a href=\"netdb?f=3&amp;m=1\">")
           .append(_t("Floodfill Summary"))
           .append("</a></li>\n").append("<li id=sameFamily><a href=\"netdb?f=3&amp;m=2\">")
           .append(_t("Same Family"))
           .append("</a></li>\n").append("<li><a href=\"netdb?f=3&amp;m=3\">")
           .append(_t("IP close to us"))
           .append("</a></li>\n")
           // netdb modes 4, 5, 6, 17 and 18 ("Same IP", "Same IPv4 /24" and
           // /16, "Same IPv6 /64" and /48) are implemented in
           // renderRouterInfoHTML() but are deliberately not linked from here.
           .append("<li><a href=\"netdb?f=3&amp;m=7\">")
           .append(_t("Pair distance"))
           .append("</a></li>\n")
           .append("<li><a href=\"netdb?f=3&amp;m=8\">")
           .append(_t("Close to us"))
           .append("</a></li>\n")
           .append("<li><a href=\"netdb?f=3&amp;m=9\">")
           .append(_t("Close to us tomorrow"))
           .append("</a></li>\n")
           .append("<li><a href=\"netdb?f=3&amp;m=10\">")
           .append(_t("DHT neighbors"))
           .append("</a></li>\n")
           .append("<li><a href=\"netdb?f=3&amp;m=11\">")
           .append(_t("Close to our destinations"))
           .append("</a></li>\n")
           .append("</ul>\n</div>\n");
        writeBuf(out, buf);

        double avgMinDist = 0;
        if (mode == 1 || mode == 8 || mode == 9 || mode == 10 || mode == 11) {
            avgMinDist = analysis.getAvgMinDist(ris);
        }
        Map<Hash, Points> points = new HashMap<>(64);

        if (mode == 0) {
            renderOverview(out, buf, nonce, analysis);
        } else if (mode == 1) {
            renderFFSummary(out, buf, ris, avgMinDist);
        } else if (mode == 2) {
            renderFamilySummary(out, buf, analysis, ris, points);
        } else if (mode == 3) {
            renderIPUsSummary(out, buf, analysis, ris, points);
        } else if (mode == 4) {
            renderIP32Summary(out, buf, analysis, ris, points);
        } else if (mode == 5) {
            renderIP24Summary(out, buf, analysis, ris, points);
        } else if (mode == 6) {
            renderIP16Summary(out, buf, analysis, ris, points);
        } else if (mode == 17) {
            renderIP64Summary(out, buf, analysis, ris, points);
        } else if (mode == 18) {
            renderIP48Summary(out, buf, analysis, ris, points);
        } else if (mode == 7) {
            renderPairSummary(out, buf, analysis, ris, points);
        } else if (mode == 8) {
            renderCloseSummary(out, buf, analysis, avgMinDist, ris, points);
        } else if (mode == 9) {
            renderCloseTmrwSummary(out, buf, analysis, us, avgMinDist, ris, points);
        } else if (mode == 10) {
            renderDHTSummary(out, buf, analysis, us, avgMinDist, ris, points);
        } else if (mode == 11) {
            renderDestSummary(out, buf, analysis, avgMinDist, ris, points);
        } else if (mode == 12) {
            // load stored analysis
            PersistSybil ps = analysis.getPersister();
            try {
                points = ps.load(date);
            } catch (IOException ioe) {
                _log.error("Failed to load stored sybil analysis for: " + date, ioe);
                out.write("<b>Failed to load analysis for " + DataHelper.formatTime(date).replace("-", " ") + "</b>: " +
                          DataHelper.escapeHTML(ioe.toString()));
                return;
            }
            if (points.isEmpty()) {
                _log.error("Empty stored sybil analysis or bad file format for: " + date);
                out.write("<b>Corrupt analysis file for " +  DataHelper.formatTime(date).replace("-", " ") + "</b>");
            } else {
                renderThreatsHTML(out, buf, date, points);
            }
        } else if (mode == 13 || mode == 16) {
            // run analysis and store it
            long now = _context.clock().now();
            points = analysis.backgroundAnalysis(mode == 16);
            if (!points.isEmpty()) {
                PersistSybil ps = analysis.getPersister();
                try {
                    ps.store(now, points);
                } catch (IOException ioe) {
                    out.write("<b>Failed to store analysis: " + ioe + "</b>");
                }
            }
            renderThreatsHTML(out, buf, now, points);
        } else if (mode == 14) {
            // show run form
            out.write("<div class=infohelp id=sybilanalysis>\n");
            renderRunForm(out, buf, nonce);
            out.write("</div>\n");
        } else if (mode == 15) {
            // show background form
            renderBackgroundForm(out, buf, nonce);
        } else if (mode == 100) {
            PersistSybil persistSybil = new PersistSybil(_context);
            persistSybil.deleteBlocklistFile();
            out.write("<div class=infohelp id=sybilanalysis>\n<b><i>");
            out.write("A restart is required to fully purge the Sybil blocklist.");
            out.write("</i></b></div>\n");
        } else {
            out.write("<div class=infohelp id=sybilanalysis>\n<b><i>");
            out.write("Unknown mode " + mode);
            out.write("</i></b></div>\n");
        }
        writeBuf(out, buf);
    }

    /**
     * <p>Render the sybil analysis overview section.
     *
     * @param out the writer receiving the rendered HTML
     * @param buf the scratch buffer the markup is built in
     * @param nonce the CSP nonce the emitted markup references
     * @param analysis supplies the persister the stored analyses are loaded from
     * @throws IOException if the HTML cannot be written to the output
     * @since 0.9.38
     */
    private void renderOverview(Writer out, StringBuilder buf, String nonce, Analysis analysis) throws IOException {
        PersistSybil ps = analysis.getPersister();
        List<Long> dates = ps.load();
        out.write("<p class=\"sybilinfo experimental\"><b>");
        out.write(_t("This is an experimental network database tool for debugging and analysis. " +
                   "Do not panic even if you see warnings indicated. " +
                   "Possible \"threats\" are summarized, however these are unlikely to be real threats. " +
                   "If you see anything you would like to discuss with the devs, contact us on IRC #i2p-dev."));
        out.write("</b></p>\n");
        out.write("<div class=infohelp id=sybilanalysis>\n");
        if (dates.isEmpty()) {
            out.write("<b><i>");
            out.write(_t("No stored analysis"));
            out.write("</b></i></div>");
        } else {
            buf.append("\n<form action=/netdb method=POST>\n" +
                       "<input type=hidden name=f value=3>\n" +
                       "<input type=hidden name=m value=12>\n" +
                       "<input type=hidden name=nonce value=\"")
               .append(nonce).append("\">\n<b>")
               .append(_t("Select stored analysis")).append(":</b> \n" +
                       "<select name=date>\n");
            boolean first = true;
            for (Long date : dates) {
                buf.append("<option value=\"").append(date).append('\"');
                if (first) {
                    buf.append(HelperBase.SELECTED);
                    first = false;
                }
                buf.append('>').append(DataHelper.formatTime(date.longValue()).replace("-", " ")).append("</option>\n");
            }
            buf.append("</select>\n<input type=submit name=action class=go value=")
               .append(_t("Review"))
               .append(">\n</form>\n</div>\n");
        }
        writeBuf(out, buf);
    }

    /**
     * <p>Render the form to start a new sybil analysis scan.
     *
     * @param out the writer receiving the rendered HTML
     * @param buf the scratch buffer the markup is built in
     * @param nonce the CSP nonce the emitted markup references
     * @throws IOException if the HTML cannot be written to the output
     * @since 0.9.38
     */
    private static void renderRunForm(Writer out, StringBuilder buf, String nonce) throws IOException {
        buf.append("<form class=sybilScan action=/netdb method=POST>\n<input type=hidden name=f value=3>\n" +
                   "<input type=hidden name=m value=13>\n<input type=hidden name=nonce value=\"")
           .append(nonce)
           .append("\">\n<table>\n<tr><td><b>")
           .append(_x("Run analysis on Floodfills only"))
           .append(":</b></td><td><input type=submit name=action class=go value=\"")
           .append(_x("Start Scan"))
           .append("\"></td></tr>\n</table>\n</form>\n<hr>\n");
        buf.append("<form class=sybilScan action=/netdb method=POST>\n" +
                   "<input type=hidden name=f value=3>\n" +
                   "<input type=hidden name=m value=16>\n" +
                   "<input type=hidden name=nonce value=\"")
           .append(nonce)
           .append("\">\n<table><tr><td><b>")
           .append(_x("Run analysis on all routers in NetDb"))
           .append(":</b></td><td><input type=submit name=action class=go value=\"")
           .append(_x("Start Scan"))
           .append("\"></td></tr>\n</table>\n</form>\n");
        writeBuf(out, buf);
    }

    /**
     * <p>Render the configuration form for background sybil analysis.
     *
     * @param out the writer receiving the rendered HTML
     * @param buf the scratch buffer the markup is built in
     * @param nonce the CSP nonce the emitted markup references
     * @throws IOException if the HTML cannot be written to the output
     * @since 0.9.38
     */
    private void renderBackgroundForm(Writer out, StringBuilder buf, String nonce) throws IOException {
        long freq = _context.getProperty(Analysis.PROP_FREQUENCY, Analysis.DEFAULT_FREQUENCY);
        buf.append("<form action=\"netdb\" method=POST>\n")
           .append("<input type=hidden name=f value=3>\n")
           .append("<input type=hidden name=m value=15>\n")
           .append("<input type=hidden name=nonce value=\"").append(nonce).append("\">\n<p class=sybilinfo><b>")
           .append(_t("The sybil detection routine can be configured to scan the Network Database on a regular interval, "))
           .append(_t("with the option to block peers meeting the configured threshold. "))
           .append(_t("Blocking peers prevents your router from building tunnels with them for the duration configured, or until the router is restarted."))
           .append("</b></p>\n<table id=sybilTask>\n<tr><th>")
           .append(_t("Configure Background Analysis"))
           .append("</th></tr>\n<tr><td>\n<div class=optionlist>\n<span class=nowrap><b>")
           .append(_t("Run task every"))
           .append(":</b>\n").append("<select name=runFrequency>\n");
        for (int i = 0; i < HOURS.length; i++) {
            buf.append("<option value=\"").append(HOURS[i]).append('"');
            long time = (long) HOURS[i] * 60*60*1000L;
            if (time == freq)
                buf.append(HelperBase.SELECTED);
            buf.append('>');
            if (HOURS[i] > 0)
                buf.append(DataHelper.formatDuration2(time));
            else
                buf.append(_t("Never"));
            buf.append("</option>\n");
        }
        boolean auto = _context.getProperty(Analysis.PROP_BLOCK, Analysis.DEFAULT_BLOCK);
        boolean nonff = _context.getBooleanProperty(Analysis.PROP_NONFF);
        String thresh = _context.getProperty(Analysis.PROP_THRESHOLD, Double.toString(Analysis.DEFAULT_BLOCK_THRESHOLD));
        long days = _context.getProperty(Analysis.PROP_BLOCKTIME, Analysis.DEFAULT_BLOCK_TIME) / (24*60*60*1000L);
        buf.append("</select>\n")
           .append("</span><br>\n<span class=nowrap><b>")
           .append(_t("Delete scans older than")).append(":</b>\n<select name=deleteAge>\n");
        long age = _context.getProperty(Analysis.PROP_REMOVETIME, Analysis.DEFAULT_REMOVE_TIME);
        for (int i = 0; i <DAYS.length; i++) {
            buf.append("<option value=\"").append(DAYS[i]).append('"');
            long time = DAYS[i] * 24L*60*60*1000;
            if (time == age)
                buf.append(HelperBase.SELECTED);
            buf.append('>');
            if (DAYS[i] > 0)
                buf.append(DataHelper.formatDuration2(time).replace("-", " "));
            else
                buf.append(_t("Never"));
            buf.append("</option>\n");
        }
        buf.append("</select>\n</span><br>\n<span class=nowrap><b>")
           .append(_t("Automatic blocking")).append(":</b><label><input type=checkbox class=\"optbox slider\" value=1 name=block");
        if (auto)
            buf.append(' ').append(HelperBase.CHECKED);
        buf.append(">").append(_t("Add detected sybils to banlist")).append("</label>")
           .append("</span><br>\n<span class=nowrap><b>")
           .append(_t("Block all detected sybils")).append(":</b><label><input type=checkbox class=\"optbox slider\" value=1 name=nonff");
        if (nonff)
            buf.append(' ').append(HelperBase.CHECKED);
        buf.append(">").append(_t("Include non-floodfill routers")).append("</label>")
           .append("</span><br>\n<span class=nowrap><b>")
           .append(_t("Minimum threshold for block")).append(":</b><input type=text name=threshold pattern=\"^[0-9]{1,4}\\.[0-9]{0,1}$\" value=\"")
           .append(thresh).append("\">").append(_t("threat points")).append("</span><br>\n<span class=nowrap><b>")
           .append(_t("Enforce block for")).append(":</b><input type=text name=days pattern=\"^[0-9]{1,4}$\" value=\"")
           .append(days).append("\">").append(_t("days")).append("</span><br>\n</td></tr>\n")
           .append("<tr><td class=optionsave><input type=submit name=action class=accept value=")
           .append(_t("Save")).append(">\n</div>\n</td></tr>\n</table>\n</form>\n");
        writeBuf(out, buf);
    }

    /**
     * <p>Render the floodfill summary section.
     *
     * @param out the writer receiving the rendered HTML
     * @param buf the scratch buffer the markup is built in
     * @param ris the known floodfills, counted but not listed here
     * @param avgMinDist the average closest-floodfill hash distance
     * @throws IOException if the HTML cannot be written to the output
     * @since 0.9.38 split out from renderRouterInfoHTML()
     */
    @SuppressWarnings("PMD.UnsynchronizedStaticFormatter")
    private synchronized void renderFFSummary(Writer out, StringBuilder buf, List<RouterInfo> ris, double avgMinDist) throws IOException {
        renderRouterInfo(buf, _context.router().getRouterInfo(), null, true, false);
        buf.append("<h3 id=known class=sybils>").append(_t("Known Floodfills")).append(": ").append(ris.size()).append("</h3>\n")
           .append("<div id=sybils_summary>\n")
           .append("<b>").append(_t("Average closest floodfill distance")).append(":</b> ").append(fmt(avgMinDist)).append("<br>\n")
           .append("<b>").append(_t("Routing Data")).append(":</b> ").append(DataHelper.formatTime(_context.routerKeyGenerator().getLastChanged())).append("<br>\n")
           .append("<b>").append(_t("Rotates in")).append(":</b> ").append(DataHelper.formatDuration(_context.routerKeyGenerator().getTimeTillMidnight())).append("\n")
           .append("</div>\n");
        writeBuf(out, buf);
    }

    /**
     * <p>Render the family group summary section.
     *
     * @param out the writer receiving the rendered HTML
     * @param buf the scratch buffer the markup is built in
     * @param analysis computes the family groups
     * @param ris the routers to group by family tag
     * @param points updated with threat points for grouped routers
     * @throws IOException if the HTML cannot be written to the output
     * @since 0.9.38 split out from renderRouterInfoHTML()
     */
    private void renderFamilySummary(Writer out, StringBuilder buf, Analysis analysis, List<RouterInfo> ris, Map<Hash, Points> points) throws IOException {
        Map<String, List<RouterInfo>> fmap = analysis.calculateIPGroupsFamily(ris, points);
        renderIPGroupsFamily(out, buf, fmap);
    }

    /**
     * <p>Render the IP group summary for our own IP address.
     *
     * @param out the writer receiving the rendered HTML
     * @param buf the scratch buffer the markup is built in
     * @param analysis groups the routers sharing our IP or prefix
     * @param ris the routers to test against our addresses
     * @param points updated with threat points for grouped routers
     * @throws IOException if the HTML cannot be written to the output
     * @since 0.9.38 split out from renderRouterInfoHTML()
     */
    private void renderIPUsSummary(Writer out, StringBuilder buf, Analysis analysis, List<RouterInfo> ris, Map<Hash, Points> points) throws IOException {
        List<RouterInfo> ri32 = new ArrayList<>(4);
        List<RouterInfo> ri24 = new ArrayList<>(4);
        List<RouterInfo> ri16 = new ArrayList<>(4);
        List<RouterInfo> ri64 = new ArrayList<>(4);
        List<RouterInfo> ri48 = new ArrayList<>(4);
        analysis.calculateIPGroupsUs(ris, points, ri32, ri24, ri16, ri64, ri48);
        renderIPGroupsUs(out, buf, ri32, ri24, ri16, ri64, ri48);
    }

    /**
     * <p>Render the /32 IP group summary.
     *
     * @param out the writer receiving the rendered HTML
     * @param buf the scratch buffer the markup is built in
     * @param analysis computes the groups of routers sharing one IPv4
     * @param ris the routers to group by full IPv4 address
     * @param points updated with threat points for grouped routers
     * @throws IOException if the HTML cannot be written to the output
     * @since 0.9.38 split out from renderRouterInfoHTML()
     */
    private void renderIP32Summary(Writer out, StringBuilder buf, Analysis analysis, List<RouterInfo> ris, Map<Hash, Points> points) throws IOException {
        Map<Integer, List<RouterInfo>> map = analysis.calculateIPGroups32(ris, points);
        renderIPGroups32(out, buf, map);
    }

    /**
     * <p>Render the /24 IP group summary.
     *
     * @param out the writer receiving the rendered HTML
     * @param buf the scratch buffer the markup is built in
     * @param analysis computes the groups sharing an IPv4 /24
     * @param ris the routers to group by IPv4 /24 prefix
     * @param points updated with threat points for grouped routers
     * @throws IOException if the HTML cannot be written to the output
     * @since 0.9.38 split out from renderRouterInfoHTML()
     */
    private void renderIP24Summary(Writer out, StringBuilder buf, Analysis analysis, List<RouterInfo> ris, Map<Hash, Points> points) throws IOException {
        Map<Integer, List<RouterInfo>> map = analysis.calculateIPGroups24(ris, points);
        renderIPGroups24(out, buf, map);
    }

    /**
     * <p>Render the /16 IP group summary.
     *
     * @param out the writer receiving the rendered HTML
     * @param buf the scratch buffer the markup is built in
     * @param analysis computes the groups sharing an IPv4 /16
     * @param ris the routers to group by IPv4 /16 prefix
     * @param points updated with threat points for grouped routers
     * @throws IOException if the HTML cannot be written to the output
     * @since 0.9.38 split out from renderRouterInfoHTML()
     */
    private void renderIP16Summary(Writer out, StringBuilder buf, Analysis analysis, List<RouterInfo> ris, Map<Hash, Points> points) throws IOException {
        Map<Integer, List<RouterInfo>> map = analysis.calculateIPGroups16(ris, points);
        renderIPGroups16(out, buf, map);
    }

    /**
     * <p>Render the /64 IPv6 group summary.
     *
     * @param out the writer receiving the rendered HTML
     * @param buf the scratch buffer the markup is built in
     * @param analysis computes the groups sharing an IPv6 /64
     * @param ris the routers to group by IPv6 /64 prefix
     * @param points updated with threat points for grouped routers
     * @throws IOException if the HTML cannot be written to the output
     * @since 0.9.57
     */
    private void renderIP64Summary(Writer out, StringBuilder buf, Analysis analysis, List<RouterInfo> ris, Map<Hash, Points> points) throws IOException {
        Map<Long, List<RouterInfo>> map = analysis.calculateIPGroups64(ris, points);
        renderIPGroups64(out, buf, map);
    }

    /**
     * <p>Render the /48 IPv6 group summary.
     *
     * @param out the writer receiving the rendered HTML
     * @param buf the scratch buffer the markup is built in
     * @param analysis computes the groups sharing an IPv6 /48
     * @param ris the routers to group by IPv6 /48 prefix
     * @param points updated with threat points for grouped routers
     * @throws IOException if the HTML cannot be written to the output
     * @since 0.9.57
     */
    private void renderIP48Summary(Writer out, StringBuilder buf, Analysis analysis, List<RouterInfo> ris, Map<Hash, Points> points) throws IOException {
        Map<Long, List<RouterInfo>> map = analysis.calculateIPGroups48(ris, points);
        renderIPGroups48(out, buf, map);
    }

    /**
     * <p>Render the pairwise distance summary.
     *
     * @param out the writer receiving the rendered HTML
     * @param buf the scratch buffer the markup is built in
     * @param analysis computes the closest floodfill pairs
     * @param ris the floodfills whose pairwise hash distances are measured
     * @param points updated with threat points for close pairs
     * @throws IOException if the HTML cannot be written to the output
     * @since 0.9.38 split out from renderRouterInfoHTML()
     */
    private void renderPairSummary(Writer out, StringBuilder buf, Analysis analysis, List<RouterInfo> ris, Map<Hash, Points> points) throws IOException {
        // Pairwise distance analysis
        List<Pair> pairs = new ArrayList<>(PAIRMAX);
        double avg = analysis.calculatePairDistance(ris, points, pairs);
        renderPairDistance(out, buf, pairs, avg);
    }

    /**
     * <p>Render the closest floodfills to our routing key.
     *
     * @param out the writer receiving the rendered HTML
     * @param buf the scratch buffer the markup is built in
     * @param analysis scores the floodfills close to our routing key
     * @param avgMinDist the average minimum floodfill hash distance
     * @param ris the floodfills, sorted in place by distance to our key
     * @param points updated with threat points for close floodfills
     * @throws IOException if the HTML cannot be written to the output
     * @since 0.9.38 split out from renderRouterInfoHTML()
     */
    private void renderCloseSummary(Writer out, StringBuilder buf, Analysis analysis, double avgMinDist, List<RouterInfo> ris, Map<Hash, Points> points) throws IOException {
        // Distance to our router analysis
        buf.append("<h3 id=ritoday class=sybils>").append(_t("Closest Floodfills to Our Routing Key (Where we Store our RI)")).append("</h3>\n")
           .append("<p class=sybil_info><a href=\"/netdb?caps=f&amp;sybil\">See all</a></p>\n");
        Hash ourRKey = _context.router().getRouterInfo().getRoutingKey();
        analysis.calculateRouterInfo(ourRKey, "our rkey", ris, points);
        renderRouterInfoHTML(out, buf, ourRKey, avgMinDist, ris);
    }

    /**
     * <p>Render the closest floodfills to tomorrow's routing key.
     *
     * @param out the writer receiving the rendered HTML
     * @param buf the scratch buffer the markup is built in
     * @param analysis scores the floodfills close to tomorrow's key
     * @param us our router hash, the base tomorrow's routing key is derived from
     * @param avgMinDist the average minimum floodfill hash distance
     * @param ris the floodfills, sorted in place by distance to that key
     * @param points updated with threat points for close floodfills
     * @throws IOException if the HTML cannot be written to the output
     * @since 0.9.38 split out from renderRouterInfoHTML()
     */
    private void renderCloseTmrwSummary(Writer out, StringBuilder buf, Analysis analysis, Hash us, double avgMinDist, List<RouterInfo> ris, Map<Hash, Points> points) throws IOException {
        // Distance to our router analysis
        RouterKeyGenerator rkgen = _context.routerKeyGenerator();
        Hash nkey = rkgen.getNextRoutingKey(us);
        buf.append("<h3 id=ritmrw class=sybils>").append(_t("Closest Floodfills to Tomorrow's Routing Key (Where we will Store our RI)")).append("</h3>\n")
           .append("<p class=sybil_info><a href=\"/netdb?caps=f&amp;sybil\">See all</a></p>\n");
        analysis.calculateRouterInfo(nkey, "our rkey (tomorrow)", ris, points);
        renderRouterInfoHTML(out, buf, nkey, avgMinDist, ris);
    }

    /**
     * <p>Render the closest floodfills to our router hash.
     *
     * @param out the writer receiving the rendered HTML
     * @param buf the scratch buffer the markup is built in
     * @param analysis scores the floodfills close to our router hash
     * @param us our router hash, the reference the distances are measured from
     * @param avgMinDist the average minimum floodfill hash distance
     * @param ris the floodfills, sorted in place by distance to our hash
     * @param points updated with threat points for close floodfills
     * @throws IOException if the HTML cannot be written to the output
     * @since 0.9.38 split out from renderRouterInfoHTML()
     */
    private void renderDHTSummary(Writer out, StringBuilder buf, Analysis analysis, Hash us, double avgMinDist, List<RouterInfo> ris, Map<Hash, Points> points) throws IOException {
        buf.append("<h3 id=dht class=sybils>").append(_t("Closest Floodfills to Our Router Hash (DHT Neighbors if we are Floodfill)")).append("</h3>\n");
        analysis.calculateRouterInfo(us, "our router", ris, points);
        renderRouterInfoHTML(out, buf, us, avgMinDist, ris);
    }

    /**
     * <p>Render the closest floodfills to our published destinations.
     *
     * @param out the writer receiving the rendered HTML
     * @param buf the scratch buffer the markup is built in
     * @param analysis scores the floodfills close to each destination key
     * @param avgMinDist the average minimum floodfill hash distance
     * @param ris the floodfills, re-sorted in place for each destination key
     * @param points updated with threat points for close floodfills
     * @throws IOException if the HTML cannot be written to the output
     * @since 0.9.38 split out from renderRouterInfoHTML()
     */
    private void renderDestSummary(Writer out, StringBuilder buf, Analysis analysis, double avgMinDist, List<RouterInfo> ris, Map<Hash, Points> points) throws IOException {
        // Distance to our published destinations analysis
        RouterKeyGenerator rkgen = _context.routerKeyGenerator();
        buf.append("<h3 id=dest class=sybils>").append(_t("Floodfills Close to Our Destinations")).append("</h3>\n");
        Map<Hash, TunnelPool> clientInboundPools = _context.tunnelManager().getInboundClientPools();
        List<Hash> destinations = new ArrayList<>(clientInboundPools.keySet());
        for (Iterator<Hash> iter = destinations.iterator(); iter.hasNext(); ) {
            Hash client = iter.next();
            if (!_context.clientManager().isLocal(client) ||
                !_context.clientManager().shouldPublishLeaseSet(client) ||
                _context.netDb().lookupLeaseSetLocally(client) == null) {
                iter.remove();
            }
        }
        if (destinations.isEmpty()) {
            buf.append("<p class=notfound>").append(_t("None")).append("</p>\n");
            writeBuf(out, buf);
            return;
        }
        for (Hash client : destinations) {
            LeaseSet ls = _context.netDb().lookupLeaseSetLocally(client);
            if (ls == null)
                continue;
            Hash rkey = ls.getRoutingKey();
            TunnelPool in = clientInboundPools.get(client);
            String name = (in != null) ? DataHelper.escapeHTML(in.getSettings().getDestinationNickname()) : client.toBase64().substring(0,4);
            String lsHash = ls.getHash().toBase64();
            buf.append("<h3 class=sybils>").append(_t("Closest floodfills to the Routing Key for"))
               .append(" ").append(name).append(" (").append(_t("where we store our LS")).append(")</h3>")
               .append("<p class=sybil_info><a href=\"/netdb?caps=f&amp;sybil=").append(lsHash).append("\">See all</a></p>\n");
            analysis.calculateRouterInfo(rkey, name, ris, points);
            renderRouterInfoHTML(out, buf, rkey, avgMinDist, ris);
            Hash nkey = rkgen.getNextRoutingKey(ls.getHash());
            buf.append("<h3 class=sybils>").append(_t("Closest floodfills to Tomorrow's Routing Key for"))
               .append(" ").append(name).append(" (").append(_t("where we will store our LS")).append(")</h3>")
               .append("<p class=sybil_info><a href=\"/netdb?caps=f&amp;sybil=").append(lsHash).append("\">See all</a></p>\n");
            analysis.calculateRouterInfo(nkey, name + " (tomorrow)", ris, points);
            renderRouterInfoHTML(out, buf, nkey, avgMinDist, ris);
        }
    }

    /**
     * <p>Render the threats analysis HTML section.
     *
     * @param out the writer receiving the rendered HTML
     * @param buf the scratch buffer the markup is built in
     * @param date ms since the epoch of the analysis being displayed
     * @param points threat points per router hash, only those at or above the
     *               display threshold are rendered
     * @throws IOException if the HTML cannot be written to the output
     * @since 0.9.38 split out from renderRouterInfoHTML()
     */
    @SuppressWarnings("PMD.UnsynchronizedStaticFormatter")
    private synchronized void renderThreatsHTML(Writer out, StringBuilder buf, long date, Map<Hash, Points> points) throws IOException {
        double threshold = Analysis.DEFAULT_BLOCK_THRESHOLD;
        try {
            threshold = Double.parseDouble(_context.getProperty(Analysis.PROP_THRESHOLD, Double.toString(threshold)));
            if (threshold < Analysis.MIN_BLOCK_POINTS)
                threshold = Analysis.MIN_BLOCK_POINTS;
        } catch (NumberFormatException nfe) { /* ignored */ }
        final double minDisplay = Math.min(threshold, MIN_DISPLAY_POINTS);
        if (!points.isEmpty()) {
            List<Hash> warns = new ArrayList<>(points.keySet());
            Collections.sort(warns, new PointsComparator(points));
            ReasonComparator rcomp = new ReasonComparator();
            buf.append("<h3 id=threats class=sybils>").append(_t("Routers with Most Threat Points"))
               .append("<span style=float:right>")
               .append(DataHelper.formatTime(date).replace("-", " ")).append("</span></h3>\n");
            for (Hash h : warns) {
                Points pp = points.get(h);
                double p = pp.getPoints();
                if (p < minDisplay)
                    break;  // sorted
                buf.append("<span class=sybil_wrap>\n");
                if (p >= 100)
                    buf.append("<p class=\"threatpoints hot\"><b>");
                else
                    buf.append("<p class=threatpoints><b>");
                buf.append(_t("Threat Points")).append(": ").append(fmt(p).replace(".00", "")).append("</b></p>\n<ul>\n");
                List<String> reasons = pp.getReasons();
                if (reasons.size() > 1)
                    Collections.sort(reasons, rcomp);
                for (String s : reasons) {
                    int c = s.indexOf(':');
                    if (c <= 0)
                        continue;
                    buf.append("<li><b>").append(s, 0, c+1).append("</b>").append(s, c+1, s.length()).append("</li>\n");
                }
                buf.append("</ul>\n");
                RouterInfo ri = (RouterInfo) _context.netDb().lookupLocallyWithoutValidation(h);
                if (ri != null) {
                    renderRouterInfo(buf, ri, null, false, false);
                } else {
                    String hash = h.toBase64();
                    buf.append("<table class=sybil_routerinfo id=hash_").append(hash,0,6).append(">\n<tr>" +
                               "<th><b>" + _t("Router") + ":</b> <code>").append(hash).append("</code></th>" +
                               "<th colspan=2><b style=float:right>" + _t("Router info not available") +
                               "</b></th></tr>\n</table>\n");
                }
                buf.append("</span>");
            }
        }
        writeBuf(out, buf);
    }

    /**
     * <p>Render the floodfill pairwise distance table.
     *
     * @param out the writer receiving the rendered HTML
     * @param buf the scratch buffer the markup is built in
     * @param pairs the closest floodfill pairs, sorted by ascending hash distance
     *              and capped at PAIRMAX; the loop breaks once MIN_CLOSE is passed
     * @param avg the average pairwise floodfill hash distance, shown in the header
     * @throws IOException if the HTML cannot be written to the output
     */
    @SuppressWarnings("PMD.UnsynchronizedStaticFormatter")
    private synchronized void renderPairDistance(Writer out, StringBuilder buf, List<Pair> pairs, double avg) throws IOException {
        buf.append("<h3 class=sybils>").append(_t("Average Floodfill Distance is")).append(" ").append(fmt(avg)).append("</h3>\n" +
                   "<h3 id=pairs class=sybils>").append(_t("Closest Floodfill Pairs by Hash")).append("</h3>\n");

        for (Pair p : pairs) {
            double distance = biLog2(p.dist);
            double point = MIN_CLOSE - distance;
            // limit display
            if (point < 2)
                break;  // sorted;
            buf.append("<p class=hashdist><b>").append(_t("Hash Distance")).append(": ").append(fmt(distance)).append(": </b>" +
                       "</p>\n");
            renderRouterInfo(buf, p.r1, null, false, false);
            renderRouterInfo(buf, p.r2, null, false, false);
        }
        writeBuf(out, buf);
    }

    /**
     * <p>Orders keys by how many routers share each.
     *
     * @param <K> the key type compared
     */
    private static class FooComparator<K extends Comparable> implements Comparator<K>, Serializable {
         /** <p>The routers, by key. */
         private final Map<K, List<RouterInfo>> _o;
         /**
          * <p>Orders keys by how many routers share each, most first.
          *
          * @param o the routers, by key, to compare by
          */
         public FooComparator(Map<K, List<RouterInfo>> o) { _o = o;}
          /**
           * <p>Orders two keys by shared-router count, then naturally.
           */
         @SuppressWarnings("unchecked")
          @Override
          public int compare(K l, K r) {
              // reverse by count
              int rv = _o.get(r).size() - _o.get(l).size();
             if (rv != 0)
                 return rv;
             // forward by IP
             return l.compareTo(r);
        }
    }

    /** <p>Orders names by how many routers share each. */
    private static class FoofComparator implements Comparator<String>, Serializable {
         /** <p>The routers, by name. */
         private final Map<String, List<RouterInfo>> _o;
         /** <p>Collator comparing the names. */
         private final Collator _comp = Collator.getInstance();
         /**
          * <p>Orders names by how many routers share each, most first.
          *
          * @param o the routers, by name, to compare by
          */
         public FoofComparator(Map<String, List<RouterInfo>> o) { _o = o;}
          /**
           * <p>Orders two names by shared-router count, then by collation.
           */
          @Override
          public int compare(String l, String r) {
              // reverse by count
              int rv = _o.get(r).size() - _o.get(l).size();
             if (rv != 0)
                 return rv;
             // forward by name
             return _comp.compare(l, r);
        }
    }

    /**
     * <p>Render the HTML for IP groups matching our own IP address.
     *
     * @param out the writer receiving the rendered HTML
     * @param buf the scratch buffer the markup is built in
     * @param ri32 routers sharing our exact IPv4 address
     * @param ri24 routers sharing our IPv4 /24
     * @param ri16 routers sharing our IPv4 /16
     * @param ri64 routers sharing our IPv6 /64
     * @param ri48 routers sharing our IPv6 /48
     * @throws IOException if the HTML cannot be written to the output
     */
    private void renderIPGroupsUs(Writer out, StringBuilder buf, List<RouterInfo> ri32,
                                  List<RouterInfo> ri24, List<RouterInfo> ri16,
                                  List<RouterInfo> ri64, List<RouterInfo> ri48) throws IOException {
        buf.append("<h3 id=ourIP class=sybils>").append(_t("Routers close to Our IP")).append("</h3>\n");
        boolean found = false;
        for (RouterInfo info : ri32) {
             buf.append("<p class=sybil_info><b>");
             buf.append(_t("Same IP as us"));
             buf.append(":</b></p>\n");
             renderRouterInfo(buf, info, null, false, false);
             found = true;
        }
        for (RouterInfo info : ri24) {
             buf.append("<p class=sybil_info><b>");
             buf.append(_t("Same IPv4 /24 as us"));
             buf.append(":</b></p>\n");
             renderRouterInfo(buf, info, null, false, false);
             found = true;
        }
        for (RouterInfo info : ri16) {
             buf.append("<p class=sybil_info><b>");
             buf.append(_t("Same IPv4 /16 as us"));
             buf.append(":</b></p>\n");
             renderRouterInfo(buf, info, null, false, false);
             found = true;
        }
        for (RouterInfo info : ri64) {
             buf.append("<p class=sybil_info><b>");
             buf.append(_t("Same IPv6 /64 as us"));
             buf.append(":</b></p>\n");
             renderRouterInfo(buf, info, null, false, false);
             found = true;
        }
        for (RouterInfo info : ri48) {
             buf.append("<p class=sybil_info><b>");
             buf.append(_t("Same IPv6 /48 as us"));
             buf.append(":</b></p>\n");
             renderRouterInfo(buf, info, null, false, false);
             found = true;
        }
        if (!found) {
            buf.append("<p class=notfound>").append(_t("None")).append("</p>\n");
        }
        writeBuf(out, buf);
    }

    /**
     * <p>Render the HTML for /32 IP groups (same IPv4 address).
     *
     * @param out the writer receiving the rendered HTML
     * @param buf the scratch buffer the markup is built in
     * @param map groups of 2 or more routers sharing one IPv4, keyed by that address
     * @throws IOException if the HTML cannot be written to the output
     */
    private void renderIPGroups32(Writer out, StringBuilder buf, Map<Integer, List<RouterInfo>> map) throws IOException {
        buf.append("<h3 id=sameIP class=sybils>").append(_t("Routers with the same IPv4")).append("</h3>\n");
        List<Integer> foo = new ArrayList<>(map.keySet());
        Collections.sort(foo, new FooComparator<>(map));
        boolean found = false;
        for (Integer ii : foo) {
            List<RouterInfo> ris = map.get(ii);
            int count = ris.size();
            int i = ii.intValue();
            int i0 = (i >> 24) & 0xff;
            int i1 = (i >> 16) & 0xff;
            int i2 = (i >> 8) & 0xff;
            int i3 = i & 0xff;
            String sip = i0 + "." + i1 + '.' + i2 + '.' + i3;
            buf.append("<p class=sybil_info><b>").append(count).append(" ").append(_t("routers with IP")).append(" <a href=\"/netdb?ip=")
               .append(sip).append("&amp;sybil\">").append(sip)
               .append("</a>:</b></p>\n");
            for (RouterInfo info : ris) {
                found = true;
                renderRouterInfo(buf, info, null, false, false);
            }
        }
        if (!found)
            buf.append("<p class=notfound>").append(_t("None")).append("</p>\n");
        writeBuf(out, buf);
    }

    /**
     * <p>Render the HTML for /24 IP groups.
     *
     * @param out the writer receiving the rendered HTML
     * @param buf the scratch buffer the markup is built in
     * @param map groups of 2 or more routers sharing an IPv4 /24, keyed by the prefix
     * @throws IOException if the HTML cannot be written to the output
     */
    private void renderIPGroups24(Writer out, StringBuilder buf, Map<Integer, List<RouterInfo>> map) throws IOException {
        buf.append("<h3 id=same24 class=sybils>").append(_t("Routers in the same IPv4 /24")).append("</h3>\n");
        List<Integer> foo = new ArrayList<>(map.keySet());
        Collections.sort(foo, new FooComparator<>(map));
        boolean found = false;
        for (Integer ii : foo) {
            List<RouterInfo> ris = map.get(ii);
            int count = ris.size();
            int i = ii.intValue();
            int i0 = i >> 16;
            int i1 = (i >> 8) & 0xff;
            int i2 = i & 0xff;
            String sip = i0 + "." + i1 + '.' + i2 + ".0/24";
            buf.append("<p class=sybil_info><b>").append(count).append(" ").append(_t("routers with IP")).append(" <a href=\"/netdb?ip=")
               .append(sip).append("&amp;sybil\">").append(sip)
               .append("</a>:</b></p>\n");
            for (RouterInfo info : ris) {
                found = true;
                renderRouterInfo(buf, info, null, false, false);
            }
        }
        if (!found)
            buf.append("<p class=notfound>").append(_t("None")).append("</p>\n");
        writeBuf(out, buf);
    }

    /**
     * <p>Render the HTML for /16 IP groups.
     *
     * @param out the writer receiving the rendered HTML
     * @param buf the scratch buffer the markup is built in
     * @param map groups of 4 or more routers sharing an IPv4 /16, keyed by the prefix
     * @throws IOException if the HTML cannot be written to the output
     */
    private void renderIPGroups16(Writer out, StringBuilder buf, Map<Integer, List<RouterInfo>> map) throws IOException {
        buf.append("<h3 id=same16 class=sybils>").append(_t("Routers in the same IPv4 /16 (4 minimum)")).append("</h3>\n");
        List<Integer> foo = new ArrayList<>(map.keySet());
        Collections.sort(foo, new FooComparator<>(map));
        boolean found = false;
        for (Integer ii : foo) {
            List<RouterInfo> ris = map.get(ii);
            int count = ris.size();
            int i = ii.intValue();
            int i0 = i >> 8;
            int i1 = i & 0xff;
            String sip = i0 + "." + i1 + ".0.0/16";
            buf.append("<p class=sybil_info><b>").append(count).append(" ").append(_t("routers with IP")).append(" <a href=\"/netdb?ip=")
               .append(sip).append("&amp;sybil\">").append(sip)
               .append("</a></b></p>\n");
            for (RouterInfo info : ris) {
                found = true;
                renderRouterInfo(buf, info, null, false, false);
            }
        }
        if (!found)
            buf.append("<p class=notfound>").append(_t("None")).append("</p>\n");
        writeBuf(out, buf);
    }

    /**
     * <p>Render the HTML for /64 IPv6 groups.
     *
     * @param out the writer receiving the rendered HTML
     * @param buf the scratch buffer the markup is built in
     * @param map groups of 2 or more routers sharing an IPv6 /64, keyed by the prefix
     * @throws IOException if the HTML cannot be written to the output
     * @since 0.9.57
     */
    private void renderIPGroups64(Writer out, StringBuilder buf, Map<Long, List<RouterInfo>> map) throws IOException {
        buf.append("<h3 id=same64 class=sybils>Routers in the same IPv6 /64</h3>");
        List<Long> foo = new ArrayList<>(map.keySet());
        Collections.sort(foo, new FooComparator<>(map));
        boolean found = false;
        for (Long ii : foo) {
            List<RouterInfo> ris = map.get(ii);
            int count = ris.size();
            long i = ii.longValue();
            int i0 = (int) ((i >> 48) & 0xffff);
            int i2 = (int) ((i >> 32) & 0xffff);
            int i4 = (int) ((i >> 16) & 0xffff);
            int i6 = (int) (i & 0xffff);
            String sip = Integer.toString(i0, 16) + ":" + Integer.toString(i2, 16) + ':' +
                         Integer.toString(i4, 16) + ':' + Integer.toString(i6, 16) + "::";
            buf.append("<p class=sybil_info><b>").append(count).append(" routers with IP <a href=\"/netdb?ip=")
               .append(sip).append("&amp;sybil\">").append(sip)
               .append("</a></b></p>\n");
            for (RouterInfo info : ris) {
                found = true;
                renderRouterInfo(buf, info, null, false, false);
            }
        }
        if (!found)
            buf.append("<p class=notfound>").append(_t("None")).append("</p>\n");
        writeBuf(out, buf);
    }

    /**
     * <p>Render the HTML for /48 IPv6 groups.
     *
     * @param out the writer receiving the rendered HTML
     * @param buf the scratch buffer the markup is built in
     * @param map groups of 4 or more routers sharing an IPv6 /48, keyed by the prefix
     * @throws IOException if the HTML cannot be written to the output
     * @since 0.9.57
     */
    private void renderIPGroups48(Writer out, StringBuilder buf, Map<Long, List<RouterInfo>> map) throws IOException {
        buf.append("<h3 id=same48 class=sybils>Routers in the same IPv6 /48 (4 minimum)</h3>");
        List<Long> foo = new ArrayList<>(map.keySet());
        Collections.sort(foo, new FooComparator<>(map));
        boolean found = false;
        for (Long ii : foo) {
            List<RouterInfo> ris = map.get(ii);
            int count = ris.size();
            long i = ii.longValue();
            int i0 = (int) ((i >> 32) & 0xffff);
            int i2 = (int) ((i >> 16) & 0xffff);
            int i4 = (int) (i & 0xffff);
            String sip = Integer.toString(i0, 16) + ":" + Integer.toString(i2, 16) + ':' +
                         Integer.toString(i4, 16) + "::";
            buf.append("<p class=sybil_info><b>").append(count).append(" routers with IP <a href=\"/netdb?ip=")
               .append(sip).append("&amp;sybil\">").append(sip)
               .append("</a></b></p>");
            for (RouterInfo info : ris) {
                found = true;
                renderRouterInfo(buf, info, null, false, false);
            }
        }
        if (!found)
            buf.append("<p class=notfound>").append(_t("None")).append("</p>\n");
        writeBuf(out, buf);
    }

    /**
     * <p>Render the HTML for router family groups.
     *
     * @param out the writer receiving the rendered HTML
     * @param buf the scratch buffer the markup is built in
     * @param map routers grouped by family tag, single-member families not displayed
     * @throws IOException if the HTML cannot be written to the output
     */
    private void renderIPGroupsFamily(Writer out, StringBuilder buf, Map<String, List<RouterInfo>> map) throws IOException {
        buf.append("<h3 id=samefamily class=sybils>").append(_t("Routers in the same Family"))
           .append("</h3><div class=\"sybil_container\">\n");
        List<String> foo = new ArrayList<>(map.keySet());
        Collections.sort(foo, new FoofComparator(map));
        boolean found = false;
        for (String s : foo) {
            List<RouterInfo> list = map.get(s);
            int count = list.size();
            String ss = DataHelper.escapeHTML(s);
            if (count > 1) {
                buf.append("<p class=family><b>").append(count).append(' ').append(_t("routers in family"))
                   .append(":</b> &nbsp;<wbr><a href=\"/netdb?fam=").append(ss).append("&amp;sybil\">").append(ss).append("</a></p>\n");
                found = true;
            }
                // limit display
                //renderRouterInfo(buf, info, null, false, false);
        }
        if (!found)
            buf.append("<p class=notfound>").append(_t("None")).append("</p>\n");
        buf.append("</div>");
        writeBuf(out, buf);
    }

    /**
     * <p>Render routers closer than MIN_CLOSE up to MAX routers.
     *
     * @param out the writer receiving the rendered HTML
     * @param buf the scratch buffer the markup is built in
     * @param us the reference hash distances are measured from, or null to omit
     *           the distance row
     * @param avgMinDist the average minimum floodfill hash distance, the
     *                   threshold the sybil warnings compare against
     * @param ris the routers to render, sorted closest first
     * @throws IOException if the HTML cannot be written to the output
     */
    @SuppressWarnings("PMD.UnsynchronizedStaticFormatter")
    private synchronized void renderRouterInfoHTML(Writer out, StringBuilder buf, Hash us, double avgMinDist,
                                      List<RouterInfo> ris) throws IOException {
        double min = 256;
        double max = 0;
        double tot = 0;
        double median = 0;
        int count = Math.min(MAX, ris.size());
        boolean isEven = (count % 2) == 0;
        int medIdx = isEven ? (count / 2) - 1 : (count / 2);
        for (int i = 0; i < count; i++) {
            RouterInfo ri = ris.get(i);
            double dist = renderRouterInfo(buf, ri, us, false, false);
            if (dist < MIN_CLOSE)
                break;
            if (dist < avgMinDist) {
                if (i == 0) {
                    //buf.append("<p><b>Not to worry, but above router is closer than average minimum distance " + fmt(avgMinDist) + "</b></p>\n");
                } else if (i == 1) {
                    buf.append("<p class=sybil_info><b>")
                       .append(_t("Not to worry, but above routers are closer than average minimum distance"))
                       .append(" ").append(fmt(avgMinDist)).append("</b></p>\n");
                } else if (i == 2) {
                    buf.append("<p class=sybil_info><b>")
                       .append(_t("Possible Sybil Warning - above routers are closer than average minimum distance"))
                       .append(" ").append(fmt(avgMinDist)).append("</b></p>\n");
                } else {
                    buf.append("<p class=sybil_info><b>")
                       .append(_t("Major Sybil Warning - above router is closer than average minimum distance"))
                       .append(" ").append(fmt(avgMinDist)).append("</b></p>\n");
                }
            }
            // this is dumb because they are already sorted
            if (dist < min)
                min = dist;
            if (dist > max)
                max = dist;
            tot += dist;
            if (i == medIdx)
                median = dist;
            else if (i == medIdx + 1 && isEven)
                median = (median + dist) / 2;
        }
        double avg = tot / count;
        buf.append("<p id=sybil_totals><b>").append(_t("Totals for")).append(" ").append(count)
           .append(" ").append(_t("floodfills"))
           .append(": &nbsp;</b><span class=netdb_name>").append(_t("MIN")).append(":</span > ")
           .append(fmt(min))
           .append("&nbsp; <span class=netdb_name>").append(_t("AVG")).append(":</span> ")
           .append(fmt(avg))
           .append("&nbsp; <span class=netdb_name>").append(_t("MEDIAN")).append(":</span> ")
           .append(fmt(median))
           .append("&nbsp; <span class=netdb_name>").append(_t("MAX")).append(":</span> ")
           .append(fmt(max)).append("</p>\n");
        writeBuf(out, buf);
    }

    /**
     * <p>Writes the buffer out and clears it.
     *
     * @param out where the text is written
     * @param buf the buffer to write
     * @throws IOException if the write fails
     */
    private static void writeBuf(Writer out, StringBuilder buf) throws IOException {
        out.append(buf);
        out.flush();
        buf.setLength(0);
    }

    /**
     * <p>Countries now in a separate bundle.
     * @param code two-letter country code
     * @return the translated country
     * @since 0.9.9
     */
    private String getTranslatedCountry(String code) {
        String name = _context.commSystem().getCountryName(code);
        return Translate.getString(name, _context, Messages.COUNTRY_BUNDLE_NAME);
    }

    /**
     * <p>Be careful to use stripHTML for any displayed routerInfo data
     * to prevent vulnerabilities.
     *
     * @param buf the scratch buffer the router-info table markup is built in
     * @param info the router to render
     * @param us ROUTING KEY or null
     * @param isUs true to render this as our own router info, omitting the
     *             family, country and profile-history links
     * @param full unused; vestigial, every caller passes false and the body
     *             never reads it
     * @return the log2 hash distance to us, or 0 if us is null
     */
    @SuppressWarnings("PMD.UnsynchronizedStaticFormatter")
    private synchronized double renderRouterInfo(StringBuilder buf, RouterInfo info, Hash us, boolean isUs, boolean full) {
        String hash = info.getHash().toBase64();

        buf.append("<table class=sybil_routerinfo id=hash_").append(hash,0,6).append(">\n");
        double distance = 0;
        if (isUs) {
            buf.append("<tr id=sybil_ourinfo><th id=our-info><b>" + _t("Our info") + ":</b> <code>").append(hash)
               .append("</code>");
        } else {
            buf.append("<tr><th><b>" + _t("Router") + ":</b> <a href=\"netdb?r=").append(hash, 0, 6)
               .append("\"><code>").append(hash).append("</code></a>");
        }
        buf.append("</th><th>");
        Hash h = info.getHash();
        if (_context.banlist().isBanlisted(h)) {
            buf.append("<a class=banlisted href=\"/profiles?show=banned\" title=\"").append(_t("Router is banlisted")).append("\">Banned</a> ");
        }
        String capsRaw = DataHelper.stripHTML(info.getCapabilities());
        String tooltip = CapabilitiesRenderer.capTooltip(_context);
        boolean hasD = capsRaw.contains("D");
        boolean hasE = capsRaw.contains("E");
        boolean hasG = capsRaw.contains("G");
        boolean isU = capsRaw.contains("U");
        String caps = CapabilitiesRenderer.linkify(capsRaw
               .replace("XO", "X")
               .replace("PO", "P")
               .replace("Kf", "fK")
               .replace("Lf", "fL")
               .replace("Mf", "fM")
               .replace("Nf", "fN")
               .replace("Of", "fO")
               .replace("Pf", "fP")
               .replace("Xf", "fX"),
               CapabilitiesRenderer.SYBIL_REPLACEMENTS);
        char tier = hasD ? 'D' : hasE ? 'E' : hasG ? 'G' : '\0';
        if (tier != 0) {
            caps = CapabilitiesRenderer.applyTierState(caps, tier, isU ? 'U' : 'R', true);
        }
        caps = caps.replace("\"><span", tooltip);
        buf.append(caps);
        buf.append("<a href=\"/netdb?v=").append(DataHelper.stripHTML(info.getVersion())).append("\">")
            .append("<span class=version title=\"").append(_t("Show all routers with this version in the NetDb"))
            .append("\">").append(DataHelper.stripHTML(info.getVersion())).append("</span></a>");
        if (!isUs) {
           buf.append("<span class=netdb_header>");
           String family = info.getOption("family");
           if (family != null) {
               buf.append("<a class=familysearch href=\"/netdb?fam=")
                  .append(family).append("\" title=\"")
                  .append(_t("Show all routers for this family in NetDb"))
                  .append("\">").append(_t("Family")).append("</a>");
           }
           buf.append("<a class=viewprofile href=\"/viewprofile?peer=")
              .append(hash).append("\" title=\"").append(_t("View profile"))
              .append("\">").append(_t("Profile")).append("</a>")
              .append("<a class=configpeer href=\"/configpeer?peer=")
              .append(hash).append("\" title=\"").append(_t("Configure peer"))
              .append("\">").append(_t("Edit")).append("</a>");
           String country = _context.commSystem().getCountry(h);
           if(country != null) {
               buf.append("<a href=\"/netdb?c=").append(country).append("\">")
                  .append("<img height=12 width=16 loading=lazy alt=\"")
                  .append(country.toUpperCase(Locale.US)).append('\"')
                  .append(" title=\"").append(getTranslatedCountry(country)).append('\"')
                  .append(" src=\"/flags.jsp?c=").append(country).append("\"> ").append("</a>");
           } else {
               buf.append("<img height=12 width=16 loading=lazy alt=\"??\"")
                  .append(" title=\"unknown\"").append(" src=\"/flags.jsp?c=a0\"></a>");
           }
        }
        buf.append("</span>");
        if (_context.portMapper().isRegistered("imagegen"))
            buf.append("<img class=identicon src=\"/imagegen/id?s=32&amp;c=")
               .append(hash.replace("=", "%3d")).append("\" height=28 width=28 loading=lazy>");
        buf.append("</th></tr>\n");
        buf.append("<tr><td class=sybilinfo_params colspan=3>\n<div class=sybilinfo_container>\n");
        if (us != null) {
           BigInteger dist = HashDistance.getDistance(us, info.getHash());
           distance = biLog2(dist);
           buf.append("<p><b>").append(_t("Hash Distance")).append(":</b> ")
              .append(fmt(distance)).append("</p>\n");
        }
        String kr = info.getOption("netdb.knownRouters");
        if (kr != null) {
            buf.append("<p><b>").append(_t("Routers")).append(":</b> ")
               .append(DataHelper.stripHTML(kr)).append("</p>\n");
        }
        String kls = info.getOption("netdb.knownLeaseSets");
        if (kls != null) {
            buf.append("<p class=sybilinfo_leasesets><b>").append(_t("LeaseSets"))
               .append(":</b> ").append(DataHelper.stripHTML(kls)).append("</p>\n");
        }
        String fam = info.getOption("family");
        if (fam != null) {
            buf.append("<p><b>").append(_t("Family")).append(":</b> <span class=sybilinfo_familyname>")
               .append(DataHelper.escapeHTML(fam)).append("</span></p>\n");
        }
        long now = _context.clock().now();
        if (!isUs) {
            PeerProfile prof = _context.profileOrganizer().getProfileNonblocking(info.getHash());
            if (prof != null) {
                long heard = prof.getFirstHeardAbout();
                if (heard > 0) {
                    long age = Math.max(now - heard, 1);
                    buf.append("<p><b>").append(_t("First heard about")).append(":</b> ")
                       .append(_t("{0} ago", DataHelper.formatDuration2(age))).append("</p>\n");
                } else {
                    buf.append("<p class=sybil_filler><b>").append(_t("First heard about"))
                       .append(":</b> ").append(_t("n/a")).append("</p>\n");
                }
                heard = prof.getLastHeardAbout();
                if (heard > 0) {
                    long age = Math.max(now - heard, 1);
                    buf.append("<p><b>").append(_t("Last heard about")).append(":</b> ")
                       .append(_t("{0} ago", DataHelper.formatDuration2(age))).append("</p>\n");
                } else {
                    buf.append("<p class=sybil_filler><b>").append(_t("Last heard about"))
                       .append(":</b> ").append(_t("n/a")).append("</p>\n");
                }
                heard = prof.getLastHeardFrom();
                if (heard > 0) {
                    long age = Math.max(now - heard, 1);
                    buf.append("<p><b>").append(_t("Last heard from")).append(":</b> ")
                       .append(_t("{0} ago", DataHelper.formatDuration2(age))).append("</p>\n");
                } else {
                    buf.append("<p class=sybil_filler><b>").append(_t("Last heard from"))
                       .append(":</b> ").append(_t("n/a")).append("</p>\n");
                }
                DBHistory dbh = prof.getDBHistory();
                if (dbh != null) {
                    heard = dbh.getLastLookupSuccessful();
                    if (heard > 0) {
                        long age = Math.max(now - heard, 1);
                        buf.append("<p><b>").append(_t("Last lookup successful")).append(":</b> ")
                           .append(_t("{0} ago", DataHelper.formatDuration2(age))).append("</p>\n");
                    }
                    heard = dbh.getLastLookupFailed();
                    if (heard > 0) {
                        long age = Math.max(now - heard, 1);
                        buf.append("<p><b>").append(_t("Last lookup failed")).append(":</b> ")
                           .append(_t("{0} ago", DataHelper.formatDuration2(age))).append("</p>\n");
                    }
                    heard = dbh.getLastStoreSuccessful();
                    if (heard > 0) {
                        long age = Math.max(now - heard, 1);
                        buf.append("<p><b>").append(_t("Last store successful")).append(":</b> ")
                           .append(_t("{0} ago", DataHelper.formatDuration2(age))).append("</p>\n");
                    }
                    heard = dbh.getLastStoreFailed();
                    if (heard > 0) {
                        long age = Math.max(now - heard, 1);
                        buf.append("<p><b>").append(_t("Last store failed")).append(":</b> ")
                           .append(_t("{0} ago", DataHelper.formatDuration2(age))).append("</p>\n");
                    }
                }
                // any other profile stuff?
            }
        }
        long age = Math.max(now - info.getPublished(), 1);
        if (isUs && _context.router().isHidden()) {
            buf.append("<p><b>").append(_t("Hidden")).append(", ").append(_t("Updated")).append(":</b> ")
               .append(_t("{0} ago", DataHelper.formatDuration2(age))).append("</p>\n");
        } else {
            buf.append("<p><b>").append(_t("Published")).append(":</b> ")
               .append(_t("{0} ago", DataHelper.formatDuration2(age))).append("</p>\n");
        }

        buf.append("<p class=sybil_filler>&nbsp;</p>\n" +
                   "</div>\n</td></tr>\n<tr><td class=sybil_addresses colspan=3>\n<table>\n<tr><td><b>" + _t("Addresses") + ":</b></td><td>");
        Collection<RouterAddress> addrs = info.getAddresses();
        if (addrs.size() > 1) {
            // addrs is unmodifiable
            List<RouterAddress> laddrs = new ArrayList<>(addrs);
            Collections.sort(laddrs, new NetDbComparators.RAComparator());
            addrs = laddrs;
        }
        for (RouterAddress addr : addrs) {
            String style = addr.getTransportStyle();
            buf.append("<br><b class=\"netdb_transport\">").append(DataHelper.stripHTML(style)).append(":</b> ");
            Map<Object, Object> p = addr.getOptionsMap();
            for (Map.Entry<Object, Object> e : p.entrySet()) {
                String name = (String) e.getKey();
                if (name.equals("key") || name.startsWith("ikey") || name.startsWith("itag") ||
                    name.startsWith("iport") || name.equals("mtu"))
                    continue;
                String val = (String) e.getValue();
                buf.append(" <span class=nowrap><span class=netdb_name>")
                   .append(_t(DataHelper.stripHTML(name)))
                   .append(":</span> <span class=netdb_info>")
                   .append(DataHelper.stripHTML(val))
                   .append("</span></span>&nbsp;\n");
            }
        }
        buf.append("</table>\n</td></tr>\n</table>\n");
        return distance;
    }

    /**
     * <p>Called from NetDbRenderer.
     *
     * @param out the writer receiving the rendered HTML
     * @param ctx the router context supplying the key generator and clock
     * @param sybils the hashes to compare, sorted in place by XOR distance
     * @param victim the base64 hash to measure from instead of our own, or null
     * @throws IOException if the HTML cannot be written to the output
     * @since 0.9.28
     */
    public static void renderSybilHTML(Writer out, RouterContext ctx, List<Hash> sybils, String victim) throws IOException {
        if (sybils.isEmpty())
            return;
        XORComparator<Hash> xor = new XORComparator<>(Hash.FAKE_HASH);
        out.write("<h3 class=tabletitle>Group Distances</h3><table class=sybil_distance><tr><th>Hash<th>Distance from previous</tr>\n");
        Collections.sort(sybils, xor);
        Hash prev = null;
        for (Hash h : sybils) {
            String hh = h.toBase64();
            out.write("<tr><td><a href=\"#" + hh.substring(0, 6) + "\"><code>" + hh + "</code></a><td>");
            if (prev != null) {
                BigInteger dist = HashDistance.getDistance(prev, h);
                writeDistance(out, dist);
            }
            prev = h;
            out.write("</tr>\n");
        }
        out.write("</table>\n");
        out.flush();

        RouterKeyGenerator rkgen = ctx.routerKeyGenerator();
        long now = ctx.clock().now();
        final int start = -3;
        now += start * 24*60*60*1000L;
        final int days = 10;
        Hash from = ctx.routerHash();
        if (victim != null) {
            Hash v = ConvertToHash.getHash(victim);
            if (v != null)
                from = v;
        }
        out.write("<h3>" + _x("Distance to ") + "<span style=text-transform:none!important>" + from.toBase64() + "</span></h3>\n");
        prev = null;
        final int limit = Math.min(10, sybils.size());
        DateFormat utcFmt = DateFormat.getDateInstance(DateFormat.MEDIUM);
        for (int i = start; i <= days; i++) {
            out.write("<h3 class=tabletitle>" + _x("Distance for") + ' ' + utcFmt.format(new Date(now)) +
                      "</h3><table class=sybil_distance><tr><th>Hash<th>Distance<th>Distance from previous</tr>\n");
            Hash rkey = rkgen.getRoutingKey(from, now);
            xor = new XORComparator<>(rkey);
            Collections.sort(sybils, xor);
            for (int j = 0; j < limit; j++) {
                Hash h = sybils.get(j);
                String hh = h.toBase64();
                out.write("<tr><td><a href=\"#" + hh.substring(0, 6) + "\"><code>" + hh + "</code></a><td>");
                BigInteger dist = HashDistance.getDistance(rkey, h);
                writeDistance(out, dist);
                out.write("<td>");
                if (prev != null) {
                    dist = HashDistance.getDistance(prev, h);
                    writeDistance(out, dist);
                }
                prev = h;
                out.write("</tr>\n");
            }
            out.write("</table>\n");
            out.flush();
            now += 24*60*60*1000;
            prev = null;
        }
    }

    /**
     * <p>Write a network distance in human units.
     *
     * @param out the writer receiving the formatted distance
     * @param dist the raw XOR hash distance, written as log2 and highlighted
     *             in red below MIN_CLOSE
     * @throws IOException if the text cannot be written to the output
     * @since 0.9.28
     */
    private static void writeDistance(Writer out, BigInteger dist) throws IOException {
        double distance = biLog2(dist);
        if (distance < MIN_CLOSE) {out.write("<span style=font-weight:600;color:red>");}
        out.write(fmt(distance));
        if (distance < MIN_CLOSE) {out.write("</span>");}
    }

    /**
     * <p>Translate a string.
     *
     * @param s the translation key, holding the English text when untranslated
     * @return the translated string, or s itself when no translation exists
     */
    private String _t(String s) {
        return Messages.getString(s, _context);
    }

    /**
     * <p>Tag only.
     *
     * @param s the English text, marked for translators but not translated here
     * @return the untranslated string, identical to s
     */
    private static final String _x(String s) {
        return s;
    }

    /**
     * <p>Translate a string with a parameter
     * This is a lot more expensive than _t(s), so use sparingly.
     *
     * @param s string to be translated containing {0}
     *          The {0} will be replaced by the parameter.
     *          Single quotes must be doubled, i.e. ' -&gt; '' in the string.
     * @param o parameter, not translated.
     *          To translate parameter also, use _t("foo {0} bar", _t("baz"))
     *          Do not double the single quotes in the parameter.
     *          Use autoboxing to call with ints, longs, floats, etc.
     * @return the translated string, with {0} replaced by the parameter
     */
    private String _t(String s, Object o) {
        return Messages.getString(s, o, _context);
    }
}
