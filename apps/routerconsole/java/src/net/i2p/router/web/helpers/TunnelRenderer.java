package net.i2p.router.web.helpers;

import java.io.IOException;
import java.io.Serializable;
import java.io.Writer;
import java.math.RoundingMode;
import net.i2p.stat.RateConstants;
import java.text.Collator;
import java.text.DecimalFormat;
import java.text.DecimalFormatSymbols;
import java.text.FieldPosition;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.regex.Pattern;
import java.util.Map;
import java.util.Set;
import java.util.function.Function;
import net.i2p.data.DataHelper;
import net.i2p.data.Hash;
import net.i2p.data.TunnelId;
import net.i2p.data.router.RouterInfo;
import net.i2p.router.CommSystemFacade;
import net.i2p.router.Router;
import net.i2p.router.RouterContext;
import net.i2p.router.TunnelInfo;
import net.i2p.router.TunnelManagerFacade;
import net.i2p.router.TunnelPoolSettings;
import net.i2p.router.TunnelTestStatus;
import net.i2p.router.transport.CommSystemFacadeImpl;
import net.i2p.router.transport.TransportImpl;
import net.i2p.router.tunnel.HopConfig;
import net.i2p.router.tunnel.pool.TunnelPool;
import net.i2p.router.web.HelperBase;
import net.i2p.router.web.Messages;
import net.i2p.stat.Rate;
import net.i2p.stat.RateStat;
import net.i2p.util.Addresses;
import net.i2p.util.ObjectCounter;
import net.i2p.util.ObjectCounterUnsafe;

/**
 * <p>For /tunnels.jsp, used by {@link TunnelHelper}.
 */
class TunnelRenderer {
    /** <p>Matches the parenthesised name in a tunnel nickname. */
    private static final Pattern TUNNEL_PAREN = Pattern.compile("\\([^)]+\\)");
    /** <p>"AT&amp;T" followed by anything (whois cleanup). */
    private static final Pattern ATT_PREFIX = Pattern.compile("(?i)AT\\s*&\\s*T\\s+.*");
    /** <p>A bare "&amp;T" run (whois cleanup). */
    private static final Pattern AMP_T_RUN = Pattern.compile("(?i)&\\s*T\\b.*");
    /** <p>The router context. */
    private final RouterContext _context;

    /**
     * <p>A bounded LRU cache extending LinkedHashMap with computeIfAbsent support.
     *
     * @param <K> the key type of the cached entries
     * @param <V> the value type stored under each key
     */
    @SuppressWarnings("java:S2975")
    private static class BoundedCache<K, V> extends LinkedHashMap<K, V> {
        /** <p>Entries the cache holds before dropping the oldest. */
        private final int _maxSize;

        /**
         * <p>Builds a cache with a size limit.
         *
         * @param maxSize the entries to keep
         */
        public BoundedCache(int maxSize) {
            super(maxSize, 0.75f, true);
            _maxSize = maxSize;
        }

        @Override
        protected boolean removeEldestEntry(Map.Entry<K, V> eldest) {
            return size() > _maxSize;
        }

        @Override
        public Object clone() {
            return super.clone();
        }

        public V computeIfAbsent(K key, Function<? super K, ? extends V> mappingFunction) {
            V value = get(key);
            if (value == null) {
                value = mappingFunction.apply(key);
                if (value != null) {
                    put(key, value);
                }
            }
            return value;
        }
    }

    /** <p>Tunnels listed before the display is truncated. */
    private int DISPLAY_LIMIT = 100;
    /** <p>Render rows in a single write up to this count; above it, flush every {@link #STREAM_BATCH} rows so the page paints progressively. */
    private static final int MAX_BEFORE_STREAMING = 100;
    /** <p>Rows rendered per flush when streaming a large table. */
    private static final int STREAM_BATCH = 100;
    /** <p>Emit a per-row data-key (peer hash) for worker-side row diffing; fragment renders only, so full pages stay byte-for-byte identical. */
    private boolean _fragmentKeys;
    /** <p>Length of the truncated base64 hash used as a per-row data-key in fragment mode. */
    private static final int KEY_LEN = 16;
    /** <p>Tunnels rendered so far on this page. */
    private int displayed;
    /** <p>Locale symbols snapshotted once at class load, cloned by every formatter. */
    private static final DecimalFormatSymbols FORMAT_SYMBOLS = DecimalFormatSymbols.getInstance();
    /** <p>DecimalFormat is not thread-safe, so tunnel rows get one formatter per thread. */
    private static final ThreadLocal<DecimalFormat> TWO_DECIMALS =
            ThreadLocal.withInitial(() -> new DecimalFormat("#0.00", FORMAT_SYMBOLS));
    /** <p>Per-thread formatter for whole numbers. */
    private static final ThreadLocal<DecimalFormat> ZERO_DECIMALS = ThreadLocal.withInitial(() -> {
        DecimalFormat fmt = new DecimalFormat("#0", FORMAT_SYMBOLS);
        fmt.setRoundingMode(RoundingMode.HALF_UP);
        return fmt;
    });
    /** <p>Scratch buffer for the formatters; NumberFormat can only format into a StringBuffer. */
    private static final ThreadLocal<StringBuffer> FMT_SCRATCH =
            ThreadLocal.withInitial(() -> new StringBuffer(32));
    /** <p>Reusable parse position; a new FieldPosition per call would defeat the reusable scratch buffer. */
    private static final ThreadLocal<FieldPosition> FMT_POS =
            ThreadLocal.withInitial(() -> new FieldPosition(0));
    /** <p>The ".00" that a whole number formats to and the trimmed forms drop. */
    private static final String ZEROES = ".00";

    /**
     * <p>Append a value with two decimal places.
     *
     * @param buf the buffer to append to
     * @param val the value to format
     */
    private static void fmt(StringBuilder buf, double val) {
        buf.append(format(TWO_DECIMALS.get(), val));
    }

    /**
     * <p>Append a value with no decimal places, rounded half up.
     *
     * @param buf the buffer to append to
     * @param val the value to format
     */
    private static void fmt0(StringBuilder buf, double val) {
        buf.append(format(ZERO_DECIMALS.get(), val));
    }

    /**
     * <p>Append a value with two decimal places, dropping every ".00".
     *
     * @param buf the buffer to append to
     * @param val the value to format
     */
    private static void fmtTrim(StringBuilder buf, double val) {
        StringBuffer scratch = format(TWO_DECIMALS.get(), val);
        int from = 0;
        int at;
        while ((at = scratch.indexOf(ZEROES, from)) >= 0) {
            buf.append(scratch, from, at);
            from = at + ZEROES.length();
        }
        buf.append(scratch, from, scratch.length());
    }

    /**
     * <p>Format through the calling thread's reusable scratch buffer.
     *
     * @param formatter the per-thread formatter
     * @param val the value to format
     * @return the reusable buffer holding the formatted text
     */
    private static StringBuffer format(DecimalFormat formatter, double val) {
        StringBuffer scratch = FMT_SCRATCH.get();
        scratch.setLength(0);
        formatter.format(val, scratch, FMT_POS.get());
        return scratch;
    }

    /**
     * <p>Hold the router context every render method reads its pools and
     * statistics from.
     *
     * @param ctx the router context to render from
     */
    public TunnelRenderer(RouterContext ctx) {
        _context = ctx;
    }

    /** <p>Cached router infos for the tunnel graph. */
    private final BoundedCache<Hash, RouterInfo> routerInfoCache = new BoundedCache<>(5000);
    /** <p>Cached reverse lookups for the tunnel graph. */
    private final BoundedCache<Hash, ReverseLookupResult> reverseLookupResults = new BoundedCache<>(5000);
    /** <p>Cached peer to IP mappings for the tunnel graph. */
    private final BoundedCache<Hash, String> peerToIP = new BoundedCache<>(5000);

    /**
     * <p>Render the whole tunnel status page: the exploratory, client and
     * participating pool summaries followed by the pool detail tables.
     *
     * @param out the writer to render to
     * @throws IOException if writing fails
     */
    public void renderStatusHTML(Writer out) throws IOException {
        boolean isAdvanced = _context.getBooleanProperty(HelperBase.PROP_ADVANCED);
        TunnelManagerFacade tm = _context.tunnelManager();
        TunnelPool ei = tm.getInboundExploratoryPool();
        TunnelPool eo = tm.getOutboundExploratoryPool();
        out.write("<div class=tablewrap>\n<h3 class=tabletitle id=exploratory>" + _t("Exploratory"));
        // links are set to float:right in CSS so they will be displayed in reverse order
        out.write(" <a href=\"/configtunnels#exploratory\" title=\"" +
               _t("Configure tunnels") + "\">[" + _t("configure") + "]</a>");
        out.write(" <a class=lsview style=pointer-events:none><span class=b32>EXPL</span></a>");
        out.write("</h3>\n");
        renderPoolSummary(out, ei, eo, null);
        renderPool(out, ei, eo);
        out.write("</div>\n");
        // add empty span so we can link to client tunnels in the sidebar
        out.write("<span id=client_tunnels></span>");

        Map<Hash, TunnelPool> clientInboundPools = tm.getInboundClientPools();
        // display name to in pool
        List<TunnelPool> sorted = new ArrayList<>(clientInboundPools.values());
        if (sorted.size() > 1)
            DataHelper.sort(sorted, new TPComparator());
        for (TunnelPool in : sorted) {
            Hash client = in.getSettings().getDestination();
            boolean isLocal = _context.clientManager().isLocal(client);
            if ((!isLocal && !isAdvanced) ||
                (getTunnelName(in).startsWith("Ping") && getTunnelName(in).contains("[")) ||
                getTunnelName(in).equals("I2Ping")) {
                continue;
            }
            TunnelPool outPool = tm.getOutboundPool(client);
            if (in.getSettings().getAliasOf() != null ||
                (outPool != null && outPool.getSettings().getAliasOf() != null)) {
                // skip aliases, we will print a header under the main tunnel pool below
                continue;
            }
            // Skip Hostchecker/ping tunnels - they have shouldTest=false
            if (!in.getSettings().shouldTest() ||
                (outPool != null && !outPool.getSettings().shouldTest())) {
                continue;
            }
            String b64 = client.toBase64().substring(0,4);
            if (isLocal) {
                String tname = getTunnelName(in);
                String tip = getPoolTip(in);
                out.write("<div class=tablewrap>\n");
                out.write("<h3 class=\"");
                if (_context.clientManager().shouldPublishLeaseSet(client)) {
                    out.write("server ");
                    if (tname.equals(_t("I2PSnark")) || tname.startsWith("I2PSnark -")) {
                        out.write("snark ");
                    }
                    else if ("messenger".equalsIgnoreCase(tname) ||
                             "i2pchat".equalsIgnoreCase(tname)) {
                        out.write("i2pchat ");
                    }
                }
                else {out.write("client ");}
                out.write("tabletitle\" ");
                if (tip != null) {
                    out.write("data-tip=\"" + tip + "\" ");
                }
                out.write("id=\"" + b64 + "\">");
                out.write(tname);
                // links are set to float:right in CSS so they will be displayed in reverse order
                if (isAdvanced) {
                    out.write(" <a href=\"/configtunnels#" + b64 +"\" title=\"" +
                              _t("Configure tunnels for session") + "\">[" + _t("configure") + "]</a>");
                } else {
                    out.write(" <a href=\"/tunnelmanager\" title=\"" +
                              _t("Configure tunnels") + "\">[" + _t("configure") + "]</a>");
                }
                out.write(" <a class=\"lsview\" href=\"/netdb?l=3#ls_" + client.toBase32().substring(0,4) + "\">" +
                          "<span class=\"b32\" title=\"" + _t("View LeaseSet") + "\">" +
                          client.toBase32().substring(0,4) + "</span></a>");
                out.write("</h3>\n");
                renderPoolSummary(out, in, outPool, client);

                // list aliases
                Set<Hash> aliases = in.getSettings().getAliases();
                if (aliases != null) {
                    for (Hash a : aliases) {
                        TunnelPool ain = clientInboundPools.get(a);
                        if (ain != null) {
                            String aname = ain.getSettings().getDestinationNickname();
                            String ab64 = a.toBase64().substring(0,4);
                            if (aname == null) {aname = ab64;}
                            out.write("<h3 class=tabletitle ");
                            out.write("id=\"" + ab64 + "\">");
                            out.write(DataHelper.escapeHTML(_t(aname)));
                            if (isAdvanced) {
                                out.write(" <a href=\"/configtunnels#" + b64 +"\" title=\"" +
                                          _t("Configure tunnels for session") + "\">[" + _t("configure") + "]</a>");
                            } else {
                                out.write(" <a href=\"/tunnelmanager\" title=\"" +
                                          _t("Configure tunnels") + "\">[" + _t("configure") + "]</a>");
                            }
                            out.write("</h3>\n");
                        }
                    }
                }
                renderPool(out, in, outPool);
                out.write("</div>\n");
            }
        }
    }

