package net.i2p.servlet;

import java.io.IOException;
import java.io.PrintWriter;
import java.io.StringWriter;
import java.nio.charset.Charset;
import javax.servlet.ServletException;
import javax.servlet.http.HttpServlet;
import javax.servlet.http.HttpServletRequest;
import javax.servlet.http.HttpServletResponse;
import net.i2p.CoreVersion;
import net.i2p.I2PAppContext;
import net.i2p.data.DataHelper;
import net.i2p.util.NativeBigInteger;
import net.i2p.util.Translate;
import org.eclipse.jetty.server.Server;

/**
 * <p>Common servlet for errors
 * This is intended for webapps and local plugins.
 * It is not appropriate for eepsites or remotely-accessible plugins,
 * as it uses local console resources.
 *
 * See http://www.eclipse.org/jetty/documentation/current/custom-error-pages.html
 * for how to add to web.xml or see examples in bundled webapps.
 *
 * Init parameters:
 * <ul>
 * <li>CSSPath - absolute URL of CSS to reference, starting with /, defaults to console theme
 * <li>name - webapp or plugin name, will be translated with bundle, e.g. SusiMail
 * <li>bundle - package of translation bundle, e.g. net.i2p.susimail.web.messages
 * </ul>
 *
 * Most strings are translated with the console bundle, as we're using the same strings
 * as in error.jsp and error500.jsp.
 *
 * Supported error codes: 403, 404, and 500+.
 * Others must be added here.
 *
 * @since 0.9.34 adapted from routerconsole error.jsp, error500.jsp, and CSSHelper
 */
public class ErrorServlet extends HttpServlet {

    /** <p>Fixed id, the servlet is never serialized across versions. */
    private static final long serialVersionUID = 99356750L;
    /** <p>The context */
    private final I2PAppContext _context;
    /** <p>Console bundle name */
    private static final String CONSOLE_BUNDLE_NAME = "net.i2p.router.web.messages";
    /** <p>Theme property name */
    private static final String PROP_THEME_NAME = "routerconsole.theme";
    /** <p>Default theme */
    private static final String DEFAULT_THEME = "dark";
    /** <p>Base theme path */
    private static final String BASE_THEME_PATH = "/themes/console/";
    /** <p>Default icon */
    private static final String DEFAULT_ICO = "images/favicon.svg";
    /** <p>Default CSS */
    private static final String DEFAULT_CSS = "console.css";
    /** <p>Proxy CSS */
    private static final String PROXY_CSS = "proxy.css";
    /** <p>to be added to head */
    private final String _icoPath = BASE_THEME_PATH + DEFAULT_ICO;
    /** <p>The CSS path */
    private String _cssPath;
    /** <p>for webapp translation */
    private String _webappName;
    /** <p>The bundle name */
    private String _bundleName;
    /** <p>The default bundle */
    private String _defaultBundle;

    /**
     * <p>Servlet for rendering error pages in webapps and plugins.
     */
    public ErrorServlet() {
        super();
        _context = I2PAppContext.getGlobalContext();
    }

    /**
     * <p>Load CSS path, webapp name, and bundle from init parameters.
     */
    @Override
    public void init() throws ServletException {
        super.init();
        _cssPath = getInitParameter("CSSPath");
        if (_cssPath == null) {
            String dir = BASE_THEME_PATH + _context.getProperty(PROP_THEME_NAME, DEFAULT_THEME);
            _cssPath = dir + '/' + DEFAULT_CSS;
        }
        _webappName = getInitParameter("name");
        if (_webappName == null) {_webappName = "unknown";}
        _bundleName = getInitParameter("bundle");
        _defaultBundle = _bundleName != null ? _bundleName : CONSOLE_BUNDLE_NAME;
    }

