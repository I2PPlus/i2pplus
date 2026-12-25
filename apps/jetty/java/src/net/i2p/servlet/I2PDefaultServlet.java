// License: Apache 2.0 / EPL 1.0. See docs/LICENSES.md
package net.i2p.servlet;

import java.io.IOException;
import java.text.Collator;
import java.text.DateFormat;
import java.text.SimpleDateFormat;
import java.util.Comparator;
import java.util.Date;
import java.util.Locale;
import java.util.TimeZone;
import javax.servlet.ServletContext;
import javax.servlet.ServletException;
import javax.servlet.UnavailableException;
import javax.servlet.http.HttpServletRequest;
import javax.servlet.http.HttpServletResponse;
import net.i2p.data.DataHelper;
import net.i2p.util.Log;
import org.eclipse.jetty.server.handler.ContextHandler;
import org.eclipse.jetty.servlet.DefaultServlet;
import org.eclipse.jetty.servlet.ErrorPageErrorHandler;
import org.eclipse.jetty.util.StringUtil;
import org.eclipse.jetty.util.URIUtil;
import org.eclipse.jetty.util.resource.Resource;
import org.eclipse.jetty.util.resource.ResourceCollection;

import java.nio.charset.StandardCharsets;
/**
 * <p>Extends DefaultServlet to set locale for the displayed time of directory listings,
 * to prevent leaking of the locale.
 *
 * @since 0.9.31
 */
public class I2PDefaultServlet extends DefaultServlet {
    /**
     * <p>Constructor. Jetty instantiates the servlet itself and {@link #init()} picks up the
     * context handler and resource base, so a bare instance is the starting state.
     */
    public I2PDefaultServlet() {}

    /** <p>Our own logger; the Jetty superclass exposes none we can reach. */
    private static final Log _log = new Log(I2PDefaultServlet.class);

    /**
     * <p>The context handler, a shadow of a private field in the superclass.
     */
    private ContextHandler _contextHandler;
    /** <p>Whether directory listing is allowed */
    private boolean _dirAllowed = true;
    /** <p>Whether ETags are enabled */
    private boolean _etags = true;
    /** <p>The resource base */
    private Resource _resourceBase;
    /** <p>The stylesheet resource */
    private Resource _stylesheet;
    /** <p>Date format for directory listing */
    private static final String FORMAT = "dd MMM yyyy HH:mm";
    /** <p>Date format for Last-Modified header */
    private static final String LAST_MODIFIED_FORMAT = "EEE, dd MMM yyyy HH:mm:ss zzz";

    /**
     * <p>Overridden to save local copies of dirAllowed, locale, resourceBase, and stylesheet.
     * Calls super.
     */
    @Override
    public void init() throws UnavailableException {
        super.init();
        _dirAllowed=getInitBoolean("dirAllowed",_dirAllowed);
        _etags=getInitBoolean("etags",_etags);

        String rb=getInitParameter("resourceBase");
        if (rb != null) {
            try {_resourceBase=_contextHandler.newResource(rb);}
            catch (Exception e){throw new UnavailableException(e.toString());}
        }

        String css=getInitParameter("stylesheet");
        try {
            if (css != null) {
                _stylesheet = Resource.newResource(css);
                if (!_stylesheet.exists()) {_stylesheet = null;}
            }
            if (_stylesheet == null) {
                _stylesheet = Resource.newResource(this.getClass().getResource("/jetty-dir.css"));
            }
        }
        catch(Exception e) { /* ignored */ }

    }

    /**
     * <p>Overridden to save the result
     * Calls super.
     */
    @Override
    protected ContextHandler initContextHandler(ServletContext servletContext) {
        ContextHandler rv = super.initContextHandler(servletContext);
        _contextHandler = rv;
        // Not Jetty's own handler: it ranks the client's Accept header by quality
        // with a sort that is quadratic in the number of values, and every status
        // with no page mapped below runs that sort on the sender's header before
        // it answers.
        ErrorPageErrorHandler errorHandler = new I2PErrorPageErrorHandler();
        errorHandler.addErrorPage(403, "/.resources/403.html");
        errorHandler.addErrorPage(404, "/.resources/404.html");
        rv.setErrorHandler(errorHandler);
        return rv;
    }