    /**
     * <p>Render the table of tunnels this router participates in, ordered either
     * by speed or by how recently they were added.
     *
     * @param out the writer to render to
     * @param bySpeed true for the fastest variety, false for most recent
     * @throws IOException if writing fails
     * @since 0.9.22
     */
    @SuppressWarnings("PMD.UnsynchronizedStaticFormatter")
    public synchronized void renderParticipating(Writer out, boolean bySpeed) throws IOException {
        renderParticipatingInternal(out, bySpeed, null);
    }

    /**
     * <p>Render only the named fragment of the participating tunnels table for
     * the contentonly fragment mode of the transit pages: the "transitPeers"
     * tbody or the "statusnotes" tfoot. Renders nothing for an unknown id, on
     * hidden-mode errors, or when no transit tunnels currently exist, so a
     * document fragment that omits the element falls back to a whole-div
     * full-page refresh on the client.
     *
     * @param out the writer to render to
     * @param bySpeed true for the fastest variety, false for most recent
     * @param id the element id to render
     * @throws IOException if writing fails
     * @since 0.9.70+
     */
    public void renderParticipatingFragment(Writer out, boolean bySpeed, String id) throws IOException {
        if (!"transitPeers".equals(id) && !"statusnotes".equals(id)) {return;}
        renderParticipatingInternal(out, bySpeed, id);
    }

    /**
     * <p>Render the participating tunnels block, or a single named fragment of
     * it. With a null fragmentId the full block is written exactly as the
     * public renderParticipating always did. The per-element mode emits only
     * that element, so the auto-refresh worker can morph just the live tbody
     * or tfoot from a contentonly response.
     *
     * @param out the writer to render to
     * @param bySpeed true for the fastest variety, false for most recent
     * @param fragmentId the fragment element id, or null for the full block
     * @throws IOException if writing fails
     * @since 0.9.70+
     */
    private synchronized void renderParticipatingInternal(Writer out, boolean bySpeed, String fragmentId) throws IOException {
        boolean isAdvanced = _context.getBooleanProperty(HelperBase.PROP_ADVANCED);
        final boolean doRows = fragmentId == null || "transitPeers".equals(fragmentId);
        final boolean doFooter = fragmentId == null || "statusnotes".equals(fragmentId);
        final boolean doChrome = fragmentId == null;
        List<HopConfig> participating = _context.tunnelDispatcher().listParticipatingTunnels();
        StringBuilder sb = new StringBuilder(Math.max(32*1024, displayed*1024));
        boolean hasTransit = !participating.isEmpty();
        if (hasTransit) {
            if (doChrome) {
                sb.append("<div class=tablewrap>\n<h3 class=tabletitle id=participating>");
                if (bySpeed) {sb.append(_t("Fastest Active Transit Tunnels"));}
                else {sb.append(_t("Most Recent Active Transit Tunnels"));}
                sb.append("&nbsp;&nbsp;<a id=refreshPage class=refreshpage style=float:right href=/transit>")
                  .append(_t("Refresh")).append("</a></h3>\n");
            }
            int bwShare = getShareBandwidth();
            if (bwShare > 12) {
                if (doChrome) {
                    sb.append("<table id=allTransit class=\"tunneldisplay tunnels_participating\">\n<thead><tr data-sort-method=thead><th class=role>")
                      .append(_t("Role")).append("</th><th class=expiry");
                    if (!bySpeed) {sb.append(" data-sort-default");}
                    sb.append(" data-sort-method=number>")
                      .append(_t("Expiry"))
                      .append("</th><th class=data title=\"")
                      .append(_t("Data transferred"))
                      .append("\" data-sort-method=number>")
                      .append(_t("Data"))
                      .append("</th><th class=speed");
                    if (bySpeed) {sb.append(" data-sort-default");}
                    sb.append(" data-sort-method=number>").append(_t("Speed")).append("</th>");
                    if (isAdvanced) {
                      //sb.append("<th class=limit data-sort-method=number>").append(_t("Limit")).append("</th>");
                      sb.append("<th class=rx data-sort-method=number>")
                        .append(_t("Receive on"))
                        .append("</th>");
                    }
                    sb.append("<th class=from>")
                       .append(_t("From"))
                       .append("</th>");
                    if (isAdvanced) {sb.append("<th class=tx>").append(_t("Send on")).append("</th>");}
                    sb.append("<th class=to>")
                       .append(_t("To"))
                       .append("</th></tr>\n</thead>\n");
                }
                if (doRows) {sb.append("<tbody id=transitPeers>\n");}
                boolean stream = participating.size() > MAX_BEFORE_STREAMING;
                if (stream) {
                    out.write(sb.toString());
                    out.flush();
                    sb.setLength(0);
                }
                int rowsSinceFlush = 0;
                // Measured transit bytes. The figure used to be the lifetime transit
                // message count times a nominal 1 KB, which charged a 63-byte build
                // reply the same as a full 1 KB payload. The two byte stats are
                // coalesced once a minute, so this trails the live tunnels by up to
                // one interval - less wrong than a size that was never measured.
                long lifetimeBytes = lifetimeBytes("tunnel.participatingBytesIn") +
                                     lifetimeBytes("tunnel.participatingBytesOut");
                int inactive = 0;
                displayed = 0;
                if (bySpeed) {DataHelper.sort(participating, new TunnelComparatorBySpeed());}
                else {DataHelper.sort(participating, new TunnelComparator());}
                final String outboundEndpoint = _t("Outbound Endpoint");
                final String inboundGateway = _t("Inbound Gateway");
                final String participant = _t("Participant");
                final String gracePeriodTip = _t("grace period");
                final String tunnelIdTip = _t("Tunnel identity");
                long now = _context.clock().now();
                for (int i = 0; i < participating.size(); i++) {
                    HopConfig cfg = participating.get(i);
                    int count = cfg.getProcessedMessagesCount();
                    if (count <= 0) {
                        inactive++;
                        continue;
                    }
                    Hash to = cfg.getSendTo();
                    Hash from = cfg.getReceiveFrom();
                    if (++displayed > DISPLAY_LIMIT) {continue;}
                    if (doRows) {
                        sb.append("<tr>");
                        if (to == null) {
                            sb.append("<td class=\"role obep\" title=\"").append(outboundEndpoint).append("\">")
                              .append(outboundEndpoint).append("</td>");
                        } else if (from == null) {
                            sb.append("<td class=\"role ibgw\" title=\"").append(inboundGateway)
                              .append("\">").append(inboundGateway).append("</td>");
                        } else {
                            sb.append("<td class=\"role ptcp\" title=\"").append(participant)
                              .append("\">").append(participant).append("</td>");
                        }
                        long timeLeft = cfg.getExpiration()-now;
                        sb.append("<td class=expiry data-sort=").append(timeLeft).append(">");
                        if (timeLeft > 0) {
                            renderExpiryBar(sb, timeLeft);
                        } else {
                            sb.append("<i>").append(gracePeriodTip).append("</i>");
                        }
                        sb.append("</td>");

                        // The row's size is the nominal estimate, not a measurement: a
                        // message priced at the 1 KB block the limiter assumes. A count
                        // of those blocks is already a count of KB, so no further
                        // division is due - the /1000 here printed a decimal KB beside a
                        // binary one.
                        double sizeInKB = count;
                        double sizeInMB = sizeInKB / 1024.0;
                        sb.append("<td class=data data-sort=")
                          .append(count).append("><span class=right>");
                        if (sizeInKB >= 1024) {fmt(sb, sizeInMB);} else {fmt0(sb, sizeInKB);}
                        sb.append("</span><span class=left>&#8239;")
                          .append(sizeInKB >= 1024 ? "MB" : "KB")
                          .append("</span></td>");

                        int lifetime = (int) ((now - cfg.getCreation()) / 1000);
                        if (lifetime <= 0) {lifetime = 1;}
                        else if (lifetime > 10*60) {lifetime = 10*60;}
                        float bps = 1024f * count / lifetime;
                        float kbps = bps / 1024;
                        sb.append("<td class=speed data-sort=").append(bps).append("><span class=right>");
                        fmt(sb, kbps);
                        sb.append("&#8239;</span><span class=left>KB/s</span></td>");

                        long recv = cfg.getReceiveTunnelId();
                        if (isAdvanced) {
                            if (recv != 0) {
                                sb.append("<td class=rx title=\"").append(tunnelIdTip).append("\"><span class=tunnel_id>")
                                  .append(recv).append("</span></td>");
                            } else {sb.append("<td class=rx><span hidden>&ndash;</span></td>");}
                        }
                        if (from != null) {sb.append("<td class=from><div class=tunnel_peer>").append(netDbLink(from)).append("</div></td>");}
                        else {sb.append("<td class=from><span hidden>&ndash;</span></td>");}
                        long send = cfg.getSendTunnelId();
                        if (isAdvanced) {
                            if (send != 0) {
                                sb.append("<td class=tx title=\"").append(tunnelIdTip).append("\"><span class=tunnel_id>")
                                  .append(send).append("</span></td>");
                            } else {
                                sb.append("<td class=tx><span hidden>&ndash;</span></td>");
                            }
                        }
                        if (to != null) {sb.append("<td class=to><div class=tunnel_peer>").append(netDbLink(to)).append("</div></td>");}
                        else {sb.append("<td class=to><span hidden>&ndash;</span></td>");}
                        sb.append("</tr>\n");
                    }
                    if (stream && ++rowsSinceFlush >= STREAM_BATCH) {
                        out.write(sb.toString());
                        out.flush();
                        sb.setLength(0);
                        rowsSinceFlush = 0;
                    }
                }
                if (doRows) {sb.append("</tbody>\n");}
                if (doFooter) {
                    sb.append("<tfoot class=statusnotes><tr><td colspan=8>");
                    if (displayed >= 2) {
                        sb.append("<b>").append(_t("Active") ).append(":</b>&nbsp;").append(displayed);
                        if (inactive > 0) {
                            sb.append("&nbsp;&bullet;&nbsp;<b>").append(_t("Inactive")).append(":</b>&nbsp;").append(inactive)
                              .append("&nbsp;&bullet;&nbsp;<b>").append(_t("Total")).append(":</b>&nbsp;").append((inactive + displayed));
                        }
                    } else if (inactive > 0) {
                        sb.append("<b>").append(_t("Inactive")).append(":</b>&nbsp;").append(inactive);
                    }
                    sb.append("</td></tr>\n<tr class=bwUsage><td colspan=8>")
                      .append("<b>").append(_t("Lifetime bandwidth usage")).append(":</b>&nbsp;")
                      .append(DataHelper.formatSize2(lifetimeBytes, true).replace("i", "")).append("B")
                      .append("</td></tr></tfoot>\n");
                }
                if (doChrome) {sb.append("</table>\n</div>\n");}
            } else if (doChrome) { // bwShare < 12K/s
                sb.append("<div class=\"statusnotes noparticipate\"><b>")
                  .append(_t("Not enough shared bandwidth to build transit tunnels.")).append("</b> <a href=\"config\">[")
                  .append(_t("Configure")).append("]</a>\n</div>\n");
            }
        } else if (doChrome && _context.router().isHidden()) {
            sb.append("<p class=infohelp>")
              .append(_t("Router is currently operating in Hidden Mode which prevents transit tunnels from being built.")).append("</p>");
        } else if (doChrome) {
            sb.append("<p class=infohelp>").append(_t("No transit tunnels currently active.")).append("</p>");
        }

        out.write(sb.toString());
        out.flush();
        sb.setLength(0);
    }

