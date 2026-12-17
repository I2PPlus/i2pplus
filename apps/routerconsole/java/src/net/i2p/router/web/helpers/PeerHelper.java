package net.i2p.router.web.helpers;

import static net.i2p.router.web.helpers.UDPSorters.*;

import java.io.IOException;
import java.io.Serializable;
import java.io.Writer;
import java.math.RoundingMode;
import java.text.DecimalFormat;
import java.text.NumberFormat;
import java.util.Collections;
import java.util.Comparator;
import java.util.Iterator;
import java.util.Map;
import java.util.Set;
import java.util.SortedMap;
import java.util.TreeSet;
import net.i2p.data.DataHelper;
import net.i2p.data.Hash;
import net.i2p.router.transport.Transport;
import net.i2p.router.transport.TransportImpl;
import net.i2p.router.transport.TransportManager;
import net.i2p.router.transport.TransportUtil;
import net.i2p.router.transport.ntcp.NTCPConnection;
import net.i2p.router.transport.ntcp.NTCPTransport;
import net.i2p.router.transport.udp.PeerState;
import net.i2p.router.transport.udp.UDPTransport;
import net.i2p.router.web.HelperBase;
import net.i2p.stat.Rate;
import net.i2p.stat.RateConstants;
import net.i2p.stat.RateStat;
import net.i2p.util.AddressType;
import net.i2p.util.Addresses;

/**
 * <p>Helper for peer connections page rendering and form processing.
 * @since 0.9.33
 */
public class PeerHelper extends HelperBase {
    /** <p>Flags selecting the peer list sort order. */
    private int _sortFlags;
    /** <p>Base URL for the peer list page. */
    private String _urlBase;
    /** <p>Transport name being displayed. */
    private String _transport;
    /** <p>Emit a data-key (peer hash) per row for worker-side row diffing; fragment renders only, so full pages stay byte-for-byte identical. */
    private boolean _fragmentKeys;
    /** <p>Length of the truncated base64 hash used as a per-row data-key in fragment mode. */
    private static final int KEY_LEN = 16;

    /** <p>Column titles of the peer list. */
    private static final String[] titles = {
                                            _x("Summary"),
                                             "NTCP",
                                             "SSU"
                                           };

    /** <p>Column link targets of the peer list. */
    private static final String[] links = {
                                             "",
                                             "?transport=ntcp",
                                             "?transport=ssu"
                                           };

    /** <p>Separator used in the peer list. */
    private static final String THINSP = " / ";

    /**
     * <p>Default constructor for the console peer summary helper.
     */
    public PeerHelper() {
    // TODO
    }
    /**
     * <p>Parses the decimal sort order, falling back to 0 when absent or invalid.
     * @param flags the decimal sort order requested by the console page; null or unparseable text falls back to 0, the default ordering
     */
    public void setSort(String flags) {
        if (flags != null) {
            try {_sortFlags = Integer.parseInt(flags);}
            catch (NumberFormatException nfe) {_sortFlags = 0;}
        } else {_sortFlags = 0;}
    }

    /**
     * <p>Stores the console URL prefix that rendered peer links are built from.
     * @param base the console URL prefix that the rendered links are built from, ending in a path separator
     */
    public void setUrlBase(String base) {_urlBase = base;}

    /**
     * <p>Restrict the peer listing to one transport, as chosen by the console's
     * transport selector.
     *
     * @param t the transport name to list peers for, as passed in the query string, or null for all transports
     * @since 0.9.38
     */
    public void setTransport(String t) {_transport = t;}

    /**
     * <p>Render the peer summary table into the page being built. The peer page is
     * written straight to the response, so there is no value to hand back.
     *
     * @return the empty string, as the page is written straight to the response
     */
    public String getPeerSummary() {
        try {renderStatusHTML(_out, _urlBase, _sortFlags);}
        catch (IOException ioe) {_log.error("Error rendering peer summary", ioe);}
        return "";
    }

    /**
     * <p>Render the whole peer page: nav bar, rings and transport summary, or the
     * single transport table when a transport is selected. Blocking, and slow
     * with many peers.
     *
     * @param out where the peer page markup is streamed to
     * @param urlBase console URL prefix the transport tab and sort links are
     *                built from
     * @param sortFlags sort column, one of the FLAG_ constants in
     *                  {@link UDPSorters}; negative reverses the order
     * @throws IOException if the response writer fails while the page is written
     * @since 0.9.31 moved from {@link TransportManager}
     */
    private void renderStatusHTML(Writer out, String urlBase, int sortFlags) throws IOException {
        if (_context.commSystem().isDummy()) {
            out.write("<p class=infohelp>");
            out.write(_t("No peer connections available"));
            out.write(": <code>i2p.vmCommSystem=true</code></p>");
            return;
        }
        renderNavBar(out);

        SortedMap<String, Transport> transports = _context.commSystem().getTransports();
        if (_transport != null) {
            for (Map.Entry<String, Transport> e : transports.entrySet()) {
                String style = e.getKey();
                Transport t = e.getValue();
                if (style.equals("NTCP") && "ntcp".equals(_transport)) {
                    NTCPTransport nt = (NTCPTransport) t;
                    render(nt, out, sortFlags);
                    break;
                } else if (style.contains("SSU") && "ssu".equals(_transport)) {
                    UDPTransport ut = (UDPTransport) t;
                    render(ut, out, urlBase, sortFlags, false);
                    break;
                } else if (style.contains("SSU") && "ssudebug".equals(_transport)) {
                    UDPTransport ut = (UDPTransport) t;
                    render(ut, out, urlBase, sortFlags, true);
                    break;
                } else if (style.equals(_transport)) {
                    // pluggable (none yet)
                    t.renderStatusHTML(out, urlBase, sortFlags);
                    break;
                }
            }
        } else if (_transport == null) {
            StringBuilder buf = new StringBuilder(1024);
            buf.append("<div class=wrap><p class=infohelp>")
               .append(_t("Your transport connection limits are automatically set based on your configured bandwidth.")).append(" ")
               .append(_t("To override these limits, add the settings {0} and {1}",
                          "<code>i2np.ntcp.maxConnections=nnn</code>",
                          "<code>i2np.udp.maxConnections=nnn</code>")).append(" ");
            if (isAdvanced()) {
                buf.append(_t("on the {0}Advanced Configuration page{1}.", "<a href=\"/configadvanced\">", "</a>"));
            } else {buf.append(_t("to your router.config file."));}
            buf.append("</p></div>\n");
            out.append(buf);
            renderPeerRings(out);
            renderSummary(out);
        }
        out.flush();
    }

    /**
     * <p>Return the currently selected tab index.
     *
     * @return the tab index matching the current transport
     * @since 0.9.38
     */
    private int getTab() {
        if ("ntcp".equals(_transport)) {return 1;}
        if ("ssu".equals(_transport)) {return 2;}
        if ("ssudebug".equals(_transport)) {return 3;}
        return 0;
    }

    /**
     * <p>Get the 1-minute average of a RateStat, or 0 if unavailable.
     * @param name the rate stat's full dotted name, e.g. {@code router.activePeers}
     * @return the average value recorded in the last minute, 0 if the stat or
     *         its 1-minute rate is not registered
     * @since 0.9.70+
     */
    private double getStatAvg(String name) {
        RateStat rs = _context.statManager().getRate(name);
        if (rs == null) return 0;
        Rate r = rs.getRate(RateConstants.ONE_MINUTE);
        if (r == null) return 0;
        return r.getAverageValue();
    }

    /**
     * <p>Get the 1-minute event count of a RateStat, preferring the current partial
     * window. For count-type stats whose event value carries no information
     * (e.g. {@code peer.testTimeout} always records 1), this is the meaningful signal -
     * the average would read a constant 1.0.
     * @param name dotted rate stat name whose 1-minute window is read
     * @return events in the last minute, 0 if the stat or its 1-minute rate is
     *         not registered
     * @since 0.9.71
     */
    private double getStatCount1m(String name) {
        RateStat rs = _context.statManager().getRate(name);
        if (rs == null) return 0;
        Rate r = rs.getRate(RateConstants.ONE_MINUTE);
        if (r == null) return 0;
        long cur = r.getCurrentEventCount();
        return cur > 0 ? cur : r.getLastEventCount();
    }

