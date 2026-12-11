package net.i2p.router.web.helpers;

import java.io.IOException;
import java.io.Writer;
import java.text.Collator;
import java.text.DecimalFormat;
import java.util.Arrays;
import java.util.Comparator;
import java.util.HashMap;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.SortedSet;
import java.util.TreeMap;
import net.i2p.data.DataHelper;
import net.i2p.router.RouterContext;
import net.i2p.router.web.Messages;
import net.i2p.stat.Frequency;
import net.i2p.stat.FrequencyStat;
import net.i2p.stat.Rate;
import net.i2p.stat.RateStat;

/**
 * <p>Dump the stats to the web admin interface.
 */
public class StatsGenerator {
    /** <p>The router whose stats are written. */
    private final RouterContext _context;

    /**
     * <p>Hold the router context whose StatManager supplies the stats.
     *
     * @param context the router context whose StatManager supplies the stats
     */
    public StatsGenerator(RouterContext context) {_context = context;}

    /**
     * <p>Generate CSV export of all stats (optionally filtered by name).
     *
     * @param out where the CSV text is written and flushed
     * @param filter optional case-insensitive stat name substring, null or empty
     *               for every stat
     * @throws IOException if the writer fails partway through the export
     * @since 0.9.70+
     */
    public void generateCSV(Writer out, String filter) throws IOException {
        StringBuilder buf = new StringBuilder(512);
        boolean hasFilter = filter != null && !filter.isEmpty();
        String lcFilter = hasFilter ? lowerFilter(filter) : null;
        buf.append("group,stat,type,period,description,average_value,last_event_count,lifetime_events\n");
        out.write(buf.toString());
        buf.setLength(0);
        Map<String, SortedSet<String>> groups = new TreeMap<>(new AlphaComparator());
        groups.putAll(_context.statManager().getStatsByGroup());
        for (Map.Entry<String, SortedSet<String>> entry : groups.entrySet()) {
            String group = entry.getKey();
            for (String stat : entry.getValue()) {
                if (hasFilter && !matchesFilter(stat, lcFilter)) continue;
                if (_context.statManager().isFrequency(stat)) {
                    FrequencyStat freq = _context.statManager().getFrequency(stat);
                    if (freq == null) continue;
                    String d = freq.getDescription();
                    if (d.isEmpty()) d = " ";
                    // escape quotes in description
                    d = d.replace("\"", "\"\"");
                    buf.append(group).append(',')
                       .append(stat).append(",frequency,0,\"")
                       .append(d).append("\",")
                       .append(freq.getEventCount() > 0 ? freq.getFrequency() : 0).append(',')
                       .append(0).append(',')
                       .append(freq.getEventCount()).append('\n');
                } else {
                    RateStat rate = _context.statManager().getRate(stat);
                    if (rate == null) continue;
                    String d = rate.getDescription();
                    if (d.isEmpty()) d = " ";
                    d = d.replace("\"", "\"\"");
                    long[] periods = rate.getPeriods();
                    Arrays.sort(periods);
                    if (periods.length == 0) {
                        buf.append(group).append(',')
                           .append(stat).append(",rate,0,\"")
                           .append(d).append("\",0,0,")
                           .append(rate.getLifetimeEventCount()).append('\n');
                    } else {
                        for (int i = 0; i < periods.length; i++) {
                            Rate curRate = rate.getRate(periods[i]);
                            if (curRate.getLastCoalesceDate() <= curRate.getCreationDate()) continue;
                            buf.append(group).append(',')
                               .append(stat).append(",rate,")
                               .append(periods[i]).append(",\"")
                               .append(d).append("\",")
                               .append(curRate.getAverageValue()).append(',')
                               .append((int) curRate.getLastEventCount()).append(',')
                               .append(rate.getLifetimeEventCount()).append('\n');
                            if (buf.length() > 4096) {
                                out.write(buf.toString());
                                buf.setLength(0);
                            }
                        }
                    }
                }
            }
        }
        out.write(buf.toString());
        out.flush();
    }

