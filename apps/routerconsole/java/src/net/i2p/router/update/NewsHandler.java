package net.i2p.router.update;

import static net.i2p.update.UpdateMethod.*;
import static net.i2p.update.UpdateType.*;

import gnu.getopt.Getopt;
import java.io.File;
import java.net.URI;
import java.net.URISyntaxException;
import java.util.ArrayList;
import java.util.List;
import net.i2p.I2PAppContext;
import net.i2p.crypto.SU3File;
import net.i2p.router.RouterContext;
import net.i2p.router.web.ConfigUpdateHelper;
import net.i2p.update.*;
import net.i2p.util.EepGet;

/**
 * <p>Task to periodically look for updates to the news.xml, and to keep
 * track of whether that has an announcement for a new version.
 * <p>
 * Overrides UpdateRunner for convenience, this is not an Updater.
 *
 * @since 0.9.4 moved from {@link NewsFetcher}, public since 0.9.57 for CLI only
 */
public class NewsHandler extends UpdateHandler implements Checker {

    /** <p>Fallback news feed URL for SU3 updates. */
    private static final String DEFAULT_BACKUP_NEWS_URL_SU3 = "http://dn3tvalnjz432qkqsvpfdqrwpqkw3ye4n4i2uyfr4jexvo3sp5ka.b32.i2p/news/news.su3";
    /** <p>Property overriding the fallback news feed URL */
    private static final String PROP_BACKUP_NEWS_URL_SU3 = "router.backupNewsURL";

    /**
     * <p>Creates the news update checker for the given update manager.
     *
     * @param ctx the router context for the news fetcher
     * @param mgr the update manager that runs the fetched update tasks
     */
    public NewsHandler(RouterContext ctx, ConsoleUpdateManager mgr) {
        super(ctx, mgr);
    }

    /**
     * <p>This will check for news or router updates (it does the same thing).
     * Should not block.
     * @param currentVersion ignored, stored locally
     */
    public UpdateTask check(UpdateType type, UpdateMethod method,
                            String id, String currentVersion, long maxTime) {
        if ((type != ROUTER_SIGNED && type != NEWS && type != NEWS_SU3) ||method != HTTP) {return null;}
        List<URI> updateSources = new ArrayList<>(2);
        try {updateSources.add(new URI(ConfigUpdateHelper.getNewsURL(_context)));} // This may be su3 or xml
        catch (URISyntaxException use) { /* ignored */ }
        try {updateSources.add(new URI(_context.getProperty(PROP_BACKUP_NEWS_URL_SU3, DEFAULT_BACKUP_NEWS_URL_SU3)));}
        catch (URISyntaxException use) { /* ignored */ }
        return new NewsFetcher(_context, _mgr, updateSources, maxTime);
    }

    /**
     * <p>CLI fetch.
     *
     * @param args command line arguments: -p proxy port, -l language, -u override news URL
     * @since 0.9.57
     */
    public static void main(String[] args) {
        I2PAppContext ctx = I2PAppContext.getGlobalContext();
        String url = ConfigUpdateHelper.getNewsURL(ctx);
        String proxyHost = "127.0.0.1";
        int proxyPort = 4444;
        String lang = null;
        boolean custom = false;
        boolean error = false;

        Getopt g = new Getopt("newshandler", args, "p:l:u:");
        int c;
        while ((c = g.getopt()) != -1) {
          switch (c) {
            case 'p':
                String s = g.getOptarg();
                int colon = s.indexOf(':');
                if (colon >= 0) {
                    if (colon > 0) {proxyHost = s.substring(0, colon);}
                    String port = s.substring(colon + 1);
                    proxyPort = Integer.parseInt(port);
                } else {proxyHost = s;}
                break;

            case 'l':
                lang = g.getOptarg();
                break;

            case 'u':
                url = g.getOptarg();
                custom = true;
                break;

            default:
                error = true;
                break;
          }
        }
        if (error || args.length - g.getOptind() != 0) {
            System.err.println("Usage: newshandler [-p 127.0.0.1[:4444]] [-l en] [-u url]");
            System.exit(1);
        }

        if (lang != null) {
            url = url + "?lang=" + lang;
            System.out.println("Fetching news for language " + lang);
        } else {System.out.println("Fetching news for English; use -l xx to fetch a different language");}
        File file = new File("news-primary.su3");
        System.out.println("Fetching news from primary server at " + url);
        test(ctx, proxyHost, proxyPort, url, file);
        if (!custom) {
            url = DEFAULT_BACKUP_NEWS_URL_SU3;
            if (lang != null) {url = url + "?lang=" + lang;}
            file = new File("news-backup.su3");
            System.out.println("Fetching news from backup server at " + url);
            test(ctx, proxyHost, proxyPort, url, file);
        }
    }

    /**
     * <p>CLI fetch.
     *
     * @param ctx the context for the HTTP client
     * @param phost the proxy host, or null for no proxy
     * @param pport the proxy port, ignored without a proxy
     * @param url the news SU3 URL to fetch
     * @param file the local file to write the download to
     * @since 0.9.57
     */
    private static void test(I2PAppContext ctx, String phost, int pport, String url, File file) {
        file.delete();
        String path = file.getAbsolutePath();
        EepGet get = new EepGet(ctx, phost, pport, 0, file.getAbsolutePath(), url);
        if (get.fetch()) {
            int status = get.getStatusCode();
            if (status == 200) {
                SU3File.main(new String[] {"showversion", path} );
                SU3File.main(new String[] {"extract", "-x", path} );
            } else {System.out.println("Failed to fetch -> Status " + status + " for " + url);}
        } else {System.out.println("Failed to fetch " + url);}
    }
}
