package net.i2p.router.web.helpers;

import java.io.IOException;
import java.io.StringWriter;
import java.io.Writer;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.regex.Pattern;

import net.i2p.data.Hash;
import net.i2p.data.router.RouterIdentity;
import net.i2p.router.CommSystemFacade;
import net.i2p.router.TunnelManagerFacade;
import net.i2p.router.peermanager.PeerProfile;
import net.i2p.router.tunnel.pool.TunnelPool;
import net.i2p.router.transport.Transport;
import net.i2p.router.transport.TransportImpl;
import net.i2p.router.transport.ntcp.NTCPConnection;
import net.i2p.router.transport.ntcp.NTCPTransport;
import net.i2p.router.transport.udp.PeerState;
import net.i2p.router.transport.udp.UDPTransport;
import net.i2p.router.web.HelperBase;
import net.i2p.stat.Rate;
import net.i2p.stat.RateConstants;
import net.i2p.stat.RateStat;

/**
 * <p>Where the router's bandwidth went, on the /bandwidth page.
 * <p>Everything here is measured bytes, not a count multiplied by a nominal size.
 * The router has always reported a total, {@code transport.sendMessageSize} and its
 * receive twin, plus a transit figure synthesised as messages times 1024; the page
 * reads the per-kind breakdowns of those totals, the measured transit bytes, and the
 * per-destination byte counters, so each row is made of the same bytes the total is
 * made of and the rows sum to it.
 * <p>One measure runs through the whole page: I2NP message bytes as the transports
 * accounted them. The bandwidth limiter's own figure, which also counts retransmits,
 * fragment headers and framing, is reported once in the summary line and is
 * deliberately not mixed into the tables.
 * <p>The tunnel-side figures are counted at the hop that handled the bytes, one
 * direction at a time, and at the same granularity the transport uses, so they are
 * subsets of the per-kind rows rather than a second, differently-priced estimate of
 * the same traffic. An inbound gateway is charged the gateway message it took off
 * the wire and the data block it put onto the tunnel; an intermediate hop is charged
 * the same block in both directions; an outbound endpoint is charged only the block
 * it took off the tunnel, because that is all the tunnel carried for it.
 * <p>Rate columns are a ten-minute average, not a one-minute one, for the reason
 * given on {@link #RATE_PERIOD}.
 *
 * @since 0.9.72+
 */
public class BandwidthHelper extends HelperBase {

    /**
     * <p>The window the speed columns report: the last ten minutes, sliding.
     * <p>A byte stat is coalesced once every {@code Router.COALESCE_TIME}, 50s, and
     * a rate only completes a window when its period has elapsed on its own grid, so
     * a one-minute rate completes every 50s or every 100s depending on where the
     * timer falls. Dividing that window by its nominal 60s therefore reads 17% low
     * four times in five and 67% high once, and the figure on the page changes with
     * the moment it was loaded rather than with the traffic. Ten minutes is an exact
     * multiple of 50s, so its window always holds exactly ten minutes of accrual and
     * the division is exact. Measured on a live router: the one-minute reading of
     * the send rate was 419,662 B/s against a ten-minute average of 264,800 B/s.
     * <p>
     * The window slides: {@link #bytesPerSecond} reads the last closed window and
     * the one still filling, over the time both of them cover, so a figure is never
     * more than the coalesce interval behind the traffic. The closed window on its
     * own is up to a whole period stale - on a router 16 minutes up it was still
     * reporting minutes 0-10, which held the startup ramp: 269 KBps against a live
     * 940 KBps.
     */
    static final long RATE_PERIOD = RateConstants.TEN_MINUTES;

    /** <p>{@link #RATE_PERIOD} in seconds, the divisor of any window total. */
    private static final long RATE_SECONDS = RATE_PERIOD / 1000;

    /**
     * <p>Coalesced samples plotted in a ring's history strip. Eight is all a rate
     * retains ({@code Rate.RECENT_SAMPLE_RING}), so at the ten-minute window this is
     * the last hour and eighty minutes.
     */
    private static final int SPARK_SAMPLES = 8;

    /** <p>How many peers the top-peers table lists, largest total first. */
    private static final int TOP_PEERS = 8;

    /** <p>Stat holding the bytes the transports sent, all kinds together. */
    private static final String SENT_TOTAL = "transport.sendMessageSize";

    /** <p>Stat holding the bytes the transports received, all kinds together. */
    private static final String RECEIVED_TOTAL = "transport.receiveMessageSize";

    /** <p>Stat holding the transit bytes we took off a tunnel. */
    private static final String TRANSIT_IN = "tunnel.participatingBytesIn";

    /** <p>Stat holding the transit bytes we put onto a tunnel. */
    private static final String TRANSIT_OUT = "tunnel.participatingBytesOut";

    /** <p>Stat holding the outbound transit bytes we declined to carry. */
    private static final String TRANSIT_DROPPED = "tunnel.participatingBytesDropped";

    /** <p>Stat holding the inbound transit bytes we declined to carry. */
    private static final String TRANSIT_DROPPED_IN = "tunnel.participatingInboundBytesDropped";

    /** <p>Stat counting the outbound transit messages we declined to carry. */
    private static final String TRANSIT_DROPPED_MSGS = "tunnel.participatingMessageDropped";

    /** <p>Stat counting the inbound transit messages we declined to carry. */
    private static final String TRANSIT_DROPPED_IN_MSGS =
            "tunnel.participatingInboundMessageDropped";

    /** <p>Stat counting the stream packets dropped while being sent. */
    private static final String STREAM_DROPPED = "stream.con.sendDropped";

    /** <p>Stat holding the payload bytes of those dropped stream packets. */
    private static final String STREAM_DROPPED_BYTES = "stream.con.sendDroppedBytes";

    /**
     * <p>The arc colours for the traffic-mix ring, one per kind, in the order the
     * kinds are listed in {@link TransportImpl#MESSAGE_KINDS}.
     */
    private static final String[] MIX_COLORS = {"green", "cyan", "blue", "yellow", "gray"};

    /**
     * <p>An em-dash, what the page prints wherever a figure has no measurement
     * behind it. The theme draws the same dash in an empty cell, so a value and an
     * absent one read alike down a column.
     */
    private static final String NO_DATA = "\u2014";

    /**
     * <p>The style class of each column, named for what the column holds rather
     * than for where it sits, so the theme can colour or size a column without
     * counting cells. The header cell and every body cell of a column carry its
     * class; a numeric cell also carries {@code bw-num}, and one that holds no
     * figure carries {@code bw-none} as well.
     */
    private static final String COL_LABEL = "bw-label";

    /** <p>Class of the inbound speed column, the rate over the page's window. */
    private static final String COL_IN = "bw-in";

    /** <p>Class of the outbound speed column, the rate over the page's window. */
    private static final String COL_OUT = "bw-out";

    /** <p>Class of the inbound total since the router started. */
    private static final String COL_LIFETIME_IN = "bw-lifetime-in";

    /** <p>Class of the outbound total since the router started. */
    private static final String COL_LIFETIME_OUT = "bw-lifetime-out";

