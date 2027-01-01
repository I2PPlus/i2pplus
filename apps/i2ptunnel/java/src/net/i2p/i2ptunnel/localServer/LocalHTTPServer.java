/* I2PTunnel is GPL'ed (with the exception mentioned in I2PTunnel.java)
 * (c) 2003 - 2004 mihi
 */
package net.i2p.i2ptunnel.localServer;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.IOException;
import java.io.OutputStream;
import java.nio.ByteBuffer;
import java.util.HashMap;
import java.util.Map;
import java.util.Properties;
import java.util.regex.Pattern;
import net.i2p.I2PAppContext;
import net.i2p.client.I2PSession;
import net.i2p.client.I2PSessionException;
import net.i2p.client.naming.NamingService;
import net.i2p.client.streaming.I2PSocketManager;
import net.i2p.crypto.Blinding;
import net.i2p.crypto.EncType;
import net.i2p.crypto.KeyPair;
import net.i2p.crypto.SigType;
import net.i2p.data.Base64;
import net.i2p.data.BlindData;
import net.i2p.data.DataFormatException;
import net.i2p.data.DataHelper;
import net.i2p.data.Destination;
import net.i2p.data.PrivateKey;
import net.i2p.data.PublicKey;
import net.i2p.data.SigningPublicKey;
import net.i2p.i2ptunnel.I2PTunnelHTTPClientBase;
import net.i2p.util.FileUtil;
import net.i2p.util.Log;
import net.i2p.util.PortMapper;
import net.i2p.util.Translate;

import java.nio.charset.CharacterCodingException;
import java.nio.charset.CharsetDecoder;
import java.nio.charset.CodingErrorAction;
import java.nio.charset.StandardCharsets;
/**
 * <p>Very simple web server.
 * <p>
 * Serve local files in the docs/ directory, for CSS and images in
 * error pages, using the reserved address proxy.i2p
 * (similar to p.p in privoxy).
 * This solves the problems with including links to the router console,
 * as assuming the router console is at 127.0.0.1 leads to broken
 * links if it isn't.
 *
 * @since 0.7.6, moved from I2PTunnelHTTPClient in 0.9
 */
public abstract class LocalHTTPServer {
    /** <p>Construct the tunnel's local HTTP server. */
    public LocalHTTPServer() {}

    /** <p>Logger for this class. */
    private static final Log _log = new Log(LocalHTTPServer.class);

    /**
     * <p>The host names the address helper may store - the same shape the
     * addressbook enforces on its own add form ({@code AddressBook.HOST_PATTERN})
     * and the addressbook webapp enforces on its add form: five to sixty-seven
     * characters of letters, digits, dots and dashes. An international name arrives
     * punycoded, so it fits. The helper's query is percent-decoded before this test,
     * so without it a name like {@code %3Cimg%20src=x%3E} is stored verbatim and
     * then rendered as markup on the addressbook pages.
     */
    private static final Pattern HOST_PATTERN = Pattern.compile("^[0-9a-zA-Z\\.-]{5,67}$");

    /** <p>Reply page for an unknown command. */
    private final static String ERR_404 =
         "HTTP/1.1 404 Not Found\r\n"+
         "Content-Type: text/plain\r\n"+
         "Connection: close\r\n"+
         "\r\n"+
         "HTTP Proxy local file not found";

    /** <p>Reply page when adding a tunnel fails. */
    private final static String ERR_ADD =
         "HTTP/1.1 409 Bad\r\n"+
         "Content-Type: text/plain\r\n"+
         "Connection: close\r\n"+
         "\r\n"+
         "Add to addressbook failed - bad parameters";

    /** <p>Reply page when a query cannot be decoded at all. */
    private final static String ERR_QUERY =
         "HTTP/1.1 400 Bad\r\n"+
         "Content-Type: text/plain\r\n"+
         "Connection: close\r\n"+
         "\r\n"+
         "Bad query - undecodable parameters";