    /**
     * <p>Reads an init parameter as a true/false value, copied from Tomcat's
     * DefaultServlet unchanged.
     *
     * @param name the parameter's name
     * @param dft the value to use when it is not set
     * @return the parameter's value, or the default
     */
    private boolean getInitBoolean(String name, boolean dft) {
        String value = getInitParameter(name);
        if (value == null || value.isEmpty()) {return dft;}
        return (value.startsWith("t") ||
                value.startsWith("T") ||
                value.startsWith("y") ||
                value.startsWith("Y") ||
                value.startsWith("1"));
    }

    /**
     * <p>Copied and modified from {@link DefaultServlet}.java.
     * Overridden to set the Locale for the dates.
     *
     * Get the resource list as a HTML directory listing.
     */
    @Override
    protected void sendDirectory(HttpServletRequest request, HttpServletResponse response,
                                 Resource resource, String pathInContext) throws IOException {
        if (!_dirAllowed) {
            response.sendError(HttpServletResponse.SC_FORBIDDEN);
            return;
        }

        byte[] data = null;
        String base = URIUtil.addPaths(request.getRequestURI(),URIUtil.SLASH);

        //If the DefaultServlet has a resource base set, use it
        if (_resourceBase != null) {
            if (_resourceBase instanceof ResourceCollection) { // handle ResourceCollection
                resource=_resourceBase.addPath(pathInContext);
            }
        }
        //Otherwise, try using the resource base of its enclosing context handler
        else if (_contextHandler.getBaseResource() instanceof ResourceCollection) {
            resource=_contextHandler.getBaseResource().addPath(pathInContext);
        }

        String dir = getListHTML(resource, base, pathInContext.length()>1);
        if (dir == null) {
            response.sendError(HttpServletResponse.SC_FORBIDDEN, "No directory");
            return;
        }

        data=dir.getBytes(StandardCharsets.UTF_8);
        response.setContentType("text/html; charset=UTF-8");
        response.setContentLength(data.length);
        response.getOutputStream().write(data);
    }