    /** <p>Class of a column counting things over the last minute. */
    private static final String COL_COUNT = "bw-count";

    /** <p>Class of a column counting things since the router started. */
    private static final String COL_LIFETIME_COUNT = "bw-lifetime-count";

    /** <p>One HTML tag, stripped to read the text a peer cell actually carries. */
    private static final Pattern PEER_MARKUP = Pattern.compile("<[^>]*>");

    /**
     * <p>Id of the {@code <tbody>} the table currently being written opens, set by
     * {@link #startTable} from the table's own id. The page refreshes each body on
     * its own, so every table needs a body addressable without touching its header.
     */
    private String _bodyId;

    /**
     * <p>Creates a helper that renders the bandwidth breakdown for the /bandwidth
     * page.
     */
    public BandwidthHelper() { /* nop */ }

    /**
     * <p>The page's tables, in the order they render, each named by the id its own
     * markup carries. The page refreshes each table on its own, so the id is also
     * the fragment name the refresh asks the server for.
     */
    static final String[] TABLE_IDS = {"bandwidthclasses", "bandwidthdestinations",
                                       "bandwidthtransit", "bandwidthdrops", "bandwidthpeers"};

    /**
     * <p>The id the ring row carries, and the fragment name its refresh asks for.
     * The refresh pairs a fragment with the element already in the document by
     * position below the nearest identified ancestor, so the rings refresh as the
     * cells under this id, exactly as a table body refreshes as the rows under its
     * table id.
     */
    static final String RINGS_ID = "bandwidthrings";

    /**
     * <p>Render one table, or the ring row, for the page's live refresh. A table is
     * rendered whole, header included, because the refresh pairs a fragment with the
     * element already in the document by its position below its nearest identified
     * ancestor - a bare body would pair with nothing - and then replaces only the
     * parts the page asks for, which are the body and the footer.
     *
     * @param id the id of the block to render, one of {@link #TABLE_IDS} or
     *           {@link #RINGS_ID}; anything else renders nothing, so an unknown
     *           fragment is an empty response, not an error
     * @since 0.9.72+
     */
    public void renderFragment(String id) {
        StringBuilder buf = new StringBuilder(8 * 1024);
        TunnelManagerFacade tm = _context.tunnelManager();
        if (RINGS_ID.equals(id)) {
            renderRings(buf);
        } else if (tm != null) {
            renderTable(buf, id, tm);
        }
        try {
            if (_out != null) {
                _out.write(buf.toString());
            }
        } catch (IOException ioe) {
            _log.error("Rendering the bandwidth fragment " + id + " failed", ioe);
        }
    }

    /**
     * <p>Write out the one table the id names.
     *
     * @param buf where the markup is appended
     * @param id the table's id, one of {@link #TABLE_IDS}
     * @param tm the tunnel manager, non-null
     */
    private void renderTable(StringBuilder buf, String id, TunnelManagerFacade tm) {
        switch (id) {
            case "bandwidthclasses":
                renderClassTable(buf);
                break;
            case "bandwidthdestinations":
                renderDestinationTable(buf, tm);
                break;
            case "bandwidthtransit":
                renderTransitTable(buf);
                break;
            case "bandwidthdrops":
                renderDropTable(buf);
                break;
            case "bandwidthpeers":
                renderPeerTable(buf);
                break;
            default:
                break;
        }
    }

    /**
     * <p>Render the whole page body: the ring row, then the traffic-class,
     * destination, transit, drop and peer tables. Each table carries its own title
     * in its header, and the fine print of a table is the title's hover text.
     *
     * @return the rendered markup when no writer has been set, otherwise an empty
     *         string, after writing to the writer set by {@link #storeWriter}
     */
    public String getBandwidthSummary() {
        StringBuilder buf = new StringBuilder(32 * 1024);
        TunnelManagerFacade tm = _context.tunnelManager();
        if (tm == null) {
            buf.append("<p class=infohelp>")
               .append(esc(_t("Bandwidth figures will appear here once the router has initialized.")))
               .append("</p>\n");
        } else {
            renderRings(buf);
            for (String id : TABLE_IDS) {
                renderTable(buf, id, tm);
            }
        }
        try {
            if (_out != null) {
                _out.write(buf.toString());
                return "";
            }
            StringWriter sw = new StringWriter(buf.length() + 1);
            sw.write(buf.toString());
            return sw.toString();
        } catch (IOException ioe) {
            _log.error("Rendering the bandwidth page failed", ioe);
            return "";
        }
    }

    /**
     * <p>Open a table with its title as the first row of its own header, so the
     * title belongs to the table it names instead of floating above it as a
     * heading. The column row carries {@code data-sort-method=thead} so the sorter
     * binds to it and not to the title.
     * <p>
     * A table declares how many columns it has, and its column row writes exactly
     * that many. A column is never a placeholder: a figure the table does not
     * measure has no column, so a dash in a column means the measurement exists
     * and came out empty, not that the page ran out of room for it.
     *
     * @param buf where the markup is appended
     * @param id the table's id, which the page's sorter is bound to
     * @param title the section title, untranslated
     * @param tip the title's hover text, already translated, null for none
     * @param columns how many columns the table writes, its label column included
     */
    private void startTable(StringBuilder buf, String id, String title, String tip, int columns) {
        // The page's live refresh replaces this table's body and nothing else, so
        // the body needs an id of its own to be addressed by.
        _bodyId = id + "Body";
        buf.append("<table id=").append(id).append(">\n<colgroup><col class=bw-label>");
        for (int i = 1; i < columns; i++) {
            buf.append("<col>");
        }
        buf.append("</colgroup>\n<thead>\n<tr><th class=bw-title colspan=").append(columns);
        if (tip != null) {
            buf.append(" title=\"").append(esc(tip)).append('"');
        }
        buf.append('>').append(esc(_t(title))).append("</th></tr>\n");
    }

    /**
     * <p>The column row, the same in every table so that a figure means the same
     * column wherever it is read. Only the first column's name changes. A heading
     * names the quantity, never the window: Speed is bytes a second over the page's
     * sliding ten-minute window, Data is bytes since the router started, and Data In
     * Data Out are what the /tunnels page already calls that same pair.
     *
     * @param buf where the markup is appended
     * @param label the first column's name, untranslated
     */
    private void writeColumns(StringBuilder buf, String label) {
        buf.append("<tr data-sort-method=thead>").append(labelCell(label));
        writeColumn(buf, "Speed In", COL_IN);
        writeColumn(buf, "Speed Out", COL_OUT);
        writeColumn(buf, "Data In", COL_LIFETIME_IN);
        writeColumn(buf, "Data Out", COL_LIFETIME_OUT);
        openBody(buf);
    }

    /**
     * <p>The first header cell of a column row, the one that names the rows.
     *
     * @param label the column's name, untranslated
     * @return the header cell markup
     */
    private String labelCell(String label) {
        return "<th class=" + COL_LABEL + '>' + esc(_t(label)) + "</th>";
    }

