package net.i2p.router.web.helpers;

/**
 * <p>What goes in the {@code Cache-Control} header of a console response.
 * <p>The JSP that wrote it picked the value with a chain of substring tests and
 * produced two defects. Every admin page carried a self-contradictory pair,
 * {@code private, no-cache, max-age=2628000}: a no-cache response is never served
 * fresh, so the 30-day max-age was dead weight on the one line a reader or a proxy
 * consults, and no dynamic page sends a validator, so the revalidation the header
 * demands cannot produce a 304 either. And the branch meant for cacheable resources
 * tested {@code uri.contains("js")}, which every {@code .jsp} path satisfies - so a
 * page requested with its extension, {@code /config.jsp} or {@code /xhrcontrol.jsp},
 * was declared immutable for thirty days.
 * <p>The decision lives here so a test can pin the pair instead of having it retyped
 * in a scriptlet. Three places wrote one: the shared {@code headers.jsi}, the two XHR
 * fragments that set their own headers rather than include it, and {@code
 * viewtheme.jsp}, which serves theme and docs files off disk and carried its own copy
 * of the resource list. All three call here.
 *
 * @since 0.9.72+
 */
public class CacheHeaderHelper {

    /**
     * <p>Thirty days, the lifetime of the console's static resources. Matches the
     * {@code ?version=} query on the theme URLs, which changes with the release.
     */
    static final long MAX_AGE_SECONDS = 2628000L;

    /**
     * <p>An admin page is never served from cache without asking the router first.
     */
    static final String NO_CACHE = "private, no-cache";

    /**
     * <p>A resource that only changes when the router is upgraded.
     */
    static final String IMMUTABLE = "private, max-age=" + MAX_AGE_SECONDS + ", immutable";

    /**
     * <p>The helper picks a header value per call; it holds nothing between them.
     */
    public CacheHeaderHelper() {}

    /**
     * <p>The {@code Cache-Control} value for a request path.
     *
     * @param uri the request URI as the container reports it, null for none
     * @return the header value, never null or empty
     * @since 0.9.72+
     */
    public static String forUri(String uri) {
        if (uri == null) {
            return NO_CACHE;
        }
        // override.css is the one theme file an operator edits in place, and xhr1.jsp
        // is the refresher whose whole job is to show what just changed. Both have to
        // ask the router every time. Checked first because override.css sits under
        // /themes/, which is otherwise cacheable.
        if (uri.contains("override.css") || uri.endsWith("xhr1.jsp")) {
            return NO_CACHE;
        }
        // Suffix tests on the path, with the query taken off first: the theme URLs
        // carry ?version=, so a suffix test on the whole URI would miss the file it is
        // naming. The old substring test for cacheable content used contains("js"),
        // which matched every .jsp path and cached admin pages for a month.
        int question = uri.indexOf('?');
        String path = question < 0 ? uri : uri.substring(0, question);
        // The image and font suffixes are here because viewtheme.jsp serves them off
        // disk. It used to carry its own copy of this list, and its fallback branch
        // stapled a no-cache directive onto the same 30-day max-age the cacheable
        // branch was supposed to grant - so a .gif or .html served out of docs/ asked
        // for a revalidation on every load and offered no validator to answer it with.
        if (path.contains("/themes/") || path.contains("flags") ||
            path.endsWith(".js") || path.endsWith(".css") || path.endsWith(".png") ||
            path.endsWith(".gif") || path.endsWith(".jpg") || path.endsWith(".webp") ||
            path.endsWith(".svg") || path.endsWith(".ico") || path.endsWith(".ttf") ||
            path.endsWith(".woff") || path.endsWith(".woff2")) {
            return IMMUTABLE;
        }
        return NO_CACHE;
    }
}