    /** <p>Reply page when a base32 address is invalid. */
    private final static String ERR_B32 =
         "HTTP/1.1 400 Bad\r\n"+
         "Content-Type: text/plain\r\n"+
         "Connection: close\r\n"+
         "\r\n"+
         "B32 update failed - bad parameters";

    /**
     * <p>The content security policy every HTML page this server writes carries. The
     * proxy's own pages fetch nothing but their stylesheet and logo from
     * {@code proxy.i2p}, and they are written by hand out of values that came from a
     * query, so a policy of none - with those two sources allowed - turns any value
     * this file forgets to escape into text instead of a script. The console and the
     * addressbook pin a nonce the same way; this server had no header at all.
     */
    private final static String CSP =
         "Content-Security-Policy: default-src 'none'; style-src http://proxy.i2p; img-src http://proxy.i2p;\r\n";

    /** <p>Reply page for a successful command. */
    private final static String OK =
         "HTTP/1.1 200 OK\r\n" +
         "Content-Type: text/plain\r\n" +
         "Cache-Control: no-cache, private, max-age=86400\r\n" +
         "Connection: close\r\n"+
         "\r\n"+
         "I2P HTTP proxy OK";

    /** <p>Reply page carrying a freshly generated destination. */
    private final static String NEWKEY =
         "HTTP/1.1 200 OK\r\n" +
         "Content-Type: text/html; charset=UTF-8\r\n" +
         "Referrer-Policy: no-referrer\r\n"+
         CSP +
         "Cache-Control: no-cache, private\r\n" +
         "Connection: close\r\n"+
         "\r\n";

    /** <p>Stylesheet links shared by the reply pages. */
    private final static String headerLinks =
        "<link href=\"http://proxy.i2p/themes/console/default/proxy.css\" rel=stylesheet>\n" +
        "<link rel=icon href=\"http://proxy.i2p/themes/console/default/images/favicon.svg\">\n";

    /** <p>Logo block shared by the reply pages. */
    private final static String logo =
        "<img src=\"http://proxy.i2p/themes/console/default/images/i2plogo.png\" alt=\"I2P+ Router Console\" border=0>";

    /**
     * <p>The response headers for a file served out of docs/themes to the proxy's
     * own pages.
     * <p>
     * Only a font carries Access-Control-Allow-Origin. A stylesheet, an image or
     * a script referenced by one of those pages is fetched in no-CORS mode and
     * needs nothing, but a web font is fetched in CORS mode, and the page that
     * references it is served at the destination's own host while the font comes
     * from proxy.i2p - a different origin. Everything else here is readable only
     * same-origin, so a clearnet page can no longer fetch proxy.css and learn,
     * with no cookie and no prompt, that this browser runs an I2P+ proxy and
     * which console theme it has.
     *
     * @param filename the path under docs/themes, as the request named it
     * @param type the content type chosen for the file
     * @return the header block, ending with the blank line before the body
     * @since 0.9.72+
     */
    static String themeResponseHeaders(String filename, String type) {
        StringBuilder buf = new StringBuilder(256);
        buf.append("HTTP/1.1 200 OK\r\nContent-Type: ").append(type).append("\r\n");
        if (type.startsWith("font/")) {
            buf.append("Access-Control-Allow-Origin: *\r\n");
        }
        if (filename.contains(".css") || filename.contains(".js") || filename.endsWith(".jpg") || filename.endsWith(".png") ||
            filename.endsWith(".webp") || filename.endsWith(".ttf") || filename.endsWith(".woff2") || filename.endsWith(".svg")) {
            buf.append("Cache-Control: max-age=2628000, immutable\r\nConnection: close\r\n\r\n");
        } else {
            buf.append("Cache-Control: private, no-cache, max-age=2628000\r\nConnection: close\r\n\r\n");
        }
        return buf.toString();
    }

