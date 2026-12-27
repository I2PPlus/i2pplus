// ========================================================================
// Copyright 199-2004 Mort Bay Consulting Pty. Ltd.
// ------------------------------------------------------------------------
// Licensed under the Apache License, Version 2.0 (the "License");
// you may not use this file except in compliance with the License.
// You may obtain a copy of the License at
// http://www.apache.org/licenses/LICENSE-2.0
// Unless required by applicable law or agreed to in writing, software
// distributed under the License is distributed on an "AS IS" BASIS,
// WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
// See the License for the specific language governing permissions and
// limitations under the License.
// ========================================================================

package org.klomp.snark.web;

import java.io.BufferedInputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.MalformedURLException;
import java.net.URI;
import java.net.URISyntaxException;
import java.util.Enumeration;
import java.util.List;
import java.util.Locale;
import javax.servlet.ServletConfig;
import javax.servlet.ServletException;
import javax.servlet.UnavailableException;
import javax.servlet.http.HttpServlet;
import javax.servlet.http.HttpServletRequest;
import javax.servlet.http.HttpServletResponse;
import net.i2p.I2PAppContext;
import net.i2p.data.ByteArray;
import net.i2p.data.DataHelper;
import net.i2p.servlet.util.WriterOutputStream;
import net.i2p.util.ByteCache;
import net.i2p.util.Log;
import net.i2p.util.SecureFile;
import net.i2p.util.SystemVersion;
import org.klomp.snark.URIUtil;

/**
 * <p>Based on DefaultServlet from Jetty 6.1.26, heavily simplified and modified to remove all
 * dependencies on Jetty libs.
 *
 * <p>Supports HEAD and GET only, for resources from the .war and local files. Supports files and
 * resource only. Supports MIME types with local overrides and additions. Supports Last-Modified.
 * Supports single request ranges.
 *
 * <p>Does not support directories or "welcome files". Does not support gzip. Does not support
 * multiple request ranges. Does not cache.
 *
 * <p>POST returns 405. Directories return 403. Jar resources are sent with a long cache directive.
 *
 * <p>------------------------------------------------------------
 *
 * <p>The default servlet. This servlet, normally mapped to /, provides the handling for static
 * content, OPTION and TRACE methods for the context. The following initParameters are supported,
 * these can be set on the servlet itself:
 *
 * <pre>
 *
 * resourceBase  Set to replace the context resource base
 *  warBase      Path allowed for resource in war
 *
 * </pre>
 */
class BasicServlet extends HttpServlet {
    /** <p>The serialization version of the servlet. */
    private static final long serialVersionUID = 1L;
    /** <p>The global application context, transient so the servlet stays serializable. */
    protected final transient I2PAppContext _context;
    /** <p>Log for this servlet's class, transient so the servlet stays serializable. */
    protected final transient Log _log;
    /**
     * <p>Base directory for serving static files. Effectively immutable after startup; volatile so
     * request threads never lock to read it.
     */
    protected volatile File _resourceBase;
    /** <p>Filesystem path of the unpacked war content. */
    private String _warBase;

    /** <p>Resolver of the served files' mime types. */
    private final transient MimeTypes _mimeTypes;

    /** <p>Same as PeerState.PARTSIZE. */
    private static final int BUFSIZE = 16 * 1024;

    /** <p>Cache supplying the file transfer buffers. */
    private transient ByteCache _cache = ByteCache.getInstance(16, BUFSIZE);

    /** <p>Browser cache time of war resources, in seconds. */
    private static final int WAR_CACHE_CONTROL_SECS = 7 * 24 * 60 * 60;
    /** <p>Browser cache time of the torrent files, in seconds. */
    private static final int FILE_CACHE_CONTROL_SECS = 30 * 24 * 60 * 60;

    /**
     * <p>The policy a file from a torrent is served under. The torrent's author chose
     * the file, and it is served from the console's own origin, so a document in
     * the torrent is a page of the console: it can read every other same-origin
     * response on the router and submit forms to it. This takes that away - no
     * script of its own, nothing it can load, no base tag to aim requests at, no
     * form it can post, and no other page allowed to frame it.
     */
    private static final String FILE_CSP =
        "sandbox; default-src 'none'; script-src 'none'; base-uri 'none'; form-action 'none'; " +
        "frame-ancestors 'self'";

