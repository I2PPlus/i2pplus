package net.i2p.router.web;

import static net.i2p.update.UpdateType.*;

import java.io.File;

import javax.servlet.http.HttpSession;

import net.i2p.I2PAppContext;
import net.i2p.data.DataHelper;
import net.i2p.router.RouterContext;
import net.i2p.router.tasks.InstallUpdate;
import net.i2p.router.update.ConsoleUpdateManager;

/**
 * <p>If news file does not exist, use file from the initialNews directory
 * in $I2P.
 *
 * @since 0.8.2
 */
public class NewsHelper extends ContentHelper {

    /**
     * <p>Leaves the context unset; setContextId() must supply it first.
     */
    public NewsHelper() {}

    /**
     * <p>Router config property recording when news was last downloaded, in milliseconds.
     */
    public static final String PROP_LAST_UPDATE_TIME = "router.updateLastDownloaded";
    /**
     * <p>Config key for when the news bar was last hidden.
     *
     * @since 0.8.12
     */
    private static final String PROP_LAST_HIDDEN = "routerconsole.newsLastHidden";
    /**
     * <p>When news was last fetched, in milliseconds since the epoch.
     * @since 0.9.4
     */
    public static final String PROP_LAST_CHECKED = "routerconsole.newsLastChecked";
    /**
     * <p>Last-Modified stamp of the news actually downloaded, in milliseconds
     * since the epoch.
     * @since 0.9.4
     */
    public static final String PROP_LAST_UPDATED = "routerconsole.newsLastUpdated";
    /**
     * <p>Last-Modified stamp of the fetch that first added an entry, in
     * milliseconds since the epoch.
     * @since 0.9.55
     */
    public static final String PROP_LAST_NEW_ENTRY = "routerconsole.newsLastNewEntry";
    /**
     * <p>Console language the news was last downloaded in.
     * @since 0.9.62
     */
    public static final String PROP_LAST_LANG = "routerconsole.newsLastLanguage";
    /**
     * <p>Default true.
     * @since 0.9.21
     */
    public static final String PROP_TRANSLATE = "routerconsole.newsTranslate";
    /**
     * <p>News XML the console fetches and parses, by its name in the feed directory.
     */
    public static final String NEWS_FILE = "news.xml";

    /**
     * <p>The news file of one context - {@link #NEWS_FILE} in the feed directory.
     * Public so the pages that render the news bar resolve the name the same way the
     * fetcher that writes it does.
     *
     * @param ctx the context whose feed directory holds the file
     * @return the file, which may not exist
     * @since 0.9.72+
     */
    public static File newsFile(I2PAppContext ctx) {
        return ctx.feedFile(NEWS_FILE);
    }

    /**
     * <p>If ANY update is in progress.
     * @return whether any update in progress
     * @since 0.9.4 was stored in system properties
     */
    public static boolean isAnyUpdateInProgress() {
        ConsoleUpdateManager mgr = ConsoleUpdateManager.getInstance();
        if (mgr == null) return false;
        return mgr.isUpdateInProgress();
    }

    /**
     * <p>If a signed or unsigned router update is in progress.
     * Does NOT cover plugins, news, etc.
     * @return whether update in progress
     * @since 0.9.4 was stored in system properties
     */
    public static boolean isUpdateInProgress() {
        ConsoleUpdateManager mgr = ConsoleUpdateManager.getInstance();
        if (mgr == null) return false;
        return mgr.isUpdateInProgress(ROUTER_SIGNED) ||
               mgr.isUpdateInProgress(ROUTER_SIGNED_SU3) ||
               mgr.isUpdateInProgress(ROUTER_UNSIGNED) ||
               mgr.isUpdateInProgress(ROUTER_DEV_SU3) ||
               mgr.isUpdateInProgress(TYPE_DUMMY);
    }

    /**
     * <p>Release update only.
     * Will be false if already downloaded.
     * @return whether update available
     * @since 0.9.4 moved from NewsFetcher
     */
    public static boolean isUpdateAvailable() {
        return false;
    }