    /**
     * <p>Render the stats page as HTML.
     * @param out where the HTML is written
     * @param showAll true to include the saturation and per-period extremes that
     *                are hidden in the default view
     * @param filter optional stat name substring filter (case-insensitive), null for all
     * @throws IOException if the writer fails partway through the page
     * @since 0.9.70+
     */
    public void generateStatsPage(Writer out, boolean showAll, String filter) throws IOException {
        StringBuilder buf = new StringBuilder(16*1024);
        boolean hasFilter = filter != null && !filter.isEmpty();
        String lcFilter = hasFilter ? lowerFilter(filter) : null;

        buf.append("<div class=\"confignav\">");

        Map<String, SortedSet<String>> unsorted = _context.statManager().getStatsByGroup();
        Map<String, Set<String>> groups = new TreeMap<>(new AlphaComparator());
        groups.putAll(unsorted);

        // Tab labels — filter groups to only show tabs with matching stats
        for (Map.Entry<String, Set<String>> entry : groups.entrySet()) {
            if (hasFilter) {
                boolean anyMatch = false;
                for (String stat : entry.getValue()) {
                    if (matchesFilter(stat, lcFilter)) {anyMatch = true; break;}
                }
                if (!anyMatch) continue;
            }
            String g = entry.getKey();
            String gid = elementId(g);
            buf.append("<label class=\"togglestat tab\" id=\"")
               .append(gid)
               .append("\" for=\"toggle_")
               .append(gid)
               .append("\">").append(_t(g)).append("</label>");
            out.append(buf);
            buf.setLength(0);
        }
        buf.append("</div>");
        buf.append("<p id=gatherstats>");
        buf.append(_t("Statistics gathered during this router's uptime")).append(" (");
        long uptime = _context.router().getUptime();
        buf.append(DataHelper.formatDuration2(uptime));
        buf.append(").  ").append( _t("The data gathered is quantized over a 1 minute period, so should just be used as an estimate."));
        buf.append(' ').append( _t("These statistics are primarily used for development and debugging."));
        buf.append(' ').append("<a href=/configstats>[").append(_t("Configure")).append("]</a>");
        buf.append("</p>");
        buf.append("<div id=statsWrap>\n");
        out.append(buf);
        buf.setLength(0);

        for (Map.Entry<String, Set<String>> entry : groups.entrySet()) {
            String group = entry.getKey();
            Set<String> stats = entry.getValue();
            // When filtering, skip groups with no matching stats
            if (hasFilter) {
                boolean anyMatch = false;
                for (String stat : stats) {
                    if (matchesFilter(stat, lcFilter)) {anyMatch = true; break;}
                }
                if (!anyMatch) continue;
            }
            buf.append("<input name=statgroup type=radio class=toggle_input id=\"toggle_")
               .append(elementId(group)).append("\"");
            if (group.equals("Router")) {buf.append(" checked");}
            buf.append(" hidden>\n");
            buf.append("<h3>").append(group).append("</h3>\n");
            buf.append("<ul class=statlist>");
            out.append(buf);
            buf.setLength(0);
            for (String stat : stats) {
                if (hasFilter && !matchesFilter(stat, lcFilter)) continue;
                buf.append("<li class=statsName id=\"").append(elementId(stat))
                   .append("\"><b>").append(stat).append("</b> ");
                if (_context.statManager().isFrequency(stat)) {renderFrequency(stat, buf);}
                else {renderRate(stat, buf, showAll);}
                out.append(buf);
                buf.setLength(0);
            }
            out.write("</ul><br>\n");
        }
        out.write("</div>");
        out.flush();
    }

