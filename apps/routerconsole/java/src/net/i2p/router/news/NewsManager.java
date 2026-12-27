package net.i2p.router.news;

import static net.i2p.app.ClientAppState.*;

import java.io.File;
import java.io.FileInputStream;
import java.io.IOException;
import java.io.Reader;
import java.text.DateFormat;
import java.text.ParseException;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Date;
import java.util.List;
import net.i2p.I2PAppContext;
import net.i2p.app.ClientApp;
import net.i2p.app.ClientAppManager;
import net.i2p.app.ClientAppState;
import net.i2p.router.web.NewsHelper;
import net.i2p.util.FileUtil;
import net.i2p.util.Log;
import net.i2p.util.SystemVersion;
import net.i2p.util.TranslateReader;
import org.cybergarage.xml.Node;

/**
 * <p>Manages I2P router news entries with in-memory storage and disk persistence.
 * <p>
 * Maintains current news entries in memory while providing methods
 * to add new entries and persist them to disk storage. Handles
 * both initial welcome news and dynamic news feed updates with
 * proper sorting and deduplication logic.
 * <p>
 * Implements ClientApp interface for lifecycle management with state
 * tracking and notification capabilities. Supports legacy news.xml
 * format for backward compatibility alongside newer structured formats.
 *
 * @since 0.9.23
 */
public class NewsManager implements ClientApp {

    /** <p>The app context. */
    private final I2PAppContext _context;
    /** <p>The log for the news. */
    private final Log _log;
    /** <p>The manager registering the news app. */
    private final ClientAppManager _cmgr;
    /** <p>The state of the news client app. */
    private volatile ClientAppState _state = UNINITIALIZED;
    /** <p>The current news entries. */
    private List<NewsEntry> _currentNews;


    /**
     * <p>ClientApp name this manager registers under with the update manager.
     */
    public static final String APP_NAME = "news";
    /** <p>The bundle of the translated news strings. */
    private static final String BUNDLE_NAME = "net.i2p.router.news.messages";

    /**
     * <p>Create a news manager and mark it initialized; no news is fetched until
     * the client app is started.
     *
     * @param ctx the application context supplying the log manager and config
     * @param listener the client app manager to notify when a new news bundle arrives
     * @param args unused; the only caller passes null, since news is read from the
     *             news file in the feed directory rather than supplied as an argument
     */
    public NewsManager(I2PAppContext ctx, ClientAppManager listener, String[] args) {
        _context = ctx;
        _cmgr = listener;
        _log = ctx.logManager().getLog(NewsManager.class);
        _state = INITIALIZED;
    }

    /**
     * <p>Return the current news entries, loading them from disk on first call.
     *
     * @return non-null, sorted by updated date, newest first
     */
    public synchronized List<NewsEntry> getEntries() {
        if (!_currentNews.isEmpty()) {return new ArrayList<>(_currentNews);}
        if (_log.shouldWarn()) {_log.warn("No real XML, falling back to news.xml");} // load old news.xml
        List<NewsEntry> rv = parseOldNews();
        if (!rv.isEmpty()) {
            _currentNews = rv;
            // Don't save to disk as we don't have the UUIDs so they will be dups ??
            return rv;
        }
        // Load and translate initialnews - we don't save it to _currentNews, as lang may change
        if (_log.shouldWarn()) {_log.warn("No news.xml found -> Falling back to bundled news");}
        return parseInitialNews();
    }

    /**
     * <p>Store each entry.
     * Old entries are always overwritten, as they may change even without the updated date changing.
     * Does NOT update the NewsEntry list.
     *
     * @param entries each one should be "entry" at the root
     * @return true if any new entry was written (not if changed)
     */
    public synchronized boolean storeEntries(List<Node> entries) {
        return PersistNews.store(_context, entries);
    }

    /**
     * <p>Add or replace each entry in the list.
     * Does NOT store them to disk.
     *
     * @param entries the entries to add or replace, matched against existing entries
     *                by id, or by title for entries parsed from the old news.xml
     */
    public synchronized void addEntries(List<NewsEntry> entries) {
        for (NewsEntry e : entries) {
            String id = e.id;
            if (id == null) {continue;}
            String title = e.title;
            boolean found = false;
            for (int i = 0; i < _currentNews.size(); i++) {
                NewsEntry old = _currentNews.get(i);
                // Try to prevent dups with those created from old news.xml, where the UUID is the title
                if (id.equals(old.id) || (title != null && title.equals(old.id))) {
                    _currentNews.set(i, e);
                    found = true;
                    break;
                }
            }
            if (!found) {_currentNews.add(e);}
        }
        Collections.sort(_currentNews);
    }

    /**
     * <p>ClientApp interface method. Loads the persisted news, sets the state to
     * running, and registers for state change notifications.
     */
    @Override
    public synchronized void startup() {
        changeState(STARTING);
        _currentNews = PersistNews.load(_context);
        if (_log.shouldInfo()) {_log.info("Initialized News Manager with " + _currentNews.size() + " entries");}
        changeState(RUNNING);
        if (_cmgr != null) {_cmgr.register(this);}
    }

    /**
     * <p>ClientApp interface.
     * @param args unused; the {@link ClientApp} contract allows stopArgs from
     * {@code clients.config}, but shutdown only sets the state to STOPPED
     */
    @Override
    public synchronized void shutdown(String[] args) {changeState(STOPPED);}
    /**
     * <p>Current app state.
     *
     * @return the current {@link ClientAppState}, {@code INITIALIZED} once
     * constructed and {@code STARTING}, {@code RUNNING} or
     * {@code STOPPED} thereafter
     */
    @Override
    public ClientAppState getState() {return _state;}
    /**
     * <p>The app's internal name.
     *
     * @return the app name {@code news}, the key this app is registered under
     */
    @Override
    public String getName() {return APP_NAME;}
    /**
     * <p>The app's display name.
     *
     * @return the display name
     */
    @Override
    public String getDisplayName() {return "News Manager";}