    /**
     * <p>A router update had been downloaded and handled by an UpdatePostProcessor.
     * It will provide wrapper-like function to install the update and restart after shutdown.
     *
     * @return whether external restart pending
     * @since 0.9.51
     */
    public static boolean isExternalRestartPending() {
        ConsoleUpdateManager mgr = ConsoleUpdateManager.getInstance();
        if (mgr == null) return false;
        return mgr.isExternalRestartPending();
    }

    /**
     * <p>Release update only.
     * Available version, will be null if already downloaded.
     * @return null if none
     * @since 0.9.4 moved from NewsFetcher
     */
    public static String updateVersion() {
        return null;
    }

    /**
     * <p>Release update only.
     * Translated message about new version available but constrained.
     * @return null if none
     * @since 0.9.9
     */
    public static String updateConstraint() {
        ConsoleUpdateManager mgr = ConsoleUpdateManager.getInstance();
        if (mgr == null) return null;
        return mgr.getUpdateConstraint(ROUTER_SIGNED, "");
    }

    /**
     * <p>Translated message about new version available but constrained.
     * @return null if none
     * @since 0.9.23
     */
    public static String unsignedUpdateConstraint() {
        ConsoleUpdateManager mgr = ConsoleUpdateManager.getInstance();
        if (mgr == null) return null;
        return mgr.getUpdateConstraint(ROUTER_UNSIGNED, "");
    }

    /**
     * <p>Translated message about new version available but constrained.
     * @return null if none
     * @since 0.9.23
     */
    public static String devSU3UpdateConstraint() {
        ConsoleUpdateManager mgr = ConsoleUpdateManager.getInstance();
        if (mgr == null) return null;
        return mgr.getUpdateConstraint(ROUTER_DEV_SU3, "");
    }

    /**
     * <p>Release update only.
     * Already downloaded but not installed version.
     * @return null if none
     * @since 0.9.4
     */
    public static String updateVersionDownloaded() {
        ConsoleUpdateManager mgr = ConsoleUpdateManager.getInstance();
        if (mgr == null) return null;
        String rv = mgr.getUpdateDownloaded(ROUTER_SIGNED_SU3);
        if (rv != null)
            return rv;
        return mgr.getUpdateDownloaded(ROUTER_SIGNED);
    }

    /**
     * <p>Will be false if already downloaded or if dev update disabled.
     * @param ctx the router context, consulted for {@code router.updateUnsigned}
     * @return whether unsigned update available
     * @since 0.9.4 moved from NewsFetcher
     */
    public static boolean isUnsignedUpdateAvailable(RouterContext ctx) {
        ConsoleUpdateManager mgr = ConsoleUpdateManager.getInstance();
        if (mgr == null) return false;
        return mgr.getUpdateAvailable(ROUTER_UNSIGNED) != null &&
               ctx.getBooleanProperty(ConfigUpdateHandler.PROP_UPDATE_UNSIGNED);
    }

    /**
     * <p>The version of the unsigned update on offer.
     * @return null if none
     * @since 0.9.4 moved from NewsFetcher
     */
    public static String unsignedUpdateVersion() {
        ConsoleUpdateManager mgr = ConsoleUpdateManager.getInstance();
        if (mgr == null) return null;
        return formatUnsignedVersion(mgr.getUpdateAvailable(ROUTER_UNSIGNED));
    }

    /**
     * <p>Already downloaded but not installed version.
     * @return null if none
     * @since 0.9.4
     */
    public static String unsignedVersionDownloaded() {
        ConsoleUpdateManager mgr = ConsoleUpdateManager.getInstance();
        if (mgr == null) return null;
        return formatUnsignedVersion(mgr.getUpdateDownloaded(ROUTER_UNSIGNED));
    }

    /**
     * <p>Will be false if already downloaded or if dev update disabled.
     * @param ctx the router context, consulted for {@code router.updateDevSU3}
     * @return whether dev s u3 update available
     * @since 0.9.20
     */
    public static boolean isDevSU3UpdateAvailable(RouterContext ctx) {
        ConsoleUpdateManager mgr = ConsoleUpdateManager.getInstance();
        if (mgr == null) return false;
        return mgr.getUpdateAvailable(ROUTER_DEV_SU3) != null &&
               ctx.getBooleanProperty(ConfigUpdateHandler.PROP_UPDATE_DEV_SU3);
    }