    /**
     * <p>The type an active document is served as instead of its own, so it cannot
     * run even by a browser that ignored the policy above.
     */
    private static final String INERT_TYPE = "application/octet-stream";

    /** <p>Bind to the global context and build a fresh MIME table. */
    public BasicServlet() {
        super();
        _context = I2PAppContext.getGlobalContext();
        _log = _context.logManager().getLog(getClass());
        _mimeTypes = new MimeTypes();
    }

    /**
     * <p>Initializes the servlet with resource and war base directories.
     *
     * @param cfg the servlet configuration
     * @throws ServletException if initialization fails
     */
    public void init(ServletConfig cfg) throws ServletException {
        super.init(cfg);
        String rb = getInitParameter("resourceBase");
        if (rb != null) {
            File f = new SecureFile(rb);
            setResourceBase(f);
        }
        String wb = getInitParameter("warBase");
        if (wb != null) {
            setWarBase(wb);
        }
    }

    /**
     * <p>Files are served from here.
     *
     * @param base the directory to serve files from
     * @throws UnavailableException if the base directory doesn't exist
     */
    protected synchronized void setResourceBase(File base) throws UnavailableException {
        if (!base.isDirectory()) {
            _log.error("Configured I2PSnark data directory " + base + " does not exist");
        }
        _resourceBase = base;
        if (_log.shouldInfo()) {
            _log.info("I2PSnark data directory: " + _resourceBase);
        }
    }

    /**
     * <p>Only paths starting with this in the path are served.
     *
     * @param base the base path that must be matched
     */
    protected void setWarBase(String base) {
        if (!base.startsWith("/")) {
            base = '/' + base;
        }
        if (!base.endsWith("/")) {
            base = base + '/';
        }
        _warBase = base;
        if (_log.shouldDebug()) {
            _log.debug("War base directory: " + _warBase);
        }
    }

    /**
     * <p>Whether a request path walks out of the directory it is served from.
     * Only a path element that is exactly <code>.</code> or <code>..</code> is a
     * direction; dots inside a name are part of the name. Torrent names are
     * chosen by whoever made the torrent and routinely hold runs of dots —
     * <code>Examples...2025</code> — so the substring test this replaces 404s
     * every page and file of those torrents. Jetty normalizes literal and
     * encoded dot segments before a request reaches a servlet, so what is left
     * for this to catch is an encoded separator, <code>/name/..%2f</code>, which
     * decodes to a <code>..</code> element.
     *
     * @param path the decoded path, null-safe
     * @return true if any element of the path is <code>.</code> or <code>..</code>
     * @since 0.9.72+
     */
    static boolean hasTraversalElement(String path) {
        if (path == null) {
            return false;
        }
        int len = path.length();
        for (int i = 0; i < len; i++) {
            int end = path.indexOf('/', i);
            if (end < 0) {
                end = len;
            }
            int elen = end - i;
            if (path.charAt(i) == '.' &&
                (elen == 1 || (elen == 2 && path.charAt(i + 1) == '.'))) {
                return true;
            }
            i = end;
        }
        return false;
    }

    /**
     * <p>Resource to serve, mapping a path to a resource. The default implementation calls
     * HttpContext.getResource but derived servlets may provide their own mapping.
     *
     * @param pathInContext The path to find a resource for.
     * @return The resource to serve or null if not existing
     */
    public File getResource(String pathInContext) {
        File r = null;
        if (!hasTraversalElement(pathInContext) && !pathInContext.endsWith("/")) {
            File f;
            synchronized (this) {
                if (_resourceBase == null) {
                    return null;
                }
                f = new File(_resourceBase, pathInContext);
            }
            if (f.exists()) {
                r = f;
            }
        }
        return r;
    }