    /**
     * <p>Render the transit tunnel summary: the counts of transit tunnels this
     * router builds, and the peers they are shared with.
     *
     * @param out the writer to render to
     * @throws IOException if writing fails
     * @since 0.9.22
     */
    @SuppressWarnings("PMD.UnsynchronizedStaticFormatter")
    public synchronized void renderTransitSummary(Writer out) throws IOException {
        renderTransitSummaryInternal(out, null);
    }

    /**
     * <p>Render only the "transitPeers" tbody of the transit-summary table for
     * the contentonly fragment mode of the transitsummary page. Renders
     * nothing for an unknown id, in hidden mode, or when fewer than two
     * transit tunnels currently exist, so a fragment that omits the element
     * falls back to a whole-div full-page refresh on the client.
     *
     * @param out the writer to render to
     * @param id the element id to render
     * @throws IOException if writing fails
     * @since 0.9.70+
     */
    public void renderTransitSummaryFragment(Writer out, String id) throws IOException {
        if (!"transitPeers".equals(id)) {return;}
        renderTransitSummaryInternal(out, id);
    }

    /**
     * <p>Render the transit-summary table, or a single named fragment of it.
     * With a null fragmentId the full table is written exactly as the public
     * renderTransitSummary always did. The fragment mode emits only the named
     * tbody so the auto-refresh worker can morph just the live rows from a
     * contentonly response.
     *
     * @param out the writer to render to
     * @param fragmentId the fragment element id, or null for the full table
     * @throws IOException if writing fails
     * @since 0.9.70+
     */
    private synchronized void renderTransitSummaryInternal(Writer out, String fragmentId) throws IOException {
        final boolean doChrome = fragmentId == null;
        List<HopConfig> participating = _context.tunnelDispatcher().listParticipatingTunnels();
        if (!participating.isEmpty() && participating.size() > 1) {
            // Counters for tunnels and bandwidth by peer
            ObjectCounterUnsafe<Hash> counts = new ObjectCounterUnsafe<>();
            ObjectCounterUnsafe<Hash> bws = new ObjectCounterUnsafe<>();
            for (HopConfig cfg : participating) {
                Hash from = cfg.getReceiveFrom();
                Hash to = cfg.getSendTo();
                int msgs = cfg.getProcessedMessagesCount();
                if (from != null) {
                    counts.increment(from);
                    if (msgs > 0) bws.add(from, msgs);
                }
                if (to != null) {
                    counts.increment(to);
                    if (msgs > 0) bws.add(to, msgs);
                }
            }

            StringBuilder tbuf = new StringBuilder(3 * 512);
            if (doChrome) {
                tbuf.append("<div class=tablewrap>\n<h3 class=tabletitle>")
                    .append(_t("Transit Tunnels by Peer (Top {0})", DISPLAY_LIMIT*10))
                    .append("</h3>\n<table id=transitSummary class=\"tunneldisplay tunnels_participating\">\n<thead><tr><th id=country data-sort-direction=ascending>")
                    .append(_t("Country"))
                    .append("</th><th id=router data-sort-direction=ascending>")
                    .append(_t("Router"))
                    .append("</th><th id=version>")
                    .append(_t("Version"))
                    .append("</th><th id=tier data-sort=LMNOPX>")
                    .append(_t("Tier"))
                    .append("</th><th id=address>")
                    .append(_t("Address"))
                    .append("</th>")
                    .append("<th id=domain data-sort-method=string data-sort-caseinsensitive>").append(_t("Domain")).append("</th>");
                tbuf.append("<th class=tcount data-sort-method=number data-sort-default>")
                    .append(_t("Tunnels"))
                    .append("</th><th id=data data-sort-method=number>")
                    .append(_t("Data"))
                    .append("</th><th id=edit data-sort-method=none>")
                    .append(_t("Edit"))
                    .append("</th></tr></thead>\n");
            }
            tbuf.append("<tbody id=transitPeers>\n");
            out.write(tbuf.toString());

            int displayed = 0;
            List<Hash> sorted = counts.sortedObjects();
            long uptime = _context.router().getUptime();
            int bannedCount = 0;
            StringBuilder sb = new StringBuilder(4 * 512);
            boolean stream = sorted.size() > MAX_BEFORE_STREAMING;
            if (stream) {
                out.flush();
            }
            int rowsSinceFlush = 0;
            final String versionTip = _t("Show all routers with this version in the NetDb");
            final String banlistedTip = _t("Router is banlisted");
            final String unknownLabel = _t("unknown");
            final String configurePeerTip = _t("Configure peer");
            final String editLabel = _t("Edit");

            for (Hash h : sorted) {
                int count = counts.count(h);

                // Defensive - skip if count <= 0 (unlikely due to sorted list but just in case)
                if (count <= 0) continue;

                if (++displayed > DISPLAY_LIMIT*10) break;

                //RouterInfo info = _context.netDb().lookupRouterInfoLocally(h);
                RouterInfo info = routerInfoCache.computeIfAbsent(h, hash -> (RouterInfo) _context.netDb().lookupLocallyWithoutValidation(hash));

                String hB64 = h.toBase64();
                String truncHash = hB64.substring(0,4);

                String ip = peerToIP.get(h);
                if (ip == null) {
                    byte[] direct = TransportImpl.getIP(h);
                    String directIP = (direct != null) ? Addresses.toString(direct) : "";
                    ip = !directIP.isEmpty() ? directIP : (info != null ? Addresses.toString(CommSystemFacadeImpl.getValidIP(info)) : null);
                    if (ip != null) {
                        peerToIP.put(h, ip);
                    }
                }

                String version = (info != null) ? info.getOption("router.version") : null;
                ReverseLookupResult rlResult = getReverseLookupInfo(h, info, uptime);
                boolean isBanned = _context.banlist().isBanlisted(h) ||
                                   _context.banlist().isBanlistedHostile(h);

                appendPeerIdentity(sb, h, hB64, truncHash, version, info, ip, rlResult,
                                   versionTip, banlistedTip, unknownLabel, isBanned);

                sb.append("<td class=tcount>").append(count).append("</td>");

                long bw = bws.count(h);
                sb.append("<td data-sort=").append(bw).append(">");
                if (bw > 0) {
                    sb.append("<span class=data>"); fmtTrim(sb, bw); sb.append("KB</span>");
                } else {sb.append("<span class=data hidden>0KB</span>");}
                sb.append("</td>");

                sb.append("<td class=isBanned hidden>");
                if (isBanned) {
                    sb.append("<span hidden>ban</span><a class=banlisted href=\"/profiles?show=banned\" title=\"")
                      .append(banlistedTip).append("\">Banned</a> ");
                    bannedCount++;
                }
                sb.append("</td>");

                sb.append("<td>");
                if (info != null && info.getHash() != null) {
                    sb.append("<a class=configpeer href=\"/configpeer?peer=")
                      .append(info.getHash())
                      .append("\" title=\"").append(configurePeerTip).append("\">")
                      .append(editLabel)
                      .append("</a>");
                }
                sb.append("</td></tr>\n");
                if (stream && ++rowsSinceFlush >= STREAM_BATCH) {
                    out.write(sb.toString());
                    out.flush();
                    sb.setLength(0);
                    rowsSinceFlush = 0;
                }
            }

            sb.append("</tbody>\n");
            if (doChrome) {sb.append("</table>\n</div>\n");}
            out.write(sb.toString());
            out.flush();
            sb.setLength(0);
        } else if (doChrome && _context.router().isHidden()) {
            out.write("<p class=infohelp>");
            out.write(_t("Router is currently operating in Hidden Mode which prevents transit tunnels from being built."));
            out.write("</p>\n");
        } else if (doChrome) {
            out.write("<p class=infohelp>");
            out.write(_t("No transit tunnels currently active."));
            out.write("</p>\n");
        }
    }