    /**
     * <p>Writes one frequency statistic.
     *
     * @param name the stat's name
     * @param buf where the text is written
     */
    private void renderFrequency(String name, StringBuilder buf) {
        FrequencyStat freq = _context.statManager().getFrequency(name);
        if (freq == null) {return;}
        buf.append("<i>");
        buf.append(freq.getDescription());
        buf.append("</i><br>");
        if (freq.getEventCount() <= 0) {
            buf.append("<ul><li class=noevents>").append(_t("No lifetime events")).append("</li></ul>\n");
            return;
        }
        long uptime = _context.router().getUptime();
        long[] periods = freq.getPeriods();
        Arrays.sort(periods);
        buf.append("<ul>");
        for (int i = 0; i < periods.length; i++) {
            if (periods[i] > uptime) {break;}
            buf.append("<li>");
            renderPeriod(buf, periods[i], _t("frequency"));
            Frequency curFreq = freq.getFrequency(periods[i]);
            buf.append(DataHelper.formatDuration2(Math.round(curFreq.getAverageInterval())));
            buf.append(" &bullet; <span class=nowrap>").append(_t("Rolling average events per period"))
               .append(": <span class=statvalue>").append(num(curFreq.getAverageEventsPerPeriod())).append("</span> &bullet; ")
               .append("</span> <span class=nowrap>").append(_t("Highest events per period")).append(": <span class=statvalue>")
               .append(num(curFreq.getMaxAverageEventsPerPeriod()))
               .append("</span></span> <span class=bullet>&bullet;</span> <br><span class=nowrap><span class=statvalue>")
               .append(_t("Lifetime average events per period")).append(": ")
               .append(num(curFreq.getStrictAverageEventsPerPeriod()))
               .append("</span></span></li>\n");
        }
        // Display the strict average
        buf.append("<li><b>").append(_t("Lifetime average frequency")).append(":</b> <span class=statvalue>")
           .append(DataHelper.formatDuration2(freq.getFrequency())).append("</span> (")
           .append(ngettext("{0} event", "{0} events", (int) freq.getEventCount()))
           .append(")</li></ul><br>\n");
    }

    /**
     * <p>Writes one rate statistic.
     *
     * @param name the stat's name
     * @param buf where the text is written
     * @param showAll true to write every time period
     */
    private void renderRate(String name, StringBuilder buf, boolean showAll) {
        RateStat rate = _context.statManager().getRate(name);
        if (rate == null) {return;}
        String d = rate.getDescription();
        if (! "".equals(d)) {buf.append("<span class=statsLongName><i>").append(d).append("</i></span><br>");}
        if (rate.getLifetimeEventCount() <= 0) {
            buf.append("<ul><li class=noevents>").append(_t("No lifetime events")).append("</li></ul>\n");
            return;
        }
        long now = _context.clock().now();
        long[] periods = rate.getPeriods();
        Arrays.sort(periods);
        buf.append("<ul>");
        for (int i = 0; i < periods.length; i++) {
            Rate curRate = rate.getRate(periods[i]);
            if (curRate.getLastCoalesceDate() <= curRate.getCreationDate())
                break;
            buf.append("<li>");
            renderPeriod(buf, periods[i], _t("rate"));
            if (curRate.getLastEventCount() > 0) {
                buf.append("<span class=nowrap>").append(_t("Average")).append(": <span class=statvalue>")
                   .append(num(curRate.getAverageValue())).append("</span> &bullet; ").append(_t("Highest average"))
                   .append(": <span class=statvalue>").append(num(curRate.getExtremeAverageValue())).append("</span>");

                if (showAll) {
                    buf.append(" &bullet; ").append(_t("Highest total in a period")).append(": <span class=statvalue>")
                       .append(num(curRate.getExtremeTotalValue())).append("</span>");
                }
                buf.append("</span>");

                // Saturation stats, which nobody understands, even when it isn't meaningless
                // Don't bother to translate
                if (showAll && curRate.getLifetimeTotalEventTime() > 0) {
                    buf.append(" <br><span class=nowrap>").append("Saturation: <span class=statvalue>")
                       .append(pct(curRate.getLastEventSaturation()))
                       .append("</span> &bullet; Saturated limit: <span class=statvalue>")
                       .append(num(curRate.getLastSaturationLimit()))
                       .append("</span> &bullet; Peak saturation: <span class=statvalue>")
                       .append(pct(curRate.getExtremeEventSaturation()))
                       .append("</span> &bullet; Peak saturated limit: <span class=statvalue>")
                       .append(num(curRate.getExtremeSaturationLimit()))
                       .append("</span></span>");
                }

            long numPeriods = curRate.getLifetimePeriods();
            if (numPeriods > 0) {
                double avgFrequency = curRate.getLifetimeEventCount() / (double)numPeriods;
                buf.append(" &bullet; ").append(_t("Average event count")).append(": <span class=statvalue>")
                   .append(num(avgFrequency)).append("</span><br><span class=nowrap>")
                   .append(_t("Events in peak period")).append(": <span class=statvalue>")
                   .append(curRate.getExtremeEventCount()) // Not really the highest event count, but the event count during period with highest total value.
                   .append("</span> &bullet; ");
                } else {buf.append("</span>");}

                buf.append(_t("Events in this period"))
                   .append(" (").append(_t("ended {0} ago", DataHelper.formatDuration2(now - curRate.getLastCoalesceDate()))).append("): ")
                   .append("<span class=statvalue>").append((int)curRate.getLastEventCount()).append("</span>").append("</span>");
            } else {buf.append(" <i>").append(_t("No events")).append(" </i>");}

            if (curRate.getSummaryListener() != null) {
                String encName = GraphHelper.urlStatName(name);
                buf.append("<br><span class=statsViewGraphs><a class=graphstat href=\"graph?stat=")
                   .append(encName)
                   .append('.').append(periods[i]).append("&amp;w=600&amp;h=200\">")
                   .append(_t("Graph Data")).append("</a> ")
                   .append(" <a class=graphstat href=\"graph?stat=").append(encName)
                   .append('.').append(periods[i])
                   .append("&amp;w=600&amp;h=200&amp;showEvents=true\">")
                   .append(_t("Graph Event Count")).append("</a> ")
                   .append(" <a class=graphstat href=\"/viewstat.jsp?stat=").append(encName)
                   .append("&amp;period=").append(periods[i])
                   .append("&amp;format=xml\" download=\"graphdata_").append(downloadName(name))
                   .append(".xml\">")
                   .append(_t("Export Data as XML")).append("</a>").append("</span>");
            }
            buf.append("</li>\n");
        }
        // Display the strict average
        buf.append("<li><b>").append(_t("Lifetime average value").replace(" value", "")).append(":</b> <span class=statvalue>")
           .append(num(rate.getLifetimeAverageValue())).append("</span> (")
           .append(ngettext("1 event", "{0} events", (int) rate.getLifetimeEventCount()))
           .append(")<br></li></ul><br>\n");
    }