    /**
     * <p>Resource to serve, mapping a path to a resource. The default implementation calls
     * HttpContext.getResource but derived servlets may provide their own mapping.
     *
     * @param pathInContext The path to find a resource for.
     * @param limit the maximum content length to serve, or 0 for unlimited
     * @return The resource to serve or null. Returns null for directories
     */
    public HttpContent getContent(String pathInContext, long limit) {
        HttpContent r = null;
        if (_warBase != null && pathInContext.startsWith(_warBase)) {
            r = new JarContent(pathInContext);
        } else {
            File f = getResource(pathInContext);
            // exists && !directory
            if (f != null && f.isFile()) {
                if (limit > 0) {
                    r = new LimitFileContent(f, limit);
                } else {
                    r = new FileContent(f);
                }
            }
        }
        return r;
    }

    protected void doGet(HttpServletRequest request, HttpServletResponse response)
            throws ServletException, IOException {
        // always starts with a '/'
        String servletpath = request.getServletPath();
        String pathInfo = request.getPathInfo();
        // ??? right??
        String pathInContext = addPaths(servletpath, pathInfo);
        long limit = 0;
        String slimit = request.getParameter("limit");
        if (slimit != null) {
            try {
                limit = Long.parseLong(slimit);
            } catch (NumberFormatException nfe) { /* ignored */ }
        }

        // Find the resource and content
        try {
            HttpContent content = getContent(pathInContext, limit);

            // Handle resource
            if (content == null) {
                if (_log.shouldWarn()) {
                    _log.warn("Not found: " + pathInContext);
                }
                response.sendError(404);
            } else {
                if (passConditionalHeaders(request, response, content)) {
                    sendData(request, response, content);
                }
            }
        } catch (IllegalArgumentException e) {
            if (_log.shouldWarn()) {
                _log.warn("Sending a webapp resource failed -> Returning an error page" +
                          "\n* Resource: " + pathInContext + Log.errorWords(e));
            }
            if (!response.isCommitted()) {
                response.sendError(500);
            }
        } catch (IOException e) { // typical browser abort
            if (_log.shouldWarn()) {
                _log.warn("Sending a webapp resource failed -> The client stopped reading" +
                          "\n* Resource: " + pathInContext + Log.errorWords(e));
            }
            throw e;
        }
    }

    /**
     * <p>Handles HTTP POST requests. Returns 405 Method Not Allowed.
     *
     * @param request the HTTP request
     * @param response the HTTP response
     * @throws ServletException if a servlet error occurs
     * @throws IOException if an I/O error occurs
     */
    protected void doPost(HttpServletRequest request, HttpServletResponse response)
            throws ServletException, IOException {
        response.sendError(405);
    }

    /**
     * <p>Handles HTTP TRACE requests. Returns 405 Method Not Allowed.
     *
     * @param request the HTTP request
     * @param response the HTTP response
     * @throws ServletException if a servlet error occurs
     * @throws IOException if an I/O error occurs
     */
    protected void doTrace(HttpServletRequest request, HttpServletResponse response)
            throws ServletException, IOException {
        response.sendError(405);
    }

    /**
     * <p>Handles HTTP OPTIONS requests. Returns 405 Method Not Allowed.
     *
     * @param request the HTTP request
     * @param response the HTTP response
     * @throws ServletException if a servlet error occurs
     * @throws IOException if an I/O error occurs
     */
    protected void doOptions(HttpServletRequest request, HttpServletResponse response)
            throws ServletException, IOException {
        response.sendError(405);
    }

    /**
     * <p>Handles HTTP DELETE requests. Returns 405 Method Not Allowed.
     *
     * @param request the HTTP request
     * @param response the HTTP response
     * @throws ServletException if a servlet error occurs
     * @throws IOException if an I/O error occurs
     */
    protected void doDelete(HttpServletRequest request, HttpServletResponse response)
            throws ServletException, IOException {
        response.sendError(405);
    }