    /**
     * <p>Append one numeric header cell.
     *
     * @param buf where the markup is appended
     * @param label the column's name, untranslated
     * @param column the column's style class
     */
    private void writeColumn(StringBuilder buf, String label, String column) {
        buf.append("<th class=\"bw-num ").append(column).append("\">")
           .append(esc(_t(label))).append("</th>");
    }

    /**
     * <p>Close the header row and open the body of the table being written, under
     * the id {@link #startTable} derived from the table's own id. The page refreshes
     * each body on its own, so the header, and with it the sorter bound to it, is
     * never replaced.
     *
     * @param buf where the markup is appended
     */
    private void openBody(StringBuilder buf) {
        buf.append("</tr></thead>\n<tbody id=").append(_bodyId).append('>');
    }

    /**
     * <p>The ring row: inbound and outbound rate against the configured cap, the
     * outbound traffic mix, the transit share of what we sent, and what we paid for
     * and did not deliver.
     *
     * @param buf where the markup is appended
     */
    private void renderRings(StringBuilder buf) {
        int inCap = _context.bandwidthLimiter().getInboundKBytesPerSecond() * 1024;
        int outCap = _context.bandwidthLimiter().getOutboundKBytesPerSecond() * 1024;
        long nowMs = now();
        double inBps = bytesPerSecond(stat(RECEIVED_TOTAL), RATE_PERIOD, nowMs);
        double outBps = bytesPerSecond(stat(SENT_TOTAL), RATE_PERIOD, nowMs);
        // Only a router younger than the window has a shorter one, and the tooltip
        // says so instead of leaving the figure to look like an average it is not.
        boolean partial = windowIncomplete(_uptime());
        buf.append("<div class=ring-box id=").append(RINGS_ID).append('>');
        buf.append(RingRenderer.renderRingCell(score(inBps, inCap), _t("Inbound"),
                  BandwidthFormatter.formatRatePerSecond(inBps),
                  rateRingTip("Message bytes received, averaged over the last ten minutes",
                              BandwidthFormatter.formatRatePerSecond(inCap), partial),
                  RingRenderer.MODE_NEUTRAL,
                  recentRates(stat(RECEIVED_TOTAL), RATE_PERIOD, SPARK_SAMPLES)));
        buf.append(RingRenderer.renderRingCell(score(outBps, outCap), _t("Outbound"),
                  BandwidthFormatter.formatRatePerSecond(outBps),
                  rateRingTip("Message bytes sent, averaged over the last ten minutes",
                              BandwidthFormatter.formatRatePerSecond(outCap), partial),
                  RingRenderer.MODE_NEUTRAL,
                  recentRates(stat(SENT_TOTAL), RATE_PERIOD, SPARK_SAMPLES)));
        buf.append(renderMixRing());
        buf.append(renderTransitRing(outBps));
        buf.append(renderWasteRing(outBps));
        buf.append("</div>\n");
    }

    /**
     * <p>The hover text for a rate ring: what it measures, what would fill it, and
     * while the router is younger than the window, that the figure averages a shorter
     * stretch than its name.
     *
     * @param measures what the ring counts, untranslated
     * @param capText the configured cap, already formatted
     * @param partial true while the window is the router's uptime, not ten minutes
     * @return the tooltip lines, translated
     */
    private String[] rateRingTip(String measures, String capText, boolean partial) {
        if (partial) {
            return new String[] {_t(measures), _t("Full at {0}", capText),
                                 _t("The window is the router's uptime until it has been up ten minutes")};
        }
        return new String[] {_t(measures), _t("Full at {0}", capText)};
    }

    /**
     * <p>The outbound traffic mix as a multi-section ring, one arc per message kind.
     *
     * @return the ring cell markup
     */
    private String renderMixRing() {
        String[] kinds = TransportImpl.MESSAGE_KINDS;
        long[] totals = new long[kinds.length];
        long total = 0;
        for (int i = 0; i < totals.length; i++) {
            totals[i] = periodBytes(stat(TransportImpl.SENT_BYTES_PREFIX + kinds[i]), RATE_PERIOD);
            total += totals[i];
        }
        if (total <= 0) {
            return RingRenderer.renderRingCell(-1, _t("Traffic mix"), NO_DATA,
                      new String[] {_t("Nothing sent in the last ten minutes")}, RingRenderer.MODE_NEUTRAL);
        }
        RingRenderer.RingSection[] sections = new RingRenderer.RingSection[totals.length];
        List<String> details = new ArrayList<>(totals.length + 1);
        details.add(_t("Last ten minutes: {0}", BandwidthFormatter.formatRatePerSecond(total * 1000d / RATE_PERIOD)));
        int used = 0;
        for (int i = 0; i < totals.length; i++) {
            if (totals[i] <= 0) {
                // a kind with nothing to draw is a line of 0% in the tooltip and no arc
                continue;
            }
            sections[used++] = new RingRenderer.RingSection((double) totals[i] / total, MIX_COLORS[i]);
            details.add(kindLabel(kinds[i]) + ": " + BandwidthFormatter.formatBytes(totals[i]) +
                        " (" + (100 * totals[i] / total) + "%)");
        }
        // The centre names the kind that dominates the minute and its share, so the
        // ring and the table below it cannot disagree about which kind that is.
        int top = 0;
        for (int i = 1; i < totals.length; i++) {
            if (totals[i] > totals[top]) {
                top = i;
            }
        }
        return RingRenderer.renderRingCell(Arrays.copyOf(sections, used),
                  (100 * totals[top] / total) + "%",
                  kindLabel(kinds[top]), details.toArray(new String[0]));
    }

    /**
     * <p>The share of what we sent that was other people's traffic.
     *
     * @param outBps the total outbound message rate, the ring's denominator
     * @return the ring cell markup
     */
    private String renderTransitRing(double outBps) {
        RateStat transit = stat(TRANSIT_OUT);
        double transitBps = bytesPerSecond(transit, RATE_PERIOD, now());
        if (outBps <= 0) {
            return RingRenderer.renderRingCell(-1, _t("Transit"), NO_DATA,
                      new String[] {_t("Nothing sent in the last ten minutes")}, RingRenderer.MODE_NEUTRAL);
        }
        double share = Math.min(transitBps / outBps, 1.0d);
        return RingRenderer.renderRingCell(share, _t("Transit"), (int) (share * 100) + "%",
                  new String[] {_t("Carried for other routers"),
                                _t("Transit rate {0}", BandwidthFormatter.formatRatePerSecond(transitBps))},
                  RingRenderer.MODE_RATIO, recentRates(transit, RATE_PERIOD, SPARK_SAMPLES));
    }