    /**
     * <p>Render the tunnel peer count table, the "all peers" tbody, or the
     * totals footer row.
     * <p>
     * Full-page mode renders header, rows, and footer as one table. Fragment
     * mode (contentonly) renders just the named element so the page can
     * refresh the tbody rows and footer without re-sending the full table.
     *
     * @param out the writer to render to
     * @throws IOException if writing fails
     * @since 0.9.70+
     */
    @SuppressWarnings("PMD.UnsynchronizedStaticFormatter")
    public synchronized void renderPeers(Writer out) throws IOException {
        PeerRows pr = preparePeerRows();
        if (!pr.validPeerList.isEmpty() && (pr.tunnelCount > 0 || pr.partCount > 0)) {
            StringBuilder headerSb = new StringBuilder(pr.validPeerList.size() * 640 + 2048);
            headerSb.append("<div class=tablewrap>\n<h3 class=tabletitle id=peercount>")
                  .append(_t("All Tunnels by Peer"))
                  .append("&nbsp;&nbsp;<a id=refreshPage class=refreshpage style=float:right href=/tunnelpeercount>")
                  .append(_t("Refresh"))
                  .append("</a></h3>\n<table id=tunnelPeerCount><thead>\n<tr><th id=country data-sort-direction=ascending>")
                  .append(_t("Country")).append("</th><th id=router>")
                  .append(_t("Router")).append("</th><th id=version>")
                  .append(_t("Version")).append("</th><th id=tier data-sort=LMNOPX>")
                  .append(_t("Tier")).append("</th><th id=address title=\"")
                  .append(_t("Primary IP address"))
                  .append("\">").append(_t("Address")).append("</th>");
            headerSb.append("<th id=domain data-sort-method=string data-sort-caseinsensitive>").append(_t("Domain")).append("</th>");
            headerSb.append("<th class=tcount colspan=2 title=\"Client and Exploratory Tunnels\" data-sort-method=number data-sort-column-key=localCount>")
                    .append(_t("Local"))
                    .append("</th><th class=tcount colspan=2 data-sort-method=number data-sort-column-key=transitCount>")
                    .append(_t("Transit"))
                    .append("</th><th id=edit data-sort-method=none>")
                    .append(_t("Edit"))
                    .append("</th></tr>\n</thead>\n<tbody id=allPeers>\n");
            out.write(headerSb.toString());
            out.flush();

            final String versionTip = _t("Show all routers with this version in the NetDb");
            final String unknownLabel = _t("unknown");
            final String configurePeerTip = _t("Configure peer");
            final String editLabel = _t("Edit");
            final int chunkSize = 50;
            for (int start = 0; start < pr.validPeerList.size(); start += chunkSize) {
                int end = Math.min(start + chunkSize, pr.validPeerList.size());
                StringBuilder chunkSb = new StringBuilder();
                for (int i = start; i < end; i++) {
                    Hash h = pr.validPeerList.get(i);
                    RouterInfo info = routerInfoCache.get(h);
                    appendPeerRow(chunkSb, h, info, pr.tunnelCount, pr.partCount,
                                  pr.localCount.count(h), pr.transitCount.count(h),
                                  versionTip, unknownLabel, configurePeerTip, editLabel);
                }
                out.write(chunkSb.toString());
                out.flush();
            }
            StringBuilder footerSb = new StringBuilder();
            appendPeerFooter(footerSb, pr.validPeerList.size(), pr.tunnelCount, pr.partCount);
            out.write(footerSb.toString());
            out.flush();
        } else {
            out.write("<p class=infohelp>");
            out.write(_t("No local or transit tunnels currently active."));
            out.write("</p>\n");
        }
    }

    /**
     * <p>Render a single named element for the contentonly fragment mode of the
     * tunnel peer count page: the "all peers" tbody with data-key rows, or
     * the totals footer row. Renders nothing for unknown ids.
     *
     * @param out the writer to render to
     * @param id the element id
     * @throws IOException if writing fails
     * @since 0.9.70+
     */
    public void renderPeerFragment(Writer out, String id) throws IOException {
        PeerRows pr = preparePeerRows();
        if (pr.validPeerList.isEmpty()) {return;}
        if ("allPeers".equals(id)) {
            _fragmentKeys = true;
            final String versionTip = _t("Show all routers with this version in the NetDb");
            final String unknownLabel = _t("unknown");
            final String configurePeerTip = _t("Configure peer");
            final String editLabel = _t("Edit");
            StringBuilder sb = new StringBuilder(4 * 1024);
            sb.append("<tbody id=allPeers>\n");
            for (Hash h : pr.validPeerList) {
                RouterInfo info = routerInfoCache.get(h);
                appendPeerRow(sb, h, info, pr.tunnelCount, pr.partCount,
                              pr.localCount.count(h), pr.transitCount.count(h),
                              versionTip, unknownLabel, configurePeerTip, editLabel);
                if (sb.length() > 64 * 1024) {out.write(sb.toString()); out.flush(); sb.setLength(0);}
            }
            sb.append("</tbody>\n");
            out.write(sb.toString());
        } else if ("tableFooter".equals(id)) {
            StringBuilder sb = new StringBuilder(512);
            sb.append("<table><tbody>");
            appendPeerFooterRow(sb, pr.validPeerList.size(), pr.tunnelCount, pr.partCount);
            sb.append("</tbody></table>\n");
            out.write(sb.toString());
        }
    }

    /**
     * <p>Data for the tunnel peer count page: the counts per peer plus the
     * validated, sorted peer list shared by the full and fragment renders.
     */
    private static class PeerRows {
        /** <p>Holds one peer's rows in the tunnel table. */
        private PeerRows() {}
        /** <p>Times each peer appears in our local tunnels. */
        final ObjectCounter<Hash> localCount = new ObjectCounter<>();
        /** <p>Times each peer appears in our transit tunnels. */
        final ObjectCounter<Hash> transitCount = new ObjectCounter<>();
        /** <p>Tunnels counted for the graph. */
        int tunnelCount;
        /** <p>Tunnel partitions counted for the graph. */
        int partCount;
        /** <p>Peers included in the graph. */
        final List<Hash> validPeerList = new ArrayList<>();
    }

    /**
     * <p>Count tunnels per peer, resolve RouterInfos and reverse lookups, and
     * build the validated peer list shared by the full and fragment renders.
     *
     * @return the prepared counts and peer list
     * @since 0.9.70+
     */
    private PeerRows preparePeerRows() {
        PeerRows pr = new PeerRows();
        pr.tunnelCount = countTunnelsPerPeer(pr.localCount);
        pr.partCount = countParticipatingPerPeer(pr.transitCount);
        long uptime = _context.router().getUptime();
        Set<Hash> peers = new HashSet<>();
        peers.addAll(pr.localCount.objects());
        peers.addAll(pr.transitCount.objects());
        List<Hash> peerList = new ArrayList<>(peers);
        Collections.sort(peerList, new CountryComparator(_context.commSystem()));
        for (Hash h : peerList) {
            RouterInfo info = routerInfoCache.computeIfAbsent(h, hash -> (RouterInfo) _context.netDb().lookupLocallyWithoutValidation(hash));
            if (info == null) {continue;}
            pr.validPeerList.add(h);
            byte[] direct = TransportImpl.getIP(h);
            String directIP = (direct != null) ? Addresses.toString(direct) : "";
            String ip = !directIP.isEmpty() ? directIP : Addresses.toString(CommSystemFacadeImpl.getValidIP(info));
            peerToIP.put(h, ip);
            ReverseLookupResult rlr = getReverseLookupInfo(h, info, uptime);
            reverseLookupResults.put(h, rlr);
        }
        return pr;
    }

    /**
     * <p>Append one tunnel peer count row: identity cells plus local and transit
     * tunnel bars and the edit link.
     *
     * @param chunkSb the buffer the row markup is appended to
     * @param h the peer's router hash
     * @param info the peer's router info, or null if it is not in the NetDb
     * @param tunnelCount total local tunnels, the denominator of the local bar
     * @param partCount total transit tunnels, the denominator of the transit bar
     * @param localTunnelCount how many local tunnels this peer is in
     * @param transitTunnelCount how many transit tunnels this peer is in
     * @param versionTip pre-translated tooltip for the version link
     * @param unknownLabel pre-translated label when the version is unknown
     * @param configurePeerTip pre-translated tooltip for the edit link
     * @param editLabel pre-translated label of the edit link
     * @since 0.9.70+
     */
    private void appendPeerRow(StringBuilder chunkSb, Hash h, RouterInfo info, int tunnelCount, int partCount,
                               int localTunnelCount, int transitTunnelCount, String versionTip,
                               String unknownLabel, String configurePeerTip, String editLabel) {
        String version = info != null ? info.getOption("router.version") : null;
        String ip = peerToIP.get(h);
        String hB64 = h.toBase64();
        String truncHash = hB64.substring(0, 4);
        ReverseLookupResult rlResult = reverseLookupResults.get(h);

        appendPeerIdentity(chunkSb, h, hB64, truncHash, version, info, ip, rlResult,
                           versionTip, null, unknownLabel, false);

        if (localTunnelCount > 0) {
            chunkSb.append("<td class=tcount data-sort-column-key=localCount data-sort=")
                   .append(localTunnelCount)
                   .append(">").append(localTunnelCount)
                   .append("</td><td class=bar data-sort-column-key=localCount>")
                   .append("<span class=percentBarOuter><span class=percentBarInner style=\"width:");
                   fmtTrim(chunkSb, localTunnelCount * 100.0 / tunnelCount);
                   chunkSb.append("%\"><span class=percentBarText>").append(localTunnelCount * 100 / tunnelCount)
                   .append("%</span></span></span>");
        } else {
            chunkSb.append("<td class=tcount colspan=2 data-sort-column-key=localCount data-sort=0>");
        }
        chunkSb.append("</td>");
        if (transitTunnelCount > 0) {
            chunkSb.append("<td class=tcount data-sort-column-key=transitCount data-sort=")
                   .append(transitTunnelCount)
                   .append(">").append(transitTunnelCount)
                   .append("</td><td class=bar data-sort-column-key=transitCount>")
                   .append("<span class=percentBarOuter><span class=percentBarInner style=\"width:");
                   fmtTrim(chunkSb, transitTunnelCount * 100.0 / partCount);
                   chunkSb.append("%\"><span class=percentBarText>").append(transitTunnelCount * 100 / partCount)
                   .append("%</span></span></span>")
                   .append("</td>");
        } else {
            chunkSb.append("<td class=tcount colspan=2 data-sort-column-key=transitCount data-sort=0></td>");
        }
        chunkSb.append("<td><a class=configpeer href=\"/configpeer?peer=")
               .append(info != null ? info.getHash() : h)
               .append("\" title=\"").append(configurePeerTip).append("\">")
               .append(editLabel)
               .append("</a></td></tr>\n");
    }