    /**
     * <p>Check modification date headers.
     *
     * @param request the HTTP request
     * @param response the HTTP response
     * @param content the body to be served, queried for type, length and modification time
     * @return true to keep going, false if handled here
     * @throws IOException if an I/O error occurs
     */
    protected boolean passConditionalHeaders(
            HttpServletRequest request, HttpServletResponse response, HttpContent content)
            throws IOException {
        try {
            if (!request.getMethod().equals("HEAD")) {
                long ifmsl = request.getDateHeader("If-Modified-Since");
                if (ifmsl != -1 && content.getLastModified() / 1000 <= ifmsl / 1000) {
                    try {
                        response.reset();
                    } catch (IllegalStateException ise) {
                        return true;
                    } // committed
                    response.setStatus(304);
                    // reset() took the isolation headers off with everything
                    // else, and the browser keeps the cached copy it is being
                    // told to reuse, so put them back.
                    writeFileSecurityHeaders(response, content);
                    response.getOutputStream().close();
                    return false;
                }
            }
        } catch (IllegalArgumentException iae) {
            // A malformed date header is the client's, and the 400 is the whole
            // answer. Sending the 400 and then rethrowing put the request on
            // Jetty's error path twice: sendError() forwards to the error page,
            // and the rethrow propagates the IAE, which Jetty's Server logger
            // prints with a 25-frame stack - 190 of those, 12% of a 22-minute log.
            if (!response.isCommitted()) {
                response.sendError(400);
            }
            return false;
        }
        return true;
    }

    /**
     * <p>Sends the content to the client, handling range requests.
     *
     * @param request the HTTP request
     * @param response the HTTP response
     * @param content the body to be served, whose stream the caller must not reuse
     * @throws IOException if an I/O error occurs
     */
    protected void sendData(
            HttpServletRequest request, HttpServletResponse response, HttpContent content)
            throws IOException {
        InputStream in = null;
        try {
            in = content.getInputStream();
        } catch (IOException e) {
            if (_log.shouldWarn()) {
                _log.warn("Not found: " + content);
            }
            response.sendError(404);
            return;
        }

        OutputStream out = null;
        try {
            out = response.getOutputStream();
        } catch (IllegalStateException e) {
            out = new WriterOutputStream(response.getWriter());
        }

        long content_length = content.getContentLength();

        // See if there are any range headers
        Enumeration<?> reqRanges = request.getHeaders("Range");

        if (reqRanges == null || !reqRanges.hasMoreElements()) {
            // If there were no ranges, send entire entity - write content normally
            // try/finally: writeHeaders or the HEAD branch throwing must not
            // leak the content stream
            try {
                writeHeaders(response, content, content_length);
                if (content_length >= 0 && request.getMethod().equals("HEAD")) {
                    // If we know the content length, don't send it to be counted
                    if (_log.shouldInfo()) {
                        _log.info("HEAD: " + content);
                    }
                } else {
                    copy(in, out);
                } // GET or unknown size for HEAD
            } finally {
                in.close();
            }
            return;
        }

        // Parse the satisfiable ranges
        List<InclusiveByteRange> ranges =
                InclusiveByteRange.satisfiableRanges(reqRanges, content_length);

        // try/finally: the 416 branch returns without ever reaching copy(), which
        // is what closes these streams on the other paths, and writeHeaders() can
        // throw before it - the content is a file handle on a download
        try {
            // If there are no satisfiable ranges, send 416 response
            // Completely punt on multiple ranges (unlike Default)
            if (ranges == null || ranges.size() != 1) {
                // The 416 has no body, so the length it advertises is the length it
                // sends. Promising the whole file here leaves a client that honours
                // Content-Length waiting for bytes that never arrive, and the
                // container may turn the short response into an error of its own.
                writeHeaders(response, content, 0);
                response.setStatus(416);
                response.setHeader(
                        "Content-Range", InclusiveByteRange.to416HeaderRangeString(content_length));
                return;
            }

            // If there is only a single valid range (must be satisfiable since were here now),
            // send that range with a 216 response
            InclusiveByteRange singleSatisfiableRange = ranges.get(0);
            long singleLength = singleSatisfiableRange.getSize(content_length);
            writeHeaders(response, content, singleLength);
            response.setStatus(206);
            response.setHeader(
                    "Content-Range", singleSatisfiableRange.toHeaderRangeString(content_length));
            copy(in, singleSatisfiableRange.getFirst(content_length), out, singleLength);
        } finally {
            in.close();
        }
    }