    /**
     * <p>Very simple web server.
     * <p>
     * Serve local files in the docs/ directory, for CSS and images in
     * error pages, using the reserved address proxy.i2p
     * (similar to p.p in privoxy).
     * This solves the problems with including links to the router console,
     * as assuming the router console is at 127.0.0.1 leads to broken
     * links if it isn't.
     * <p>
     * Ignore all request headers (If-Modified-Since, etc.)
     * <p>
     * There is basic protection here -
     * {@link net.i2p.util.FileUtil#readFile} prevents traversal above the base directory -
     * but inproxy/gateway ops would be wise to block proxy.i2p to prevent
     * exposing the docs/ directory or perhaps other issues through
     * uncaught vulnerabilities.
     * Restrict to the /themes/ directory for now.
     *
     * @param context the I2P app context
     * @param sockMgr only for /b32, otherwise ignored
     * @param out the output stream
     * @param method the HTTP method
     * @param targetRequest decoded path only, non-null
     * @param query raw (encoded), may be null
     * @param proxyNonce the proxy nonce
     * @param allowGzip whether gzip is allowed
     * @throws IOException if an I/O error occurs
     */
    public static void serveLocalFile(I2PAppContext context, I2PSocketManager sockMgr,
                                      OutputStream out, String method, String targetRequest,
                                      String query, String proxyNonce, boolean allowGzip) throws IOException {
        // a home page message for the curious...
        if (targetRequest.equals("/")) {
            out.write(OK.getBytes(StandardCharsets.UTF_8));
            out.flush();
            return;
        }
        if ((method.equals("GET") || method.equals("HEAD")) &&
            targetRequest.startsWith("/themes/")) {
            String filename = null;
            try {
                filename = targetRequest.substring(8); // "/themes/".length
            } catch (IndexOutOfBoundsException ioobe) {
                 return;
            }
            // Basic check first - reject obvious path traversal
            if (filename.contains("..") || filename.contains("//") || filename.startsWith("/"))
                return;
            // theme hack before file creation
            if (filename.startsWith("console/default/"))
                filename = filename.replaceFirst("default", context.getProperty("routerconsole.theme", "dark"));
            File themesDir = new File(context.getBaseDir(), "docs/themes");
            File file = new File(themesDir, filename);
            // Validate canonical path to prevent traversal
            try {
                String canonical = file.getCanonicalPath();
                String themesCanonical = themesDir.getCanonicalPath();
                if (!canonical.startsWith(themesCanonical + File.separator))
                    return;
            } catch (IOException ioe) {
                return;
            }
            if (file.exists() && !file.isDirectory()) {
                String type;
                if (filename.endsWith(".css"))
                    type = "text/css; charset=UTF-8";
                else if (filename.endsWith(".js"))
                    type = "text/javascript";
                else if (filename.endsWith(".ico"))
                    type = "image/x-icon";
                else if (filename.endsWith(".png"))
                    type = "image/png";
                else if (filename.endsWith(".gif"))
                    type = "image/gif";
                else if (filename.endsWith(".jpg"))
                    type = "image/jpeg";
                else if (filename.endsWith(".webp"))
                    type = "image/webp";
                else if (filename.endsWith(".svg"))
                    type = "image/svg+xml";
                else if (filename.endsWith(".ttf"))
                    type = "font/ttf";
                else if (filename.endsWith(".woff"))
                    type = "font/woff";
                else if (filename.endsWith(".woff2"))
                    type = "font/woff2";
                else if (filename.endsWith(".pdf"))
                    type = "application/pdf";
                else if (filename.endsWith(".txt"))
                    type = "text/plain";
                else if (filename.endsWith(".xhtml"))
                    type = "application/xhtml+xml";
                else type = "text/html; charset=UTF-8";
                out.write(themeResponseHeaders(filename, type).getBytes(StandardCharsets.UTF_8));
                FileUtil.readFile(filename, themesDir.getAbsolutePath(), out);
                return;
            }
        }

        // Add to addressbook (form submit)
        // Parameters are url, host, dest, nonce, and master | router | private.
        // Do the add and redirect.
        if (targetRequest.equals("/add")) {
            if (query == null) {
                out.write(ERR_ADD.getBytes(StandardCharsets.UTF_8));
                return;
            }
            Map<String, String> opts;
            try {
                opts = decodeQuery(query);
            } catch (IllegalArgumentException iae) {
                // The whole query is refused, so nothing was looked up, stored or
                // sent - a partly decoded one loses every parameter after the bad
                // escape, which is what used to happen
                out.write(ERR_QUERY.getBytes(StandardCharsets.UTF_8));
                return;
            }

            String url = opts.get("url");
            String host = opts.get("host");
            String b64Dest = opts.get("dest");
            String nonce = opts.get("nonce");
            String referer = opts.get("referer");
            String book = "privatehosts.txt";
            if (opts.get("master") != null)
                book = "userhosts.txt";
            else if (opts.get("router") != null)
                book = "hosts.txt";
            Destination dest = null;
            if (b64Dest != null) {
                try {
                    dest = new Destination(b64Dest);
                } catch (DataFormatException dfe) {
                    if (_log.shouldLog(Log.WARN))
                        _log.warn("Saving the address book entry failed -> Not a valid destination" +
                                  "\n* Address book: " + book + " * Length: " + b64Dest.length() + " characters");
                }
            }
            if (DataHelper.eqCT(proxyNonce, nonce) && url != null && host != null && dest != null) {
                if (!validHost(host)) {
                    // The rejected name is not logged: the query is percent-decoded,
                    // so the value may itself carry control characters.
                    if (_log.shouldWarn())
                        _log.warn("Address helper add refused -> Host name is not storable" +
                                  " * Length: " + host.length() + " characters");
                    out.write(ERR_ADD.getBytes(StandardCharsets.UTF_8));
                    return;
                }
                NamingService ns = context.namingService();
                Properties nsOptions = new Properties();
                nsOptions.setProperty("list", book);
                if (referer != null && referer.startsWith("http")) {
                    String ref = DataHelper.escapeHTML(referer);
                    String from = "<a href=\"" + ref + "\">" + ref + "</a>";
                    nsOptions.setProperty("s", _t("Added via address helper from {0}", from));
                } else {
                    nsOptions.setProperty("s", _t("Added via address helper"));
                }
                boolean success = ns.put(host, dest, nsOptions);
                writeRedirectPage(out, success, host, book, url);
                return;
            }
            out.write(ERR_ADD.getBytes(StandardCharsets.UTF_8));

        } else if (targetRequest.equals("/b32")) {
            // Send a blinding info message (form submit)
            // Parameters are url, host, nonce, code, privkey, secret, action.
            // Store the results and either display them or redirect.
            if (query == null) {
                out.write(ERR_ADD.getBytes(StandardCharsets.UTF_8));
                return;
            }
            Map<String, String> opts;
            try {
                opts = decodeQuery(query);
            } catch (IllegalArgumentException iae) {
                // The whole query is refused, so nothing was looked up, stored or
                // sent - a partly decoded one loses every parameter after the bad
                // escape, which is what used to happen
                out.write(ERR_QUERY.getBytes(StandardCharsets.UTF_8));
                return;
            }

            String err = null;
            String url = opts.get("url");
            String host = opts.get("host");
            String nonce = opts.get("nonce");
            String code = opts.get("code");
            String privkey = opts.get("privkey");
            if (privkey != null)
                privkey = privkey.trim();
            String secret = opts.get("secret");
            if (secret != null)
                secret = secret.trim();
            String action = opts.get("action");
            if (DataHelper.eqCT(proxyNonce, nonce) && url != null && host != null && code != null) {
                boolean success = true;
                PrivateKey privateKey = null;
                PublicKey publicKey = null;
                if (!code.equals("2") && !code.equals("4")) {
                    secret = null;
                } else if (secret == null || secret.isEmpty()) {
                    err = _t("Missing lookup password");
                    success = false;
                }

                int authType = BlindData.AUTH_NONE;
                if (!code.equals("3") && !code.equals("4")) {
                    /* not a redirect or error response; no key exchange is needed */
                } else if ("newdh".equals(action) || "newpsk".equals(action)) {
                    // newpsk probably not required
                    KeyPair kp = context.keyGenerator().generatePKIKeys(EncType.ECIES_X25519);
                    privateKey = kp.getPrivate();
                    publicKey = kp.getPublic();
                    authType = action.equals("newdh") ? BlindData.AUTH_DH : BlindData.AUTH_PSK;
                } else if (privkey == null || privkey.isEmpty()) {
                    err = _t("Missing private key");
                    success = false;
                } else {
                    byte[] data = Base64.decode(privkey);
                    if (data == null || data.length != 32) {
                        err = _t("Invalid private key");
                        success = false;
                    } else {
                        privateKey = new PrivateKey(EncType.ECIES_X25519, data);
                        authType = BlindData.AUTH_PSK;
                    }
                }

                if (success) {
                    try {
                        // get spk and blind type
                        BlindData bd = Blinding.decode(context, host);
                        SigningPublicKey spk = bd.getUnblindedPubKey();
                        SigType bt = bd.getBlindedSigType();
                        bd = new BlindData(context, spk, bt, secret, authType, privateKey);
                        long now = context.clock().now();
                        bd.setDate(now);
                        long exp = now + BlindData.lifetime(bd.getAuthRequired(), bd.getSecretRequired());
                        bd.setExpiration(exp);
                        I2PSession sess = sockMgr.getSession();
                        sess.sendBlindingInfo(bd);
                        if ("newdh".equals(action) || "newpsk".equals(action)) {
                            String key;
                            if ("newdh".equals(action))
                                key = publicKey != null ? publicKey.toBase64() : null;
                            else
                                key = privateKey != null ? privateKey.toBase64() : null;
                            if (key == null) { return; }
                            StringBuilder buf = new StringBuilder(1024);
                            PortMapper pm = context.portMapper();
                            String conURL = pm.getConsoleURL();
                            buf.append(NEWKEY)
                               .append("<!DOCTYPE html>\n<html lang=\"" + _lang() + "\">\n<head>\n")
                               .append("<meta name=viewport content=\"width=device-width, initial-scale=1\">\n")
                               .append("<title>").append(_t("Your new encryption key")).append("</title>\n").append(headerLinks)
                               .append("</head>\n<body>\n<div class=logo>\n<a href=\"").append(conURL).append("\" title=\"")
                               .append(_t("Router Console")).append("\">").append(logo).append("</a><hr>\n");
                            if (pm.isRegistered(PortMapper.SVC_SUSIDNS))
                                buf.append("<a href=\"").append(conURL).append("susidns/index\">").append(_t("Addressbook")).append("</a> ");
                            buf.append("<a href=\"").append(conURL).append("config\">").append(_t("Configuration")).append("</a> ")
                               .append("<a href=\"").append(conURL).append("help/\">").append(_t("Help")).append("</a>\n")
                               .append("</div>\n<div class=warning id=warning>\n")
                               .append("<h3>").append(_t("Your new encryption key")).append("</h3>\n")
                               .append("<p id=key>").append(key).append("</p>\n")
                               .append("<p>").append(_t("Copy the key and send it to the server operator.")).append(' ')
                               .append(_t("After you are granted permission, you may proceed to the website."))
                               .append("</p>\n")
                               .append("<p><a href=\"").append(DataHelper.escapeHTML(url)).append("\">").append(DataHelper.escapeHTML(url)).append("</a></p></div>");
                            out.write(buf.toString().getBytes(StandardCharsets.UTF_8));
                            I2PTunnelHTTPClientBase.writeFooter(out);
                        } else {
                            writeB32RedirectPage(out, host, url);
                        }
                        return;
                    } catch (IllegalArgumentException iae) {
                        err = iae.toString();
                    } catch (I2PSessionException ise) {
                        err = ise.toString();
                    }
                }
            }
            out.write(ERR_B32.getBytes(StandardCharsets.UTF_8));
            if (err != null)
                out.write(("\n\n" + err + "\n\n" + _t("Go back and fix the error")).getBytes(StandardCharsets.UTF_8));
        } else {
            out.write(ERR_404.getBytes(StandardCharsets.UTF_8));
        }
        out.flush();
    }