    /**
     * <p>Render peer-landscape ring dashboard above the transport summary table.
     * Ten rings: Active, Fast, HighCap, Reliable, Floodfill, Known,
     * Profiles, Unreachable, Banned, Test Fail.
     * @param out where the ring dashboard markup is written
     * @throws IOException if the rendered dashboard cannot be written to the page
     * @since 0.9.70+
     */
    private void renderPeerRings(Writer out) throws IOException {
        int active = (int) getStatAvg("router.activePeers");
        int known = (int) getStatAvg("router.knownPeers");
        int fast = (int) getStatAvg("router.fastPeers");
        int highCap = (int) getStatAvg("router.highCapacityPeers");
        int integrated = (int) getStatAvg("router.integratedPeers");
        int unreachable = (int) getStatAvg("router.unreachablePeers");
        int banned = (int) getStatAvg("router.bannedPeers");
        int quality = (int) getStatAvg("peer.qualityPeerCount");
        int profileCount = (int) getStatAvg("peer.profileCount");
        int activeProfileCount = (int) getStatAvg("peer.activeProfileCount");

        StringBuilder buf = new StringBuilder(4096);
        buf.append("<div id=peerstats>");

        // 1. Active
        String activeStr = active > 0 ? String.valueOf(active) : "\u2014";
        double activeScore = active > 0 ? Math.min(active / 200.0, 1.0) : -1;
        buf.append(RingRenderer.renderRingCell(activeScore, _t("Active"), activeStr,
                  new String[]{_t("Peers reached in the last 60s"), _t("Full at {0}", 200)},
                  RingRenderer.MODE_ACTIVITY));

        // 2. Fast
        String fastStr = fast > 0 ? String.valueOf(fast) : "\u2014";
        double fastScore = fast > 0 && known > 0 ? Math.min((double) fast / known, 1.0) : -1;
        buf.append(RingRenderer.renderRingCell(fastScore, _t("Fast"), fastStr,
                  new String[]{_t("Low-latency peers for tunnel participation"),
                               _t("{0} of {1} known", fast, known)},
                  RingRenderer.MODE_ACTIVITY));

        // 3. HighCap
        String hcStr = highCap > 0 ? String.valueOf(highCap) : "\u2014";
        double hcScore = highCap > 0 && known > 0 ? Math.min((double) highCap / known, 1.0) : -1;
        buf.append(RingRenderer.renderRingCell(hcScore, _t("HighCap"), hcStr,
                  new String[]{_t("High-bandwidth peers for many tunnels"),
                               _t("{0} of {1} known", highCap, known)},
                  RingRenderer.MODE_ACTIVITY));

        // 4. Reliable
        String qStr = quality > 0 ? String.valueOf(quality) : "\u2014";
        double qScore = quality > 0 && known > 0 ? Math.min((double) quality / known, 1.0) : -1;
        buf.append(RingRenderer.renderRingCell(qScore, _t("Reliable"), qStr,
                  new String[]{_t("Peers with good acceptance and recent activity"),
                               _t("{0} of {1} known", quality, known)},
                  RingRenderer.MODE_ACTIVITY));

        // 5. Floodfill
        String ffStr = integrated > 0 ? String.valueOf(integrated) : "\u2014";
        double ffScore = integrated > 0 && known > 0 ? Math.min((double) integrated / known, 1.0) : -1;
        buf.append(RingRenderer.renderRingCell(ffScore, _t("Floodfill"), ffStr,
                  new String[]{_t("Peers that store and serve NetDb info"),
                               _t("{0} of {1} known", integrated, known)},
                  RingRenderer.MODE_ACTIVITY));

        // 6. Known
        String knownStr = known > 0 ? String.valueOf(known) : "\u2014";
        double knownScore = known > 0 ? Math.min(known / 5000.0, 1.0) : -1;
        buf.append(RingRenderer.renderRingCell(knownScore, _t("Known"), knownStr,
                  new String[]{_t("Total entries in network database"), _t("Full at {0}", 5000)},
                  RingRenderer.MODE_NEUTRAL));

        // 7. Profiles
        String apStr = (activeProfileCount > 0 && profileCount > 0) ?
                       (activeProfileCount * 100 / profileCount) + "%" : "\u2014";
        double apScore = (activeProfileCount > 0 && profileCount > 0) ?
                         Math.min((double) activeProfileCount / profileCount, 1.0) : -1;
        buf.append(RingRenderer.renderRingCell(apScore, _t("Profiles"), apStr,
                  new String[]{_t("Profiles with activity in the last hour"),
                               _t("{0} of {1} stored", activeProfileCount, profileCount)},
                  RingRenderer.MODE_HEALTH));

        // 8. Unreachable
        String unStr = String.valueOf(unreachable);
        double unScore = known > 0 ? Math.max(0, 1.0 - (double) unreachable / known) : 1.0;
        buf.append(RingRenderer.renderRingCell(unScore, _t("Unreachable"), unStr,
                  new String[]{_t("Peers without a published address"),
                               _t("{0} of {1} known", unreachable, known)},
                  RingRenderer.MODE_HEALTH));

        // 9. Banned
        String banStr = String.valueOf(banned);
        double banScore = banned > 0 ? Math.max(0, 1.0 - banned / 50.0) : 1.0;
        buf.append(RingRenderer.renderRingCell(banScore, _t("Banned"), banStr,
                  new String[]{_t("Peers excluded from all interactions"),
                               _t("{0} of {1} known", banned, known)},
                  RingRenderer.MODE_HEALTH));

        // 10. Test Fail - a count stat, the event value is always 1, so the
        // signal is the number of events in the window, not the average
        double testFails = getStatCount1m("peer.testTimeout");
        String tfStr = testFails > 0 ? String.format("%.0f", testFails) + _t("/min") : "\u2014";
        double tfScore = testFails > 0 ? Math.max(0, 1.0 - testFails / 10.0) : 1.0;
        buf.append(RingRenderer.renderRingCell(tfScore, _t("Test Fail"), tfStr,
                  new String[]{_t("Connectivity test failures in the last minute"),
                               _t("Empty at {0}/min", 10)},
                  RingRenderer.MODE_HEALTH));

        buf.append("</div>");
        out.write(buf.toString());
    }

    /**
     * <p>Render the peer connectivity summary section.
     *
     * @param out where the transport summary table is written
     * @throws IOException if the summary table cannot be written to the page
     * @since 0.9.56
     */
    private void renderSummary(Writer out) throws IOException {
        Set<AddressType> connected = Addresses.getConnectedAddressTypes();
        TransportUtil.IPv6Config ntcpConfig = TransportUtil.getIPv6Config(_context, "NTCP");
        TransportUtil.IPv6Config ssuConfig = TransportUtil.getIPv6Config(_context, "SSU");
        boolean showIPv4 = connected.contains(AddressType.IPV4) &&
                           (ntcpConfig != TransportUtil.IPv6Config.IPV6_ONLY ||
                            ssuConfig != TransportUtil.IPv6Config.IPV6_ONLY);
        boolean showIPv6 = connected.contains(AddressType.IPV6) &&
                           (ntcpConfig != TransportUtil.IPv6Config.IPV6_DISABLED ||
                            ssuConfig != TransportUtil.IPv6Config.IPV6_DISABLED);

        StringBuilder buf = new StringBuilder(6*1024);
        buf.append("<div class=wrap><h3 id=transports>").append(_t("Peer Connections")).append("</h3>\n")
           .append("<table id=transportSummary>\n<thead><tr>")
           .append("<th>").append(_t("Transport")).append("</th>");

        if (showIPv4) {
            buf.append("<th class=\"ipv4 in\">").append(_t("IPv4")).append("&nbsp;<span>").append(_t("Inbound")).append("</span></th>")
               .append("<th class=\"ipv4 out\">").append(_t("IPv4")).append("&nbsp;<span>").append(_t("Outbound")).append("</span></th>");
        }
        if (showIPv6) {
            buf.append("<th class=\"ipv6 in\">").append(_t("IPv6")).append("&nbsp;<span>").append(_t("Inbound")).append("</span></th>")
               .append("<th class=\"ipv6 out\">").append(_t("IPv6")).append("&nbsp;<span>").append(_t("Outbound")).append("</span></th>");
        }

        buf.append("<th title=\"").append(_t("Active connections / Max permitted")).append("\">")
           .append(_t("Connections / Limit")).append("</th>")
           .append("</tr></thead>\n<tbody>\n");

        boolean warnInbound = !_context.router().isHidden() && _context.router().getUptime() > 15*60*1000;
        int[] totals = new int[5];
        int[] totalBw = new int[4];
        int totalLimits = 0;
        int rows = 0;

        SortedMap<String, Transport> transports = _context.commSystem().getTransports();
        for (Map.Entry<String, Transport> e : transports.entrySet()) {
            String style = e.getKey();
            Transport t = e.getValue();
            int[] counts = t.getPeerCounts();
            int[] bandwidths = new int[4];
            getTransportBandwidth(t, counts, bandwidths);

            for (int idx = 0; idx < 8; idx += 4) {
                if (style.equals("NTCP") && idx == 0) {continue;}
                if (style.equals("SSU") && idx == 0) {continue;}

                rows++;
                buf.append("<tr><td><b>").append(style).append(1 + (idx / 4)).append("</b></td>");

                int total = 0;
                for (int i = 0; i < 4; i++) {total += counts[idx + i];}

                for (int i = 0; i < 4; i++) {
                    if (!showIPv4 && i < 2) {continue;}
                    if (!showIPv6 && i >= 2) {break;}

                    int cnt = counts[idx + i];
                    int bps = bandwidths[i];

                    boolean notice = cnt <= 0 && ((i & 0x01) != 0 || warnInbound);
                    if (!notice) {
                        totals[i + 1] += cnt;
                        totalBw[i] += bps;
                    }
                    buf.append(summaryCell(cnt, bps, notice));
                }

                int limit = TransportImpl.getTransportMaxConnections(_context, style);
                totalLimits += limit;

                int percent = limit > 0 ? (int) Math.min(100L * total / limit, 100) : 0;

                buf.append("<td><span class=\"percentBarOuter\">")
                   .append("<span class=\"percentBarInner\" style=\"width:").append(percent).append("%\">")
                   .append("<span class=\"percentBarText\">").append(total).append(" / ").append(limit).append("</span>")
                   .append("</span></span></td></tr>\n");
            }
        }

        buf.append("</tbody>\n");

        if (rows > 1) {
            buf.append("<tfoot><tr class=tablefooter><td><b>").append(_t("Total")).append("</b>");

            for (int i = 1; i < 5; i++) {
                if (!showIPv4 && i > 0 && i < 3) { continue; }
                if (!showIPv6 && i >= 3) { break; }

                int cnt = totals[i];

                buf.append("</td><td");
                if (cnt <= 0 && ((i & 0x01) == 0 || warnInbound)) {buf.append(" class=warn");}
                buf.append("><span class=cnt>").append(cnt).append("</span>");
                if (cnt > 0) {
                    buf.append(" <span class=rate>").append(StreamHelper.formatKBps(totalBw[i - 1])).append("</span>");
                }
            }

            int totalConnections = 0;
            for (int i = 1; i < 5; i++) {totalConnections += totals[i];}

            buf.append("</td><td>").append(totalConnections).append(" / ").append(totalLimits).append("</td></tr></tfoot>\n");
        }
        buf.append("</table></div>\n");
        out.append(buf);
    }