    /**
     * <p>The type a downloaded file is served as: an inert one for every type a
     * browser would run as a document or a script, and the type it has for
     * everything it would only display. An HTML, SVG or XML file inside a torrent
     * is markup the torrent's author wrote, and it arrives on the console's own
     * origin; images, video, audio and plain text are left alone because snark's
     * own pages display them inline.
     *
     * @param mime the type the file's name maps to, may be null
     * @return {@link #INERT_TYPE} for a type that runs, mime otherwise
     * @since 0.9.72+
     */
    static String inertType(String mime) {
        if (mime == null) {
            return null;
        }
        String type = mime.toLowerCase(Locale.US);
        int semi = type.indexOf(';');
        if (semi >= 0) {
            type = type.substring(0, semi).trim();
        }
        if (type.equals("text/html") || type.equals("application/xhtml+xml") ||
            type.endsWith("+xml") || type.equals("text/xml") || type.equals("application/xml") ||
            type.contains("javascript") || type.contains("ecmascript")) {
            return INERT_TYPE;
        }
        return mime;
    }

    /**
     * <p>Isolates a file from a torrent from the rest of the console. Only the file
     * content is touched: the webapp's own resources come from the war and are
     * trusted, and they keep their caching and their scripts.
     * <p>
     * A document in a torrent is otherwise a page of the console - same host, same
     * port, same origin - so its script can read the stats, the logs and the
     * address book and post to the config pages. The policy removes the script;
     * the type demotion removes the document, for a browser that ignores the
     * policy. X-Content-Type-Options is already set for everything this servlet
     * serves.
     *
     * @param response the response being written
     * @param content the body being served, a file only if it came from a torrent
     * @since 0.9.72+
     */
    static void writeFileSecurityHeaders(HttpServletResponse response, HttpContent content) {
        if (!(content instanceof FileContent)) {
            return;
        }
        response.setHeader("Referrer-Policy", "no-referrer");
        response.setHeader("Cross-Origin-Resource-Policy", "same-origin");
        response.setHeader("Content-Security-Policy", FILE_CSP);
    }

    /**
     * <p>Write response headers for the content.
     *
     * @param response the HTTP response
     * @param content the body being served, consulted for type and cache lifetime
     * @param count the content length
     * @throws IOException if an I/O error occurs
     */
    protected void writeHeaders(HttpServletResponse response, HttpContent content, long count)
            throws IOException {
        String rtype = response.getContentType();
        String ctype = content.getContentType();
        boolean downloaded = content instanceof FileContent;
        if (rtype != null && rtype.contains("javascript")) {
            response.setCharacterEncoding("utf-8");
        } else if (ctype != null) {
            response.setContentType(ctype);
            if (ctype.contains("javascript")) {
                response.setCharacterEncoding("utf-8");
            }
        }
        // A file from a torrent arrives on the console's own origin, so a document
        // in it is a page of the console. Demote the types a browser would run.
        if (downloaded) {
            String served = inertType(ctype);
            if (served != null && !served.equals(ctype)) {
                response.setContentType(served);
                response.setHeader("Content-Disposition", "attachment");
            }
        }
        response.setHeader("X-Content-Type-Options", "nosniff");
        long lml = content.getLastModified();
        if (lml > 0) {
            response.setDateHeader("Last-Modified", lml);
        }

        if (count != -1) {
            if (count <= Integer.MAX_VALUE) {
                response.setContentLength((int) count);
            } else {
                response.setHeader("Content-Length", Long.toString(count));
            }
            response.setHeader("Accept-Ranges", "bytes");
        } else {
            response.setHeader("Accept-Ranges", "none");
        }

        long ct = content.getCacheTime();
        if (downloaded) {
            // Not immutable: the same name in the download directory can belong to
            // the next torrent, and a document pinned for a month would come back
            // with the type and the isolation of the file it used to be.
            response.setHeader("Cache-Control", "private, max-age=" + ct);
        } else if (ct >= 0) {
            if (ctype != null
                    && (ctype.contains("javascript")
                            || ctype.contains("text/")
                            || ctype.contains("image/")
                            || ctype.contains("font"))) {
                response.setHeader("Cache-Control", "private, max-age=" + ct + ", immutable");
            } else {
                response.setHeader("Cache-Control", "no-cache, private, max-age=" + ct);
            }
        } else {
            response.setHeader("Cache-Control", "private, max-age=" + ct + ", immutable");
        }
        writeFileSecurityHeaders(response, content);
    }


