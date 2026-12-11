package net.i2p.router.web;

import java.text.DateFormat;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Date;
import java.util.List;
import net.i2p.I2PAppContext;
import net.i2p.app.ClientAppManager;
import net.i2p.data.DataHelper;
import net.i2p.router.news.NewsEntry;
import net.i2p.router.news.NewsManager;
import net.i2p.util.SystemVersion;

/**
 * <p>HTML-formatted full news entries.
 *
 * @since 0.9.23
 */
public class NewsFeedHelper extends HelperBase {
    /**
     * <p>Create the helper; the superclass constructor sets up the request context.
     */
    public NewsFeedHelper() {super();}

    /** <p>Index of the first item to show. */
    private int _start;
    /** <p>How many items to show. */
    private int _limit = 2;

    /**
     * <p>Less than or equal to zero means all.
     * @param limit less than or equal to zero means all
     */
    public void setLimit(int limit) {_limit = limit;}
    /**
     * <p>Starting index.
     * @param start the starting index
     */
    public void setStart(int start) {_start = start;}
    /**
     * <p>Get the formatted HTML entries.
     * @return non-null, "" if none
     */
    public String getEntries() {return getEntries(_context, _start, _limit, 0);}

    /**
     * <p>Get the formatted HTML entries.
     *
     * @param ctx the router context
     * @param start the starting index
     * @param max less than or equal to zero means all
     * @param ageLimit time before now, less than or equal to zero means all (after the first)
     * @return non-null, "" if none
     */
    static String getEntries(I2PAppContext ctx, int start, int max, long ageLimit) {
        if (max <= 0) {max = Integer.MAX_VALUE;}
        StringBuilder buf = new StringBuilder(512);
        List<NewsEntry> entries = Collections.emptyList();
        ClientAppManager cmgr = ctx.clientAppManager();
        if (cmgr != null) {
            NewsManager nmgr = (NewsManager) cmgr.getRegisteredApp(NewsManager.APP_NAME);
            if (nmgr != null) {
                entries = nmgr.getEntries();
                NewsEntry init = nmgr.getInitialNews();
                if (init != null &&
                    // crude check to see if it's already in there
                    (entries.size() != 1 || !DataHelper.eq(entries.get(0).title, init.title))) {
                    entries = new ArrayList<>(entries);
                    entries.add(init);
                }
            }
        }
        if (!entries.isEmpty()) {
            DateFormat fmt = DateFormat.getDateInstance(DateFormat.MEDIUM);
            // the router sets the JVM time zone to UTC but saves the original here so we can get it
            fmt.setTimeZone(SystemVersion.getSystemTimeZone(ctx));
            int i = 0;
            long now = ctx.clock().now();
            for (NewsEntry entry : entries) {
                if (i < start) {i++; continue;}
                if (i > start && entry.updated > 0 && ageLimit > 0 && entry.updated < now - ageLimit) {break;}
                buf.append("<div class=\"newsentry lazy\">\n<h3>");
                if (entry.updated > 0) {
                    Date date = new Date(entry.updated);
                    buf.append("<span class=\"newsDate\">").append(fmt.format(date).replace("-", " ")).append("</span> ");
                }
                if (entry.link != null) {
                    buf.append("<a href=\"").append(DataHelper.escapeHTML(entry.link)).append("\" target=_blank>");
                }
                buf.append(DataHelper.escapeHTML(entry.title));
                if (entry.link != null) {buf.append("</a>");}
                if (entry.authorName != null) {
                    buf.append(" <span class=\"newsAuthor\" title=\"Post author\"><i>")
                       .append(DataHelper.escapeHTML(entry.authorName)).append("</i></span>\n");
                }
                buf.append("</h3>\n<div class=\"newscontent\">\n")
                   .append(entry.content.replace("<a href", "<a target=_blank href").replace("target=_blank>", ">"))
                   .append("\n</div>\n</div>\n");
                if (++i >= start + max) {break;}
            }
        }
        return buf.toString();
    }

}