    /**
     * <p>Send the redirect result page to the browser.
     * <p>
     * Package-visible for testing.
     *
     * @param out the stream to write the HTTP response to
     * @param success true if the entry was saved to the addressbook, false to report the failure
     * @param host the host that was added, shown decoded as an IDN in the page title
     * @param book the addressbook file changed, e.g. "hosts.txt", shown by translated name
     * @param url the URL to redirect the browser to
     * @throws IOException if writing to the browser stream fails
     * @since 0.8.7
     */
    static void writeRedirectPage(OutputStream out, boolean success, String host, String book, String url) throws IOException {
        String tbook;
        if ("hosts.txt".equals(book))
            tbook = _t("router");
        else if ("userhosts.txt".equals(book))
            tbook = _t("master");
        else if ("privatehosts.txt".equals(book))
            tbook = _t("private");
        else
            tbook = book;

        PortMapper pm = I2PAppContext.getGlobalContext().portMapper();
        String conURL = pm.getConsoleURL();
        // Escaped: the name is the query's own, and this page is written by the
        // proxy rather than by the console, so there is no nonce-bearing policy to
        // soften an unescaped value - only the CSP header below.
        String idn = DataHelper.escapeHTML(I2PTunnelHTTPClientBase.decodeIDNHost(host));
        // No Access-Control-Allow-Origin: nothing fetches this page
        // cross-origin, and with the header any page that has rebound its own
        // origin to the proxy can read whether the add succeeded.
        out.write(("HTTP/1.1 200 OK\r\n"+
                  "Content-Type: text/html; charset=UTF-8\r\n" +
                  "Referrer-Policy: no-referrer\r\n" +
                  CSP +
                  "Connection: close\r\n\r\n" +
                  "<!DOCTYPE html>\n<html lang=\"" + _lang() + "\">\n<head>\n<title>" + _t("Redirecting to {0}", idn) + "</title>\n" + headerLinks +
                  "<meta http-equiv=\"Refresh\" content=\"1; url=" + DataHelper.escapeHTML(url) + "\">\n</head>\n<body>\n" +
                  "<div class=logo>\n<a href=\"" + conURL + "\" title=\"" + _t("Router Console") + "\">" + logo +
                  "</a><hr>\n").getBytes(StandardCharsets.UTF_8));
        if (pm.isRegistered(PortMapper.SVC_SUSIDNS))
            out.write(("<a href=\"" + conURL + "susidns/index\">" + _t("Addressbook") + "</a> ").getBytes(StandardCharsets.UTF_8));
        out.write(("<a href=\"" + conURL + "config\">" + _t("Configuration") + "</a> " +
                  "<a href=\"" + conURL + "help/\">" + _t("Help") + "</a>\n").getBytes(StandardCharsets.UTF_8));
        out.write(("</div>\n<div class=\"warning redirect\" id=warning>\n<h3>" + _t("Redirection in progress") + "&hellip;</h3>\n<br>\n<p><b>" +
                  (success ?
                           _t("Saved {0} to the {1} addressbook, redirecting now.", idn, tbook).replace("now.", "now&hellip;") :
                           _t("Failed to save {0} to the {1} addressbook, redirecting now.", idn, tbook).replace("now.", "now&hellip;")) +
                  "</h3>\n<hr><p><a href=\"" + DataHelper.escapeHTML(url) + "\">" +
                  _t("Click here if you are not redirected automatically.") +
                  "</a></p>\n<br></div>\n").getBytes(StandardCharsets.UTF_8));
        I2PTunnelHTTPClientBase.writeFooter(out);
        out.flush();
    }