    /**
     * <p>Append the totals footer row of the tunnel peer count table.
     *
     * @param footerSb the buffer the footer row markup is appended to
     * @param validPeerCount peers with a router info, shown as "unique peers"
     * @param tunnelCount total local tunnels, shown as "local"
     * @param partCount total transit tunnels, shown as "transit", row omitted at 0
     * @since 0.9.70+
     */
    private void appendPeerFooterRow(StringBuilder footerSb, int validPeerCount, int tunnelCount, int partCount) {
        footerSb.append("<tr class=tablefooter data-sort-method=none><td colspan=4><b>")
                .append(validPeerCount)
                .append(" ")
                .append(_t("unique peers"))
                .append("</b></td><td></td>");
        footerSb.append("<td></td>");
        footerSb.append("<td colspan=2><b>")
                .append(tunnelCount)
                .append(" ")
                .append(_t("local"))
                .append("</b></td>");
        if (partCount > 0) {
            footerSb.append("<td colspan=2><b>")
                    .append(partCount)
                    .append(" ")
                    .append(_t("transit"))
                    .append("</b></td>");
        } else {
            footerSb.append("<td></td>");
        }
        footerSb.append("<td></td></tr>");
    }

    /**
     * <p>Append the closing tfoot and wrapper for the tunnel peer count table.
     *
     * @param footerSb the buffer the footer row and closing markup are appended to
     * @param validPeerCount peers with a router info, shown as "unique peers"
     * @param tunnelCount total local tunnels, shown as "local"
     * @param partCount total transit tunnels, shown as "transit", row omitted at 0
     * @since 0.9.70+
     */
    private void appendPeerFooter(StringBuilder footerSb, int validPeerCount, int tunnelCount, int partCount) {
        footerSb.append("</tbody>\n<tfoot>");
        appendPeerFooterRow(footerSb, validPeerCount, tunnelCount, partCount);
        footerSb.append("</tfoot>\n</table>\n</div>\n");
    }

    /**
     * <p>Encapsulates results of a reverse DNS lookup and related domain information
     * for a router peer IP address.
     * @since 0.9.68+
     */
    private static class ReverseLookupResult {
        /** <p>Holds the answer to a reverse lookup. */
        private ReverseLookupResult() {}
        /** <p>The peer's IP address text. */
        String ip;
        /** <p>The peer's canonical host name, may be null. */
        String canonicalHostName;
        /** <p>The peer's domain name, may be null. */
        String domain;
        /** <p>The peer's whois text, may be null. */
        String whois;
    }

    /**
     * <p>Performs a cached reverse lookup for the given router hash and its RouterInfo,
     * returning canonical hostname, domain, and cleaned WHOIS data if available.
     * <p>
     * Uses internal cache to avoid repeated DNS lookups and performs string cleanup
     * on WHOIS data for better display. Reverse lookups occur only if enabled
     * and uptime exceeds 30 seconds.
     *
     * @param h the router's hash identifier
     * @param info the RouterInfo instance for the router (may be null)
     * @param uptime current router uptime in milliseconds
     * @return a ReverseLookupResult holding the IP, canonical hostname, domain, and WHOIS info
     */
    private ReverseLookupResult getReverseLookupInfo(Hash h, RouterInfo info, long uptime) {
        ReverseLookupResult result = new ReverseLookupResult();

        byte[] direct = TransportImpl.getIP(h);
        String directIP = (direct != null) ? Addresses.toString(direct) : "";
        String ip = !directIP.isEmpty() ? directIP : (info != null ? Addresses.toString(CommSystemFacadeImpl.getValidIP(info)) : null);
        result.ip = ip;

        if (ip != null && uptime > 30 * 1000) {
            String rl = _context.commSystem().getLocalHostName(ip);
            result.canonicalHostName = rl;

            if (rl != null && rl.contains(" ")) {
                String whois = rl.replace("Administered by ", "")
                    .replace("Asia Pacific Network Information Centre (APNIC)", "APNIC")
                    .replace("Latin American and Caribbean IP address Regional Registry (LACNIC)", "LACNIC")
                    .replace("African Network Information Center (AFRINIC)", "AFRINIC")
                    .replace("RIPE Network Coordination Centre (RIPE)", "RIPE")
                    .replace("RIPE NCC", "RIPE")
                    .replace("Charter Communications Inc (CC-3517)", "CHARTER")
                    .replace("Google Fiber Inc. (GF)", "GOOGLE-FIBER")
                    .replace("Oracle Corporation (ORACLE-4)", "ORACLE")
                    .replace("FIBERNETICS CORPORATION (FC-1108)", "GIBERNETICS CORP")
                    .replace("FranTech Solutions (SYNDI-5)", "FRANTECH")
                    .replace("StormyCloud Inc (STORM-17)", "STORMYCLOUD")
                    .replace("T-Mobile USA, Inc. (TMOBI)", "T-MOBILE USA")
                    .replace("Data Bridge Limited (DBL-136)", "DATA BRIDGE LTD")
                    .replace("Mediacom Communications Corp (MCC-244)", "MEDIACOM")
                    .replace("AT&T Enterprises, LLC (AEL-360)", "AT&T")
                    .replace("AT&T Services, Inc.", "AT&T")
                    .replace("YELCOT TELEPHONE COMPANY (YELCOT)", "YELCOT")
                    .replace("State University of New York at Stony Brook (SUNYASB-Z)", "SUNYASB")
                    .replace("Cloudflare, Inc. (CLOUD14)", "CLOUDFLARE")
                    .replace("DigitalOcean, LLC (DO-13)", "DIGITALOCEAN")
                    .replace("Nortex Communications Company", "NORTEX")
                    .replace("ROOT", _t("PRIVATE IP ADDRESS"))
                    .replace("NON-RIPE-NCC-MANAGED-ADDRESS-BLOCK", "unknown")
                    .replace("unknown", _t("unknown"));
                whois = TUNNEL_PAREN.matcher(whois).replaceAll("");
                whois = ATT_PREFIX.matcher(whois).replaceAll("AT&T");
                whois = AMP_T_RUN.matcher(whois).replaceAll("AT&T").trim();
                result.whois = whois;
                result.domain = null;
            } else if (rl != null) {
                result.domain = CommSystemFacadeImpl.getDomain(rl);
                result.whois = null;
            } else {
                result.domain = null;
                result.whois = null;
            }
        }

        return result;
    }

    /**
     * <p>Render the "tunnelsContainer" fragment for the contentonly fragment mode
     * of the local tunnels page: the container div plus the tunnel summaries
     * and the tunnel-guide section it holds on the full page. The element is
     * written without the "hidden" attribute that the full page uses for the
     * no-JS fallback, because the JS-enabled page shows and hides the block
     * interactively and the browser hides it while the refresh runs anyway.
     *
     * @param out the writer to render to
     * @param id the element id to render
     * @throws IOException if writing fails
     * @since 0.9.70+
     */
    public void renderTunnelFragment(Writer out, String id) throws IOException {
        if (!"tunnelsContainer".equals(id)) {return;}
        out.write("<div id=tunnelsContainer>\n");
        renderStatusHTML(out);
        renderGuide(out);
        out.write("</div>\n");
    }

    /**
     * <p>Renders an HTML table describing the bandwidth tiers used for tunnels,
     * including their ranges and labels, and writes the output to the provided Writer.
     *
     * @param out the Writer to which the HTML content is written
     * @throws IOException if an I/O error occurs during writing
     */
    public void renderGuide(Writer out) throws IOException {
        StringBuilder buf = new StringBuilder(1024);
        buf.append("<div class=tablewrap>\n<h3 class=tabletitle id=defs>")
           .append(_t("Bandwidth Tiers"))
           .append("</h3>\n<table id=tunnel_defs>\n<tbody><tr><td>&nbsp;</td><td><span class=tunnel_cap><b>L</b></span></td><td>")
           .append(_t("{0} shared bandwidth", range(Router.MIN_BW_L, Router.MIN_BW_M)))
           .append("</td><td><span class=tunnel_cap><b>M</b></span></td><td>")
           .append(_t("{0} shared bandwidth", range(Router.MIN_BW_M + 1, Router.MIN_BW_N)))
           .append("</td><td>&nbsp;</td></tr>\n<tr><td>&nbsp;</td><td><span class=tunnel_cap><b>N</b></span></td><td>")
           .append(_t("{0} shared bandwidth", range(Router.MIN_BW_N + 1, Router.MIN_BW_O)))
           .append("</td><td><span class=tunnel_cap><b>O</b></span></td><td>")
           .append(_t("{0} shared bandwidth", range(Router.MIN_BW_O + 1, Router.MIN_BW_P)))
           .append("</td><td>&nbsp;</td></tr>\n<tr><td>&nbsp;</td><td><span class=tunnel_cap><b>P</b></span></td><td>")
           .append(_t("{0} shared bandwidth", range(Router.MIN_BW_P + 1, Router.MIN_BW_X)))
           .append("</td><td><span class=tunnel_cap><b>X</b></span></td><td>")
           .append(_t("Over {0} shared bandwidth", Router.MIN_BW_X + "KB/s"))
           .append("</td><td></td></tr></tbody>\n</table>\n</div>\n");
        out.append(buf);
        out.flush();
        buf.setLength(0);
    }

    /**
     * <p>Format one tunnel capacity band for display. The bounds are the
     * {@code Router.MIN_BW_*} constants, in the same 1024-byte blocks per second the
     * bandwidth configuration is written in, so they are printed as they are: the
     * number on the page is the number the operator types into the config field, and
     * rescaling them to decimal KB/s made a router configured for 64 read as 66.
     * <p>
     * Both bounds are inclusive, matching the class thresholds, which are
     * {@code bwLim <= MIN_BW_*}: a router at exactly the upper bound is in this band,
     * and the next band starts one above it.
     *
     * @param f start of the band in KB/s of 1024-byte blocks, inclusive
     * @param t end of the band in KB/s, inclusive
     * @return the band as a "first - last KB/s" string
     * @since 0.9.33
     */
    static String range(int f, int t) {
        return f + " - " + t + " KB/s";
    }

    /** <p>Sorts tunnels by hop configuration. */
    private static class TunnelComparator implements Comparator<HopConfig>, Serializable {
          /** <p>Orders hops by their tunnel. */
          private TunnelComparator() {}

          /**
           * <p>Order participating tunnels by expiration, latest first. An
           * expiration before the epoch is treated as 0.
           */
          @Override
          public int compare(HopConfig l, HopConfig r) {
             long le = l.getExpiration();
             long re = r.getExpiration();
             if (le < 0) {le = 0;}
             if (re < 0) {re = 0;}
             if (le < re) {return 1;}
             if (le > re) {return -1;}
             return 0;
        }
    }

