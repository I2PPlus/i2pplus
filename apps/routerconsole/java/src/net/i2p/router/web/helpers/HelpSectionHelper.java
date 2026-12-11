package net.i2p.router.web.helpers;

import java.io.IOException;
import java.text.Collator;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.List;
import java.util.Locale;
import net.i2p.router.web.HelperBase;
import net.i2p.router.web.Messages;
import net.i2p.router.web.PluginStarter;

/**
 * <p>Render the configuration menu at the top of all the config pages.
 * refactored from confignav.jsp to reduce size and make translation easier.
 */
public class HelpSectionHelper extends HelperBase {

    /**
     * <p>Create the helper; the superclass constructor sets up the request context.
     */
    public HelpSectionHelper() { super(); }

    /** <p>help-X.jsp. */
    private static final String[] pages =
                                          {"", "configuration", "sidebar", "reseeding", "advancedsettings",
                                           "faq", "reachability", "reseed", "jsonrpc", "legal" };

    /** <p>Translation keys for the tab titles. */
    private static final String[] titles =
                                          {_x("Overview"),
                                           _x("Configuration"),
                                           _x("Sidebar"),
                                           _x("Reseeding"),
                                           _x("FAQ"),
                                           _x("JSON-RPC API") };

    /**
     * <p>One help tab.
     *
     * @since 0.9.19
     */
    private static class Tab {
        /** <p>Page the tab links to. */
        public final String page;
        /** <p>Title shown on the tab. */
        public final String title;
        /**
         * <p>Names one navigation tab.
         *
         * @param p page the tab links to
         * @param t title shown on the tab
         */
        public Tab(String p, String t) {
            page = p; title = t;
        }
    }

    /**
     * <p>Sorts help tabs by localized title.
     *
     * @since 0.9.19
     */
    private class TabComparator implements Comparator<Tab> {
         /** <p>Fixed id, the comparator is never serialized across versions. */
         private static final long serialVersionUID = 1L;
         /** <p>Orders titles by locale collation. */
         private final Collator coll;

         /** <p>Creates the comparator with the default locale. */
         public TabComparator() {
             super();
             coll = Collator.getInstance(new Locale(Messages.getLanguage(_context)));
         }

         @Override
         public int compare(Tab l, Tab r) {
             return coll.compare(l.title, r.title);
        }
    }

    /**
     * <p>Render the help navigation bar.
     *
     * @param requestURI the current request URI
     * @throws IOException if rendering fails
     */
    public void renderNavBar(String requestURI) throws IOException {
        if (_context == null) { return; }
        StringBuilder buf = new StringBuilder(1024);
        int numTabs = Math.min(pages.length, titles.length);
        List<Tab> tabs = new ArrayList<>(numTabs);
        for (int i = 0; i < numTabs; i++) {tabs.add(new Tab(pages[i], _t(titles[i])));}
        Collections.sort(tabs, new TabComparator());
        for (int i = 0; i < tabs.size(); i++) {
            String page = "help-" + tabs.get(i).page;
            if (requestURI.endsWith(page) || requestURI.endsWith(page + ".jsp")) {
                buf.append("<span class=tab2>").append(tabs.get(i).title); // we are there
            } else { // we are not there, make a link
                buf.append("<span class=tab>").append("<a href=\"").append(page).append("\">")
                   .append(tabs.get(i).title).append("</a>");
            }
            buf.append("</span>\n");
        }
        _out.append(buf);
    }

}