    /**
     * <p>Write a blinding info redirect page to the output stream.
     * <p>
     * Package-visible for testing.
     *
     * @param out the output stream to write to
     * @param host the blinded host
     * @param url the URL to redirect to
     * @throws IOException if an I/O error occurs
     * @since 0.9.43
     */
    static void writeB32RedirectPage(OutputStream out, String host, String url) throws IOException {
        PortMapper pm = I2PAppContext.getGlobalContext().portMapper();
        String conURL = pm.getConsoleURL();
        // Escaped, as in the add page above: the value is the query's own, and this
        // page carries no nonce-bearing policy of the console's to fall back on.
        String idn = DataHelper.escapeHTML(I2PTunnelHTTPClientBase.decodeIDNHost(host));
        // No Access-Control-Allow-Origin: nothing fetches this page
        // cross-origin, and with the header any page that has rebound its own
        // origin to the proxy can read which destination was saved.
        out.write(("HTTP/1.1 200 OK\r\n" +
                  "Content-Type: text/html; charset=UTF-8\r\n" +
                  "Referrer-Policy: no-referrer\r\n" +
                  CSP +
                  "Connection: close\r\n\r\n" +
                  "<!DOCTYPE html>\n<html lang=\"" + _lang() + "\">\n<head>\n<title>" + _t("Redirecting to {0}", idn) + "</title>\n" + headerLinks +
                  "<meta http-equiv=\"Refresh\" content=\"1; url=" + DataHelper.escapeHTML(url) + "\">\n</head>\n<body>\n" +
                  "<div class=logo>\n<a href=\"" + conURL + "\" title=\"" + _t("Router Console") + "\">" + logo +
                  "</a><hr>\n").getBytes(StandardCharsets.UTF_8));
        if (pm.isRegistered(PortMapper.SVC_SUSIDNS))
            out.write(("<a href=\"" + conURL + "susidns/index\">" + _t("Addressbook") + "</a> ").getBytes(StandardCharsets.UTF_8));
        out.write(("<a href=\"" + conURL + "config\">" + _t("Configuration") + "</a> " +
                  "<a href=\"" + conURL + "help/\">" + _t("Help") + "</a>\n").getBytes(StandardCharsets.UTF_8));
        out.write(("</div>\n<div class=\"warning redirect\" id=warning>\n<h3>" +
                  _t("Saved the authentication for {0}, redirecting now.", idn).replace("now.", "now&hellip;") +
                  "</b></p>\n<hr>\n<p><a href=\"" + DataHelper.escapeHTML(url) + "\">" +
                  _t("Click here if you are not redirected automatically.") +
                  "</a></p>\n<br>\n</div>\n").getBytes(StandardCharsets.UTF_8));
        I2PTunnelHTTPClientBase.writeFooter(out);
        out.flush();
    }

