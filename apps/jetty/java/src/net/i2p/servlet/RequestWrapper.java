// License: GPLv2+. See docs/LICENSES.md
package net.i2p.servlet;

import java.io.IOException;
import java.io.InputStream;
import java.util.Enumeration;
import java.util.Hashtable;
import java.util.Locale;
import javax.servlet.ServletException;
import javax.servlet.http.HttpServletRequest;
import javax.servlet.http.HttpSession;
import javax.servlet.http.Part;
import net.i2p.I2PAppContext;
import net.i2p.data.DataHelper;
import net.i2p.util.Log;

/**
 * <p>Wraps an HttpServletRequest and adds multipart-aware access to the
 * parameters and files of a <code>multipart/form-data</code> request,
 * using the Servlet 3.0 <code>Part</code> API.
 *
 * Only the multipart variants of the accessors are wrapped; everything
 * else is passed straight through. The Servlet API container already
 * parses multipart requests, so this class deliberately does not parse
 * them again.
 *
 * A part larger than the 64KB MAX_STRING_SIZE limit is not read into a
 * String, and an IllegalStateException from the container (which signals an
 * oversized request) is logged and rethrown.
 *
 * @since 0.9.19 moved from susimail so it may be used by routerconsole too
 */
public class RequestWrapper {

    /** <p>The request being wrapped. */
    private final HttpServletRequest httpRequest;
    /** <p>True when the body is a multipart form. */
    private final boolean isMultiPartRequest;
    /** <p>Parameter values decoded from the body. */
    private final Hashtable<String, String> cache;
    /** <p>Parameter names already enumerated. */
    private Hashtable<String, Integer> cachedParameterNames;
    /** <p>Largest parameter value read, in bytes. */
    private static final int MAX_STRING_SIZE = 64*1024;

    /**
     * <p>Wrap a servlet request, noting whether it carries multipart parts.
     *
     * @param httpRequest the request to wrap
     */
    public RequestWrapper(HttpServletRequest httpRequest) {
      cache = new Hashtable<>();
      this.httpRequest = httpRequest;
      String contentType = httpRequest.getContentType();
      isMultiPartRequest = contentType != null && contentType.toLowerCase(Locale.US).startsWith("multipart/form-data");
    }

    /**
     * <p>The session bound to this request.
     *
     * @param b true to create a session when the request has none
     * @return the bound session, or a new one when b is true
     */
    public HttpSession getSession(boolean b) {return httpRequest.getSession(b);}

    /**
     * <p>Look up a request parameter, falling back to the multipart part of the
     * same name.
     *
     * @param name Specific parameter key
     * @return parameter value, or null when neither a parameter nor a part
     *         carries that name
     */
    public String getParameter(String name) {return getParameter(name, null);}

    /**
     * <p>The session bound to this request, created if it has none.
     *
     * @return the bound session, created if the request has none
     */
    public HttpSession getSession() {return httpRequest.getSession();}

    /**
     * <p>The names this request carries, multipart part names included.
     *
     * @return List of request parameter names
     * @throws IllegalStateException if the request is too large
     */
    public Enumeration<String> getParameterNames() {
        if (isMultiPartRequest) {
            if (cachedParameterNames == null) {
                cachedParameterNames = new Hashtable<>();
                try {
                    Integer DUMMY = Integer.valueOf(0);
                    for (Part p : httpRequest.getParts()) {cachedParameterNames.put(p.getName(), DUMMY);}
                } catch (IOException ioe) {log(ioe);}
                catch (ServletException se) {log(se);}
                catch (IllegalStateException ise) {log(ise); throw ise;}
            }
            return cachedParameterNames.keys();
        } else {return httpRequest.getParameterNames();}
    }

    /**
     * <p>The declared length of the request body.
     *
     * @return The total length of the content.
     */
    public int getContentLength() {return httpRequest.getContentLength();}

    /**
     * <p>The request's content type header.
     *
     * @return The content type of the request.
     */
    public String getContentType() {return httpRequest.getContentType();}