    /**
     * <p>Handle GET request and render error page HTML.
     */
    @Override
    protected void doGet(HttpServletRequest req, HttpServletResponse resp) throws ServletException, IOException {
        resp.setCharacterEncoding("UTF-8");
        resp.setHeader("X-Content-Type-Options", "nosniff");
        resp.setHeader("Accept-Ranges", "none");
        resp.setHeader("Cache-Control", "private, no-cache, max-age=3600");
        resp.setHeader("Pragma", "no-cache");
        // add unsafe-inline script-src to allow iframe escape to function
        resp.setHeader("Content-Security-Policy", "default-src 'self'; style-src 'self' 'unsafe-inline'; img-src 'self' data:; form-action 'none'; object-src 'none'; media-src 'none'");
        Integer ERROR_CODE = (Integer) req.getAttribute("javax.servlet.error.status_code");
        String ERROR_URI = (String) req.getAttribute("javax.servlet.error.request_uri");
        String ERROR_MESSAGE = (String) req.getAttribute("javax.servlet.error.message");
        Throwable ERROR_THROWABLE = (Throwable) req.getAttribute("javax.servlet.error.exception");
        int errorCode = ERROR_CODE != null ? ERROR_CODE.intValue() : 0;
        if (ERROR_CODE != null) {resp.setStatus(errorCode);}
        if (ERROR_URI == null) {ERROR_URI = "";}
        else {ERROR_URI = DataHelper.escapeHTML(ERROR_URI);}
        if (ERROR_MESSAGE == null) {ERROR_MESSAGE = "";}
        else {ERROR_MESSAGE = DataHelper.escapeHTML(ERROR_MESSAGE);}
        if (errorCode == 404 &&
            (ERROR_URI.endsWith(".png") ||
             ERROR_URI.endsWith(".jpg") ||
             ERROR_URI.endsWith(".gif") ||
             ERROR_URI.endsWith(".ico") ||
             ERROR_URI.endsWith(".svg") ||
             ERROR_URI.endsWith(".txt") ||
             ERROR_URI.endsWith(".js") ||
             ERROR_URI.endsWith(".css"))) {
            // keep it simple
            resp.setContentType("text/plain");
            PrintWriter out = resp.getWriter();
            out.println(_t("Error {0}", 404) + ": " + ERROR_URI + ' ' + _t("not found"));
            out.close();
            return;
        }
        resp.setContentType("text/html");
        PrintWriter out = resp.getWriter();
        String themePath = BASE_THEME_PATH + _context.getProperty(PROP_THEME_NAME, DEFAULT_THEME) + "/";
        out.print("<!DOCTYPE HTML>\n");
        out.print("<html>\n<head>\n<title>");
        if (errorCode == 404) {out.print(_t("Error 404: Page Not Found").replace("Page", "Resource"));}
        else {out.print(_t("Error 500: Internal Error"));}
        out.print("</title>\n");
        out.print("<meta http-equiv=\"Content-Type\" content=\"text/html; charset=utf-8\">\n");
        out.print("<link href=\"" + _cssPath + '?' + CoreVersion.VERSION + "\" rel=stylesheet>\n");
        out.print("<link href=\"" + themePath + PROXY_CSS + "\" rel=stylesheet>\n");
        if (_icoPath != null)
            out.print("<link rel=icon href=\"" + _icoPath + "\">\n");
        out.print("<script>if (top.location.href !== location.href) top.location.href = location.href;</script>\n"); // breakout of iframe
        out.print("<script src=\"/js/iframeResizer/iframeResizer.contentWindow.js\"></script>\n"); // or ensure embedded correctly elsewise
        out.print("</head>\n<body id=servletError>\n");
        out.print("<div class=logo>");
        out.print("<a href=\"/\" title=\"" + _t("Router Console") + "\"><img src=\"" + themePath +
                  "/images/i2plogo.png\" alt=\"" + _t("I2P Router Console").replace("I2P", "I2P+") +
                  "\" border=0></a>\n<hr>\n");
        out.print("<a href=\"/config\">" + _t("Configuration") + "</a> <a href=\"/help\">" + _t("Help") + "</a>");
        out.print("</div>\n");
        out.print("<div class=warning id=warning>\n");
        out.print("<h3>" + _w(_webappName) + ": ");
        if (errorCode == 404) {out.print(_t("Page Not Found").replace("Page", "Resource"));}
        else {out.print(_t("Internal Server Error"));}
        out.print("</h3>\n");
        outputMessage(out, errorCode, ERROR_MESSAGE, ERROR_URI, ERROR_THROWABLE);
        out.print("<span data-iframe-height></span>\n</div>\n</body>\n</html>");
        out.close();
    }