    /**
     * <p>What we paid for and did not deliver: messages that expired in the outbound
     * queue, transit traffic we declined, and stream packets dropped in flight.
     *
     * @param outBps the total outbound message rate in bytes per second
     * @return the ring cell markup
     */
    private String renderWasteRing(double outBps) {
        long wasted = 0;
        for (String kind : TransportImpl.MESSAGE_KINDS) {
            wasted += periodBytes(stat(TransportImpl.EXPIRED_BYTES_PREFIX +
                                       TransportImpl.capitalizedKind(kind)), RATE_PERIOD);
        }
        wasted += periodBytes(stat(TRANSIT_DROPPED), RATE_PERIOD);
        wasted += periodBytes(stat(TRANSIT_DROPPED_IN), RATE_PERIOD);
        wasted += periodBytes(stat(STREAM_DROPPED_BYTES), RATE_PERIOD);
        if (wasted <= 0) {
            // A size, not a rate: the figure this ring carries is bytes given up in
            // the window, and a rate here would be a different quantity in the same
            // place as the byte figure this branch replaces once there is any. The
            // window is always measuring, so the zero is a finding: nothing was
            // given up, which is this ring at its best.
            return RingRenderer.renderRingCell(1, _t("Wasted"),
                      BandwidthFormatter.formatBytes(0),
                      new String[] {_t("Nothing given up in the last ten minutes")},
                      RingRenderer.MODE_HEALTH);
        }
        // Both sides of the ratio are bytes over the same window: what the
        // transports did send, plus what was queued and then given up. The given-up
        // bytes are not all sends - an inbound transit block declined at the share
        // limit was received, never forwarded - so the denominator is what we tried
        // to carry, not what we sent.
        double attempted = outBps * RATE_SECONDS + wasted;
        double share = Math.min(wasted / attempted, 1.0d);
        return RingRenderer.renderRingCell(1 - share, _t("Wasted"), BandwidthFormatter.formatBytes(wasted),
                  new String[] {_t("Bytes given up after we had already paid for them"),
                                _t("{0}% of what we tried to carry", (int) (share * 100))},
                  RingRenderer.MODE_HEALTH);
    }

    /**
     * <p>The traffic-class table: bytes by what the message was for, in and out, as a
     * rate and for the router's lifetime.
     *
     * @param buf where the markup is appended
     */
    private void renderClassTable(StringBuilder buf) {
        double limiterIn = _context.bandwidthLimiter().getReceiveBps();
        double limiterOut = _context.bandwidthLimiter().getSendBps();
        startTable(buf, "bandwidthclasses", "Traffic by subsystem",
                   _t("Every byte a transport accounted for is filed under what the message was for, "
                      + "so the rows sum to the totals. A kind with no traffic is not shown. The speed "
                      + "columns average the last ten minutes. The bandwidth limiter currently "
                      + "charges {0} in "
                      + "and {1} out, a figure that also counts retransmits, fragment headers and "
                      + "framing.",
                      BandwidthFormatter.formatRate(limiterIn),
                      BandwidthFormatter.formatRate(limiterOut)), 5);
        writeColumns(buf, "Purpose");
        for (String kind : TransportImpl.MESSAGE_KINDS) {
            RateStat in = stat(TransportImpl.RECEIVED_BYTES_PREFIX + kind);
            RateStat outStat = stat(TransportImpl.SENT_BYTES_PREFIX + kind);
            long inBytes = lifetimeBytes(in);
            long outBytes = lifetimeBytes(outStat);
            if (inBytes == 0 && outBytes == 0) {
                // a kind this router has never used, or one only a newer build sends
                continue;
            }
            writeLabelCell(buf);
            buf.append(esc(kindLabel(kind))).append("</td>");
            writeRateCell(buf, COL_IN, bytesPerSecond(in, RATE_PERIOD, now()));
            writeRateCell(buf, COL_OUT, bytesPerSecond(outStat, RATE_PERIOD, now()));
            writeBytesCell(buf, COL_LIFETIME_IN, lifetimeBytes(in));
            writeBytesCell(buf, COL_LIFETIME_OUT, lifetimeBytes(outStat));
            buf.append("</tr>\n");
        }
        buf.append("</tbody>\n<tfoot class=statusnotes>");
        writeFooterLabelCell(buf);
        buf.append(esc(_t("All messages"))).append("</td>");
        writeRateCell(buf, COL_IN, bytesPerSecond(stat(RECEIVED_TOTAL), RATE_PERIOD, now()));
        writeRateCell(buf, COL_OUT, bytesPerSecond(stat(SENT_TOTAL), RATE_PERIOD, now()));
        writeBytesCell(buf, COL_LIFETIME_IN, lifetimeBytes(stat(RECEIVED_TOTAL)));
        writeBytesCell(buf, COL_LIFETIME_OUT, lifetimeBytes(stat(SENT_TOTAL)));
        buf.append("</tr></tfoot>\n</table>\n");
    }

    /**
     * <p>The per-destination table: the bytes that moved over the tunnels each of our
     * own destinations holds, including the tunnels it has already replaced.
     *
     * @param buf where the markup is appended
     * @param tm the tunnel manager holding the client pools
     */
    private void renderDestinationTable(StringBuilder buf, TunnelManagerFacade tm) {
        Map<Hash, long[]> rows = new HashMap<>();
        Map<Hash, long[]> rates = new HashMap<>();
        Map<Hash, String> names = new HashMap<>();
        collectDestination(rows, rates, names, tm.getInboundClientPools());
        collectDestination(rows, rates, names, tm.getOutboundClientPools());
        if (rows.isEmpty()) {
            buf.append("<p class=infohelp>").append(esc(_t("No client tunnels are running."))).append("</p>\n");
            return;
        }
        List<Hash> sorted = new ArrayList<>(rows.keySet());
        Collections.sort(sorted, (a, b) -> Long.compare(sum(rows.get(b)), sum(rows.get(a))));
        startTable(buf, "bandwidthdestinations", "Our destinations",
                   _t("Bytes measured per tunnel and summed per destination, including the tunnels "
                      + "each pool has already replaced, so the byte figures are a lifetime roll-up, "
                      + "not a sampled one. The speed columns are those same counters sampled every "
                      + "50s and averaged over the last ten minutes; a pool younger than that "
                      + "averages the time it has been up. Out is what we pushed onto the "
                      + "destination's outbound tunnels; a reply we send back up an inbound tunnel "
                      + "is not attributed to it."), 5);
        writeDestinationColumns(buf);
        long totalIn = 0;
        long totalOut = 0;
        long totalRateIn = 0;
        long totalRateOut = 0;
        for (Hash h : sorted) {
            long[] row = rows.get(h);
            long[] rate = rates.get(h);
            totalIn += row[0];
            totalOut += row[1];
            totalRateIn += rate[0];
            totalRateOut += rate[1];
            String name = names.get(h);
            writeLabelCell(buf);
            buf.append(esc(name != null ? name : "[" + h.toShortBase32() + "]")).append("</td>");
            writeRateCell(buf, COL_IN, rate[0]);
            writeRateCell(buf, COL_OUT, rate[1]);
            writeBytesCell(buf, COL_LIFETIME_IN, row[0]);
            writeBytesCell(buf, COL_LIFETIME_OUT, row[1]);
            buf.append("</tr>\n");
        }
        buf.append("</tbody>\n<tfoot class=statusnotes>");
        writeFooterLabelCell(buf);
        buf.append(esc(_t("Total"))).append("</td>");
        writeRateCell(buf, COL_IN, totalRateIn);
        writeRateCell(buf, COL_OUT, totalRateOut);
        writeBytesCell(buf, COL_LIFETIME_IN, totalIn);
        writeBytesCell(buf, COL_LIFETIME_OUT, totalOut);
        buf.append("</tr></tfoot>\n</table>\n");
    }