    /**
     * <p>One tier cell of the transport summary: the peer count, and beside it the
     * bandwidth those peers are carrying.
     * <p>The rate is rendered because the page already pays to measure it -
     * {@link #getTransportBandwidth} summed a rate per tier for every transport on
     * every refresh, and the value was dropped on the floor: the array it was
     * accumulated in was never read. A cell that reports 40 IPv4 inbound peers
     * said nothing about whether those 40 are carrying anything.
     *
     * @param cnt peers in this tier of this transport
     * @param bps bytes per second those peers are carrying
     * @param notice true to mark the cell with the "no peers" warning style
     * @return the complete table cell, closed, never null
     * @since 0.9.72+
     */
    static String summaryCell(int cnt, int bps, boolean notice) {
        StringBuilder buf = new StringBuilder(96);
        buf.append("<td");
        if (notice) {buf.append(" class=notice");}
        buf.append("><span class=cnt>").append(cnt).append("</span>");
        if (cnt > 0) {
            buf.append(" <span class=rate>").append(StreamHelper.formatKBps(bps)).append("</span>");
        }
        return buf.append("</td>").toString();
    }

    /**
     * <p>Sums peer counts and bandwidth for one transport.
     *
     * @param transport the transport to measure
     * @param peerCounts out: peers per bandwidth tier
     * @param bandwidths out: bandwidth per tier, rendered by {@link #summaryCell}
     */
    private void getTransportBandwidth(Transport transport, int[] peerCounts, int[] bandwidths) {
        if (transport instanceof NTCPTransport) {
            NTCPTransport nt = (NTCPTransport) transport;
            for (NTCPConnection con : nt.getPeers()) {
                if (!con.isEstablished()) continue;
                boolean ipv6 = con.isIPv6();
                boolean inbound = con.isInbound();
                int bpsIn = (int) con.getRecvRate();
                int bpsOut = (int) con.getSendRate();

                if (ipv6) {
                    if (inbound) {
                        peerCounts[2]++;
                        bandwidths[2] += bpsIn;
                    } else {
                        peerCounts[3]++;
                        bandwidths[3] += bpsOut;
                    }
                } else {
                    if (inbound) {
                        peerCounts[0]++;
                        bandwidths[0] += bpsIn;
                    } else {
                        peerCounts[1]++;
                        bandwidths[1] += bpsOut;
                    }
                }
            }
        } else if (transport instanceof UDPTransport) {
            UDPTransport ut = (UDPTransport) transport;
            long now = _context.clock().now();
            for (PeerState peer : ut.getPeers()) {
                if (peer.getRemotePeer() == null) continue;
                boolean ipv6 = peer.isIPv6();
                boolean inbound = peer.isInbound();
                int bpsIn =  peer.getReceiveBps(now);
                int bpsOut =  peer.getSendBps(now);

                if (ipv6) {
                    if (inbound) {
                        peerCounts[2]++;
                        bandwidths[2] += bpsIn;
                    } else {
                        peerCounts[3]++;
                        bandwidths[3] += bpsOut;
                    }
                } else {
                    if (inbound) {
                        peerCounts[0]++;
                        bandwidths[0] += bpsIn;
                    } else {
                        peerCounts[1]++;
                        bandwidths[1] += bpsOut;
                    }
                }
            }
        }
    }

    /**
     * <p>Render a single named element for the contentonly fragment mode.
     * Renders nothing for ids the current transport view does not own.
     * <p>
     * The ring grid is the exception: it is rendered only on the summary view,
     * the one view with no transport selected, so it is refreshed without
     * looking a transport up at all.
     *
     * @param id the element id
     * @throws IOException if an I/O error occurs
     * @since 0.9.70+
     */
    public void renderFragment(String id) throws IOException {
        if (_context.commSystem().isDummy()) {return;}
        if (_transport == null) {
            if ("peerstats".equals(id)) {renderPeerRings(_out);}
            return;
        }
        _fragmentKeys = true;
        SortedMap<String, Transport> transports = _context.commSystem().getTransports();
        for (Map.Entry<String, Transport> e : transports.entrySet()) {
            String style = e.getKey();
            Transport t = e.getValue();
            if (style.equals("NTCP") && "ntcp".equals(_transport)) {
                renderNTCPFragment((NTCPTransport) t, _out, id, _sortFlags);
                return;
            } else if (style.contains("SSU") && ("ssu".equals(_transport) || "ssudebug".equals(_transport))) {
                renderSSUFragment((UDPTransport) t, _out, id, _sortFlags, "ssudebug".equals(_transport));
                return;
            }
        }
    }

    /**
     * <p>Render a named NTCP element in fragment mode: the count heading,
     * the tbody with data-key rows, or the totals tfoot.
     *
     * @param nt the NTCP transport whose peers are re-rendered
     * @param out where the fragment markup is written
     * @param id DOM id of the element to re-render: ntcpcon, peersNTCP or ntcpfoot
     * @param sortFlags sort column, one of the FLAG_ constants in
     *                  {@link UDPSorters}; negative reverses the order
     * @throws IOException if the fragment cannot be written to the page
     * @since 0.9.70+
     */
    private void renderNTCPFragment(NTCPTransport nt, Writer out, String id, int sortFlags) throws IOException {
        boolean IPv6Enabled = _context.getBooleanProperty("i2np.ntcp.ipv6") ||
                              _context.getBooleanProperty("i2np.udp.ipv6");
        TreeSet<NTCPConnection> peers = new TreeSet<>(getNTCPComparator(sortFlags));
        peers.addAll(nt.getPeers());
        for (Iterator<NTCPConnection> iter = peers.iterator(); iter.hasNext();) {
            if (!iter.next().isEstablished()) {iter.remove();}
        }
        if ("ntcpcon".equals(id)) {
            StringBuilder buf = new StringBuilder(256);
            renderNTCPCount(buf, nt.countActivePeers(), nt.getMaxConnections());
            out.append(buf);
            return;
        }
        long now = _context.clock().now();
        int peerCount = peers.size();
        if ("peersNTCP".equals(id)) {
            StringBuilder buf = new StringBuilder(4*1024);
            buf.append("<tbody id=peersNTCP>\n");
            NTCPTotals totals = new NTCPTotals();
            for (NTCPConnection con : peers) {
                if (!includeNTCP(con, peerCount, now)) {continue;}
                renderNTCPRow(buf, con, now, IPv6Enabled, peerCount, totals);
                if (buf.length() > 64*1024) {out.append(buf); buf.setLength(0);}
            }
            buf.append("</tbody>\n");
            out.append(buf);
            return;
        }
        if ("ntcpfoot".equals(id)) {
            StringBuilder scratch = new StringBuilder(512);
            NTCPTotals totals = new NTCPTotals();
            for (NTCPConnection con : peers) {
                if (!includeNTCP(con, peerCount, now)) {continue;}
                renderNTCPRow(scratch, con, now, IPv6Enabled, peerCount, totals);
            }
            if (!peers.isEmpty()) {
                StringBuilder buf = new StringBuilder(512);
                buf.append("<table id=ntcpconnections>");
                renderNTCPFooter(buf, IPv6Enabled, nt.countActivePeers(), peerCount, totals);
                buf.append("</tfoot></table>");
                out.append(buf);
            }
        }
    }