    /**
     * <p>Changes the state of the client app.
     *
     * @param state the new state
     */
    private synchronized void changeState(ClientAppState state) {
        _state = state;
        if (_cmgr != null) {_cmgr.notify(this, state, null, null);}
    }

    /**
     * <p>Reads the news saved by a previous run.
     *
     * @return the saved entries
     */
    private List<NewsEntry> parseOldNews() {
        File file = NewsHelper.newsFile(_context);
        String newsContent = FileUtil.readTextFile(file.toString(), -1, true);
        if (newsContent == null || newsContent.isEmpty()) {return Collections.emptyList();}
        return parseNews(newsContent, false);
    }

    /**
     * <p>The initial (Welcome to I2P) news.
     *
     * @return entry with first-installed date stamp, or null
     * @since 0.9.28
     */
    public NewsEntry getInitialNews() {
        List<NewsEntry> list = parseInitialNews();
        if (list.isEmpty()) {return null;}
        NewsEntry rv = list.get(0);
        long installed = _context.getProperty("router.firstInstalled", 0L);
        if (installed > 0) {rv.updated = installed;}
        return rv;
    }

    /**
     * <p>Reads the news shipped with the router.
     *
     * @return the built-in entries
     */
    private List<NewsEntry> parseInitialNews() {
        File file = new File(_context.getBaseDir(), "docs/initialNews/initialNews.xml");
        Reader reader = null;
        try {
            char[] buf = new char[512];
            StringBuilder out = new StringBuilder(2048);
            reader = new TranslateReader(_context, BUNDLE_NAME, new FileInputStream(file));
            int len;
            while((len = reader.read(buf)) > 0) {out.append(buf, 0, len);}
            List<NewsEntry> rv = parseNews(out.toString(), true);
            if (!rv.isEmpty()) {rv.get(0).updated = _context.clock().now();}
            else if (_log.shouldWarn()) {_log.warn("Failed to load " + file);}
            return rv;
        } catch (IOException ioe) {
            if (_log.shouldWarn())
                _log.warn("Reading the initial news file failed -> Starting with no news entries" +
                          "\n* File: " + file + Log.errorWords(ioe));
            return Collections.emptyList();
        } finally {
            try {
                if (reader != null) {reader.close();}
            } catch (IOException foo) { /* ignored */ }
        }
    }

    /**
     * <p>Used for initialNews.xml and news.xml.
     *
     * @param newsContent the raw news file contents to scan for headings
     * @param addMissingDiv true for initialNews, false for news.xml
     * @return the news entries found in document order, empty if no headings
     */
    private List<NewsEntry> parseNews(String newsContent, boolean addMissingDiv) {
        List<NewsEntry> rv = new ArrayList<>();
        // Parse news content for headings.
        boolean foundEntry = false;
        int start = newsContent.indexOf("<h3>");
        while (start >= 0) {
            NewsEntry entry = new NewsEntry();
            // Add offset to start:
            // 4 - gets rid of <h3>
            // 16 - gets rid of the date as well (assuming form "<h3>yyyy-mm-dd: Foobarbaz...")
            // Don't truncate the "congratulations" in initial news
            if (newsContent.length() > start + 16 &&
                newsContent.substring(start + 4, start + 6).equals("20") &&
                newsContent.substring(start + 14, start + 16).equals(": ")) {
                // initialNews.xml, or old news.xml from server
                entry.updated = RFC3339Date.parse3339Date(newsContent.substring(start + 4, start + 14));
                newsContent = newsContent.substring(start+16);
            } else {
                newsContent = newsContent.substring(start+4);
                int colon = newsContent.indexOf(": ");
                if (colon > 0 && colon <= 10) {
                    //  Parse the format we wrote it out in, in NewsFetcher.outputOldNewsXML()
                    //  Doesn't work if the date has a : in it, but SHORT and MEDIUM hopefully do not
                    //  Was originally SHORT, switched to MEDIUM in 0.9.43
                    DateFormat fmt = DateFormat.getDateInstance(DateFormat.MEDIUM);
                    // the router sets the JVM time zone to UTC but saves the original here so we can get it
                    fmt.setTimeZone(SystemVersion.getSystemTimeZone(_context));
                    try {
                        Date date = fmt.parse(newsContent.substring(0, colon));
                        entry.updated = date.getTime();
                    } catch (ParseException pe) {
                        // try SHORT
                        try {
                            fmt = DateFormat.getDateInstance(DateFormat.SHORT);
                            fmt.setTimeZone(SystemVersion.getSystemTimeZone(_context));
                            Date date = fmt.parse(newsContent.substring(0, colon));
                            entry.updated = date.getTime();
                        } catch (ParseException pe2) { /* ignored */ } // can't find date, will be zero
                    }
                    newsContent = newsContent.substring(colon + 2);
                }
            }
            int end = newsContent.indexOf("</h3>");
            if (end >= 0) {
                String heading = newsContent.substring(0, end);
                entry.title = heading;
                // use title as UUID
                entry.id = heading;
                newsContent = newsContent.substring(end + 5);
                end = newsContent.indexOf("<h3>");
                if (end > 0) {entry.content = newsContent.substring(0, end);}
                else {entry.content = newsContent;}
                // initialNews.xml has the <div> before the <h3>, not after, so we lose it...
                // add it back.
                if (addMissingDiv) {entry.content = "<div>\n" + entry.content;}
                rv.add(entry);
                start = end;
            }
        }
        Collections.sort(rv);
        return rv;
    }

}