    /** <p>From Jetty HttpContent.java. */
    public interface HttpContent {
        /**
         * <p>Content type.
         *
         * @return the MIME type of the content, as sent in the Content-Type header
         */
        String getContentType();

        /**
         * <p>Last modified.
         *
         * @return the last modification time in milliseconds since the epoch
         */
        long getLastModified();

        /**
         * <p>In seconds.
         *
         * @return how long the content may be cached, in seconds
         */
        int getCacheTime();

        /**
         * <p>Content length.
         *
         * @return the size of the content in bytes
         */
        long getContentLength();

        /**
         * <p>Input stream.
         *
         * @return a fresh stream over the content, which the caller must close
         * @throws IOException if the content cannot be opened for reading
         */
        InputStream getInputStream() throws IOException;
    }

    /** <p>HTTP content backed by a file on disk. */
    private class FileContent implements HttpContent {
        /** <p>The file to serve. */
        private final File _file;

        /**
         * <p>Builds the content for one file.
         *
         * @param file the file to serve
         */
        public FileContent(File file) {
            _file = file;
        }

        /**
         * <p>The content type.
         *
         * @return the MIME type for the response header
         */
        public String getContentType() {
            return getMimeType(_file.toString());
        }

        /**
         * <p>The last modified time.
         *
         * @return the last modified
         */
        public long getLastModified() {
            return _file.lastModified();
        }

        /**
         * <p>The cache time.
         *
         * @return max-age in seconds for the Cache-Control header
         */
        public int getCacheTime() {
            return FILE_CACHE_CONTROL_SECS;
        }

        /**
         * <p>The content length.
         *
         * @return the byte length for the Content-Length header
         */
        public long getContentLength() {
            return _file.length();
        }

        /**
         * <p>The input stream.
         *
         * @return a stream over the response body
         */
        public InputStream getInputStream() throws IOException {
            if (getContentLength() > 4 * 1024 * 1024) {
                return new BufferedInputStream(new FileInputStream(_file), 64 * 1024);
            }
            return new BufferedInputStream(new FileInputStream(_file));
        }

        /**
         * <p>String form of the content.
         */
        @Override
        public String toString() {
            return "File \"" + _file + '"';
        }
    }

    /** <p>File content with byte limit. */
    private class LimitFileContent extends FileContent {
        /** <p>Most bytes to read, negative for all of them. */
        private final long _limit;

        /**
         * <p>Create a content provider for the file, limited to the given byte count.
         *
         * @param file the file to serve, read only from its start
         * @param limit max bytes to serve
         */
        public LimitFileContent(File file, long limit) {
            super(file);
            _limit = Math.min(limit, file.length());
        }

        /**
         * <p>The content length.
         *
         * @return the byte length for the Content-Length header
         */
        @Override
        public long getContentLength() {
            return _limit;
        }
    }

    /** <p>HTTP content backed by an entry in the war file. */
    private class JarContent implements HttpContent {
        /** <p>Path of the entry inside the war file. */
        private final String _path;

        /**
         * <p>Builds the content for one war entry.
         *
         * @param path the path of the entry inside the war file
         */
        public JarContent(String path) {
            _path = path;
        }

        /**
         * <p>The content type.
         *
         * @return the MIME type for the response header
         */
        public String getContentType() {
            return getMimeType(_path);
        }

        /**
         * <p>The last modified time.
         *
         * @return the last modified
         */
        public long getLastModified() {
            String cpath = getServletContext().getContextPath();
            String cname =
                    cpath.isEmpty()
                            ? "i2psnark"
                            : cpath.substring(1)
                                    .replace("/", "_"); // This won't work if we aren't at top level
            return (new File(_context.getBaseDir(), "webapps/" + cname + ".war")).lastModified();
        }

        /**
         * <p>The cache time.
         *
         * @return max-age in seconds for the Cache-Control header
         */
        public int getCacheTime() {
            return WAR_CACHE_CONTROL_SECS;
        }

        /**
         * <p>The content length.
         *
         * @return the byte length for the Content-Length header
         */
        public long getContentLength() {
            return -1;
        }