    /**
     * <p>Add one pool map's tunnels to the per-destination totals.
     *
     * @param rows destination hash to {received bytes, sent bytes}
     * @param rates destination hash to {received Bps, sent Bps}, measured over
     *              {@link #RATE_PERIOD} where the pool's samples cover it
     * @param names destination hash to the nickname the operator gave it, when set
     * @param pools the client pools of one direction, by destination
     */
    private void collectDestination(Map<Hash, long[]> rows, Map<Hash, long[]> rates,
                                    Map<Hash, String> names,
                                    Map<Hash, TunnelPool> pools) {
        if (pools == null) {
            return;
        }
        for (Map.Entry<Hash, TunnelPool> entry : pools.entrySet()) {
            TunnelPool pool = entry.getValue();
            if (pool == null) {
                continue;
            }
            // The pool keeps a byte roll-up of the tunnels it has already replaced,
            // so this is the destination's traffic since the pool started, not only
            // what its current tunnels happened to carry. The direction is measured
            // per tunnel, never inferred from which pool map we are walking.
            long[] row = rows.computeIfAbsent(entry.getKey(), k -> new long[2]);
            row[0] += pool.getLifetimeBytesIn();
            row[1] += pool.getLifetimeBytesOut();
            // The rate comes from the pool's own sampled counters, not from these
            // totals: dividing a lifetime roll-up by an unrecorded span would report
            // a rate that changes when the page is reloaded and means nothing.
            long[] rate = rates.computeIfAbsent(entry.getKey(), k -> new long[2]);
            rate[0] += pool.getBytesPerSecond(true, RATE_PERIOD);
            rate[1] += pool.getBytesPerSecond(false, RATE_PERIOD);
            String nickname = pool.getSettings().getDestinationNickname();
            if (nickname != null && !nickname.isEmpty()) {
                names.put(entry.getKey(), nickname);
            }
        }
    }

    /**
     * <p>The transit table: what we carried for other routers, measured at the hop
     * that handled it, and what we declined to carry.
     *
     * @param buf where the markup is appended
     * @param tm the tunnel manager holding the participating count
     */
    private void renderTransitTable(StringBuilder buf) {
        RateStat in = stat(TRANSIT_IN);
        RateStat outStat = stat(TRANSIT_OUT);
        startTable(buf, "bandwidthtransit", "Transit traffic",
                   _t("Bytes measured at the hop that handled them, not priced at a nominal size. "
                      + "In is what we took off a tunnel, Out what we put onto one. A first hop is "
                      + "charged the gateway message arriving and the block leaving; a middle hop is "
                      + "charged the same block twice, once each way; a last hop is charged only the "
                      + "block arriving, so In exceeds Out by exactly the traffic that ended here. "
                      + "The speed columns average the last ten minutes."), 5);
        writeColumns(buf, "Role");
        writeLabelCell(buf);
        buf.append(esc(_t("Carried for other routers"))).append("</td>");
        writeRateCell(buf, COL_IN, bytesPerSecond(in, RATE_PERIOD, now()));
        writeRateCell(buf, COL_OUT, bytesPerSecond(outStat, RATE_PERIOD, now()));
        writeBytesCell(buf, COL_LIFETIME_IN, lifetimeBytes(in));
        writeBytesCell(buf, COL_LIFETIME_OUT, lifetimeBytes(outStat));
        buf.append("</tr>\n</tbody>\n</table>\n");
    }

    /**
     * <p>The drop table: bytes given up after they were queued, by where they were
     * given up.
     *
     * @param buf where the markup is appended
     */
    private void renderDropTable(StringBuilder buf) {
        startTable(buf, "bandwidthdrops", "Dropped",
                   _t("Bytes given up after the router had already paid to receive them or to "
                      + "queue them, so the row label says which side gave them up: the send "
                      + "queue and the streaming row are ours to send, the transit rows are "
                      + "blocks we declined to carry. The first pair counts what was given up "
                      + "over the same ten-minute window the speed columns use, except the "
                      + "streaming row, which counts packets rather than messages. A place that "
                      + "has given up nothing is not shown. Hover a row for what happened there."), 5);
        writeDropColumns(buf);
        long totalBytes = 0;
        long totalCount = 0;
        long totalMinute = 0;
        double totalRate = 0;
        for (String kind : TransportImpl.MESSAGE_KINDS) {
            String cap = TransportImpl.capitalizedKind(kind);
            RateStat bytes = stat(TransportImpl.EXPIRED_BYTES_PREFIX + cap);
            RateStat msgs = stat(TransportImpl.EXPIRED_STAT_PREFIX + cap);
            long lifeBytes = lifetimeBytes(bytes);
            long lifeCount = lifetimeCount(msgs);
            double rate = bytesPerSecond(bytes, RATE_PERIOD, now());
            long minute = periodCount(msgs, RATE_PERIOD);
            totalBytes += lifeBytes;
            totalCount += lifeCount;
            totalMinute += minute;
            totalRate += rate;
            writeDropRow(buf, _t("Send queue: {0}", kindLabel(kind)),
                         _t("Expired in the send queue before it was written"),
                         minute, lifeCount, rate, lifeBytes);
        }
        // The share limit has two gates and four stats: the send gate charges the
        // outbound budget when we already hold a block and refuse to hand it on,
        // the receipt gate charges the inbound budget when we refuse a block as it
        // arrives. They are separate rows because they are separate decisions, and
        // a rising count on one says something different from a rising count on the
        // other about why our transit share is falling.
        RateStat transitDropped = stat(TRANSIT_DROPPED);
        RateStat transitMsgs = stat(TRANSIT_DROPPED_MSGS);
        long transitBytes = lifetimeBytes(transitDropped);
        double transitRate = bytesPerSecond(transitDropped, RATE_PERIOD, now());
        long transitMinute = periodCount(transitMsgs, RATE_PERIOD);
        long transitCount = lifetimeCount(transitMsgs);
        totalBytes += transitBytes;
        totalRate += transitRate;
        totalMinute += transitMinute;
        totalCount += transitCount;
        writeDropRow(buf, _t("Transit share limit, on send"),
                     _t("Refused to forward a transit block we already held, because sending it "
                        + "would exceed our share of the bandwidth"),
                     transitMinute, transitCount, transitRate, transitBytes);
        RateStat transitDroppedIn = stat(TRANSIT_DROPPED_IN);
        RateStat transitMsgsIn = stat(TRANSIT_DROPPED_IN_MSGS);
        long transitBytesIn = lifetimeBytes(transitDroppedIn);
        double transitRateIn = bytesPerSecond(transitDroppedIn, RATE_PERIOD, now());
        long transitMinuteIn = periodCount(transitMsgsIn, RATE_PERIOD);
        long transitCountIn = lifetimeCount(transitMsgsIn);
        totalBytes += transitBytesIn;
        totalRate += transitRateIn;
        totalMinute += transitMinuteIn;
        totalCount += transitCountIn;
        writeDropRow(buf, _t("Transit share limit, on receipt"),
                     _t("Refused a transit block as it arrived, because carrying it would exceed "
                        + "our share of the bandwidth"),
                     transitMinuteIn, transitCountIn, transitRateIn, transitBytesIn);
        RateStat streamDropped = stat(STREAM_DROPPED_BYTES);
        RateStat streamMsgs = stat(STREAM_DROPPED);
        long streamBytes = lifetimeBytes(streamDropped);
        double streamRate = bytesPerSecond(streamDropped, RATE_PERIOD, now());
        long streamMinute = periodCount(streamMsgs, RATE_PERIOD);
        long streamCount = lifetimeCount(streamMsgs);
        totalBytes += streamBytes;
        totalRate += streamRate;
        totalMinute += streamMinute;
        totalCount += streamCount;
        writeDropRow(buf, _t("Streaming sends"),
                     _t("Packets given up while sending over a stream, counted as packets "
                        + "rather than messages"),
                     streamMinute, streamCount, streamRate, streamBytes);
        buf.append("</tbody>\n<tfoot class=statusnotes>");
        writeFooterLabelCell(buf);
        buf.append(esc(_t("Total"))).append("</td>");
        writeCountCell(buf, COL_COUNT, totalMinute);
        writeCountCell(buf, COL_LIFETIME_COUNT, totalCount);
        writeRateCell(buf, COL_OUT, totalRate);
        writeBytesCell(buf, COL_LIFETIME_OUT, totalBytes);
        buf.append("</tr></tfoot>\n</table>\n");
    }

