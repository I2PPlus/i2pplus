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
public class ConfigNavHelper extends HelperBase {
    /**
     * <p>Construct a new ConfigNavHelper.
     */
    public ConfigNavHelper() {}

    /** <p>configX.jsp. */
    private static final String[] pages =
                                          {"", "net", "ui", "sidebar", "home", "service", "update", "tunnels",
                                           "clients", "peer", "keyring", "logging", "stats",
                                           "i2cp", "plugins", "webapps",  "reseed", "advanced", "family", "ban",
                                           "tuning"};

    /** <p>Translation keys for the tab titles. */
    private static final String[] titles =
                                          {_x("Bandwidth"), _x("Network"), _x("UI"), _x("Sidebar"), _x("Home Page"),
                                           _x("Service"), _x("Update"), _x("Tunnels"),
                                           _x("Clients"), _x("Peers"), _x("Keyring"), _x("Logging"), _x("Stats"),
                                           _x("I2CP"), _x("Plugins"), _x("Web Apps"),
                                           _x("Reseeding"), _x("Advanced"), _x("Router Family"), _x("Bans"),
                                           _x("Auto-Tuning") };

    /**
     * <p>A configuration tab entry with page name and display title.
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
     * <p>Comparator for sorting tabs alphabetically by title.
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
     * <p>Render the configuration navigation bar.
     *
     * @param requestURI the current request URI
     * @throws java.io.IOException if writing to the output fails
     */
    public void renderNavBar(String requestURI) throws IOException {
        StringBuilder buf = new StringBuilder(1024);
        buf.append("<link rel=stylesheet href=/themes/console/confignav.css>\n");
        List<Tab> tabs = new ArrayList<>(pages.length);
        boolean hidePlugins = !PluginStarter.pluginsEnabled(_context);
        for (int i = 0; i < pages.length; i++) {
            if (hidePlugins && pages[i].equals("plugins")) {continue;}
            tabs.add(new Tab(pages[i], _t(titles[i])));
        }
        Collections.sort(tabs, new TabComparator());
        for (int i = 0; i < tabs.size(); i++) {
            String page = "config" + tabs.get(i).page;
            String id = page;
            if (id.equals("config")) {id = "configbandwidth";}
            id = id.replace("config", "nav_");
            if (requestURI.endsWith(page) || requestURI.endsWith(page + ".jsp")) {// we are there
                buf.append("<span id=").append(id).append(" class=tab2>").append(tabs.get(i).title);
            } else {
                // we are not there, make a link
                buf.append("<span id=").append(id).append(" class=tab title=\"").append(tabs.get(i).title).append("\">");
                if (page.equals("configembed")) {page = "embed";}
                buf.append("<a href=\"").append(page).append("\">").append(tabs.get(i).title).append("</a>");
            }
            buf.append("</span>\n");
        }
        _out.append(buf);
    }

}