    /**
     * <p>The content type declared by a single multipart part.
     *
     * @param partName the multipart part to read the content type from
     * @return the content type
     * @throws IllegalStateException if the request is too large
     */
    public String getContentType(String partName) {
        String result = null;
        if (isMultiPartRequest) {
            try {
                Part p = httpRequest.getPart(partName);
                if (p != null) {result = p.getContentType();}
            } catch (IOException ioe) {log(ioe);}
            catch (ServletException se) {log(se);}
            catch (IllegalStateException ise) {log(ise); throw ise;}
        }
        return result;
    }

    /**
     * <p>Look up a request attribute; multipart parts are not consulted.
     *
     * @param string the name of the request attribute to look up
     * @return the attribute, or null when the request carries none of that name
     */
    public Object getAttribute(String string) {return httpRequest.getAttribute(string);}

    /**
     * <p>Look up a request parameter or multipart part, falling back to a default.
     *
     * @param name the request parameter or multipart part name to look up
     * @param defaultValue returned when the request carries no value for name; for a
     *                     multipart part also returned when the part is absent
     * @return the value, or defaultValue when the request carries none
     * @throws IllegalStateException if the request is too large
     */
    public String getParameter(String name, String defaultValue) {
      String result = defaultValue;
        if (isMultiPartRequest) {
            String str = cache.get(name);
            if (str != null) {result = str;}
            else {
                InputStream in = null;
                try {
                    Part p = httpRequest.getPart(name);
                    if (p != null) {
                        long len = p.getSize();
                        if (len > MAX_STRING_SIZE) {throw new IOException("String too big: " + len);}
                        in = p.getInputStream();
                        byte[] data = new byte[(int) len];
                        DataHelper.read(in, data);
                        String enc = httpRequest.getCharacterEncoding();
                        if (enc == null) {enc = "UTF-8";}
                        result = new String(data, enc);
                        cache.put(name, result);
                    }
                } catch (IOException ioe) {log(ioe);}
                catch (ServletException se) {log(se);}
                catch (IllegalStateException ise) {log(ise);throw ise;}
                finally {
                    if (in != null) {
                        try { in.close(); }
                        catch (IOException ioe) { /* ignored */ }
                    }
                }
            }
        } else {
            String str = httpRequest.getParameter(name);
            if (str != null) {result = str;}
        }
        return result;
    }

    /**
     * <p>The filename the client submitted with a multipart part.
     *
     * @param partName the multipart part to read the submitted filename from
     * @return the submitted filename, or null when the part is absent
     * @throws IllegalStateException if the request is too large
     */
    public String getFilename(String partName) {
        String result = null;
        if (isMultiPartRequest) {
          try {
              Part p = httpRequest.getPart(partName);
              if (p != null) {result = p.getSubmittedFileName();}
          } catch (IOException ioe) {log(ioe);}
          catch (ServletException se) {log(se);}
          catch (IllegalStateException ise) {log(ise); throw ise;}
        }
        return result;
    }

    /**
     * <p>Open a multipart part's body for reading.
     *
     * @param partName the multipart part to open the body of
     * @return the input stream
     * @throws IllegalStateException if the request is too large
     */
    public InputStream getInputStream(String partName) {
        InputStream result = null;
        if (isMultiPartRequest) {
            try {
                Part p = httpRequest.getPart(partName);
                if (p != null) {result = p.getInputStream();}
            } catch (IOException ioe) {log(ioe);}
            catch (ServletException se) {log(se);}
            catch (IllegalStateException ise) {log(ise); throw ise;}
        }
        return result;
    }

    /**
     * <p>Log a request error.
     *
     * @param e the exception to log
     * @since 0.9.33
     */
    private static void log(Exception e) {
        Log log = I2PAppContext.getGlobalContext().logManager().getLog(RequestWrapper.class);
        log.error("Multipart form error", e);
    }

}