    /**
     * <p>Whether the address helper may store this name. The name arrives from the
     * helper's query, percent-decoded, and is written into an addressbook file that
     * several pages render some time later, so the shape is checked here, at the one
     * write path, rather than at each render.
     * <p>
     * Package-visible for testing.
     *
     * @param host the decoded name from the query, or null if it was absent
     * @return true if the name is one the addressbook can hold
     * @since 0.9.72+
     */
    static boolean validHost(String host) {
        return host != null && HOST_PATTERN.matcher(host).matches();
    }

    /**
     * <p>Parse an encoded query.
     * Only supports ONE value per key.
     *
     * @param query an ENCODED query, non-null
     * @return map of DECODED keys to DECODED values, non-null. Values may be empty.
     * @throws IllegalArgumentException if any key or value is not valid encoded
     *                                  text, so that a query is never partly
     *                                  decoded and the parameters after the bad
     *                                  escape silently missing
     * @since 0.9.43 adapted from {@link net.i2p.i2ptunnel.I2PTunnelHTTPClient#removeHelper}
     */
    static Map<String, String> decodeQuery(String query) {
        Map<String, String> rv = new HashMap<>(8);
        int keystart = 0;
        int valstart = -1;
        String key = null;
        for (int i = 0; i <= query.length(); i++) {
            char c = i < query.length() ? query.charAt(i) : '&';
            if (c == ';' || c == '&') {
                // end of key or value
                if (valstart < 0)
                    key = query.substring(keystart, i);
                if (!key.isEmpty()) {
                    String decodedKey = decode(key);
                    String value = valstart >= 0 ? query.substring(valstart, i) : "";
                    String decodedValue = decode(value);
                    rv.put(decodedKey, decodedValue);
                }
                keystart = i + 1;
                valstart = -1;
            } else if (c == '=' && valstart < 0) {
                // end of key
                key = query.substring(keystart, i);
                valstart = i + 1;
            }
        }
        return rv;
    }