    /**
     * <p>The version of the development SU3 update on offer.
     * @return null if none
     * @since 0.9.20
     */
    public static String devSU3UpdateVersion() {
        ConsoleUpdateManager mgr = ConsoleUpdateManager.getInstance();
        if (mgr == null) return null;
        return mgr.getUpdateAvailable(ROUTER_DEV_SU3);
    }

    /**
     * <p>Already downloaded but not installed version.
     * @return null if none
     * @since 0.9.20
     */
    public static String devSU3VersionDownloaded() {
        ConsoleUpdateManager mgr = ConsoleUpdateManager.getInstance();
        if (mgr == null) return null;
        return mgr.getUpdateDownloaded(ROUTER_DEV_SU3);
    }

    /**
     * <p>Convert long date stamp to
     * date/time in the system locale, local time zone.
     * @param ver the unsigned update's version, a modification time in ms
     * @return the date and time in the local zone, null if ver is null or not a number
     * @since 0.9.4 moved from NewsFetcher
     */
    private static String formatUnsignedVersion(String ver) {
        if (ver != null) {
            try {
                long modtime = Long.parseLong(ver);
                return DataHelper.formatTime(modtime);
            } catch (NumberFormatException nfe) { /* ignored */ }
        }
        return null;
    }

    /**
     * <p>The update manager's own status line.
     * @return "" if none
     * @since 0.9.4 moved from UpdateHelper
     */
    public static String getUpdateStatus() {
        ConsoleUpdateManager mgr = ConsoleUpdateManager.getInstance();
        if (mgr == null) return "";
        return mgr.getStatus();
    }

    /**
     * <p>When the update manager last set its status line, so a finished update
     * message can be dropped from the sidebar once it has been on screen long
     * enough to read.
     *
     * @return the time in ms, 0 when no status has been set since startup
     * @since 0.9.72+
     */
    public static long updateStatusTime() {
        ConsoleUpdateManager mgr = ConsoleUpdateManager.getInstance();
        if (mgr == null) return 0;
        return mgr.getStatusTime();
    }

    /**
     * <p>If we haven't downloaded news yet, use the translated initial news file.
     * @return up to three entries no older than 60 days
     */
    @Override
    public String getContent() {
        // show a min of 1, max of 3, none older than 60 days over min
        return NewsFeedHelper.getEntries(_context, 0, 3, 60*24*60*60*1000L);
    }

    /**
     * <p>Is the news newer than the last time it was hidden?
     * @return whether show news
     * @since 0.8.12
     */
    public boolean shouldShowNews() {
        return shouldShowNews(_context);
    }

    /**
     * <p>Whether the news file is newer than the stamp saved when it was hidden.
     * @param ctx the router context to read the hidden-news stamp from
     * @return whether show news
     * @since 0.9.4
     */
    public static boolean shouldShowNews(RouterContext ctx) {
        long lastUpdated = lastNewEntry(ctx);
        if (lastUpdated <= 0)
            return true;
        long last = ctx.getProperty(PROP_LAST_HIDDEN, 0L);
        return lastUpdated > last;
    }

    /**
     * <p>Save config with the timestamp of the current news to hide, or 0 to show.
     * @param yes true to show the news, false to stamp it as hidden
     * @since 0.8.12
     */
    public void showNews(boolean yes) {
        showNews(_context, yes);
    }

    /**
     * <p>Save config with the timestamp of the current news to hide, or 0 to show.
     * @param ctx the router context whose config is updated
     * @param yes true to show the news, false to stamp it as hidden
     * @since 0.9.4
     */
    public static void showNews(RouterContext ctx, boolean yes) {
        long stamp = yes ? 0 : lastNewEntry(ctx);
        ctx.router().saveConfig(PROP_LAST_HIDDEN, Long.toString(stamp));
    }

    /**
     * <p>The news and update status block: how long ago news was last fetched and
     * updated, which update is on offer, and links to hide or show the news.
     * @return the rendered status block
     * @since 0.9.4 moved from NewsFetcher
     */
    public String status() {
        return status(_context);
    }