    /**
     * <p>Render a named SSU element in fragment mode: the count heading,
     * the tbody with data-key rows, or the totals tfoot.
     *
     * @param ut the SSU transport whose peers are re-rendered
     * @param out where the fragment markup is written
     * @param id DOM id of the element to re-render: ssucon, peersSSU or ssufoot
     * @param sortFlags sort column, one of the FLAG_ constants in
     *                  {@link UDPSorters}; negative reverses the order
     * @param debugmode true renders the advanced view, with the extra columns
     * @throws IOException if the fragment cannot be written to the page
     * @since 0.9.70+
     */
    private void renderSSUFragment(UDPTransport ut, Writer out, String id, int sortFlags, boolean debugmode) throws IOException {
        TreeSet<PeerState> peers = new TreeSet<>(getComparator(sortFlags));
        peers.addAll(ut.getPeers());
        if ("ssucon".equals(id)) {
            StringBuilder buf = new StringBuilder(256);
            renderSSUCount(buf, ut.countActivePeers(), ut.getMaxConnections(), debugmode);
            out.append(buf);
            return;
        }
        long now = _context.clock().now();
        int peerCount = peers.size();
        if ("peersSSU".equals(id)) {
            StringBuilder buf = new StringBuilder(4*1024);
            buf.append("<tbody id=peersSSU>\n");
            SSUTotals totals = new SSUTotals();
            for (PeerState peer : peers) {
                if (!includeSSU(peer, peerCount, now)) {continue;}
                renderSSURow(buf, peer, now, debugmode, totals);
                if (buf.length() > 64*1024) {out.append(buf); buf.setLength(0);}
            }
            buf.append("</tbody>\n");
            out.append(buf);
            return;
        }
        if ("ssufoot".equals(id)) {
            StringBuilder scratch = new StringBuilder(512);
            SSUTotals totals = new SSUTotals();
            for (PeerState peer : peers) {
                if (!includeSSU(peer, peerCount, now)) {continue;}
                renderSSURow(scratch, peer, now, debugmode, totals);
            }
            if (totals.numPeers > 0) {
                StringBuilder buf = new StringBuilder(512);
                buf.append("<table id=udpconnections>");
                renderSSUFooter(buf, debugmode, ut, totals);
                buf.append("</table>");
                out.append(buf);
            }
        }
    }

    /**
     * <p>Whether an NTCP connection is recent enough to render.
     *
     * @param con the NTCP connection being considered for display
     * @param peerCount the number of established connections, which selects the idle cutoff
     * @param now the current time
     * @return true when the connection is rendered
     * @since 0.9.70+
     */
    private static boolean includeNTCP(NTCPConnection con, int peerCount, long now) {
        if (peerCount >= 300 && (con.getTimeSinceReceive(now) > 60*1000 || con.getTimeSinceSend(now) > 60*1000)) {return false;}
        if (peerCount >= 100 && (con.getTimeSinceReceive(now) > 3*60*1000 || con.getTimeSinceSend(now) > 3*60*1000)) {return false;}
        return !(con.getTimeSinceReceive(now) > 10*60*1000 || con.getTimeSinceSend(now) > 10*60*1000);
    }

    /**
     * <p>Whether an SSU peer is recent enough to render.
     *
     * @param peer the SSU peer state whose last receive time is tested
     * @param peerCount the total peer count, which selects the idle cutoff
     * @param now the current time
     * @return true when the peer is rendered
     * @since 0.9.70+
     */
    private static boolean includeSSU(PeerState peer, int peerCount, long now) {
        if (peerCount >= 300 && now-peer.getLastReceiveTime() > 60*1000) {return false;}
        if (peerCount >= 100 && now-peer.getLastReceiveTime() > 3*60*1000) {return false;}
        return now-peer.getLastReceiveTime() <= 10*60*1000;
    }

    /**
     * <p>Render the peer page navigation bar.
     *
     * @param out where the tab bar markup is written
     * @throws IOException if the tab bar cannot be written to the page
     * @since 0.9.38
     */
    private void renderNavBar(Writer out) throws IOException {
        StringBuilder buf = new StringBuilder(1024);
        buf.append("<div class=confignav id=peerNav>");
        int tab = getTab();
        for (int i = 0; i < titles.length; i++) {
            if (i == tab) {buf.append("<span class=tab2>").append(_t(titles[i]));} // we are there
            else {
                if (i == 1) {
                    if (!_context.getBooleanPropertyDefaultTrue(TransportManager.PROP_ENABLE_NTCP)) {continue;}
                } else if (i == 2) {
                    if (!_context.getBooleanPropertyDefaultTrue(TransportManager.PROP_ENABLE_UDP)) {continue;}
                }
                // we are not there, make a link
                buf.append("<span class=tab>").append("<a href=\"peers")
                   .append(links[i]).append("\">").append(_t(titles[i])).append("</a>");
            }
            buf.append("</span>\n");
        }
        buf.append("</div>");
        out.append(buf);
    }


    /**
     * <p>Render the NTCP transport peer listing.
     *
     * @param nt the NTCP transport whose established connections are listed
     * @param out where the peer table markup is written
     * @param sortFlags sort column, one of the FLAG_ constants in
     *                  {@link UDPSorters}; negative reverses the order
     * @throws IOException if the peer table cannot be written to the page
     * @since 0.9.31 moved from {@link NTCPTransport}
     */
    private void render(NTCPTransport nt, Writer out, int sortFlags) throws IOException {
        boolean IPv6Enabled = _context.getBooleanProperty("i2np.ntcp.ipv6") ||
                              _context.getBooleanProperty("i2np.udp.ipv6");
        TreeSet<NTCPConnection> peers = new TreeSet<>(getNTCPComparator(sortFlags));
        peers.addAll(nt.getPeers());

        for (Iterator<NTCPConnection> iter = peers.iterator(); iter.hasNext();) {
            // outbound conns get put in the map before they are established
            if (!iter.next().isEstablished()) {
                iter.remove();
            }
        }

        StringBuilder buf = new StringBuilder(4*1024);
        renderNTCPHeader(buf, IPv6Enabled, nt.countActivePeers(), nt.getMaxConnections(), !peers.isEmpty());
        out.append(buf);
        buf.setLength(0);
        long now = _context.clock().now();
        int peerCount = peers.size();
        NTCPTotals totals = new NTCPTotals();
        for (NTCPConnection con : peers) {
            // exclude older peers
            if (peerCount >= 300 && (con.getTimeSinceReceive(now) > 60*1000 || con.getTimeSinceSend(now) > 60*1000)) {
                continue;
            } else if (peerCount >= 100 && (con.getTimeSinceReceive(now) > 3*60*1000 || con.getTimeSinceSend(now) > 3*60*1000)) {
                continue;
            } else if (con.getTimeSinceReceive(now) > 10*60*1000 || con.getTimeSinceSend(now) > 10*60*1000) {
                continue;
            }
            renderNTCPRow(buf, con, now, IPv6Enabled, peerCount, totals);
            out.append(buf);
            buf.setLength(0);
        }
        buf.append("</tbody>");
        if (!peers.isEmpty()) {
            renderNTCPFooter(buf, IPv6Enabled, nt.countActivePeers(), peerCount, totals);
        }
        buf.append("</tfoot></table>\n</div></div>\n");
        out.append(buf);
        buf.setLength(0);
    }