    /**
     * <p>One row of the drop table. A place that has given up nothing is skipped
     * entirely rather than shown as a line of zeros.
     *
     * @param buf where the markup is appended
     * @param label where the bytes were given up, already translated
     * @param tip what happened there, untranslated, shown on hover
     * @param minute messages given up in the last minute
     * @param lifetime messages given up since the router started
     * @param rate bytes per second given up over the last minute
     * @param lifeBytes bytes given up since the router started
     */
    private void writeDropRow(StringBuilder buf, String label, String tip, long minute,
                              long lifetime, double rate, long lifeBytes) {
        if (lifeBytes == 0 && lifetime == 0) {
            return;
        }
        writeLabelCell(buf, tip);
        buf.append(esc(label)).append("</td>");
        writeCountCell(buf, COL_COUNT, minute);
        writeCountCell(buf, COL_LIFETIME_COUNT, lifetime);
        writeRateCell(buf, COL_OUT, rate);
        writeBytesCell(buf, COL_LIFETIME_OUT, lifeBytes);
        buf.append("</tr>\n");
    }

    /**
     * <p>The peers we are spending bandwidth with, largest first. The counters come
     * from the peer profiles, which the transport feeds on every confirmed send and
     * receive, so a peer that never answered is not in the table at all.
     *
     * @param buf where the markup is appended
     */
    private void renderPeerTable(StringBuilder buf) {
        CommSystemFacade cs = _context.commSystem();
        if (cs == null) {
            return;
        }
        List<long[]> rows = new ArrayList<>(16);
        List<Hash> peers = new ArrayList<>(16);
        // A peer we are reachable over both transports is one peer, and its profile
        // counters are one pair of totals, so the second sighting would render the
        // same row twice with the same numbers.
        Set<Hash> seen = new HashSet<>(32);
        for (Transport t : cs.getTransports().values()) {
            if (t instanceof NTCPTransport) {
                for (NTCPConnection con : ((NTCPTransport) t).getPeers()) {
                    if (!con.isEstablished()) {continue;}
                    RouterIdentity ident = con.getRemotePeer();
                    if (ident != null) {addPeer(rows, peers, seen, ident.getHash());}
                }
            } else if (t instanceof UDPTransport) {
                for (PeerState peer : ((UDPTransport) t).getPeers()) {
                    Hash h = peer.getRemotePeer();
                    if (h != null) {addPeer(rows, peers, seen, h);}
                }
            }
        }
        if (rows.isEmpty()) {
            return;
        }
        // Largest total first; a peer that has carried nothing is not worth a row.
        List<Integer> order = new ArrayList<>(rows.size());
        for (int i = 0; i < rows.size(); i++) {
            if (rows.get(i)[0] + rows.get(i)[1] > 0) {
                order.add(i);
            }
        }
        Collections.sort(order, (a, b) -> Long.compare(sum(rows.get(b)), sum(rows.get(a))));
        int shown = Math.min(order.size(), TOP_PEERS);
        startTable(buf, "bandwidthpeers", "Top peers",
                   _t("Bytes since the peer profile was created, not across restarts, so the speed "
                           + "columns are empty here. Showing the {0} busiest of {1} peers with traffic.",
                           shown, order.size()), 5);
        writeColumns(buf, "Peer");
        for (int i = 0; i < shown; i++) {
            int idx = order.get(i);
            // The console's standard peer cell: flag, NetDb link, bandwidth class.
            // A peer the renderer has nothing to say about gets the word instead,
            // so a row is never a blank cell the reader has to guess at.
            String cell = cs.renderPeerHTML(peers.get(idx), true);
            writeLabelCell(buf);
            buf.append(isBlankPeerCell(cell) ? esc(_t("Unknown")) : cell).append("</td>");
            writeEmptyCell(buf, COL_IN);
            writeEmptyCell(buf, COL_OUT);
            writeBytesCell(buf, COL_LIFETIME_IN, rows.get(idx)[0]);
            writeBytesCell(buf, COL_LIFETIME_OUT, rows.get(idx)[1]);
            buf.append("</tr>\n");
        }
        buf.append("</tbody>\n</table>\n");
    }

    /**
     * <p>The column row for the per-destination table. It carries the same four
     * columns as every other table on the page, so a figure sits under the same
     * heading wherever it is read; the speed pair is empty because the pool
     * roll-up is a lifetime total. Nothing else is shown here - a tunnel count
     * would be a different quantity, measured over a different span, sitting in
     * a table of bytes.
     *
     * @param buf where the markup is appended
     */
    private void writeDestinationColumns(StringBuilder buf) {
        buf.append("<tr data-sort-method=thead>").append(labelCell("Destination"));
        writeColumn(buf, "Speed In", COL_IN);
        writeColumn(buf, "Speed Out", COL_OUT);
        writeColumn(buf, "Data In", COL_LIFETIME_IN);
        writeColumn(buf, "Data Out", COL_LIFETIME_OUT);
        openBody(buf);
    }

    /**
     * <p>The column row for the table of bytes given up. Its first pair counts the
     * messages rather than the bytes, in the columns every other table uses for its
     * speed and data figures. That pair is direction-neutral: a send
     * that expired in the queue and a transit block declined at the door are both
     * bytes the router paid for and got nothing for, and which side it was is said
     * in the row label, where it can be said in words rather than implied by a
     * heading.
     *
     * @param buf where the markup is appended
     */
    private void writeDropColumns(StringBuilder buf) {
        buf.append("<tr data-sort-method=thead>").append(labelCell("Location"));
        writeColumn(buf, "Messages", COL_COUNT);
        writeColumn(buf, "Lifetime Messages", COL_LIFETIME_COUNT);
        writeColumn(buf, "Speed", COL_OUT);
        writeColumn(buf, "Data", COL_LIFETIME_OUT);
        openBody(buf);
    }