    /**
     * <p>Copied and modified from Resource.java
     * Modified to set the Locale for the dates.
     *
     * Get the resource list as a HTML directory listing.
     * @param res the directory resource to render as a listing
     * @param base The base URL
     * @param parent True if the parent directory should be included
     * @return String of HTML
     * @throws IOException declared on the copied method, but every call that throws it is caught here
     */
    private static String getListHTML(Resource res, String base, boolean parent) throws IOException {
        base = URIUtil.canonicalPath(base);
        if (base == null || !res.isDirectory()) {return null;}

        String[] ls = res.list();
        if (ls == null) {return null;}
        DataHelper.sort(ls, new FileComparator(res));

        String decodedBase = URIUtil.decodePath(base);
        String title =       "Directory: " + deTag(decodedBase);
        String pwd =         "Directory: <a href=\"" + deTag(decodedBase) + "\">" + deTag(decodedBase) + "</a>";
        String inlineCSS =   "<style>\n" +
                             "#dirlist {margin: 2.5%; padding: 0; font-family: Open Sans, Segoe UI, Droid Sans, Noto Sans, sans-serif; " +
                             "font-size: 11pt; color: #333; border: 1px solid #ddd; background: #999}\n" +
                             "table {border-collapse: collapse}\n" +
                             "b, th {font-weight: 700; font-size: 90%}\n" +
                             "tr:nth-child(odd) {background: #eee}\n" +
                             "tr:nth-child(even) {background: #ddd}\n" +
                             "tr:hover {background: #ffd}\n" +
                             "#dirlist th, #dirlist td {padding: 4px 8px}\n" +
                             "#dirlist th {border-bottom: 1px solid #ddd; background: #fff}\n" +
                             "#dirlist td:nth-child(n+2) {font-size: 90%}\n" +
                             "h1 {margin: -1px -1px 0; padding: 5px 8px; font-size: 14pt; background: #f2f2f2; " +
                             "border: 1px solid #ddd}\n" +
                             "#dirlist a {text-decoration: none; outline: none; color: #b33}\n" +
                             "#dirlist td a {width: 100%; display: inline-block; font-weight: 600}\n" +
                             "#dirlist a:visited {color: #700}\n" +
                             "#dirlist a:hover, #dirlist a:focus {color: #d30}\n" +
                             "</style>\n";
        String tableHeader = "<table border=0 width=100% class=listing>\n" +
                             "<thead>\n<tr><th align=left class=name><b>Name</b></th>" +
                             "<th align=right nowrap class=lastmodified><b>Last modified (UTC)</b></th>" +
                             "<th align=right nowrap class=size><b>Size (bytes)</b></th></tr>\n</thead>\n<tbody>\n";
        StringBuilder buf=new StringBuilder(4096);
        buf.append("<!DOCTYPE HTML>\n<html>\n<head>\n<title>").append(title).append("</title>\n<meta charset=utf-8>\n")
           .append(inlineCSS)
           .append("<link href=/.resources/jetty-dir.css rel=stylesheet>\n")
           .append("</head>\n<body id=dirlist>\n<h1>").append(pwd).append("</h1>\n")
           .append(tableHeader);
        if (parent) {
            buf.append("<tr><td class=name><a href=\"").append(URIUtil.addPaths(base,"../"))
               .append("\">Parent Directory</a></td><td class=lastmodified></td><td class=size></td></tr>\n");
        }

        String encodedBase = hrefEncodeURI(base);

        DateFormat dfmt = new SimpleDateFormat(FORMAT, Locale.UK);
        TimeZone utc = TimeZone.getTimeZone("GMT");
        dfmt.setTimeZone(utc);
        for (int i = 0; i < ls.length; i++) {
            Resource item;
            try {item = res.addPath(ls[i]);}
            catch (IOException ioe) {
                System.out.println("Skipping file in directory listing: " + ioe.getMessage());
                continue;
            } catch (RuntimeException re) {
                // Jetty bug, addPath() argument must be unencoded,
                // but does not escape [],so it throws an unchecked exception:
                //
                // java.nio.file.InvalidPathException:
                // Illegal character in path at index xx: file:/home/.../[test].txt: [test].txt
                //   at org.eclipse.jetty.util.resource.FileResource.addPath(FileResource.java:213)
                //   ...
                //
                //  Catch here and continue so we show the rest of the listing,
                // and don't output the full path in the error page
                // TODO actually handle it
                System.out.println("Skipping file in directory listing: " + re.getMessage());
                continue;
            }

            if (!(ls[i].startsWith(".") || ls[i].equals("jetty-dir.css") || ls[i].equals("favicon.ico") || ls[i].equals("favicon.svg") ||
                  ls[i].equals("favicon.png") || ls[i].endsWith("~") || ls[i].endsWith("_") || ls[i].endsWith(".bak") ||
                  ls[i].endsWith(".backup") || ls[i].endsWith(".orig") || ls[i].endsWith(".old") || ls[i].endsWith("_files/"))) {
                buf.append("<tr><td class=name><a href=\"");

                String path = URIUtil.addPaths(encodedBase,URIUtil.encodePath(ls[i]));
                boolean isDir = item.isDirectory();
                buf.append(path);

                if (isDir && !path.endsWith("/")) {buf.append(URIUtil.SLASH);}
                buf.append("\">").append(deTag(ls[i])).append("</a></td><td width=1% nowrap class=lastmodified>")
                   .append(dfmt.format(new Date(item.lastModified())))
                   .append("</td><td width=1% align=right class=size>");
                if (!isDir) {buf.append(item.length());}
                buf.append("</td></tr>\n");
            }
        }
        buf.append("</tbody>\n</table>\n").append("</body>\n</html>\n");

        return buf.toString();
    }

    /**
     * <p>Compares files in directory listing, directories before files.
     *
     * @since 0.9.51
     */
    private static class FileComparator implements Comparator<String> {
        /** <p>Order to apply to the file names. */
        private final Comparator<Object> _coll;
        /** <p>The directory whose contents are compared. */
        private final Resource _base;