    /**
     * <p>Append the NTCP peer table header, including the IPv6 column when enabled.
     *
     * @param buf the buffer the header markup is appended to; the caller writes
     *            it out and resets it
     * @param ipv6Enabled true to add the IPv6 column, set from the NTCP or UDP
     *                    ipv6 property
     * @param activePeers established connection count shown in the heading
     * @param maxConnections configured NTCP connection limit shown beside it
     * @param hasPeers false writes only the heading and the table opener, and
     *                 skips the column headers
     * @since 0.9.70+
     */
    private void renderNTCPHeader(StringBuilder buf, boolean ipv6Enabled, int activePeers,
                                  int maxConnections, boolean hasPeers) {
        buf.append("<div id=ntcp>\n<h3 id=ntcpcon title=\"")
           .append(_t("Current / maximum permitted"))
           .append("\">")
           .append(_t("NTCP connections"))
           .append(":&nbsp; ")
           .append(activePeers)
           .append(" / ")
           .append(maxConnections)
           .append("<span id=topCount hidden></span></h3>\n<div class=widescroll>\n<table id=ntcpconnections class=cells>\n");
        if (!hasPeers) {return;}
        buf.append("<thead><tr><th class=peer>")
           .append(_t("Peer"))
           .append("</th><th class=caps title=\"")
           .append(_t("Peer capabilities"))
           .append("\">")
           .append(_t("Caps"))
           .append("</th><th class=direction title=\"")
           .append(_t("Direction/Introduction"))
           .append("\">")
           .append(_t("Dir"))
           .append("</th>");
        if (ipv6Enabled) {
            buf.append("<th class=ipv6>")
               .append(_t("IPv6"))
               .append("</th>");
        }
        buf.append("<th class=idle title=\"")
           .append(_t("Peer inactivity"))
           .append("\">")
           .append(_t("Idle"))
           .append("</th><th class=inout title=\"")
           .append(_t("Average inbound/outbound rate (KBps)"))
           .append("\" data-sort-method=number>")
           .append(_t("In / Out"))
           .append("</th><th class=uptime title=\"")
           .append(_t("Duration of connection to peer"))
           .append("\" data-sort-method=number>")
           .append(_t("Up"))
           .append("</th><th class=skew title=\"")
           .append(_t("Peer's clockskew relative to our clock"))
           .append("\" data-sort-method=number>")
           .append(_t("Skew"))
           .append("</th><th class=tx title=\"")
           .append(_t("Messages sent"))
           .append("\" data-sort-method=number>")
           .append(_t("TX"))
           .append("</th><th class=rx title=\"")
           .append(_t("Messages received"))
           .append("\">")
           .append(_t("RX"))
           .append("</th><th class=queue title=\"")
           .append(_t("Queued messages to send to peer"))
           .append("\" data-sort-method=number>")
           .append(_t("Out Queue"))
            .append("</th><th class=edit></th></tr></thead>\n<tbody id=peersNTCP>\n");
    }

    /**
     * <p>Append the NTCP connections heading fragment containing the count.
     *
     * @param buf the buffer to append to
     * @param activePeers the established connection count
     * @param maxConnections the configured connection limit
     * @since 0.9.70+
     */
    private void renderNTCPCount(StringBuilder buf, int activePeers, int maxConnections) {
        buf.append("<h3 id=ntcpcon title=\"")
           .append(_t("Current / maximum permitted"))
           .append("\">")
           .append(_t("NTCP connections"))
           .append(":&nbsp; ")
           .append(activePeers)
           .append(" / ")
           .append(maxConnections)
           .append("<span id=topCount hidden></span></h3>\n");
    }

    /**
     * <p>Append one NTCP peer row and accumulate its stats into totals.
     *
     * @param buf the buffer the row markup is appended to
     * @param con an established NTCP connection to render as one row
     * @param now current time in ms since the epoch, the base for the idle times
     * @param ipv6Enabled true to emit the IPv6 cell for this peer
     * @param peerCount peers listed, which sets the idle window a rate must fall
     *                  inside to be counted: 60s above 300 peers, 3min above 100
     * @param totals accumulators this row's rates, uptime and clock skew are
     *               added to
     * @since 0.9.70+
     */
    private void renderNTCPRow(StringBuilder buf, NTCPConnection con, long now, boolean ipv6Enabled,
                               int peerCount, NTCPTotals totals) {
        Hash h = con.getRemotePeer().calculateHash();
        boolean isInbound = con.isInbound();
        buf.append("<tr class=lazy");
        if (_fragmentKeys) {buf.append(" data-key=\"").append(h.toBase64(), 0, KEY_LEN).append("\"");}
        buf.append("><td class=peer data-sort-direction=ascending>")
           .append(_context.commSystem().renderPeerHTML(h, false))
           .append("</td><td class=caps>")
           .append(_context.commSystem().renderPeerCaps(h, false))
           .append("</td><td class=direction data-sort=").append(isInbound ? "in" : "out").append(">");
        if (isInbound) {
            buf.append("<span class=inbound title=\"").append(_t("Inbound")).append("\"></span>");
        } else {
            buf.append("<span class=outbound title=\"").append(_t("Outbound")).append("\"></span>");
        }
        buf.append("</td>");
        if (ipv6Enabled) {
            buf.append("<td class=ipv6>");
            if (con.isIPv6()) {buf.append("<span class=isIPv6>&#x2713;</span>");}
            else {buf.append("");}
            buf.append("</td>");
        }
        buf.append("<td class=idle data-sort=").append(con.getTimeSinceReceive(now)).append("><span class=right>")
           .append(DataHelper.formatDuration2(con.getTimeSinceReceive(now)))
           .append("</span>")
           .append(THINSP)
           .append("<span class=left>")
           .append(DataHelper.formatDuration2(con.getTimeSinceSend(now)))
           .append("</span></td>");

        buf.append("<td class=inout data-sort=")
           .append((con.getRecvRate() + con.getSendRate()) / 1024 > 0.01 ? (con.getRecvRate() + con.getSendRate()) / 1024 : 0)
           .append(">");
        String rx = formatRate(con.getRecvRate() / 1024).replace(".00", "");
        String tx = formatRate(con.getSendRate() / 1024).replace(".00", "");
        if (con.getRecvRate() >= 0.01 || con.getSendRate() >= 0.01) {
            buf.append("<span class=right>");
            if ((peerCount >= 300 && con.getTimeSinceReceive(now) <= 60*1000) ||
                (peerCount >= 100 && con.getTimeSinceReceive(now) <= 3*60*1000) ||
                con.getTimeSinceReceive(now) <= 10*60*1000) {
                float r = con.getRecvRate();
                buf.append(rx);
                totals.bpsRecv += r;
            } else {buf.append("0");}
            buf.append("</span>")
               .append(THINSP)
               .append("<span class=left>");
            if ((peerCount >= 300 && con.getTimeSinceSend(now) <= 60*1000) ||
                (peerCount >= 100 && con.getTimeSinceSend(now) <= 3*60*1000) ||
                con.getTimeSinceSend(now) <= 10*60*1000) {
                float r = con.getSendRate();
                buf.append(tx);
                totals.bpsSend += r;
            } else {buf.append("0");}
            buf.append("</span>");
        }
        totals.totalUptime += con.getUptime();
        totals.offsetTotal += con.getClockSkew();
        buf.append("</td><td class=uptime data-sort=").append(con.getUptime()).append("><span>")
           .append(DataHelper.formatDuration2(con.getUptime()))
           .append("</span></td><td class=skew data-sort=").append(con.getClockSkew()).append(">");
        if (con.getClockSkew() > 0) {
            buf.append("<span>")
               .append(DataHelper.formatDuration2(1000 * con.getClockSkew()))
               .append("</span>");
        }
        totals.totalSend += con.getMessagesSent();
        totals.totalRecv += con.getMessagesReceived();
        long outQueue = con.getOutboundQueueSize();
        buf.append("</td><td class=tx><span>")
           .append(con.getMessagesSent())
           .append("</span></td><td class=rx><span>")
           .append(con.getMessagesReceived())
           .append("</span></td><td class=queue>");
        if (outQueue > 0) {
            buf.append("<span class=qmsg title=\"Queued messages: ")
               .append(outQueue)
               .append("\">")
               .append(outQueue)
               .append("</span>");
        }
        if (con.isBacklogged()) {
            buf.append("&nbsp;<span class=backlogged title=\"")
               .append(_t("Connection is backlogged"))
               .append("\">!!</span>");
        }
        buf.append("<td class=edit><a class=configpeer href=\"/configpeer?peer=")
           .append(h.toBase64())
           .append("\" title=\"")
           .append(_t("Configure peer"))
           .append("\" alt=\"[")
           .append(_t("Configure peer"))
           .append("]\">")
           .append(_t("Edit"))
           .append("</a></td></tr>\n");
    }