        /**
         * <p>The input stream.
         *
         * @return a stream over the response body
         */
        public InputStream getInputStream() throws IOException {
            InputStream rv = getServletContext().getResourceAsStream(_path);
            if (rv == null) {
                throw new IOException("Not found");
            }
            return rv;
        }

        /**
         * <p>String form of the servlet.
         */
        @Override
        public String toString() {
            return "Jar resource: " + _path;
        }
    }

    /**
     * <p>Load MIME type mappings from a resource file.
     *
     * @param resourcePath the resource path in the classpath, without ".properties" extension
     */
    protected void loadMimeMap(String resourcePath) {
        _mimeTypes.loadMimeMap(resourcePath);
    }

    /**
     * <p>The MIME type by filename extension.
     *
     * @param filename A file name
     * @return MIME type matching the longest dot extension of the file name.
     */
    protected String getMimeType(String filename) {
        String rv = _mimeTypes.getMimeByExtension(filename);
        if (rv != null) {
            return rv;
        }
        return getServletContext().getMimeType(filename);
    }

    /**
     * <p>Add a MIME type mapping for an extension.
     *
     * @param extension the file extension (without the dot)
     * @param type the MIME type to associate with the extension
     */
    protected void addMimeMapping(String extension, String type) {
        _mimeTypes.addMimeMapping(extension, type);
    }

    /**
     * <p>Simple version of {@code URIUtil.addPaths()}.
     *
     * @param base the base path
     * @param path the path to add (may be null)
     * @return the combined path
     */
    protected static String addPaths(String base, String path) {
        if (path == null) {
            return base;
        }
        if (path.equals("/")) {
            if (base.endsWith("/")) {
                return base;
            }
            return base + path;
        }
        String rv = (new File(base, path)).toString();
        if (SystemVersion.isWindows()) {
            rv = rv.replace("\\", "/");
        }
        return rv;
    }

    /**
     * <p>Simple version of {@code URIUtil.decodePath()}.
     * @param path the path to decode
     * @return the decoded path
     * @throws MalformedURLException if the path contains invalid escape sequences
     */
    protected static String decodePath(String path) throws MalformedURLException {
        if (!path.contains("%")) {
            return path;
        }
        try {
            URI uri = new URI(path.replace("[", "%5B").replace("]", "%5D"));
            return uri.getPath();
        } catch (URISyntaxException use) {
            // for ease of use, since a USE is not an IOE but a MUE is...
            throw new MalformedURLException(use.getMessage());
        }
    }

    /**
     * <p>Simple version of {@link org.klomp.snark.URIUtil#encodePath}.
     * @param path the path to encode
     * @return the encoded path
     */
    protected static String encodePath(String path) {
        return URIUtil.encodePath(path);
    }

    /**
     * <p>Write from in to out.
     *
     * @param in the input stream to read from
     * @param out the output stream to write to
     * @throws IOException if an I/O error occurs
     */
    private void copy(InputStream in, OutputStream out) throws IOException {
        copy(in, 0, out, -1);
    }

    /**
     * <p>Copy bytes from input stream to output stream.
     *
     * @param in the input stream to read from
     * @param skip the number of bytes to skip before copying
     * @param out the output stream to write to
     * @param len the number of bytes to copy, or -1 for all remaining bytes
     * @throws IOException if an I/O error occurs
     */
    private void copy(InputStream in, long skip, OutputStream out, final long len)
            throws IOException {
        ByteArray ba = _cache.acquire();
        byte[] buf = ba.getData();
        try {
            if (skip > 0) {
                DataHelper.skip(in, skip);
            }
            int read = 0;
            long tot = 0;
            boolean done = false;
            while ((read = in.read(buf)) != -1 && !done) {
                if (len >= 0) {
                    tot += read;
                    if (tot >= len) {
                        read -= (int) (tot - len);
                        done = true;
                    }
                }
                out.write(buf, 0, read);
            }
        } finally {
            _cache.release(ba, false);
            if (in != null) {
                try {
                    in.close();
                } catch (IOException ioe) { /* ignored */ }
            }
            if (out != null) {
                try {
                    out.close();
                } catch (IOException ioe) { /* ignored */ }
            }
        }
    }
}