    /**
     * <p>Writes one period column of a rate table.
     *
     * @param buf where the text is written
     * @param period the period length, in ms
     * @param name the stat's name
     */
    private static void renderPeriod(StringBuilder buf, long period, String name) {
        buf.append("<b>").append(DataHelper.formatDuration2(period)).append(" ").append(name).append(":</b> ");
    }

    /**
     * <p>The download filename offered for a stat's XML export.
     *
     * <p>Stat names carry dots, spaces and, for a per-tunnel stat, brackets around a
     * user-supplied nickname, all of which landed in the download attribute verbatim,
     * so a nickname holding a double quote closed the attribute early. Dots and
     * spaces become underscores and anything HTML-significant is escaped; a plain
     * name such as {@code bw.sendRate} still reads {@code graphdata_bw_sendRate.xml}.
     *
     * @param name the stat name as registered
     * @return a filename safe inside a quoted HTML attribute
     * @since 0.9.72+
     */
    static String downloadName(String name) {
        return DataHelper.escapeHTML(name.replace('.', '_').replace(' ', '_'));
    }

    /**
     * <p>The DOM id for a stat or stat-group name, as written into the id and for
     * attributes of the stats pages.
     *
     * <p>Spaces become underscores and the brackets around a per-tunnel nickname
     * are dropped - the form the page's label/for pairing is built in - and the
     * result is then escaped, so a name holding a quote cannot close the
     * attribute it is written into. Both halves of a label/for pair go through
     * this method, so the escaping cannot pull them apart. A plain name such as
     * {@code router.fastPeers} comes back unchanged; {@code [skank.i2p] InBps}
     * becomes {@code skank.i2p_InBps}.
     *
     * @param name the stat or group name as registered, not null
     * @return the text to write inside a quoted id or for attribute
     * @since 0.9.72+
     */
    static String elementId(String name) {
        return DataHelper.escapeHTML(name.replace(" ", "_").replace("[", "").replace("]", ""));
    }

    /**
     * <p>The stats filter as it is compared: folded to lower case ASCII.
     *
     * <p>Stat names are ASCII, and so is the text typed into the filter box, so
     * the fold names a locale instead of following the machine's. Under a
     * Turkish default locale an upper-case I folds to a dotless ı, and a filter
     * of "JobQueue" or "InstallationID" then matches no stat at all - the page
     * comes back empty rather than wrong.
     *
     * @param filter the filter as typed, not null or empty
     * @return the text every stat name is compared against
     * @since 0.9.72+
     */
    static String lowerFilter(String filter) {
        return filter.toLowerCase(Locale.US);
    }