    /**
     * <p>Order participating tunnels by throughput, fastest first.
     *
     * @since 0.9.35
     */
    private static class TunnelComparatorBySpeed implements Comparator<HopConfig>, Serializable {
          /** <p>Orders hops by their tunnel's bandwidth. */
          private TunnelComparatorBySpeed() {}

          /**
           * <p>Rate each tunnel over the time since it was created, capped at 600
           * seconds so a very old tunnel is not credited with its whole life,
           * and divide by at least one second.
           */
          @Override
          public int compare(HopConfig l, HopConfig r) {
             long now = System.currentTimeMillis();
             int countL = l.getProcessedMessagesCount();
             int countR = r.getProcessedMessagesCount();
             int lifeL = (int) Math.min((now - l.getCreation()) / 1000, 600);
             int lifeR = (int) Math.min((now - r.getCreation()) / 1000, 600);
             if (lifeL <= 0) lifeL = 1;
             if (lifeR <= 0) lifeR = 1;
             float bpsL = 1024f * countL / lifeL;
             float bpsR = 1024f * countR / lifeR;
             return Float.compare(bpsR, bpsL);
        }
    }

    /** <p>Sorts tunnel infos for the display. */
    private static class TunnelInfoComparator implements Comparator<TunnelInfo>, Serializable {
          /** <p>Orders tunnels by their info. */
          private TunnelInfoComparator() {}

          /**
           * <p>Order the tunnels of a pool by expiration, latest first.
           */
          @Override
          public int compare(TunnelInfo l, TunnelInfo r) {
             long le = l.getExpiration();
             long re = r.getExpiration();
             if (le < re) {return 1;}
             if (le > re) {return -1;}
             return 0;
        }
    }

    /**
     * <p>Sort tunnels by the name of the tunnel.
     * @since 0.9.57
     */
    private class TPComparator implements Comparator<TunnelPool> {
          /** <p>Orders tunnel pools by name. */
          private TPComparator() {}
          /** <p>Collator comparing the peer names. */
          private final Collator _comp = Collator.getInstance();
          /**
           * <p>Order pools by locale-collated display name, falling back to the
           * destination base32 and then to the next expiration.
           */
          @Override
          public int compare(TunnelPool l, TunnelPool r) {
             int rv = _comp.compare(getTunnelName(l), getTunnelName(r));
             if (rv != 0) {return rv;}
             rv = l.getSettings().getDestination().toBase32().compareTo(r.getSettings().getDestination().toBase32());
             if (rv != 0) {return rv;}
             long lexp = getNextExpiry(l);
             long rexp = getNextExpiry(r);
             if (lexp != rexp) {
                 return lexp > rexp ? 1 : -1;
             }
             return 0;
         }
    }

    /**
     * <p>Get display name for the tunnel.
     *
     * @param in the inbound pool whose settings provide the destination nickname
     * @return the escaped nickname, or the base32 destination when unnamed
     * @since 0.9.57
     */
    private String getTunnelName(TunnelPool in) {
        TunnelPoolSettings ins = in.getSettings();
        String name = ins.getDestinationNickname();
        if (name == null) {
            TunnelPoolSettings outPool = _context.tunnelManager().getOutboundSettings(ins.getDestination());
            if (outPool != null) {name = outPool.getDestinationNickname();}
        }
        if (name != null) {return DataHelper.escapeHTML(_t(name));}
        return ins.getDestination().toBase32();
    }

    /**
     * <p>Get the pool's torrent names for the tooltip, when the tunnel is a shared
     * I2PSnark pool destination and the i2psnark.poolMembers session property is set.
     * Single-torrent pools have the torrent's name for a nickname, so the check matches
     * all I2PSnark tunnels; dedicated destinations have no poolMembers property.
     *
     * @param in the tunnel pool
     * @return the escaped tooltip text, or null for a dedicated destination
     */
    private String getPoolTip(TunnelPool in) {
        String name = in.getSettings().getDestinationNickname();
        if (name == null || !name.startsWith("I2PSnark -")) {
            return null;
        }
        String members = in.getSettings().getUnknownOptions().getProperty("i2psnark.poolMembers");
        if (members == null || members.length() == 0) {
            return null;
        }
        return DataHelper.escapeHTML(members);
    }

    /**
     * <p>Renders one tunnel pool's table.
     *
     * @param out where the HTML is written
     * @param in the inbound pool, may be null
     * @param outPool the outbound pool, may be null
     * @throws IOException if the write fails
     */
    private void renderPool(Writer out, TunnelPool in, TunnelPool outPool) throws IOException {
        Comparator<TunnelInfo> comp = new TunnelInfoComparator();
        List<TunnelInfo> tunnels;
        if (in == null) {tunnels = new ArrayList<>();}
        else {
            tunnels = in.listTunnels();
            Collections.sort(tunnels, comp);
        }
        if (outPool != null) {
            List<TunnelInfo> otunnels = outPool.listTunnels();
            Collections.sort(otunnels, comp);
            tunnels.addAll(otunnels);
        }

        // Measured bytes over every tunnel the pool has used, not the message
        // count times a nominal 1 KB.
        long bytesIn = (in != null ? in.getLifetimeBytesIn() : 0);
        long bytesOut = (outPool != null ? outPool.getLifetimeBytesOut() : 0);

        int live = 0;
        int maxLength = 1;
        for (int i = 0; i < tunnels.size(); i++) {
            TunnelInfo info = tunnels.get(i);
            int length = info.getLength();
            if (length > maxLength) {maxLength = length;}
        }
        StringBuilder buf = new StringBuilder(32*1024);
        boolean tableOpen = !tunnels.isEmpty();
        if (tableOpen) {
            appendTableHeader(buf, maxLength);
        }
        final String tib = _t("Inbound");
        final String tob = _t("Outbound");
        final String localHopTip = _t("Locally hosted tunnel");
        final String localLabel = _t("Local");
        final String tunnelIdTip = _t("Tunnel identity");
        boolean stream = tunnels.size() > MAX_BEFORE_STREAMING;
        if (stream) {
            flushBuf(out, buf);
        }
        int rowsSinceFlush = 0;
        long now = _context.clock().now();
        for (int i = 0; i < tunnels.size(); i++) {
            TunnelInfo info = tunnels.get(i);
            long timeLeft = info.getExpiration()-now;
            if (timeLeft <= 0) {continue;} // don't display tunnels in their grace period
            live++;
            renderTunnelRow(buf, info, timeLeft, maxLength, tib, tob, localHopTip, localLabel, tunnelIdTip);
            if (stream && ++rowsSinceFlush >= STREAM_BATCH) {
                flushBuf(out, buf);
                rowsSinceFlush = 0;
            }
        }

          int colCount = 5 + maxLength;
          // The tfoot belongs to the tunnel table; with no table open it would be
          // left loose in the wrapper div, so emit body+footer+closer as one unit.
          if (tableOpen) {
              buf.append("</tbody>\n<tfoot class=statusnotes>")
                 .append("<tr class=bwUsage><td colspan=").append(colCount)
                 .append(" class=center><b>").append(_t("Lifetime bandwidth usage")).append(":&nbsp;&nbsp;")
                 .append(DataHelper.formatSize2(bytesIn, true).replace("i", ""))
                 .append("B ").append(_t("in")).append(", ")
                 .append(DataHelper.formatSize2(bytesOut, true).replace("i", ""))
                 .append("B ").append(_t("out")).append("</b></td></tr></tfoot>\n");
              buf.append("</table>\n");
          }
          flushBuf(out, buf);
      }


    /**
     * <p>Append the tunnel table header row: In/Out, Status, Expiry, Latency,
     * Data, Gateway, Participants, and Endpoint columns. The Participants
     * column spans the longest tunnel minus the first and last hops.
     *
     * @param buf the buffer the header markup is appended to
     * @param maxLength the longest tunnel length in hops, deciding which
     *                  participant and endpoint columns are emitted
     * @since 0.9.70+
     */
    private void appendTableHeader(StringBuilder buf, int maxLength) {
        buf.append("<table class=\"tunneldisplay tunnels_client\">\n<thead>\n<tr><th title=\"")
           .append(_t("Inbound or outbound?"))
           .append("\">")
           .append(_t("In/Out"))
           .append("</th><th class=status title=\"")
           .append(_t("Tunnel test status"))
           .append("\">")
           .append(_t("Status"))
           .append("</th><th>")
           .append(_t("Expiry"))
           .append("</th><th class=latency title=\"")
           .append(_t("Latency"))
           .append("\">")
           .append(_t("Latency"))
           .append("</th><th title=\"")
           .append(_t("Data transferred"))
           .append("\">")
           .append(_t("Data"))
           .append("</th><th>")
           .append(_t("Gateway"))
           .append("</th>");
        if (maxLength > 3) {
            buf.append("<th colspan=\"")
               .append(maxLength - 2)
               .append("\">")
               .append(_t("Participants"))
               .append("</th>");
        } else if (maxLength == 3) {buf.append("<th>").append(_t("Participant")).append("</th>");}
          if (maxLength > 1) {buf.append("<th>").append(_t("Endpoint")).append("</th>");}
          buf.append("</tr>\n</thead>\n<tbody>\n");
      }


    /**
     * <p>The lifetime total a byte-valued stat has collected since the router
     * started, for a bandwidth footer.
     *
     * @param name the stat name
     * @return the lifetime bytes, 0 when nothing has registered that name
     */
    private long lifetimeBytes(String name) {
        RateStat stat = _context.statManager().getRate(name);
        if (stat == null) {
            return 0;
        }
        Rate rate = stat.getRate(RateConstants.TEN_MINUTES);
        return rate != null ? (long) rate.getLifetimeTotalValue() : 0;
    }

