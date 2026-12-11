package net.i2p.router.web;

import java.io.File;
import java.io.IOException;
import java.util.Locale;
import java.util.Map;
import javax.servlet.ServletException;
import javax.servlet.http.HttpServletRequest;
import javax.servlet.http.HttpServletResponse;
import net.i2p.I2PAppContext;
import org.eclipse.jetty.server.Request;
import org.eclipse.jetty.server.handler.HandlerWrapper;
import org.eclipse.jetty.server.session.SessionHandler;
import org.eclipse.jetty.servlet.ServletHandler;
import org.eclipse.jetty.webapp.WebAppContext;

/**
 * <p>Convert foo.jsp to foo_xx.jsp for language xx.
 * This is appropriate for jsps with large amounts of text.
 * <p>
 * Also, as of 0.8.2, rewrite "/" and "/index.html" to "/index.jsp",
 * and "/foo" to "/foo.jsp".
 *
 */
public class LocaleWebAppHandler extends HandlerWrapper {
    /** <p>The router context whose locale is set. */
    private final I2PAppContext _context;
    /** <p>The webapp context whose locale is set. */
    private final WebAppContext _wac;

    /**
     * <p>Create handler for localized JSP resolution and Jetty integration.
     *
     * @param ctx app context supplying the {@code routerconsole.lang} property
     * @param path context path the console is served under
     * @param warPath filesystem location of the console WAR
     * @param tmpdir directory Jetty unpacks the WAR into
     * @param servletHandler handler holding the console servlets
     */
    public LocaleWebAppHandler(I2PAppContext ctx, String path, String warPath,
                                File tmpdir, ServletHandler servletHandler) {
        super();
        _context = ctx;
        _wac = new WebAppContext(warPath, path);
        setInitParams(WebAppStarter.INIT_PARAMS);
        _wac.setTempDirectory(tmpdir);
        _wac.setExtractWAR(false);
        _wac.setSessionHandler(new SessionHandler());
        _wac.setServletHandler(servletHandler);
        setHandler(_wac);
    }

    /**
     * <p>Handle foo.jsp by converting to foo_xx.jsp
     * for language xx, where xx is the language for the default locale,
     * or as specified in the {@code routerconsole.lang} property.
     * Unless language == "en".
     */
    @Override
    public void handle(String pathInContext,
                       Request baseRequest,
                       HttpServletRequest httpRequest,
                       HttpServletResponse httpResponse)
         throws IOException, ServletException
    {

        // transparent rewriting
        if (pathInContext.equals("/") || pathInContext.equals("/index.html")) {
            // home page
            pathInContext = "/index.jsp";
        }
        if (pathInContext.equals("/help/") || pathInContext.equals("/help/index")) {
            // help section table of contents
            pathInContext = "/help/index.jsp";
        }
        if ((pathInContext.contains("/help/") && (!pathInContext.endsWith(".jsp")))) {
            pathInContext += ".jsp";
        } else if ((pathInContext.indexOf('/', 1) < 0) &&
                   (!pathInContext.endsWith(".jsp")) &&
                   (!pathInContext.endsWith(".log")) &&
                   (!pathInContext.endsWith(".txt")) &&
                   (!pathInContext.equals("/login")) &&
                   (!pathInContext.equals("/logout"))) {
            // add .jsp to pages at top level
            pathInContext += ".jsp";
        }

        String newPath = pathInContext;
        // We only ended up doing this for help.jsp, so save some effort
        // unless we translate more pages like this
        if (pathInContext.equals("/help.jsp")) {
            int len = pathInContext.length();
            // ...but leave foo_xx.jsp alone
            if (len < 8 || pathInContext.charAt(len - 7) != '_') {
                String lang = _context.getProperty(Messages.PROP_LANG);
                if (lang == null || lang.length() <= 0)
                    lang = Locale.getDefault().getLanguage();
                if (lang != null && !lang.isEmpty() && !lang.equals("en")) {
                    String testPath = pathInContext.substring(0, len - 4) + '_' + lang + ".jsp";
                    // Do we have a servlet for the new path that isn't the catchall *.jsp?
                    @SuppressWarnings("rawtypes")
                    Map.Entry servlet = _wac.getServletHandler().getHolderEntry(testPath);
                    if (servlet != null) {
                        String servletPath = (String) servlet.getKey();
                        if (servletPath != null && !servletPath.startsWith("*")) {
                            // success!!
                            newPath = testPath;
                        }
                    }
                }
            }
        } else if (pathInContext.startsWith("/js/") || pathInContext.endsWith(".css")) {
            // war internal. Every .js and .css under the war is UTF-8 on disk, so say so:
            // the default here is ISO-8859-1, which turns each non-ASCII byte of a UTF-8
            // sequence into its own Latin-1 character. vdomParser.js carries the whole
            // named-entity table (nbsp, thinsp, ndash, bull, aacute...) as raw literals,
            // and morphdom.js and tunnels.js have non-ASCII too, so a Latin-1 label makes
            // the browser decode those literals as mojibake and the auto-refreshed cells
            // render wrong. Matches the .css case added in 79dd448087.
            httpResponse.setCharacterEncoding("UTF-8");
        }
        super.handle(newPath, baseRequest, httpRequest, httpResponse);
    }

    /**
     * <p>Mysteriously removed from Jetty 7.
     *
     * @param params the init parameter map to copy to the web app context
     */
    private void setInitParams(Map<?,?> params) {
        setInitParams(_wac, params);
    }

    /**
     * <p>Copy init params from map to WebAppContext.
     *
     * @param context the web app context the parameters are copied into
     * @param params the init parameter map to copy from
     * @since Jetty 7
     */
    public static void setInitParams(WebAppContext context, Map<?,?> params) {
        for (Map.Entry<?,?> e : params.entrySet()) {
            context.setInitParameter((String)e.getKey(), (String)e.getValue());
        }
    }
}