    /**
     * <p>The news and update status block.
     * @param ctx the router context supplying the news and update state
     * @return the rendered status block
     * @since 0.9.4 moved from NewsFetcher
     */
    public static String status(RouterContext ctx) {
        return status(ctx, null);
    }

    /**
     * <p>The news and update status block.
     * @param ctx the router context supplying the news and update state
     * @param session the caller's session, not consulted while rendering
     * @return the rendered status block
     * @since 0.9.69
     */
    public static String status(RouterContext ctx, HttpSession session) {
        StringBuilder buf = new StringBuilder(128);
        long now = ctx.clock().now();
        buf.append("<span id=newsStatus><i>");
        long lastUpdated = lastUpdated(ctx);
        long lastFetch = lastChecked(ctx);
        if (lastUpdated > 0) {
            buf.append(Messages.getString("News last updated {0} ago.",
                DataHelper.formatDuration2(now - lastUpdated),ctx)).append('\n');
        }
        if (lastFetch > lastUpdated) {
            buf.append(Messages.getString("News last checked {0} ago.",
                                          DataHelper.formatDuration2(now - lastFetch),
                                          ctx));
        }
        String unsignedUpdateURL = ctx.getProperty("router.updateUnsignedURL");
        boolean isPlus = unsignedUpdateURL == null || unsignedUpdateURL.contains("skank.i2p");
        if (isDevSU3UpdateAvailable(ctx)) {
            buf.append("\nSigned development update available (").append(updateVersion()).append(")");
        } else if (isUnsignedUpdateAvailable(ctx) && isPlus) {
            buf.append("\nI2P+ update available (").append(unsignedUpdateVersion()).append(")");
        } else if (isPlus && unsignedVersionDownloaded() != null) {
            buf.append("\nI2P+ update downloaded (").append(unsignedVersionDownloaded()).append(") - restart to install.");
        } else if (isUnsignedUpdateAvailable(ctx)) {
             buf.append("\nUnsigned update available (").append(unsignedUpdateVersion()).append(")");
        } else if (unsignedVersionDownloaded() != null) {
             buf.append("\nUnsigned update downloaded (").append(unsignedVersionDownloaded()).append(") - restart to install.");
        } else {
             buf.append("\nNo update currently available.");
        }
        buf.append("</i></span><span id=newsDisplay>");
        // headers.jsi validates the consoleNonce parameter against the session's nonce
        // queue before it applies the news parameter, so a link carrying the static
        // rotating nonce is refused and Hide/Show news does nothing at all.
        String consoleNonce = session != null ? CSSHelper.getNonce(session) : CSSHelper.getNonce();
        if (lastUpdated > 0 && consoleNonce != null) {
            if (shouldShowNews(ctx)) {
                buf.append(" <a href=\"/home?news=0&amp;consoleNonce=").append(consoleNonce).append("\">")
                   .append(Messages.getString("Hide news", ctx));
            } else {
                buf.append(" <a href=\"/home?news=1&amp;consoleNonce=").append(consoleNonce).append("\">")
                   .append(Messages.getString("Show news", ctx));
            }
            buf.append("</a> | <a href=\"/news\">")
               .append(Messages.getString("Show all news", ctx))
               .append("</a></span>");
        }
        return buf.toString();
    }

    /**
     * <p>Whether installing an update is blocked outright: updates switched off, an
     * install directory this router cannot write, or a package-managed install that
     * has not opted in to updating from the console.
     * @param ctx the router context supplying the update and base dir settings
     * @return true if updates are disabled or the base dir is not writable
     * @since 0.9.4 moved from NewsFetcher
     */
    public static boolean dontInstall(RouterContext ctx) {
        return blockedByConfig(isUpdateDisabled(ctx), isBaseReadonly(ctx),
                               isPackageManagerInstall(ctx), consoleUpdatesEnabled(ctx));
    }