        /**
         * <p>Compares files against the base resource.
         *
         * @param base the resource base for resolving file entries
         */
        public FileComparator(Resource base) {
            _base = base;
            _coll = Collator.getInstance(Locale.US);
        }

        /**
         * <p>Compare two file or directory names, directories first.
         */
        public int compare(String a, String b) {
            try {
                Resource ra = _base.addPath(a);
                Resource rb = _base.addPath(b);
                boolean da = ra.isDirectory();
                boolean db = rb.isDirectory();
                if (da && !db) return -1;
                if (!da && db) return 1;
            } catch (Exception e) { /* ignored */ } // see above
            return _coll.compare(a, b);
        }
    }

    /**
     * <p>Copied unchanged from Resource.java
     *
     * Encode any characters that could break the URI string in an HREF.
     * Such as &lt;a href="/path/to;&lt;script&gt;Window.alert("XSS"+'%20'+"here");&lt;/script&gt;"&gt;Link&lt;/a&gt;
     *
     * The above example would parse incorrectly on various browsers as the "&lt;" or '"' characters
     * would end the href attribute value string prematurely.
     *
     * @param raw the text to be placed inside the href, not yet encoded
     * @return the defanged text.
     */
    private static String hrefEncodeURI(String raw) {
        StringBuffer buf = null;

        loop:
        for (int i = 0; i < raw.length(); i++) {
            char c = raw.charAt(i);
            switch(c) {
                case '\'':
                case '"':
                case '<':
                case '>':
                    buf=new StringBuffer(raw.length()<<1);
                    break loop;
            }
        }
        if (buf == null) {return raw;}

        for (int i = 0; i < raw.length(); i++) {
            char c = raw.charAt(i);
            switch(c) {
              case '"':
                  buf.append("%22");
                  continue;
              case '\'':
                  buf.append("%27");
                  continue;
              case '<':
                  buf.append("%3C");
                  continue;
              case '>':
                  buf.append("%3E");
                  continue;
              default:
                  buf.append(c);
                  continue;
            }
        }

        return buf.toString();
    }

    /**
     * <p>Copied unchanged from Resource.java
     *
     * @param raw the text to strip XML markup from
     * @return the sanitized text, safe to embed in the directory listing
     */
    private static String deTag(String raw) {return StringUtil.sanitizeXmlString(raw);}

    /**
     * <p>Whether every percent sign in a raw query string is followed by two hex
     * digits, which is the encoding Jetty's parameter parser requires. It throws
     * BadMessageException on anything else, from inside the welcome-file forward,
     * and logs the stack. Package-visible so the rule is testable without a request.
     *
     * @param raw the raw, undecoded query string
     * @return true if Jetty can decode it
     * @since 0.9.72+
     */
    static boolean isPercentEncoded(String raw) {
        for (int i = 0; i < raw.length(); i++) {
            if (raw.charAt(i) != '%')
                continue;
            if (i + 2 >= raw.length() || !isHex(raw.charAt(i + 1)) || !isHex(raw.charAt(i + 2)))
                return false;
            i += 2;
        }
        return true;
    }

    /**
     * <p>Whether a character is a hexadecimal digit, upper or lower case.
     *
     * @param c the character to test
     * @return true for 0-9, a-f and A-F
     */
    private static boolean isHex(char c) {
        return c >= '0' && c <= '9' || c >= 'a' && c <= 'f' || c >= 'A' && c <= 'F';
    }

    /**
     * <p>Puts the two response headers an eepsite should not be served without on the
     * response, then runs the request. Skipped for a response that already carries
     * them, so a filter or a context that chose its own policy wins.
     * <p>
     * Without nosniff, a browser given a file of the wrong type back from an eepsite
     * guesses, and a text upload beginning with a tag runs as script in that eepsite's
     * origin. Without no-referrer, a page on an eepsite that links out sends the
     * eepsite's own address, base32 host included, to the site being linked to.
     *
     * @param request the request being served
     * @param response the response the headers are set on
     * @throws ServletException if the request cannot be handled
     * @throws IOException if the response cannot be written
     * @since 0.9.72+
     */
    @Override
    protected void service(HttpServletRequest request, HttpServletResponse response) throws ServletException, IOException {
        setSecurityHeaders(response);
        super.service(request, response);
    }