    /**
     * <p>Needed if the errored page was a POST
     * @since 0.9.35
     */
    @Override
    protected void doPost(HttpServletRequest req, HttpServletResponse resp) throws ServletException, IOException {
        doGet(req, resp);
    }

    /**
     * <p>Override for specific cases.
     * This supports 403, 404, and 500+.
     * Output HTML that goes inside the div.
     *
     * @param out where the HTML is written
     * @param errorCode e.g. 404
     * @param errorMsg non-null, may be empty, already HTML-escaped
     * @param errorURI non-null, may be empty, already HTML-escaped
     * @param errorCause may be null
     */
    protected void outputMessage(PrintWriter out, int errorCode, String errorMsg, String errorURI, Throwable errorCause) {
        String themePath = BASE_THEME_PATH + _context.getProperty(PROP_THEME_NAME, DEFAULT_THEME) + "/";
        printStylesheet(out, themePath);
        if (errorCode == 404) {print404Error(out, errorURI);}
        else if (errorCode == 403 || errorCode >= 500 || errorCause != null) {printInternalError(out, errorCode, errorMsg, errorURI, errorCause);}
        else {printUnsupportedError(out, errorCode);}
    }

    /**
     * <p>Links the theme's stylesheet into the error page.
     *
     * @param out where the page is written
     * @param themePath path of the active theme
     */
    private void printStylesheet(PrintWriter out, String themePath) {
        out.print("<link href=\"" + themePath + PROXY_CSS + "\" rel=stylesheet>\n");
        out.print("<style>#xhr{opacity:1!important;animation:none!important}</style>\n");
    }

    /**
     * <p>Writes the not-found error page.
     *
     * @param out where the page is written
     * @param errorURI the address that was not found
     */
    private void print404Error(PrintWriter out, String errorURI) {
        out.print("<p>" + _t("Sorry! You appear to be requesting a non-existent Router Console page or resource.") + "</p>\n");
        out.print("<hr>\n");
        out.print("<p><b>" + _t("Error {0}", 404) + ": " + errorURI + "&nbsp;" + _t("not found") + "</b></p>\n");
    }

    /**
     * <p>Writes the internal error page.
     *
     * @param out where the page is written
     * @param errorCode the HTTP status to show
     * @param errorMsg the message to show
     * @param errorURI the address that failed
     * @param errorCause the exception, may be null
     */
    private void printInternalError(PrintWriter out, int errorCode, String errorMsg, String errorURI, Throwable errorCause) {
        out.print("<p><b>" + _t("Sorry! There has been an internal error.") + "</b></p>\n");
        out.print("<hr>\n");
        out.print("<p>");
        out.print(_t("Please report bugs on {0} or {1}",
                       "<a href=\"https://github.com/I2PPlus/i2pplus/issues\" target=_blank>github.com</a>",
                       "<a href=\"http://git.idk.i2p/I2P_Developers/i2p.i2p/issues\" target=_blank>git.idk.i2p</a>"));
        out.print(".</p>\n");
        out.print("<p>" + _t("Please include this information in bug reports") + ":</p>\n");
        out.print("</div>\n");
        out.print("<div class=sorry id=warning2>\n");
        out.print("<h3>" + _t("Error Details") + "</h3>\n");
        out.print("<div id=stacktrace>\n");
        out.print("<p>" + _t("Error {0}", errorCode) + ": " + errorURI + "&nbsp;" + errorMsg + "</p>\n");
        if (errorCause != null && _context.getBooleanProperty("routerconsole.showErrorStack")) {
            out.print("<p>" + getSanitizedStackTrace(errorCause) + "</p>\n");
        } else if (errorCause != null && errorMsg.isEmpty()) {
            out.print("<p>" + DataHelper.escapeHTML(errorCause.getMessage()) + "</p>\n");
        }
        out.print("</div>\n");
        out.print("<h3>" + _t("I2P Version and Running Environment").replace("I2P", "I2P+") + "</h3>\n");
        printSystemInfo(out);
        out.print("<p>" + _t("Note that system information, log timestamps, and log messages may provide clues to your location; please review everything you include in a bug report.") + "</p>\n");
    }