    /**
     * <p>Decode percent-encoded (%xx) strings.
     * <p>
     * A run of escapes is one byte sequence, decoded as UTF-8, so a character
     * encoded as several %xx pairs comes back as that character. A bare '%', an
     * escape with a non-hex digit after it, and a run of escapes that is not valid
     * UTF-8 are all errors: stopping at the first one, as this used to, silently
     * dropped the rest of the parameter and everything after it.
     *
     * @param s the encoded string
     * @return the decoded string
     * @throws IllegalArgumentException if the string is not valid encoded text
     * @since 0.8.7
     */
    public static String decode(String s) {
        if (!s.contains("%"))
            return s;
        StringBuilder buf = new StringBuilder(s.length());
        ByteArrayOutputStream escaped = new ByteArrayOutputStream(s.length());
        int i = 0;
        while (i < s.length()) {
            char c = s.charAt(i);
            if (c != '%') {
                buf.append(c);
                i++;
                continue;
            }
            // Collect the whole run of escapes before decoding any of it - a
            // multi-byte character arrives as several pairs and only the run
            // together is a character.
            while (i < s.length() && s.charAt(i) == '%') {
                if (i + 2 >= s.length())
                    throw new IllegalArgumentException("Incomplete escape at " + i);
                int hi = Character.digit(s.charAt(i + 1), 16);
                int lo = Character.digit(s.charAt(i + 2), 16);
                if (hi < 0 || lo < 0)
                    throw new IllegalArgumentException("Not a hex escape at " + i);
                escaped.write((hi << 4) | lo);
                i += 3;
            }
            buf.append(decodeEscapes(escaped));
            escaped.reset();
        }
        return buf.toString();
    }