    /**
     * <p>Append the NTCP peer table footer with the accumulated totals.
     *
     * @param buf the buffer the footer markup is appended to
     * @param ipv6Enabled true widens the label cell to colspan 5 to cover the
     *                    IPv6 column
     * @param activePeers established connection count shown in the "n peers" label
     * @param peerCount rows rendered, the divisor of the average uptime and clock
     *                  skew, so it must be greater than 0
     * @param totals per-column sums accumulated from the rendered rows
     * @since 0.9.70+
     */
    private void renderNTCPFooter(StringBuilder buf, boolean ipv6Enabled, int activePeers,
                                  int peerCount, NTCPTotals totals) {
        String rx = formatRate(totals.bpsRecv/1024).replace(".00", "");
        String tx = formatRate(totals.bpsSend/1024).replace(".00", "");
        buf.append("<tfoot><tr class=tablefooter><td class=peer colspan=")
           .append(ipv6Enabled ? "5" : "4")
           .append("><b>")
           .append(ngettext("{0} peer", "{0} peers", activePeers))
           .append("</b></td><td class=inout nowrap><span class=right><b>")
           .append(rx)
           .append("</b></span>")
           .append(THINSP)
           .append("<span class=left><b>")
           .append(tx)
           .append("</b></span></td><td class=uptime><span><b>")
           .append(DataHelper.formatDuration2(totals.totalUptime/peerCount))
           .append("</b></span></td><td class=skew><span><b>")
           .append(DataHelper.formatDuration2(totals.offsetTotal*1000/peerCount))
           .append("</b></span></td><td class=tx><span><b>")
           .append(totals.totalSend)
           .append("</b></span></td><td class=rx><span><b>")
           .append(totals.totalRecv)
           .append("</b></span></td><td colspan=2></td></tr>\n");
    }

    /**
     * <p>Totals accumulated while rendering NTCP peer rows.
     *
     * @since 0.9.70+
     */
    private static final class NTCPTotals {
        /** <p>Sums the NTCP connection counts. */
        private NTCPTotals() {}
        /** <p>Current send rate, in bytes per second. */
        float bpsSend;
        /** <p>Current receive rate, in bytes per second. */
        float bpsRecv;
        /** <p>Total peer uptime, in ms. */
        long totalUptime;
        /** <p>Summed clock offsets, in ms. */
        long offsetTotal;
        /** <p>Total bytes sent to peers. */
        long totalSend;
        /** <p>Total bytes received from peers. */
        long totalRecv;
    }

    /** <p>Formatter for the rate display. */
    private static final NumberFormat _rateFmt = new DecimalFormat("#,##0.00");
    static {_rateFmt.setRoundingMode(RoundingMode.HALF_UP);}

    /**
     * <p>Formats a rate for the peer list.
     *
     * @param rate the rate, in bytes per second
     * @return the formatted text
     */
    private static String formatRate(float rate) {
        if (rate < 0.005f) {return "0";}
        synchronized (_rateFmt) {return _rateFmt.format(rate);}
    }

    /**
     * <p>Returns the comparator for the chosen sort.
     *
     * @param sortFlags the sort flags
     * @return the comparator to use
     */
    private Comparator<NTCPConnection> getNTCPComparator(int sortFlags) {
        Comparator<NTCPConnection> rv = AlphaComparator.instance();
        if (sortFlags < 0) {rv = Collections.reverseOrder(rv);}
        return rv;
    }

    /** <p>Sorts peers alphabetically. */
    private static class AlphaComparator extends PeerComparator {
        /** <p>The shared alphabetical comparator. */
        private static final AlphaComparator _instance = new AlphaComparator();
        /**
         * <p>Returns the shared comparator, ordering connections by remote peer hash.
         *
         * @return the shared instance
         */
        public static final AlphaComparator instance() {return _instance;}

        /** <p>Created once, as the shared instance below. */
        private AlphaComparator() {}
    }

    /** <p>Sorts NTCP connections by a chosen field. */
    private static class PeerComparator implements Comparator<NTCPConnection>, Serializable {
        /** <p>Orders NTCP peers by connection time. */
        private PeerComparator() {}

        /**
         * <p>Orders two connections by their remote peer's router hash.
         */
        @Override
        public int compare(NTCPConnection l, NTCPConnection r) {
            if (l == null || r == null) {throw new IllegalArgumentException();}
            return HashComparator.comp(l.getRemotePeer().calculateHash(), r.getRemotePeer().calculateHash());
        }
    }


    /**
     * <p>Render the SSU/UDP transport peer listing.
     *
     * @param ut the SSU transport whose peer states are listed
     * @param out where the peer table markup is written
     * @param urlBase console URL prefix the sort links are built from
     * @param sortFlags sort column, one of the FLAG_ constants in
     *                  {@link UDPSorters}; negative reverses the order
     * @param debugmode true for the advanced view: the extra columns, the
     *                  per-column sort links and the wider footer
     * @throws IOException if the peer table cannot be written to the page
     * @since 0.9.31 moved from {@link UDPTransport}
     */
    private void render(UDPTransport ut, Writer out, String urlBase, int sortFlags, boolean debugmode) throws IOException {
        TreeSet<PeerState> peers = new TreeSet<>(getComparator(sortFlags));
        peers.addAll(ut.getPeers());
        StringBuilder buf = new StringBuilder(4*1024);
        renderSSUHeader(buf, urlBase, sortFlags, debugmode, ut.countActivePeers(), ut.getMaxConnections(), !peers.isEmpty());
        out.append(buf);
        buf.setLength(0);
        long now = _context.clock().now();
        SSUTotals totals = new SSUTotals();
        for (PeerState peer : peers) {
            if (peers.size() >= 300 && now-peer.getLastReceiveTime() > 60*1000) {continue;} // don't include old peers
            if (peers.size() >= 100 && now-peer.getLastReceiveTime() > 3*60*1000) {continue;}
            else if (now-peer.getLastReceiveTime() > 10*60*1000) {continue;}
            renderSSURow(buf, peer, now, debugmode, totals);
            out.append(buf);
            buf.setLength(0);
        }
        buf.append("</tbody>\n");
        if (totals.numPeers > 0) {
            renderSSUFooter(buf, debugmode, ut, totals);
        }
        buf.append("</table>\n</div>\n</div>\n");
        out.append(buf);
        buf.setLength(0);
    }