    /**
     * <p>Look up one peer's byte totals and add them to the table's rows, once per
     * peer however many transports reach it.
     *
     * @param rows one {received, sent} pair per peer, parallel to peers
     * @param peers the hash of each peer, parallel to rows, for the peer cell
     * @param seen the peers already on the table, updated in place
     * @param peer the peer to add
     */
    private void addPeer(List<long[]> rows, List<Hash> peers, Set<Hash> seen, Hash peer) {
        if (!seen.add(peer)) {
            return;
        }
        PeerProfile profile = _context.profileOrganizer().getProfileNonblocking(peer);
        if (profile == null) {
            return;
        }
        rows.add(new long[] {profile.getBytesReceived(), profile.getBytesSent()});
        peers.add(peer);
    }

    /**
     * <p>Look up a rate stat by name.
     *
     * @param name the stat name
     * @return the stat, or null when nothing has registered that name
     */
    private RateStat stat(String name) {
        return _context.statManager().getRate(name);
    }

    /**
     * <p>Open the row's label cell, the one naming the row.
     *
     * @param buf where the markup is appended
     */
    private static void writeLabelCell(StringBuilder buf) {
        buf.append("<tr><td class=").append(COL_LABEL).append('>');
    }

    /**
     * <p>Open the row's label cell with the tooltip carrying what the short label
     * leaves out, so a row stays one line wide in a narrow column.
     *
     * @param buf where the markup is appended
     * @param tip the tooltip, untranslated
     */
    private void writeLabelCell(StringBuilder buf, String tip) {
        buf.append("<tr><td class=").append(COL_LABEL)
           .append(" title=\"").append(esc(_t(tip))).append("\">");
    }

    /**
     * <p>Open a table's footer row and its label cell. The totals-row class goes on
     * the row itself: a second opener above it leaves an empty row in the document
     * and the footer unstyled, and the fragment parser the live refresh diffs
     * against nests the two rows rather than closing the first, so the footer
     * renders doubled after the first refresh.
     *
     * @param buf where the markup is appended
     */
    static void writeFooterLabelCell(StringBuilder buf) {
        buf.append("<tr class=bwUsage><td class=").append(COL_LABEL).append('>');
    }

    /**
     * <p>True when the peer renderer returned nothing a reader could read - null,
     * or markup with no text and no image in it. A blank label cell looks like a
     * formatting failure and gives the row nothing to sort or search on, so the
     * caller prints the word instead.
     *
     * @param cell the markup rendered for one peer
     * @return true when the cell carries no content
     */
    static boolean isBlankPeerCell(String cell) {
        if (cell == null) {return true;}
        if (!cell.contains("<img") && !cell.contains("<svg")) {
            return PEER_MARKUP.matcher(cell).replaceAll(" ").trim().isEmpty();
        }
        return false;
    }

    /**
     * <p>Open one numeric cell of the named column, unclosed.
     *
     * @param buf where the markup is appended
     * @param column the column's style class
     */
    private static void writeCell(StringBuilder buf, String column) {
        buf.append("<td class=\"bw-num ").append(column).append('"');
    }

    /**
     * <p>Append one rate cell, sorted on the raw bytes per second.
     *
     * @param buf where the markup is appended
     * @param column the column's style class
     * @param bytesPerSecond the rate to show
     */
    private static void writeRateCell(StringBuilder buf, String column, double bytesPerSecond) {
        writeCell(buf, column);
        buf.append(" data-sort=").append((long) bytesPerSecond).append('>')
           .append(esc(BandwidthFormatter.formatRate(bytesPerSecond))).append("</td>");
    }

    /**
     * <p>True while the router is younger than the page's rate period, so the window
     * the figures average is the router's uptime rather than ten minutes. The window
     * still measures - {@link #bytesPerSecond} reads the partial one - but a reader
     * told "ten minutes" about a figure covering two minutes is being told wrong.
     *
     * @param uptime how long the router has been running, in ms
     * @return true when the window is shorter than {@link #RATE_PERIOD}
     */
    static boolean windowIncomplete(long uptime) {
        return uptime < RATE_PERIOD;
    }

    /**
     * <p>The clock a rate's windows are stamped with. {@code Rate.now()} is the OS
     * clock on purpose, not the corrected {@code Clock}, because a window must not
     * stretch when the router skews its event clock; the span this feeds is measured
     * against those stamps, so it comes from the same clock and not the other one.
     *
     * @return the current time in ms
     */
    static long now() {
        return System.currentTimeMillis();
    }

    /**
     * <p>How long this router has been up, 0 when there is no router to ask - which
     * is a router that has measured nothing yet.
     *
     * @return the uptime in ms
     */
    private long _uptime() {
        return _context.router() == null ? 0 : _context.router().getUptime();
    }

    /**
     * <p>Append one byte-count cell, sorted on the raw count.
     *
     * @param buf where the markup is appended
     * @param column the column's style class
     * @param bytes the count to show
     */
    private static void writeBytesCell(StringBuilder buf, String column, long bytes) {
        writeCell(buf, column);
        buf.append(" data-sort=").append(bytes).append('>')
           .append(esc(BandwidthFormatter.formatBytes(bytes))).append("</td>");
    }

    /**
     * <p>Append one count cell, sorted on the raw count.
     *
     * @param buf where the markup is appended
     * @param column the column's style class
     * @param count the count to show
     */
    private static void writeCountCell(StringBuilder buf, String column, long count) {
        writeCell(buf, column);
        buf.append(" data-sort=").append(count).append('>').append(count).append("</td>");
    }

    /**
     * <p>Append a cell for a figure this table does not measure. The theme draws a
     * dash in it, so a column that does not apply reads as not measured rather
     * than as a zero.
     *
     * @param buf where the markup is appended
     * @param column the column's style class
     */
    private static void writeEmptyCell(StringBuilder buf, String column) {
        buf.append("<td class=\"bw-num bw-none ").append(column).append("\"></td>");
    }

    /**
     * <p>The ring's fill: how close the current rate is to the configured cap.
     *
     * @param bytesPerSecond the current rate
     * @param cap the configured cap in bytes per second, 0 or less for unlimited
     * @return 0.0 to 1.0, or -1 for "nothing to measure"
     */
    static double score(double bytesPerSecond, int cap) {
        if (bytesPerSecond <= 0 || cap <= 0) {
            return -1;
        }
        return Math.min(bytesPerSecond / cap, 1.0d);
    }