    /**
     * <p>Decodes one run of escaped bytes as UTF-8, refusing anything the encoder
     * would not have written.
     *
     * @param escaped the bytes the escapes decoded to
     * @return the text those bytes hold
     * @throws IllegalArgumentException if the bytes are not valid UTF-8
     */
    private static String decodeEscapes(ByteArrayOutputStream escaped) {
        CharsetDecoder decoder = StandardCharsets.UTF_8.newDecoder().
                                  onMalformedInput(CodingErrorAction.REPORT).
                                  onUnmappableCharacter(CodingErrorAction.REPORT);
        try {
            return decoder.decode(ByteBuffer.wrap(escaped.toByteArray())).toString();
        } catch (CharacterCodingException e) {
            throw new IllegalArgumentException("Escaped bytes are not UTF-8", e);
        }
    }

    /** <p>These strings go in the jar, not the war. */
    private static final String BUNDLE_NAME = "net.i2p.i2ptunnel.proxy.messages";

    /**
     * <p>Language tag for the lang attribute of the pages we write, the same
     * console language the _t() helpers below translate with.
     *
     * @return non-null two- or three-letter language tag
     * @since 0.9.72+
     */
    private static String _lang() {
        return Translate.getLanguage(I2PAppContext.getGlobalContext());
    }

    /**
     * <p>Translate a message key using the proxy message bundle.
     *
     * @param key the message key to translate
     * @return the translated string
     */
    protected static String _t(String key) {
        return Translate.getString(key, I2PAppContext.getGlobalContext(), BUNDLE_NAME);
    }

    /**
     * <p>Translate a message key with one parameter.
     *
     * @param key the message key to translate
     * @param o the parameter to substitute for {0}
     * @return the translated string
     */
    protected static String _t(String key, Object o) {
        return Translate.getString(key, o, I2PAppContext.getGlobalContext(), BUNDLE_NAME);
    }

    /**
     * <p>Translate a message key with two parameters.
     *
     * @param key the message key to translate
     * @param o the parameter to substitute for {0}
     * @param o2 the parameter to substitute for {1}
     * @return the translated string
     */
    protected static String _t(String key, Object o, Object o2) {
        return Translate.getString(key, o, o2, I2PAppContext.getGlobalContext(), BUNDLE_NAME);
    }

}