    /**
     * <p>Append one tunnel row: direction badge, test status, expiry bar,
     * latency, data transferred, and the peer cells.
     * <p>Terminates the row only - the caller closes {@code </tbody>} once,
     * after the last row.
     *
     * @param buf the buffer the row markup is appended to
     * @param info the tunnel to render
     * @param timeLeft ms until the tunnel expires, greater than 0
     * @param maxLength the longest tunnel in the table, the peer cells are padded to
     * @param tib pre-translated "Inbound" label for the direction cell
     * @param tob pre-translated "Outbound" label for the direction cell
     * @param localHopTip pre-translated tooltip for the local hop badge
     * @param localLabel pre-translated label for the local hop badge
     * @param tunnelIdTip pre-translated tooltip for the hop's tunnel id
     * @since 0.9.70+
     */
    private void renderTunnelRow(StringBuilder buf, TunnelInfo info, long timeLeft, int maxLength,
                                String tib, String tob, String localHopTip, String localLabel, String tunnelIdTip) {
        TunnelTestStatus testStatus = info.getTestStatus();
        boolean isInbound = info.isInbound();
        boolean isFailed = (testStatus == TunnelTestStatus.FAILED ||
                            testStatus == TunnelTestStatus.TOO_SLOW ||
                            testStatus == TunnelTestStatus.OVER_BUDGET);
        boolean isFailing = (testStatus == TunnelTestStatus.FAILING);
        boolean isGood = (testStatus == TunnelTestStatus.GOOD);
        boolean isTesting = (testStatus == TunnelTestStatus.TESTING);
        String rowClass = isFailed ? " class=failed" :
                          isFailing && isTesting ? " class=\"failing testing\"" :
                          isGood && isTesting ? " class=\"good testing\"" :
                          isFailing ? " class=failing" :
                          isGood ? " class=good" :
                          isTesting ? " class=testing" :
                          " class=untested";
        if (isInbound) {
            buf.append("<tr").append(rowClass).append("><td class=direction data-sort=in><span class=inbound title=\"")
               .append(tib)
               .append("\"><img src=/themes/console/images/inbound.svg alt=\"")
               .append(tib)
               .append("\"></span></td>");
        } else {
            buf.append("<tr").append(rowClass).append("><td class=direction data-sort=out><span class=outbound title=\"")
               .append(tob)
               .append("\"><img src=/themes/console/images/outbound.svg alt=\"")
               .append(tob)
               .append("\"></span></td>");
        }
        renderTestStatus(buf, info);
        buf.append("<td class=expiry>"); renderExpiryBar(buf, timeLeft); buf.append("</td>");

        int latency = info.getLastLatency();
        buf.append("<td class=latency data-sort=").append(latency).append(">");
        if (latency > 0) {
            buf.append(latency).append("&#8239;").append(_t("ms"));
        }
        buf.append("</td>");

        // Measured bytes, not a message count dressed up as bytes. The cell used to
        // be getProcessedMessagesCount() * 1024 / 1000, then multiplied by 1024/1000
        // again for display, so it reported a number that was neither messages nor
        // bytes, and it charged every tunnel as if each message were exactly 1 KB.
        long bytes = info.getVerifiedBytesTransferred();
        buf.append("<td class=data data-sort=").append(bytes).append(">");
        if (bytes > 0) {
            buf.append(DataHelper.formatSize2(bytes, true)).append('B');
        }
        buf.append("</td>");
        int length = info.getLength();
        boolean isAdvanced = _context.getBooleanProperty(HelperBase.PROP_ADVANCED);
          appendPeerCells(buf, info, length, maxLength, isAdvanced, localHopTip, localLabel, tunnelIdTip);
          buf.append("</tr>\n");
      }


    /**
     * <p>Append the peer cells for one tunnel: the local hop renders as a
     * "Local" badge with the tunnel id when advanced mode is on, other hops
     * render as netdb links with their tunnel ids. Zero-hop and short tunnels
     * are padded with empty cells to align the table columns.
     *
     * @param buf the buffer the peer cells are appended to
     * @param info the tunnel whose hops are rendered
     * @param length the number of hops in this tunnel
     * @param maxLength the longest tunnel in the table, the number of cells to pad to
     * @param isAdvanced true to show each hop's tunnel id, from the advanced-mode property
     * @param localHopTip pre-translated tooltip for the local hop badge
     * @param localLabel pre-translated label for the local hop badge
     * @param tunnelIdTip pre-translated tooltip for the hop's tunnel id
     * @since 0.9.70+
     */
    private void appendPeerCells(StringBuilder buf, TunnelInfo info, int length, int maxLength,
                                 boolean isAdvanced, String localHopTip, String localLabel, String tunnelIdTip) {
        boolean isInbound = info.isInbound();
        for (int j = 0; j < length; j++) {
            Hash peer = info.getPeer(j);
            TunnelId id = (info.isInbound() ? info.getReceiveTunnelId(j) : info.getSendTunnelId(j));
            if (_context.routerHash().equals(peer)) {
                if (length < maxLength && length == 1 && isInbound) {
                    for (int k = 1; k < maxLength; k++) { // pad before inbound zero hop
                        buf.append("<td></td>");
                    }
                }
                buf.append(" <td><span class=\"tunnel_peer tunnel_local\" title=\"")
                   .append(localHopTip).append("\">").append(localLabel).append("</span>");
                if (isAdvanced) {
                    buf.append("<span class=tunnel_id title=\"").append(tunnelIdTip).append("\">")
                       .append((id == null ? "" : "" + id)).append("</span>");
                }
                buf.append("</td>");
            } else {
                buf.append(" <td><div class=tunnel_peer>").append(netDbLink(peer)).append("</div>");
                if (isAdvanced) {
                    buf.append("<span class=tunnel_id title=\"").append(tunnelIdTip).append("\">")
                       .append((id == null ? "" : " " + id)).append("</span>");
                }
                buf.append("</td>");
            }
            if (length < maxLength && ((length == 1 && !isInbound) || j == length - 2)) {
                // pad out outbound zero hop; non-zero-hop pads in middle
                for (int k = length; k < maxLength; k++) {buf.append("<td></td>");}
            }
        }
    }

    /**
     * <p>Write the buffered HTML to the output writer and clear the buffer,
     * used to flush large tables in batches so the page paints progressively.
     *
     * @param out the writer the buffer is written to
     * @param buf the buffer to write and then clear
     * @throws IOException if writing fails
     * @since 0.9.70+
     */
    private void flushBuf(Writer out, StringBuilder buf) throws IOException {
        out.append(buf);
        out.flush();
        buf.setLength(0);
    }

    /**
     * <p>Append the tunnel test status cell, with the status-specific tooltip.
     *
     * @param buf the buffer the status cell is appended to
     * @param info the tunnel whose test status is displayed
     * @since 0.9.70+
     */
    private void renderTestStatus(StringBuilder buf, TunnelInfo info) {
        TunnelTestStatus testStatus = info.getTestStatus();
        buf.append("<td class=status>");
        switch (testStatus) {
            case GOOD:
                buf.append("<span class=ok title=\"").append(_t("Test successful")).append("\"></span>");
                break;
            case TESTING:
                buf.append("<span class=testing title=\"").append(_t("Test in progress")).append("\"></span>");
                break;
            case FAILING:
                int fails = info.getConsecutiveFailures();
                buf.append("<span class=failing title=\"").append(_t("Test failing (failures: {0})", fails)).append("\"></span>");
                break;
            case FAILED:
                buf.append("<span class=failed title=\"").append(_t("Test failed (3 consecutive failures)")).append("\"></span>");
                break;
            case TOO_SLOW:
                buf.append("<span class=failed title=\"").append(_t("Tunnel too slow - scheduled for early expiry")).append("\"></span>");
                break;
            case OVER_BUDGET:
                buf.append("<span class=failed title=\"").append(_t("Pool over budget - scheduled for early expiry")).append("\"></span>");
                break;
            default:
                buf.append("<span class=untested title=\"").append(_t("Not yet tested")).append("\"></span>");
                break;
        }
        buf.append("</td>");
    }

    /**
     * <p>Render the lifetime bandwidth table: bytes sent and received by each
     * tunnel of the two pools combined, longest-lived tunnel first.
     *
     * @param out the writer to render to
     * @param in inbound pool to list, or null for none
     * @param outPool outbound pool to list, or null for none
     * @throws IOException if writing fails
     */
    public void renderLifetimeBandwidth(Writer out, TunnelPool in, TunnelPool outPool) throws IOException {
        Comparator<TunnelInfo> comp = new TunnelInfoComparator();
        List<TunnelInfo> tunnels;
        if (in == null) {tunnels = new ArrayList<>();}
        else {
            tunnels = in.listTunnels();
            Collections.sort(tunnels, comp);
        }
        if (outPool != null) {
            List<TunnelInfo> otunnels = outPool.listTunnels();
            Collections.sort(otunnels, comp);
            tunnels.addAll(otunnels);
        }
        int maxLength = 1;
        for (int i = 0; i < tunnels.size(); i++) {
            TunnelInfo info = tunnels.get(i);
            int length = info.getLength();
            if (length > maxLength) {maxLength = length;}
        }
        StringBuilder buf = new StringBuilder(32*1024);
        if (!tunnels.isEmpty()) {
            buf.append("<table id=tunnelbandwidth><tr><th>")
               .append(_t("Tunnel Name")).append("</th><th>").append(_t("Data In"))
               .append("</th><th>").append(_t("Data Out")).append("</th></tr>\n");
        }
        long lifetimeIn = 0;
        long lifetimeOut = 0;
        for (int i = 0; i < tunnels.size(); i++) {
            TunnelInfo info = tunnels.get(i);
            // Measured bytes, per tunnel, from the counter every hop role feeds.
            // The row used to print the running total rather than the tunnel's own
            // figure, so every row included the other rows, and the figure itself was
            // a message count times 1024. Only one column is non-zero per row: we hold
            // one hop role per tunnel, so an outbound tunnel is one we put bytes onto
            // and an inbound tunnel one we take bytes off.
            long bytesIn = info.getProcessedBytesIn();
            long bytesOut = info.getProcessedBytesOut();
            lifetimeIn += bytesIn;
            lifetimeOut += bytesOut;
            String nickname = in != null ? getTunnelName(in) : null;
            String tunnelName = nickname != null ? nickname : _t("Unknown");
            buf.append("<tr><td>").append(tunnelName).append("</td><td data-sort=").append(bytesIn).append('>')
               .append(DataHelper.formatSize2(bytesIn, true)).append("B</td><td data-sort=").append(bytesOut).append('>')
               .append(DataHelper.formatSize2(bytesOut, true)).append("B</td></tr>\n");
        }
        if (!tunnels.isEmpty()) {
            buf.append("<tfoot class=statusnotes><tr class=bwUsage><td>")
               .append(_t("Total")).append("</td><td>")
               .append(DataHelper.formatSize2(lifetimeIn, true)).append("B</td><td>")
               .append(DataHelper.formatSize2(lifetimeOut, true)).append("B</td></tr></tfoot>\n");
        }
        buf.append("</table>\n");
        out.append(buf);
        out.flush();
        buf.setLength(0);
    }