    /**
     * <p>Writes the method-not-supported page.
     *
     * @param out where the page is written
     * @param errorCode the HTTP status to show
     */
    private void printUnsupportedError(PrintWriter out, int errorCode) {
        out.print("<p>" + _t("Unsupported error") + " " + errorCode + "</p>\n");
    }

    /**
     * <p>Formats a stack trace with the paths stripped.
     *
     * @param errorCause the exception to format
     * @return the trace to show, null if there is none
     */
    private String getSanitizedStackTrace(Throwable errorCause) {
        StringWriter sw = new StringWriter(2048);
        PrintWriter pw = new PrintWriter(sw);
        errorCause.printStackTrace(pw);
        pw.flush();
        String trace = sw.toString();
        trace = trace.replace("&", "&amp;")
                     .replace("<", "&lt;")
                     .replace(">", "&gt;")
                     .replace("\n", "<br>&nbsp;&nbsp;&nbsp;&nbsp;\n");
        return trace;
    }

    /**
     * <p>Writes the router version block of the error page.
     *
     * @param out where the page is written
     */
    private void printSystemInfo(PrintWriter out) {
        String version = System.getProperty("router.version", CoreVersion.VERSION);
        out.print("<p id=sysinfo>");
        out.print("<b>" + _t("I2P version") + ":</b> " + version + "<br>");
        out.print("<b>" + _t("Java version") + ":</b> " + System.getProperty("java.vendor") + ' ' + System.getProperty("java.version") +
                    " (" + System.getProperty("java.runtime.name") + ' ' + System.getProperty("java.runtime.version") + ")<br>");
        out.print("<b>" + _t("Wrapper version") + ":</b> " + System.getProperty("wrapper.version", "none") + "<br>");
        try {
            out.print("<b>" + _t("Server version") + ":</b> " + Server.getVersion() + "<br>");
        } catch (Throwable t) {
            // ignore
        }
        out.print("<b>" + _t("Platform") + ":</b> " + System.getProperty("os.name") + ' ' + System.getProperty("os.arch") +
                    ' ' + System.getProperty("os.version") + "<br>");
        out.print("<b>" + _t("Processor") + ":</b> " + NativeBigInteger.cpuModel() + " (" + NativeBigInteger.cpuType() + ")<br>");
        out.print("<b>Jbigi:</b> " + NativeBigInteger.loadStatus() + "<br>");
        out.print("<b>" + _t("Encoding") + ":</b> " + System.getProperty("file.encoding") + "<br>");
        out.print("<b>" + _t("Charset") + ":</b> " + Charset.defaultCharset().name());
        out.print("</p>\n");
    }

    /**
     * <p>Translate a string using the webapp bundle.
     *
     * @param s the string to translate
     * @return the translated string
     */
    protected String _w(String s) {return Translate.getString(s, _context, _defaultBundle);}

    /**
     * <p>Translate a string using the console bundle.
     *
     * @param s the string to translate
     * @return the translated string
     */
    protected String _t(String s) {return Translate.getString(s, _context, CONSOLE_BUNDLE_NAME);}

    /**
     * <p>Translate a string using the console bundle.
     *
     * @param s the string to translate
     * @param o argument substituted into the translation
     * @return the translated string
     */
    protected String _t(String s, Object o) {return Translate.getString(s, o, _context, CONSOLE_BUNDLE_NAME);}

    /**
     * <p>Translate a string using the console bundle.
     *
     * @param s the string to translate
     * @param o argument substituted into the translation
     * @param o2 second argument substituted into the translation
     * @return the translated string
     */
    protected String _t(String s, Object o, Object o2) {return Translate.getString(s, o, o2, _context, CONSOLE_BUNDLE_NAME);}

}