    /**
     * <p>Append the SSU peer table header, including the sort links in debug mode.
     *
     * @param buf the buffer the header markup is appended to
     * @param urlBase page path the sort links point at, without a query string
     * @param sortFlags column and direction currently in effect, as passed to
     *                  {@link UDPSorters#getComparator}; negative means descending
     * @param debugmode true adds the sort links, the IPv6 column and the
     *                  advanced-view table class; false adds the link to it
     * @param activePeers active peer count shown in the heading
     * @param maxConnections configured UDP connection limit shown beside it
     * @param hasPeers false writes only the heading and the table opener, and
     *                 skips the column headers
     * @since 0.9.70+
     */
    private void renderSSUHeader(StringBuilder buf, String urlBase, int sortFlags, boolean debugmode,
                                 int activePeers, int maxConnections, boolean hasPeers) {
        buf.append("<div id=udp>\n<h3 id=udpcon title=\"")
           .append(_t("Current / maximum permitted"))
           .append("\">")
           .append(_t("UDP connections"))
           .append(":&nbsp; ")
           .append(activePeers)
           .append(" / ")
           .append(maxConnections);
        if (!debugmode) {
            buf.append("&nbsp;<span id=ssuadv><a href=\"/peers?transport=ssudebug\">")
               .append(_t("Advanced View"))
               .append("</a></span>");
        }
        buf.append("<span id=topCount hidden></span></h3>\n<div class=widescroll>\n<table id=udpconnections class=\"");
        if (debugmode) {buf.append("advancedview ");}
        buf.append("cells\">\n");
        if (!hasPeers) {return;}
        buf.append("<thead><tr class=smallhead><th class=peer>")
           .append(_t("Peer"));
        if (debugmode) {
            buf.append("<br>");
            if (sortFlags != FLAG_ALPHA) {
                appendSortLinks(buf, urlBase, sortFlags, _t("Sort by peer hash"), FLAG_ALPHA);
            }
        }
        buf.append("</th><th class=caps>")
           .append(_t("Caps"))
           .append("</th><th class=direction title=\"")
           .append(_t("Direction/Introduction"))
           .append("\">")
           .append(_t("Dir"));
        if (debugmode) {
            buf.append("</th><th class=ipv6>")
               .append(_t("IPv6"));
        }
        buf.append("</th><th class=idle title=\"")
           .append(_t("Peer inactivity"))
           .append("\" data-sort-method=number>")
           .append(_t("Idle"));
        if (debugmode) {
            buf.append("<br>");
            appendSortLinks(buf, urlBase, sortFlags, _t("Sort by idle inbound"), FLAG_IDLE_IN);
            buf.append("<span style=vertical-align:bottom> / </span>");
            appendSortLinks(buf, urlBase, sortFlags, _t("Sort by idle outbound"), FLAG_IDLE_OUT);
        }
        buf.append("</th><th class=inout title=\"")
           .append(_t("Average inbound/outbound rate (KBps)"))
           .append("\" data-sort-method=number>")
           .append(_t("In / Out"));
        if (debugmode) {
            buf.append("<br>");
            appendSortLinks(buf, urlBase, sortFlags, _t("Sort by inbound rate"), FLAG_RATE_IN);
            buf.append("<span style=vertical-align:bottom> / </span>");
            appendSortLinks(buf, urlBase, sortFlags, _t("Sort by outbound rate"), FLAG_RATE_OUT);
        }
        buf.append("</th><th class=uptime title=\"")
           .append(_t("Duration of connection to peer"))
           .append("\" data-sort-method=number><div class=peersort>")
           .append(_t("Up"));
        if (debugmode) {
            buf.append("<br>");
            appendSortLinks(buf, urlBase, sortFlags, _t("Sort by connection uptime"), FLAG_UPTIME);
        }
        buf.append("</div></th><th class=skew title=\"")
           .append(_t("Peer's clockskew relative to our clock"))
           .append("\" data-sort-method=number><div class=peersort>")
           .append(_t("Skew"));
        if (debugmode) {
            buf.append("<br>");
            appendSortLinks(buf, urlBase, sortFlags, _t("Sort by clock skew"), FLAG_SKEW);
        }
        buf.append("</div></th><th class=tx title=\"")
           .append(_t("Messages sent"))
           .append("\"><div class=peersort>")
           .append(_t("TX"));
        if (debugmode) {
            buf.append("<br>");
            appendSortLinks(buf, urlBase, sortFlags, _t("Sort by packets sent"), FLAG_SEND);
        }
        buf.append("</div></th><th class=rx title=\"")
           .append(_t("Messages received"))
           .append("\"><div class=peersort>")
           .append(_t("RX"));
        if (debugmode) {
            buf.append("<br>");
            appendSortLinks(buf, urlBase, sortFlags, _t("Sort by packets received"), FLAG_RECV);
        }
        buf.append("</div></th><th class=duptx title=\"")
           .append(_t("Retransmitted packets"))
           .append("\"><div class=peersort>")
           .append(_t("Dup TX"));
        if (debugmode) {
            buf.append("<br>");
            appendSortLinks(buf, urlBase, sortFlags, _t("Sort by packets retransmitted"), FLAG_RESEND);
        }
        buf.append("</div></th><th class=duprx title=\"")
           .append(_t("Received duplicate packets"))
           .append("\"><div class=peersort>")
           .append(_t("Dup RX"));
        if (debugmode) {
            buf.append("<br>");
            appendSortLinks(buf, urlBase, sortFlags, _t("Sort by packets received more than once"), FLAG_DUP);
        }
        buf.append("</div></th>");
        if (debugmode) {
            buf.append("<th class=cwnd title=\"")
               .append(_t("Congestion window"))
               .append("\">CWND<br>");
            appendSortLinks(buf, urlBase, sortFlags, _t("Sort by congestion window"), FLAG_CWND);
            buf.append("</th><th class=sst title=\"")
               .append(_t("Slow start threshold"))
               .append("\"><div class=peersort>SST<br>");
            appendSortLinks(buf, urlBase, sortFlags, _t("Sort by slow start threshold"), FLAG_SSTHRESH);
            buf.append("</div></th>\n<th class=rtt title=\"")
               .append(_t("Round trip time"))
               .append("\"><div class=peersort>RTT<br>");
            appendSortLinks(buf, urlBase, sortFlags, _t("Sort by round trip time"), FLAG_RTT);
            buf.append("</div></th><th class=rto title=\"")
               .append(_t("Retransmission timeout"))
               .append("\"><div class=peersort>RTO<br>");
            appendSortLinks(buf, urlBase, sortFlags, _t("Sort by retransmission timeout"), FLAG_RTO);
            buf.append("</div></th>\n<th class=mtu title=\"")
               .append(_t("Maximum transmission unit"))
               .append("\">MTU<br>");
            appendSortLinks(buf, urlBase, sortFlags, _t("Sort by outbound maximum transmit unit"), FLAG_MTU);
            buf.append("</th>");
        }
        buf.append("<th class=edit data-sort-method=none></th></tr></thead>\n<tbody id=peersSSU>\n");
    }

    /**
     * <p>Append the UDP connections heading fragment containing the count.
     *
     * @param buf the buffer to append to
     * @param activePeers the established connection count
     * @param maxConnections the configured connection limit
     * @param debugmode render the advanced view link
     * @since 0.9.70+
     */
    private void renderSSUCount(StringBuilder buf, int activePeers, int maxConnections, boolean debugmode) {
        buf.append("<h3 id=udpcon title=\"")
           .append(_t("Current / maximum permitted"))
           .append("\">")
           .append(_t("UDP connections"))
           .append(":&nbsp; ")
           .append(activePeers)
           .append(" / ")
           .append(maxConnections);
        if (!debugmode) {
            buf.append("<span id=ssuadv><a href=\"/peers?transport=ssudebug\">")
               .append(_t("Advanced View"))
               .append("</a></span>");
        }
        buf.append("<span id=topCount hidden></span></h3>\n");
    }