    /**
     * <p>The bytes per second a byte-valued stat is carrying over the window the
     * page reports. The stat's value is a message size, so the window's total is
     * bytes and dividing it by the time that total covers is the rate.
     * <p>The window is what makes this accurate or not. {@code CoalesceStatsEvent}
     * derives the sidebar's {@code bw.sendBps} from the one-minute rate of
     * {@code transport.sendMessageSize} with this same division, and that window is
     * not a multiple of the 50s coalesce interval, so it holds one or two coalesced
     * samples and the figure swings by the timer's phase. This page reads the
     * ten-minute rate instead, whose window is always a whole multiple of that
     * interval.
     * <p>The window slides. A rate closes a window only when its period has elapsed
     * on its own grid, so the closed window on its own is up to a whole period stale
     * before anyone reads it - ten minutes of traffic the page never shows. The
     * counters for the window still filling hold everything accrued since then, so
     * the two together are the last ten minutes plus what has accumulated since,
     * over the time both of them cover: two windows at most when the coalescer is
     * keeping up, and never more than the coalesce interval behind the traffic.
     *
     * @param stat the stat, or null
     * @param period the window in ms
     * @param now the current time in ms, on the clock the rate was created with, so
     *            the span is measured against the stamps the rate wrote
     * @return the rate in bytes per second, 0 when the stat or window has no data
     */
    static double bytesPerSecond(RateStat stat, long period, long now) {
        if (stat == null) {
            return 0;
        }
        Rate rate = stat.getRate(period);
        if (rate == null) {
            return 0;
        }
        double bytes = rate.getLastTotalValue() + rate.getCurrentTotalValue();
        long span = measuredSpan(rate, now);
        if (bytes <= 0 || span <= 0) {
            return 0;
        }
        return bytes * 1000d / span;
    }

    /**
     * <p>How much time a rate's figures actually cover: the window that last closed,
     * plus the one still filling.
     * <p>A rate stamps its samples on its own period grid ({@code coalesceDueMs}), so
     * the closed window began one period before the last stamp and the filling window
     * runs from that stamp to now. Before the first coalesce the grid sits at the
     * rate's creation, and that is where the span starts: a router's first figure
     * then averages its whole life rather than a window it never had.
     *
     * @param rate the rate to measure
     * @param now the current time in ms, on the clock the rate was created with
     * @return the measured span in ms, two periods at most while the coalescer keeps
     *         up, never negative
     */
    static long measuredSpan(Rate rate, long now) {
        long start = Math.max(rate.getCreationDate(),
                              rate.getLastCoalesceDate() - rate.getPeriod());
        return Math.max(now - start, 0L);
    }

    /**
     * <p>The bytes a byte-valued stat has carried over the window the page reports:
     * the closed window and the one still filling, the same pair
     * {@link #bytesPerSecond} divides.
     *
     * @param stat the stat, or null
     * @param period the window in ms
     * @return the bytes measured, 0 when the stat has no data
     */
    static long periodBytes(RateStat stat, long period) {
        if (stat == null) {
            return 0;
        }
        Rate rate = stat.getRate(period);
        return rate != null ? (long) (rate.getLastTotalValue() + rate.getCurrentTotalValue()) : 0;
    }

    /**
     * <p>The events a count-valued stat has recorded over the window the page
     * reports: the closed window and the one still filling.
     *
     * @param stat the stat, or null
     * @param period the window in ms
     * @return the event count, 0 when the stat has no data
     */
    static long periodCount(RateStat stat, long period) {
        if (stat == null) {
            return 0;
        }
        Rate rate = stat.getRate(period);
        return rate != null ? rate.getLastEventCount() + rate.getCurrentEventCount() : 0;
    }

    /**
     * <p>The lifetime total a stat has carried, read from its longest window, which
     * is the one that has been accumulating longest.
     *
     * @param stat the stat, or null
     * @return the lifetime total, 0 when the stat has no data
     */
    static long lifetimeBytes(RateStat stat) {
        if (stat == null) {
            return 0;
        }
        long longest = 0;
        for (long period : stat.getPeriods()) {
            if (period > longest) {
                longest = period;
            }
        }
        Rate rate = stat.getRate(longest);
        return rate != null ? (long) rate.getLifetimeTotalValue() : 0;
    }

    /**
     * <p>The lifetime event count a stat has recorded.
     *
     * @param stat the stat, or null
     * @return the lifetime event count, 0 when the stat has no data
     */
    static long lifetimeCount(RateStat stat) {
        return stat != null ? stat.getLifetimeEventCount() : 0;
    }

    /**
     * <p>The per-sample rates behind a stat, oldest first, for a ring's history
     * strip. Each coalesced sample holds the bytes its window carried, so the
     * sample's rate is that total over the window length.
     *
     * @param stat the stat, or null
     * @param period the window the samples belong to, the same one the speed columns
     *               read, so the strip and the figures beside it cannot disagree
     * @param count the most samples to take
     * @return the rates in bytes per second, or null when fewer than two samples
     *         exist, which is not enough to draw a line
     */
    static double[] recentRates(RateStat stat, long period, int count) {
        if (stat == null) {
            return null;
        }
        Rate rate = stat.getRate(period);
        if (rate == null) {
            return null;
        }
        List<Rate.CoalescedSample> samples = rate.getRecentSamples(count);
        if (samples == null || samples.size() < 2) {
            return null;
        }
        double[] rv = new double[samples.size()];
        int i = 0;
        for (Rate.CoalescedSample sample : samples) {
            rv[i++] = sample.period > 0 ? sample.totalValue * 1000d / sample.period : 0;
        }
        return rv;
    }

    /**
     * <p>The label the page uses for one message kind. It follows the stat token
     * where the token is a word an operator knows, so a figure on the page and the
     * same figure in the stats file carry the same name. "Data" is the traffic-
     * carrying messages - our own and the blocks we carry for others, with the
     * delivery status messages that acknowledge them - not our traffic alone.
     *
     * @param kind one of {@link TransportImpl#MESSAGE_KINDS}
     * @return the label, never null
     */
    private String kindLabel(String kind) {
        switch (kind) {
            case TransportImpl.KIND_DATA: return _t("Data");
            case TransportImpl.KIND_BUILD: return _t("Tunnel builds");
            case TransportImpl.KIND_BUILD_REPLY: return _t("Build replies");
            case TransportImpl.KIND_NETDB: return _t("NetDB");
            default: return _t("Other");
        }
    }

    /**
     * <p>The sum of a destination's received and sent bytes, the sort key.
     *
     * @param row the {received, sent} pair
     * @return the combined total
     */
    private static long sum(long[] row) {
        return row[0] + row[1];
    }

    /**
     * <p>HTML-escape a string.
     *
     * @param s the text to escape, may be null
     * @return the escaped text, or an empty string for null
     */
    private static String esc(String s) {
        if (s == null) {
            return "";
        }
        StringBuilder buf = new StringBuilder(s.length() + 16);
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            switch (c) {
                case '&': buf.append("&amp;"); break;
                case '<': buf.append("&lt;"); break;
                case '>': buf.append("&gt;"); break;
                case '"': buf.append("&#34;"); break;
                case '\'': buf.append("&#39;"); break;
                default: buf.append(c);
            }
        }
        return buf.toString();
    }
}