    /**
     * <p>Does this stat name contain the filter, ignoring case? Both sides are
     * folded, so a name registered in upper case and a filter typed in lower
     * case still find each other.
     *
     * @param stat the stat name as registered
     * @param lcFilter the filter from {@link #lowerFilter(String)}
     * @return true if the stat is kept by the filter
     * @since 0.9.72+
     */
    static boolean matchesFilter(String stat, String lcFilter) {
        return stat.toLowerCase(Locale.US).contains(lcFilter);
    }

    /** <p>Formatter for plain numbers. */
    private static final ThreadLocal<DecimalFormat> _fmt = ThreadLocal.withInitial(() -> new DecimalFormat("###,##0.0##"));
    /**
     * <p>Formats a plain number.
     *
     * @param num the value to format
     * @return the text to show
     */
    private static final String num(double num) {
        // The formatter is ThreadLocal for exactly this reason: the instance
        // is shared by formats on this request thread and no other, so it is
        // kept and reused instead of constructed per number.
        return _fmt.get().format(num);
    }

    /** <p>Formatter for percentages. */
    private static final ThreadLocal<DecimalFormat> _pct = ThreadLocal.withInitial(() -> new DecimalFormat("#0.00%"));
    /**
     * <p>Formats a percentage.
     *
     * @param num the value to format
     * @return the text to show
     */
    private static final String pct(double num) {
        // ThreadLocal formatter, shared by this thread only: keep it, as for
        // num().
        return _pct.get().format(num);
    }

    /**
     * <p>The collator for group-name ordering. A Collator is not thread-safe, so
     * it is kept per thread; building one per comparison (the old code)
     * constructed a RuleBasedCollator on every TreeMap comparison.
     */
    private static final ThreadLocal<Collator> _collator = ThreadLocal.withInitial(() -> Collator.getInstance(Locale.getDefault(Locale.Category.FORMAT)));

    /**
     * <p>Translated sort
     * Inner class, can't be Serializable.
     * @since 0.9.3
     */
    private class AlphaComparator implements Comparator<String> {
        /** <p>Orders stat names alphabetically. */
        private AlphaComparator() {}
        /** <p>Translated names, one per compared group name. */
        private final Map<String, String> _translated = new HashMap<>();

        /**
         * <p>Order the router sections first, then the translated section names.
         */
        @Override
        public int compare(String lhs, String rhs) {
            // put the Router sections at the top of the page (compare raw keys, not translated)
            boolean lrouter = lhs.equals("Router");
            boolean rrouter = rhs.equals("Router");
            if (lrouter && !rrouter) {return -1;}
            if (rrouter && !lrouter) {return 1;}
            lrouter = lhs.startsWith("Router");
            rrouter = rhs.startsWith("Router");
            if (lrouter && !rrouter) {return -1;}
            if (rrouter && !lrouter) {return 1;}

            return _collator.get().compare(translated(lhs), translated(rhs));
        }

        /**
         * <p>The translated name for a group, cached so the sort translates
         * each name once instead of on every comparison.
         *
         * @param name the raw group name
         * @return the translated group name
         */
        private String translated(String name) {
            String rv = _translated.get(name);
            if (rv == null) {
                rv = _t(name);
                _translated.put(name, rv);
            }
            return rv;
        }
    }

    /**
     * <p>Translate a string.
     *
     * @param s the string to look up in the console bundle
     * @return the translation, or s itself when there is none
     */
    private String _t(String s) {return Messages.getString(s, _context);}

    /**
     * <p>Translate a string carrying one parameter.
     *
     * @param s the string to look up, with {0} where the parameter goes
     * @param o the parameter substituted for {0}, not itself translated
     * @return the translated string with {0} replaced
     */
    private String _t(String s, Object o) {return Messages.getString(s, o, _context);}

    /**
     * <p>Translate a string whose form depends on a count (ngettext).
     *
     * @param s the singular English text, also the lookup key
     * @param p the plural English text
     * @param n the count deciding which form is used
     * @return the translated form for that count
     */
    private String ngettext(String s, String p, int n) {return Messages.getString(n, s, p, _context);}

}
