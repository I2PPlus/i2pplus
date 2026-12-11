package i2p.susi.dns;

import java.io.IOException;
import java.io.InputStream;
import java.io.PrintWriter;
import javax.servlet.ServletException;
import javax.servlet.http.HttpServlet;
import javax.servlet.http.HttpServletRequest;
import javax.servlet.http.HttpServletResponse;
import net.i2p.CoreVersion;
import net.i2p.I2PAppContext;
import net.i2p.util.TranslateReader;

/**
 * <p>Translate a svg file on-the-fly.
 * svg file must contain strings tagged with _("...")
 * See TranslateReader for details.
 *
 * We don't bother parsing the XML and replacing entities,
 * since we had TranslateReader already.
 * If we want to use svg files unmodified, we'll have to parse the XML
 * and replace the title and tspan elements.
 *
 * Servlet path contains .svg files in the /svg/ directory.
 *
 * @since 0.9.34
 */
public class TranslateSVGServlet extends HttpServlet {

    /** <p>Pinned for serialized-form compatibility. */
    private static final long serialVersionUID = 18638760L;
    /** <p>App context for naming and other services. */
    private final I2PAppContext _context;
    /** <p>Directory under the webapp holding the SVG files. */
    private static final String DIR = "/svg";

    /**
     * <p>Create a new TranslateSVGServlet.
     */
    public TranslateSVGServlet() {
        super();
        _context = I2PAppContext.getGlobalContext();
    }

    /**
     * <p>Handle GET requests for SVG translation.
     *
     * @param req the HTTP request
     * @param resp the HTTP response
     * @throws ServletException if a servlet error occurs
     * @throws IOException if an I/O error occurs
     */
    @Override
    protected void doGet(HttpServletRequest req, HttpServletResponse resp) throws ServletException, IOException {
        // this is the part after /images
        String path = req.getPathInfo();
        if (path == null || !path.endsWith(".svg")) {
            resp.sendError(404);
            return;
        }
        path = DIR + path;
        try (InputStream in = getServletContext().getResourceAsStream(path)) {
            if (in == null) {
                resp.sendError(404);
                return;
            }
            String etag = '"' + System.getProperty("router.version", CoreVersion.VERSION) + '"';
            String requestETag = req.getHeader("If-None-Match");
            if (etag.equals(requestETag)) {
                resp.setStatus(304);
                return;
            }

            resp.setCharacterEncoding("UTF-8");
            resp.setHeader("X-Content-Type-Options", "nosniff");
            resp.setHeader("Accept-Ranges", "none");
            resp.setDateHeader("Expires", _context.clock().now() + 2628000000L);
            resp.setHeader("Cache-Control", "no-cache, private, max-age=2628000, immutable");
            resp.setHeader("Pragma", "no-cache");
            resp.setContentType("image/svg+xml; charset=utf8");
            resp.setHeader("ETag", etag);

            PrintWriter out = resp.getWriter();
            try (TranslateReader tr = new TranslateReader(_context, Messages.BUNDLE_NAME, in)) {
                char[] buf = new char[256];
                int read;
                while ((read = tr.read(buf)) != -1) {
                    out.write(buf, 0, read);
                }
            }
        }
    }
}