    /**
     * <p>The whole of dontInstall() as four booleans, so every combination can be
     * tested without a router, a config file or an install directory. A package
     * install is blocked unless the console has been opted in, because a package
     * upgrade replaces the same jars a console update writes and has no way to know
     * an update got there first; every other install is the router's own business.
     *
     * @param updateDisabled whether updating is switched off in the config
     * @param baseReadonly whether the install directory cannot be written
     * @param packageInstall whether a package manager owns the install directory
     * @param consoleUpdates whether that package install has opted in anyway
     * @return true when no update may be installed here
     * @since 0.9.72+ split out of dontInstall
     */
    static boolean blockedByConfig(boolean updateDisabled, boolean baseReadonly,
                                   boolean packageInstall, boolean consoleUpdates) {
        return updateDisabled || baseReadonly || (packageInstall && !consoleUpdates);
    }

    /**
     * <p>Whether a package manager owns the install tree this router runs from,
     * read from the marker the package leaves there.
     *
     * @param ctx the router context supplying the base dir to look in
     * @return true when the install tree carries the package marker
     * @since 0.9.72+
     */
    public static boolean isPackageManagerInstall(RouterContext ctx) {
        return InstallUpdate.isPackageManagerInstall(ctx.getBaseDir());
    }

    /**
     * <p>Whether the operator has opted a package-managed install in to fetching and
     * installing updates from the console. Off by default, so such an install leaves
     * updating to its package manager.
     *
     * @param ctx the router context consulted for {@code router.updateFromConsole}
     * @return true when a package install may update itself from the console
     * @since 0.9.72+
     */
    public static boolean consoleUpdatesEnabled(RouterContext ctx) {
        return ctx.getBooleanProperty(ConfigUpdateHandler.PROP_UPDATE_FROM_CONSOLE);
    }

    /**
     * <p>Whether updating has been switched off in the config.
     * @param ctx the router context consulted for {@code router.updateDisabled}
     * @return whether update disabled
     * @since 0.9.9
     */
    public static boolean isUpdateDisabled(RouterContext ctx) {
        return ctx.getBooleanProperty(ConfigUpdateHandler.PROP_UPDATE_DISABLED);
    }

    /**
     * <p>Whether an update could not be written even if it were allowed. This is
     * the same test the router makes before it extracts a staged update, so the
     * console never offers what the install cannot take.
     * @param ctx the router context supplying the base dir to test
     * @return whether base readonly
     * @since 0.9.9
     */
    public static boolean isBaseReadonly(RouterContext ctx) {
        return !InstallUpdate.canWriteInstallDir(new File(ctx.getBaseDir(), "history.txt"),
                                                 ctx.getBaseDir());
    }

    /**
     * <p>When news was last fetched, whether or not anything changed.
     * @param ctx the router context to read the fetch stamp from
     * @return milliseconds since the epoch, or 0 if never fetched
     * @since 0.9.4
     */
    public static long lastChecked(RouterContext ctx) {
        return ctx.getProperty(PROP_LAST_CHECKED, 0L);
    }

    /**
     * <p>When the news was last downloaded.
     * @param ctx the router context to read the stamp from and save it to
     * @return milliseconds since the epoch, or 0 if unknown
     * @since 0.9.4
     */
    public static long lastUpdated(RouterContext ctx) {
        // A stored "0" means the file was absent when last checked; only an
        // absent property means the stamp was never stored. Treating 0 as
        // unknown re-stats and rewrites router.config on every render while
        // the news file is missing.
        if (ctx.getProperty(PROP_LAST_UPDATED) != null) {
            return ctx.getProperty(PROP_LAST_UPDATED, 0L);
        }
        File newsFile = newsFile(ctx);
        long rv = newsFile.lastModified();
        ctx.router().saveConfig(PROP_LAST_UPDATED, Long.toString(rv));
        return rv;
    }

    /**
     * <p>When we last got a new news entry.
     *
     * @param ctx the router context, used for the property and to save the fallback
     * @return the last new entry time, or the last update time if none is stored
     * @since 0.9.55
     */
    private static long lastNewEntry(RouterContext ctx) {
        // As in lastUpdated(): a stored "0" is a known stamp, not a missing
        // one, so it must not re-derive and re-save on every render.
        if (ctx.getProperty(PROP_LAST_NEW_ENTRY) != null) {
            return ctx.getProperty(PROP_LAST_NEW_ENTRY, 0L);
        }
        long rv = lastUpdated(ctx);
        ctx.router().saveConfig(PROP_LAST_NEW_ENTRY, Long.toString(rv));
        return rv;
    }

}