    /**
     * <p>Tally the exploratory and client tunnels longer than one hop, counting
     * each of their peers into lc.
     *
     * @param lc the counter to fill in, keyed by peer hash
     * @return total number of non-fallback expl. + client tunnels
     */
    private int countTunnelsPerPeer(ObjectCounter<Hash> lc) {
        List<TunnelPool> pools = new ArrayList();
        _context.tunnelManager().listPools(pools);
        int tunnelCount = 0;
        for (TunnelPool tp : pools) {
            for (TunnelInfo info : tp.listTunnels()) {
                if (info.getLength() > 1) {
                    tunnelCount++;
                    for (int j = 0; j < info.getLength(); j++) {
                        Hash peer = info.getPeer(j);
                        if (!_context.routerHash().equals(peer)) {lc.increment(peer);}
                    }
                }
            }
        }
        return tunnelCount;
    }

    /**
     * <p>Tally the transit tunnels this router participates in, counting the
     * receive-from and send-to peer of each into pc.
     *
     * @param pc the counter to fill in, keyed by the participating peer hashes
     * @return total number of part. tunnels
     */
    private int countParticipatingPerPeer(ObjectCounter<Hash> pc) {
        List<HopConfig> participating = _context.tunnelDispatcher().listParticipatingTunnels();
        for (HopConfig cfg : participating) {
            Hash from = cfg.getReceiveFrom();
            if (from != null) {pc.increment(from);}
            Hash to = cfg.getSendTo();
            if (to != null) {pc.increment(to);}
        }
        return participating.size();
    }

    /** <p>Sorts peers by country then name. */
    private static class CountryComparator implements Comparator<Hash> {
        /**
         * <p>Order router hashes by the country code they resolve to, with an
         * unknown country sorted last.
         *
         * @param comm the source of the peer locations
         */
        public CountryComparator(CommSystemFacade comm) {this.comm = comm;}
        /**
         * <p>Compare the two countries as plain strings, substituting "zzzz"
         * for an unknown one so it sorts after every real code.
         */
        @Override
        public int compare(Hash l, Hash r) {
            // get both countries
            String lc = this.comm.getCountry(l);
            String rc = this.comm.getCountry(r);

            // make them non-null
            lc = (lc == null) ? "zzzz" : lc;
            rc = (rc == null) ? "zzzz" : rc;

            // let String handle the rest
            return lc.compareTo(rc);
        }

        /** <p>Source of the peer locations. */
        private CommSystemFacade comm;
    }

    /**
     * <p>Builds the netdb link for one peer.
     *
     * @param peer the peer hash
     * @return the HTML link
     */
    private String netDbLink(Hash peer) {
        return _context.commSystem().renderPeerHTML(peer, true);
    }

    /**
     * <p>Builds the country flag image for one peer.
     *
     * @param peer the peer hash
     * @return the HTML image tag, empty if unknown
     */
    private String peerFlag(Hash peer) {
        return _context.commSystem().renderPeerFlag(peer);
    }

    /**
     * <p>Append the identity cells shared by the peer tables: country flag,
     * router hash link, version with netdb link, tier caps, IP address,
     * and reverse-lookup domain. The callers append the data cells and
     * the row terminator.
     *
     * @param sb the buffer the identity cells are appended to
     * @param h the hash of the peer being rendered
     * @param hB64 base64 of the peer hash for the netdb link
     * @param truncHash short hash label
     * @param version router version, may be null
     * @param info RouterInfo for the caps cell, may be null
     * @param ip primary IP address, may be null
     * @param rl reverse lookup result, may be null
     * @param versionTip tooltip for the version link
     * @param banlistedTip tooltip for the banlisted marker
     * @param unknownLabel fallback label for missing domains
     * @param isBanned whether the peer is banlisted
     */
    private void appendPeerIdentity(StringBuilder sb, Hash h, String hB64, String truncHash,
                                    String version, RouterInfo info, String ip, ReverseLookupResult rl,
                                    String versionTip, String banlistedTip, String unknownLabel,
                                    boolean isBanned) {
        sb.append("<tr");
        if (_fragmentKeys) {sb.append(" data-key=\"").append(hB64, 0, KEY_LEN).append("\"");}
        sb.append("><td>")
          .append(peerFlag(h))
          .append("</td><td><span class=routerHash><a href=\"netdb?r=")
          .append(hB64)
          .append("\">")
          .append(truncHash)
           .append("</a></span></td><td data-sort=")
           .append(version != null ? DataHelper.stripHTML(version) : "").append(">");
        if (version != null) {
            sb.append("<span class=version title=\"")
              .append(versionTip)
              .append("\"><a href=\"/netdb?v=")
              .append(DataHelper.stripHTML(version))
              .append("\">")
              .append(DataHelper.stripHTML(version))
              .append("</a></span>");
        } else if (isBanned) {
            sb.append("<span class=banlisted title=\"")
              .append(banlistedTip)
              .append("\">???</span>");
        } else {sb.append("<span>???</span>");}
        sb.append("</td><td>");
        if (info != null) {
            sb.append(_context.commSystem().renderPeerCaps(h, false));
        } else {
            sb.append("<table class=\"rid ric\"><tr><td class=rbw>?</td></tr></table>");
        }
        sb.append("</td><td><span class=ipaddress>");
        if (ip != null && !ip.isEmpty() && !"null".equals(ip)) {
            if (ip.contains(":")) {sb.append("<span hidden>[IPv6]</span>");}
            sb.append(ip);
        } else {sb.append("&ndash;");}
        sb.append("</span></td>");
        sb.append("<td>");
        if (rl != null && rl.canonicalHostName != null &&
            !rl.canonicalHostName.isEmpty() && !rl.ip.equals(rl.canonicalHostName)) {
            String display = (rl.whois != null) ? rl.whois : rl.domain;
            if (display == null) {display = unknownLabel;}
            sb.append("<span class=rlookup title=\"").append(DataHelper.escapeHTML(rl.canonicalHostName)).append("\">")
              .append(DataHelper.escapeHTML(display)).append("</span>");
        } else {
            sb.append("&ndash;");
        }
        sb.append("</td>");
    }

    /**
     * <p>Copied from {@link ConfigNetHelper}.
     * @return in KBytes per second
     * @since 0.9.32
     */
    private int getShareBandwidth() {
        int irateKBps = _context.bandwidthLimiter().getInboundKBytesPerSecond();
        int orateKBps = _context.bandwidthLimiter().getOutboundKBytesPerSecond();
        double pct = _context.router().getSharePercentage();
        if (irateKBps < 0 || orateKBps < 0) {return ConfigNetHelper.DEFAULT_SHARE_KBPS;}
        return (int) (pct * Math.min(irateKBps, orateKBps));
    }

    /**
     * <p>Translate a string.
     *
     * @param s the translation key, holding the English text when untranslated
     * @return the translated string, or s itself when no translation exists
     */
    private String _t(String s) {return Messages.getString(s, _context);}

    /**
     * <p>Translate a string and substitute one parameter into it. Single quotes
     * in s must be doubled for MessageFormat; do not double them in o.
     *
     * @param s the string to be translated, containing {0}
     * @param o the parameter, not translated itself
     * @return the translated string with {0} replaced by o
     */
    public String _t(String s, Object o) {return Messages.getString(s, o, _context);}

    /**
     * <p>Generate a percentage bar for expiry time, appending straight to the row buffer.
     *
     * @param buf the buffer the bar markup is appended to
     * @param timeLeft ms until the tunnel expires, clamped at 0, bar full at 10 minutes
     */
    private void renderExpiryBar(StringBuilder buf, long timeLeft) {
        if (timeLeft <= 0) {timeLeft = 0;}
        boolean fiveLeft = timeLeft < 5*60*1000;
        boolean threeLeft = timeLeft < 3*60*1000;
        boolean oneLeft = timeLeft < 60*1000;
        int percent = (int) Math.min(100, timeLeft * 100.0 / 600000);
        buf.append("<span class=\"percentBarOuter");
        if (fiveLeft) {buf.append(" 5m");}
        else if (threeLeft) {buf.append(" 3m");}
        else if (oneLeft) {buf.append(" 1m");}
        buf.append("\"><span class=percentBarInner style=width:")
           .append(percent)
           .append("%><span class=percentBarText>");
        buf.append(DataHelper.formatDuration2(timeLeft));
        buf.append("</span></span></span>");
    }

    /**
     * <p>Render a summary table for a tunnel pool.
     *
     * @param out the writer to render to
     * @param in the inbound pool, not null
     * @param outPool the outbound pool, or null for none
     * @param client the destination the pool serves, unused by the current body
     * @throws IOException if writing fails
     * @since 0.9.68+
     */
    private void renderPoolSummary(Writer out, TunnelPool in, TunnelPool outPool, Hash client) throws IOException {
        int inCount = in.getActiveTunnelCount();
        int outCount = outPool != null ? outPool.getActiveTunnelCount() : 0;
        int inWanted = in.getSettings().getQuantity() + in.getSettings().getBackupQuantity();
        int outWanted = outPool != null ? outPool.getSettings().getQuantity() + outPool.getSettings().getBackupQuantity() : 0;
        int inBuilding = in.getInProgressCount() + in.getTestingTunnelCount();
        int outBuilding = outPool != null ? outPool.getInProgressCount() + outPool.getTestingTunnelCount() : 0;

        String sep = " / ";
        boolean buildIn = inBuilding > 0;
        boolean buildOut = outBuilding > 0;

        out.write("<table class=poolsummary>\n");
        out.write("<thead><tr><th></th>");
        out.write("<th class=inCount title=\"" + _t("Inbound") + ": " + _t("Active / Configured") + "\">" +
                   inCount + sep + inWanted + "</th>");
        out.write("<th class=outCount title=\"" + _t("Outbound") + ": " + _t("Active / Configured") + "\">" +
                   outCount + sep + outWanted + "</th><th class=sep></th>");
        out.write("<th class=\"inBuild" + (buildIn ? " building" : "") + "\" title=\"" + _t("Inbound") +
                  ": " + _t("Building") + "&hellip;\">" + inBuilding + "</th>");
        out.write("<th class=\"outBuild" + (buildOut ? " building" : "") + "\"  title=\"" + _t("Outbound") +
                  ": " + _t("Building") + "&hellip;\">" + outBuilding + "</th>");
        out.write("</tr></thead>\n</table>\n");
    }

    /**
     * <p>Get next tunnel expiry from pool (excludes failed tunnels).
     *
     * @param pool the pool scanned for the earliest live tunnel expiry
     * @return ms since the epoch of that expiry, 0 if no tunnel qualifies
     */
    private long getNextExpiry(TunnelPool pool) {
        long next = 0;
        for (TunnelInfo ti : pool.listTunnels()) {
            // Skip failed tunnels - they should not affect expiry sorting
            if (ti.getTunnelFailed() ||
                ti.getTestStatus() == TunnelTestStatus.FAILED ||
                ti.getConsecutiveFailures() > 1) {
                continue;
            }
            long exp = ti.getExpiration();
            if (next == 0 || exp < next) {
                next = exp;
            }
        }
        return next;
    }

}