    /**
     * <p>Adds the nosniff and no-referrer headers to the response, each only if the
     * response does not already carry it. Package-visible for testing.
     *
     * @param response the response to set the headers on
     * @since 0.9.72+
     */
    static void setSecurityHeaders(HttpServletResponse response) {
        if (!response.containsHeader("X-Content-Type-Options"))
            response.setHeader("X-Content-Type-Options", "nosniff");
        if (!response.containsHeader("Referrer-Policy"))
            response.setHeader("Referrer-Policy", "no-referrer");
    }

    /**
     * <p>Handle GET request, set Last-Modified header, delegate to super.
     */
    @Override
    protected void doGet(HttpServletRequest request, HttpServletResponse response) throws ServletException, IOException {
        // Jetty's welcome-file forward merges the query parameters, and a query it
        // cannot decode throws BadMessageException from inside that forward, which
        // Jetty's Server logger then prints with a 25-frame stack - 3,119 stack
        // lines, 45% of a 4-minute log. Parse the query here, where the failure is
        // ours to answer. Jetty memoizes the parse, so this does not duplicate the
        // work the forward would have done, and the rule stays Jetty's own: a
        // hand-rolled check of %xx escapes misses the raw spaces, angle brackets,
        // braces and non-ASCII bytes that Jetty also rejects.
        try {
            request.getParameterMap();
        } catch (RuntimeException re) {
            // setStatus, not sendError: sendError runs the same forward that throws
            if (_log.shouldDebug())
                _log.debug("Rejecting a request with an undecodable query -> " + DataHelper.messageOf(re));
            response.setStatus(HttpServletResponse.SC_BAD_REQUEST);
            response.setContentType("text/plain");
            response.setCharacterEncoding("UTF-8");
            response.getWriter().write("Bad query encoding");
            return;
        }
        String resourcePath = request.getRequestURI().substring(request.getContextPath().length()); // Get the resource path from the request URI
        Resource resource = getResource(resourcePath); // Call the super implementation to handle the request and obtain the resource
        if(resource == null) {
            response.sendError(HttpServletResponse.SC_NOT_FOUND);
            return;
        }

        long lastModified = resource.lastModified(); // Set the Last-Modified header to the last modified date of the resource
        if(lastModified > 0) {
            SimpleDateFormat sdf = new SimpleDateFormat(LAST_MODIFIED_FORMAT, Locale.US);
            sdf.setTimeZone(TimeZone.getTimeZone("GMT"));
            response.setHeader("Last-Modified", sdf.format(new Date(lastModified)));
        }

        super.doGet(request, response); // Let the super implementation handle the response
    }

    /**
     * <p>The cached resource for the path, if any.
     *
     * @return the resource for the path, or the first extension alias that
     * resolves when the aliases init parameter is "true", else null
     */
    @Override
    public Resource getResource(String path) {
        Resource resource = super.getResource(path); // First, try to get the resource with the requested path

        if (resource != null || !"true".equals(getInitParameter("aliases"))) {
            return resource; // If a resource is found or aliases are not enabled, return it
        }

        // Aliases are enabled, so try to find a resource with a different extension
        int dotIndex = path.lastIndexOf(".");
        if (dotIndex != -1) {
            String pathWithoutExtension = path.substring(0, dotIndex);
            String[] aliases = {
                pathWithoutExtension + ".gif",
                pathWithoutExtension + ".htm",
                pathWithoutExtension + ".jpeg",
                pathWithoutExtension + ".jpg",
                pathWithoutExtension + ".php",
                pathWithoutExtension + ".png",
                pathWithoutExtension + ".shtml",
                pathWithoutExtension + ".webp",
                pathWithoutExtension + ".xhtml"
            };

            for (String alias : aliases) {
                resource = super.getResource(alias);
                if (resource != null) {return resource;} // If a resource is found with a different extension, return it
            }
        }

        return null; // If no resource is found, return null
    }

}
