package net.i2p.router.web.helpers;

import java.util.Map;
import java.util.TreeMap;
import net.i2p.data.DataHelper;
import net.i2p.router.web.HelperBase;

/**
 * <p>Helper for searches.
 *
 * @since 0.9
 */
public class SearchHelper extends HelperBase {

    /**
     * <p>No query or engine chosen yet, and the engine map starts empty until
     * {@link #buildEngineMap()} parses the router property.
     */
    public SearchHelper() {}

    /** <p>Engine the search form submits to. */
    private String _engine;
    /** <p>Text being searched for. */
    private String _query;
    /** <p>The search engines, by name. */
    private Map<String, String> _engines = new TreeMap<>();

    /** <p>Separator between engines in the config property. */
    private static final char S = ',';
    /** <p>Search engines config property. */
    static final String PROP_ENGINES = "routerconsole.searchEngines";
    /** <p>Property naming the default search engine. */
    private static final String PROP_DEFAULT = "routerconsole.searchEngine";
    /** <p>Engine used when the property is unset. */
    private static final String DEFAULT = "shinobi.i2p";

    /** <p>Default search engine list. */
    static final String ENGINES_DEFAULT =
        // TODO: add a checkbox or dropdown to UI to choose default engine
        "ahmia.i2p"                + S +     "http://ahmia.i2p/search/?q=%s" + S +
        "i2pforum.i2p"             + S +     "http://i2pforum.i2p/search.php?keywords=%s" + S +
        "hackaday.i2p"             + S +     "http://hackaday.i2p/blog/?s=%s" + S +
        "isitup.i2p"               + S +     "http://isitup.i2p/api/check?sitename=%s" + S +
        "mojeek.i2p"               + S +     "http://mojeek.i2p/search?date=1&size=1&t=40&q=%s" + S +
        "newsnow.i2p"              + S +     "http://newsnow.i2p/?search=%s" + S +
        "notbob.i2p"               + S +     "http://notbob.i2p/cgi-bin/defcon.cgi?search=%s" + S +
        "pinterest"                + S +     "http://binternet.lostskunk-dnr.i2p/search.php?q=%s" + S +
        "psychonaut.i2p"           + S +     "http://psychonaut.i2p/w/index.php?search=%s&fulltext=Search" + S +
        "ramble.i2p"               + S +     "http://ramble.i2p/search?q=%s" + S +
        "slashdot.i2p"             + S +     "http://slashdot.i2p/index2.pl?fhfilter=%s" + S +
        "shinobi.i2p"              + S +     "http://shinobi.i2p/search?query=%s" + S +
        "shreddit.i2p/r/i2p"       + S +     "http://shreddit.i2p/r/i2p/search?q=%s&restrict_sr=on" + S +
        "teddit.i2p/r/i2p"         + S +     "http://teddit.i2p/r/i2p/search?q=%s&restrict_sr=on" + S +
        "tracker2.postman.i2p"     + S +     "http://tracker2.postman.i2p/?search=%s" + S +
        "tube.i2p"                 + S +     "http://tube.i2p/search?query=%s" + S +
        "wiki.i2p-projekt.i2p"     + S +     "http://wiki.i2p-projekt.i2p/wiki/index.php?search=%s" + S +
        "wikiless.i2p"             + S +     "http://wikiless.i2p/w/index.php?search=%s&fulltext=Search" + S +
        "wordnik.i2p"              + S +     "http://wordnik.i2p/words?myWord=%s" +
        "";

    /**
     * <p>Selects the search engine, saving a non-default choice as the new default.
     * <p>The name is only saved if the engine list holds it. It arrives as a query
     * parameter on a GET with no form and no nonce, so a cross-origin request can
     * supply any string, and writing that to router.config makes it a menu entry on
     * every later search page.
     *
     * @param s search engine name to select; a known, non-default value is saved as
     *          the new default
     */
    public void setEngine(String s) {
        _engine = s;
        if (s != null) {
            String dflt = _context.getProperty(PROP_DEFAULT, DEFAULT);
            buildEngineMap();
            if (shouldSaveDefault(s, dflt, _engines.containsKey(s))) {
                _context.router().saveConfig(PROP_DEFAULT, s);
            }
        }
    }

    /**
     * <p>Whether a requested engine is worth writing to the config: a name the
     * engine list actually holds, and not the one already saved.
     * <p>
     * Package-visible for testing.
     *
     * @param requested the engine a request asked for, may be null
     * @param current the engine the config holds as the default
     * @param known whether the engine list holds an engine by that name
     * @return whether the config is worth rewriting
     * @since 0.9.72+
     */
    static boolean shouldSaveDefault(String requested, String current, boolean known) {
        return requested != null && known && !requested.equals(current);
    }

    /**
     * <p>Stores the search string to hand to the selected engine.
     * @param s the search string to hand to the selected engine
     */
    public void setQuery(String s) {_query = s;}

    /** <p>The separator as a string, for splitting. */
    private static final String SS = Character.toString(S);

    /** <p>Reads the engine list from the config. */
    private void buildEngineMap() {
        String config = _context.getProperty(PROP_ENGINES, ENGINES_DEFAULT);
        String[] args = DataHelper.split(config, SS);
        for (int i = 0; i < args.length - 1; i += 2) {
            String name = args[i];
            String url = args[i+1];
            _engines.put(name, url);
        }
    }

    /**
     * <p>Builds the HTML select element listing configured engines, or a notice if none.
     * @return the select markup, or the "no engines" notice
     */
    public String getSelector() {
        buildEngineMap();
        if (_engines.isEmpty()) {return "<b>No search engines specified</b>";}
        String dflt = _context.getProperty(PROP_DEFAULT, DEFAULT);
        StringBuilder buf = new StringBuilder(1024);
        buf.append("<select name=\"engine\" title=\"").append(_t("Select search engine")).append("\">");
        for (String name : _engines.keySet()) {
            buf.append("<option value=\"").append(name).append('\"');
            if (name.equals(dflt)) {buf.append(SELECTED);}
            buf.append('>').append(name).append("</option>\n");
        }
        buf.append("</select>\n");
        return buf.toString();
    }

    /**
     * <p>Build and return the search URL for the current query.
     *
     * @return null on error
     */
    public String getURL() {
        if (_engine == null || _query == null) {return null;}
        _query = DataHelper.escapeHTML(_query).trim();
        if (_query.length() <= 0) {return null;}
        buildEngineMap();
        String url = _engines.get(_engine);
        if (url == null) {return null;}
        if (url.contains("%s")) {url = url.replace("%s", _query);}
        else {url += _query;}
        return url;
    }

}
