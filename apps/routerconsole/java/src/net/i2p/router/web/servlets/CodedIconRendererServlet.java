package net.i2p.router.web.servlets;

import java.io.File;
import java.io.IOException;
import java.io.OutputStream;
import java.util.Arrays;
import javax.servlet.ServletException;
import javax.servlet.http.HttpServlet;
import javax.servlet.http.HttpServletRequest;
import javax.servlet.http.HttpServletResponse;
import net.i2p.I2PAppContext;
import net.i2p.router.web.NavHelper;
import net.i2p.util.FileUtil;

/**
 * <p>Serve plugin icons, at /Plugins/pluginicon?plugin=foo.
 *
 * @since 0.9.25
 */
public class CodedIconRendererServlet extends HttpServlet {

    /**
     * <p>Constructor. The container instantiates the servlet reflectively with no
     * arguments, so the object must stay usable with no configured state.
     */
    public CodedIconRendererServlet() {}

    /** <p>Pinned for serialized-form compatibility. */
    private static final long serialVersionUID = 16851750L;
    /** <p>The router's data directory. */
    private static final String base = I2PAppContext.getGlobalContext().getBaseDir().getAbsolutePath();
    /** <p>Path separator of this system. */
    private static final String slash = String.valueOf(File.separatorChar);
    /** <p>Where the console theme icons are kept. */
    private static final String file = "docs" + slash + "themes" + slash + "console" + slash + "images" + slash + "plugin.png";

     @Override
     protected void doGet(HttpServletRequest srq, HttpServletResponse srs) throws ServletException, IOException {
         byte[] data;
         String name = srq.getParameter("plugin");
         data  = NavHelper.getInstance().getBinary(name);

         // Set common headers
         srs.setContentType("image/png");
         srs.setHeader("X-Content-Type-Options", "nosniff");
         srs.setHeader("Accept-Ranges", "none");
         srs.setHeader("Cache-Control", "private, max-age=2628000, immutable");
         OutputStream os = srs.getOutputStream();

         // Binary data is present
         if (data != null) {
             srs.setHeader("Content-Length", Integer.toString(data.length));
             int content = Arrays.hashCode(data);
             int chksum = srq.getIntHeader("If-None-Match"); //returns -1 if no such header
             // Don't render if icon already present
             if (content != chksum) {
                 srs.setIntHeader("ETag", content);
                 try{
                     os.write(data);
                     os.flush();
                     os.close();
                 } catch(IOException e) {
                     I2PAppContext.getGlobalContext().logManager().getLog(getClass()).warn("Error writing binary image data for plugin", e);
                 }
             } else {
                 srs.setStatus(304);
                 srs.getOutputStream().close();
             }
         } else {
             // Binary data is not present but must be substituted by file on disk
             File pfile = new File(base, file);
             srs.setHeader("Content-Length", Long.toString(pfile.length()));
             try {
                 long lastmod = pfile.lastModified();
                 if (lastmod > 0) {
                     long iflast = srq.getDateHeader("If-Modified-Since");
                     if (iflast >= ((lastmod/1000) * 1000)) {srs.sendError(304, "Not Modified");}
                     else {
                         srs.setDateHeader("Last-Modified", lastmod);
                         FileUtil.readFile(file, base, os);
                     }
                 }
             } catch(IOException e) {
                 if (!srs.isCommitted()) {srs.sendError(403, e.toString());}
                 else {
                     I2PAppContext.getGlobalContext().logManager().getLog(getClass()).warn("Error serving plugin.png", e);
                     throw e;
                 }
             }
         }
     }
}