    /**
     * <p>Append one SSU peer row and accumulate its stats into totals.
     *
     * @param buf the buffer the row markup is appended to
     * @param peer the peer state to render as one row
     * @param now current time in ms since the epoch, the base for the idle
     *            times and the uptime
     * @param debugmode true adds the IPv6, ban and failed-send notes and the
     *                  congestion-window, RTT, RTO and MTU cells
     * @param totals accumulators this row's rates, timings and packet counts are
     *               added to
     * @since 0.9.70+
     */
    private void renderSSURow(StringBuilder buf, PeerState peer, long now, boolean debugmode, SSUTotals totals) {
        Hash h = peer.getRemotePeer();
        boolean isInbound = peer.isInbound();
        boolean introToUs = peer.getTheyRelayToUsAs() > 0;
        boolean introToThem = peer.getWeRelayToThemAs() > 0;
        buf.append("<tr class=lazy");
        if (_fragmentKeys) {buf.append(" data-key=\"").append(h.toBase64(), 0, KEY_LEN).append("\"");}
        buf.append("><td class=peer nowrap>")
           .append(_context.commSystem().renderPeerHTML(h, false))
           .append("</td><td class=caps>")
           .append(_context.commSystem().renderPeerCaps(h, false))
           .append("</td><td class=direction nowrap data-sort=")
           .append(isInbound ? "in" : "out")
           .append(introToUs ? "IntroToUs" : introToThem ? "IntroToThem" : "").append(">");
        if (isInbound) {
            buf.append("<span class=inbound title=\"")
               .append(_t("Inbound"));
        } else {
            buf.append("<span class=outbound title=\"")
               .append(_t("Outbound"));
        }
        buf.append("\"></span>");
        if (introToThem) {
            buf.append("&nbsp;&nbsp;<span class=\"inbound small\" title=\"")
               .append(_t("We offered to introduce them"))
               .append("\">");
        }
        if (introToUs) {
            buf.append("&nbsp;&nbsp;<span class=\"outbound small\" title=\"")
               .append(_t("They offered to introduce us"))
               .append("\">");
        }
        if (introToUs || introToThem) {buf.append("</span>");}
        if (debugmode) {
            boolean appended = false;
            int cfs = peer.getConsecutiveFailedSends();
            if (cfs > 0) {
                if (!appended) {buf.append("<br>");}
                buf.append(" <i>")
                   .append(ngettext("{0} fail", "{0} fails", cfs))
                   .append("</i>");
                appended = true;
            }
            if (_context.banlist().isBanlisted(h, "SSU")) {
                if (!appended) {buf.append("<br>");}
                buf.append(" <i>")
                   .append(_t("Banned"))
                   .append("</i>");
            }
        }
        buf.append("</td>");
        if (debugmode) {
            buf.append("<td class=ipv6>");
            if (peer.isIPv6()) {buf.append("&#x2713;");}
            else {buf.append("");}
            buf.append("</td>");
        }
        long idleIn = Math.max(now-peer.getLastReceiveTime(), 0);
        long idleOut = Math.max(now-peer.getLastSendTime(), 0);
        int recvBps = peer.getReceiveBps(now);
        int sendBps = peer.getSendBps(now);
        int totalBps = recvBps + sendBps;
        String rx = formatKBps(recvBps).replace(".00", "");
        String tx = formatKBps(sendBps).replace(".00", "");
        buf.append("<td class=idle data-sort=").append(idleIn).append("><span class=right>")
           .append(DataHelper.formatDuration2(idleIn))
           .append("</span>")
           .append(THINSP)
           .append("<span class=left>")
           .append(DataHelper.formatDuration2(idleOut))
           .append("</span></td><td class=inout nowrap data-sort=")
           .append(totalBps / 1024f > 0.01f ? totalBps / 1024f : 0f)
           .append(">");
        if (recvBps > 0 || sendBps > 0) {
            buf.append("<span class=right>")
               .append(rx)
               .append("</span>")
               .append(THINSP)
               .append("<span class=left>")
               .append(tx)
               .append("</span>");
        }
        long uptime = now - peer.getKeyEstablishedTime();
        long skew = peer.getClockSkew();
        long sent = peer.getMessagesSent();
        long recv = peer.getMessagesReceived();
        long resent = peer.getPacketsRetransmitted();
        long dupRecv = peer.getPacketsReceivedDuplicate();
        buf.append("</td><td class=uptime data-sort=").append(uptime).append("\">")
           .append(DataHelper.formatDuration2(uptime))
           .append("</td><td class=skew data-sort=").append(skew).append("\">")
           .append(DataHelper.formatDuration2(skew))
           .append("</td><td class=tx><span class=right>")
           .append(sent)
           .append("</span></td><td class=rx><span class=right>")
           .append(recv)
           .append("</span></td><td class=duptx>");
        if (resent > 0) {buf.append("<span class=right>").append(resent).append("</span>");}
        buf.append("</td>");
        buf.append("<td class=duprx>");
        if (dupRecv > 0) {buf.append("<span class=right>").append(dupRecv).append("</span>");}
        buf.append("</td>");
        long sendWindow = peer.getSendWindowBytes();
        int rtt = peer.getRTT();
        int rto = peer.getRTO();
        if (debugmode) {
            buf.append("<td class=cwnd><span class=right>")
               .append(sendWindow/1024)
               .append("K</span>")
               .append(THINSP)
               .append("<span class=right>")
               .append(peer.getConcurrentSends())
               .append("</span>")
               .append(THINSP)
               .append("<span class=right>")
               .append(peer.getConcurrentSendWindow())
               .append("</span>")
               .append(THINSP)
               .append("<span class=left>")
               .append(peer.getConsecutiveSendRejections())
               .append("</span>");
            if (peer.isBacklogged()) {
                buf.append("<br><span class=peerBacklogged>").append(_t("backlogged")).append("</span>");
            }
            buf.append("</td><td class=sst>")
               .append(peer.getSlowStartThreshold()/1024)
               .append("K</td><td class=rtt>");
            if (rtt > 0) {buf.append(DataHelper.formatDuration2(rtt));}
            else {buf.append("n/a");}
            buf.append("</td><td class=rto>")
               .append(DataHelper.formatDuration2(rto))
               .append("</td><td class=mtu><span class=right>")
               .append(peer.getMTU())
               .append("</span>")
               .append(THINSP)
               .append("<span class=left>")
               .append(peer.getReceiveMTU())
               .append("</span></td>");
        }
        buf.append("<td class=edit><a class=configpeer href=\"/configpeer?peer=")
           .append(h.toBase64())
           .append("\" title=\"")
           .append(_t("Configure peer"))
           .append("\" alt=\"[")
           .append(_t("Configure peer"))
           .append("]\">")
           .append(_t("Edit"))
           .append("</a></td></tr>\n");
        totals.bpsIn += recvBps;
        totals.bpsOut += sendBps;
        totals.uptimeMsTotal += uptime;
        totals.skewTotal += skew;
        totals.cwinTotal += sendWindow;
        if (rtt > 0) {
            totals.rttTotal += rtt;
            totals.numRTTPeers++;
        }
        totals.rtoTotal += rto;
        totals.sendTotal += sent;
        totals.recvTotal += recv;
        totals.resentTotal += resent;
        totals.dupRecvTotal += dupRecv;
        totals.numPeers++;
    }

    /**
     * <p>Append the SSU peer table footer with the accumulated totals.
     *
     * @param buf the buffer the footer markup is appended to
     * @param debugmode true widens the label cell to colspan 5 and adds the
     *                  congestion-window, RTT, RTO and MTU cells
     * @param ut transport supplying the active peer count for the label and our
     *           own MTU for the footer
     * @param totals sums accumulated from the rendered rows; numPeers is the
     *               divisor of the averages, so it must be greater than 0
     * @since 0.9.70+
     */
    private void renderSSUFooter(StringBuilder buf, boolean debugmode, UDPTransport ut, SSUTotals totals) {
        String bwin = formatKBps(totals.bpsIn).replace(".00", "");
        String bwout = formatKBps(totals.bpsOut).replace(".00", "");
        buf.append("<tfoot><tr class=tablefooter><td class=peer colspan=");
        if (debugmode) {buf.append("5");}
        else {buf.append("4");}
        buf.append("><b>")
           .append(ngettext("{0} peer", "{0} peers", ut.countActivePeers()))
           .append("</b></td><td class=inout nowrap><span class=right><b>")
           .append(bwin)
           .append("</b></span>")
           .append(THINSP)
           .append("<span class=left><b>")
           .append(bwout)
           .append("</b></span></td><td class=uptime><b>")
           .append(DataHelper.formatDuration2(totals.uptimeMsTotal/totals.numPeers))
           .append("</b></td><td class=skew><b>")
           .append(DataHelper.formatDuration2(totals.skewTotal/totals.numPeers))
           .append("</b></td>\n<td class=tx><b>")
           .append(totals.sendTotal)
           .append("</b></td><td class=rx><b>")
           .append(totals.recvTotal)
           .append("</b></td>\n<td class=duptx><b>")
           .append(totals.resentTotal)
           .append("</b></td><td class=duprx><b>")
           .append(totals.dupRecvTotal)
           .append("</b></td>");
        if (debugmode) {
            buf.append("<td class=cwnd><b>")
               .append(totals.cwinTotal/((long) totals.numPeers * 1024))
               .append("K</b></td><td class=sst>&nbsp;</td><td class=rtt><b>");
            if (totals.numRTTPeers > 0) {
                buf.append(DataHelper.formatDuration2(totals.rttTotal/totals.numRTTPeers));
            } else {buf.append("n/a");}
            buf.append("</b></td><td class=rto><b>")
               .append(DataHelper.formatDuration2(totals.rtoTotal/totals.numPeers))
               .append("</b></td><td class=mtu><b>")
               .append(ut.getMTU(false))
               .append("</b></td>");
        }
        buf.append("<td class=edit></td></tr></tfoot>\n");
    }

    /**
     * <p>Totals accumulated while rendering SSU peer rows.
     *
     * @since 0.9.70+
     */
    private static final class SSUTotals {
        /** <p>Sums the SSU connection counts. */
        private SSUTotals() {}
        /** <p>Current inbound rate, in bytes per second. */
        int bpsIn;
        /** <p>Current outbound rate, in bytes per second. */
        int bpsOut;
        /** <p>Total SSU peer uptime, in ms. */
        long uptimeMsTotal;
        /** <p>Summed clock skews, in ms. */
        long skewTotal;
        /** <p>Summed congestion windows, in bytes. */
        long cwinTotal;
        /** <p>Summed round trip times, in ms. */
        long rttTotal;
        /** <p>Summed retransmission timeouts, in ms. */
        long rtoTotal;
        /** <p>Total bytes sent over SSU. */
        long sendTotal;
        /** <p>Total bytes received over SSU. */
        long recvTotal;
        /** <p>Total bytes resent over SSU. */
        long resentTotal;
        /** <p>Total duplicate bytes received over SSU. */
        long dupRecvTotal;
        /** <p>Number of SSU peers summed. */
        int numPeers;
        /** <p>SSU peers with a round trip time. */
        int numRTTPeers;
    }

    /** <p>Formatter for the SSU stats display. */
    private static final DecimalFormat _fmt = new DecimalFormat("#,##0.00");
    static {_fmt.setRoundingMode(RoundingMode.HALF_UP);}

    /**
     * <p>Formats a byte rate for display.
     *
     * @param bps the rate, in bytes per second
     * @return the formatted text
     */
    private static final String formatKBps(int bps) {
        if (bps < 5) {return "0";}
        synchronized (_fmt) {return _fmt.format((float)bps/1024);}
    }

}
