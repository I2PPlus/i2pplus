package net.i2p.imagegen;

import com.docuverse.identicon.IdenticonUtil;
import java.io.IOException;
import javax.servlet.ServletException;
import javax.servlet.http.HttpServlet;
import javax.servlet.http.HttpServletRequest;
import javax.servlet.http.HttpServletResponse;
import net.i2p.data.Hash;
import net.i2p.util.ConvertToHash;

import java.nio.charset.StandardCharsets;
/**
 * <p>This servlet generates random art (visual identifier) images.
 *
 * @since 0.9.25
 */
public class RandomArtServlet extends HttpServlet {

    /**
     * <p>A fresh servlet on format version 1 with the default 24 hour identicon expiry;
     * init() may raise the version when a newer format is requested.
     */
    public RandomArtServlet() {}

    /** <p>Pinned for serialized-form compatibility. */
    private static final long serialVersionUID = -3507466186902317988L;
    /** <p>Request parameter naming the identicon code. */
    private static final String PARAM_IDENTICON_CODE_SHORT = "c";
    /** <p>Request parameter naming the identicon mode. */
    private static final String PARAM_IDENTICON_MODE_SHORT = "m";
    /** <p>How long a generated identicon may be cached - 24 hours. */
    private static final long DEFAULT_IDENTICON_EXPIRES_IN_MILLIS = 24 * 60 * (long) 60 * 1000;
    /** <p>Bumped when the rendered output format changes. */
    private int version = 1;
    /** <p>How long a rendered identicon stays in the cache. */
    private long identiconExpiresInMillis = DEFAULT_IDENTICON_EXPIRES_IN_MILLIS;

    /**
     * <p>Handle GET request: generate random art from destination hash.
     */
    @Override
    protected void doGet(HttpServletRequest request,
            HttpServletResponse response) throws ServletException, IOException {

        if (request.getCharacterEncoding() == null)
            request.setCharacterEncoding("UTF-8");
        String codeParam = request.getParameter(PARAM_IDENTICON_CODE_SHORT);
        boolean codeSpecified = codeParam != null && !codeParam.isEmpty();
        if (!codeSpecified) {
            response.setStatus(404);
            return;
                }
        String modeParam = request.getParameter(PARAM_IDENTICON_MODE_SHORT);
        boolean html = modeParam == null || modeParam.startsWith("h");
        String identiconETag = IdenticonUtil.getIdenticonETag(codeParam.hashCode(), 0,
                version);
        String requestETag = request.getHeader("If-None-Match");

        if (requestETag != null && requestETag.equals(identiconETag)) {
            response.setStatus(HttpServletResponse.SC_NOT_MODIFIED);
        } else {
            Hash h = ConvertToHash.getHash(codeParam);
            if (h == null) {
                response.setStatus(404);
            } else {
                StringBuilder buf = new StringBuilder(512);
                if (html) {
                    response.setContentType("text/html");
                    buf.append("<!DOCTYPE html>\n<html lang=en>\n<head>\n<meta http-equiv=\"Content-Type\" content=\"text/html; charset=utf-8\">\n" +
                    "<meta name=viewport content=\"width=device-width, initial-scale=1\">\n" +
                    "<title>Random Art</title>\n");
                    buf.append("<style>\nhtml,body{margin:0;padding:0;min-height:100%;overflow:hidden}\n");
                    buf.append("#container{height:100%;display:table;position:absolute;top:calc(50% - 192px);left:calc(50% - 180px);text-align:center}\n");
                    buf.append("span{padding:2px;width:24px;height:24px;display:inline-block;line-height:24px;vertical-align:middle;text-align:center;");
                    buf.append("font-size:24pt;border:1px solid #fff;box-shadow:0 0 0 1px #bbb;background:#fff}\n.spacer{background:#e8e8e8}\n");
                    buf.append(".spacer:nth-child(odd){background:#ddd}\n#title{display:none}\n");
                    buf.append("pre{width:360px;background:#fff}\n");
                    buf.append("</style>\n</head>\n<body>\n");
                } else {
                    response.setContentType("text/plain");
                    response.setCharacterEncoding("UTF-8");
                }
                response.setHeader("X-Content-Type-Options", "nosniff");
                response.setHeader("Accept-Ranges", "none");
                response.setHeader("Cache-control", "max-age=2628000, immutable");
                buf.append(RandomArt.gnutls_key_fingerprint_randomart(h.getData(), "SHA", 256, "", true, html));
                if (html)
                    buf.append("\n</body>\n</html>");

                // set ETag and, if code was provided, Expires header
                response.setHeader("ETag", identiconETag);
                if (codeSpecified) {
                    long expires = System.currentTimeMillis()
                            + identiconExpiresInMillis;
                    response.addDateHeader("Expires", expires);
                }

                // return image bytes to requester
                byte[] imageBytes = buf.toString().getBytes(StandardCharsets.UTF_8);
                response.setContentLength(imageBytes.length);
                response.getOutputStream().write(imageBytes);
            }
        }
    }
}
