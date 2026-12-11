/*
 * CyberHTTP for Java
 * Copyright (C) Satoshi Konno 2002
 */

package org.cybergarage.http;

import java.net.URL;

/**
 * <p>Utility class providing HTTP protocol constants and helper methods.
 *
 * <p>This class contains commonly used HTTP protocol constants including:
 *
 * <ul>
 *   <li>HTTP methods (GET, POST, HEAD, etc.)
 *   <li>HTTP headers (Content-Type, Host, etc.)
 *   <li>HTTP status codes and versions
 *   <li>UPnP-specific constants
 * </ul>
 *
 * <p>Also provides utility methods for URL manipulation and validation.
 *
 * @version 1.0
 * @since 1.0
 */
public class HTTP {
    /**
     * <p>Constructor. The header names, status codes and URL helpers below are all
     * static, so an instance holds nothing.
     */
    public HTTP() {}

    ////////////////////////////////////////////////
    // Constants
    ////////////////////////////////////////////////

    /** <p>Host HTTP header field name */
    public static final String HOST = "Host";

    /** <p>Default HTTP version string */
    public static final String VERSION = "1.1";
    /** <p>HTTP/1.0 version string */
    public static final String VERSION_10 = "1.0";
    /** <p>HTTP/1.1 version string */
    public static final String VERSION_11 = "1.1";

    /** <p>HTTP line terminator (CR+LF) */
    public static final String CRLF = "\r\n";
    /** <p>Carriage return character */
    public static final byte CR = '\r';
    /** <p>Line feed character */
    public static final byte LF = '\n';
    /** <p>Tab character */
    public static final String TAB = "\t";

    /** <p>SOAPAction HTTP header field name */
    public static final String SOAP_ACTION = "SOAPAction";

    /** <p>M-SEARCH HTTP method (used by UPnP discovery) */
    public static final String M_SEARCH = "M-SEARCH";
    /** <p>NOTIFY HTTP method (used by UPnP eventing) */
    public static final String NOTIFY = "NOTIFY";
    /** <p>POST HTTP method */
    public static final String POST = "POST";
    /** <p>GET HTTP method */
    public static final String GET = "GET";
    /** <p>HEAD HTTP method */
    public static final String HEAD = "HEAD";
    /** <p>SUBSCRIBE HTTP method (used by UPnP eventing) */
    public static final String SUBSCRIBE = "SUBSCRIBE";
    /** <p>UNSUBSCRIBE HTTP method (used by UPnP eventing) */
    public static final String UNSUBSCRIBE = "UNSUBSCRIBE";

    /** <p>Date HTTP header field name */
    public static final String DATE = "Date";
    /** <p>Cache-Control HTTP header field name */
    public static final String CACHE_CONTROL = "Cache-Control";
    /** <p>Cache-Control no-cache directive value */
    public static final String NO_CACHE = "no-cache";
    /** <p>Cache-Control max-age directive name */
    public static final String MAX_AGE = "max-age";
    /** <p>Connection HTTP header field name */
    public static final String CONNECTION = "Connection";
    /** <p>Connection close directive value */
    public static final String CLOSE = "close";
    /** <p>Keep-Alive HTTP header field name */
    public static final String KEEP_ALIVE = "Keep-Alive";
    /** <p>Content-Type HTTP header field name */
    public static final String CONTENT_TYPE = "Content-Type";
    /** <p>Charset parameter name within Content-Type */
    public static final String CHARSET = "charset";
    /** <p>Content-Length HTTP header field name */
    public static final String CONTENT_LENGTH = "Content-Length";
    /** <p>Content-Language HTTP header field name */
    public static final String CONTENT_LANGUAGE = "Content-Language";
    /** <p>Content-Range HTTP header field name */
    public static final String CONTENT_RANGE = "Content-Range";
    /** <p>Bytes range unit value for Content-Range */
    public static final String CONTENT_RANGE_BYTES = "bytes";
    /** <p>Range HTTP header field name */
    public static final String RANGE = "Range";
    /** <p>Transfer-Encoding HTTP header field name */
    public static final String TRANSFER_ENCODING = "Transfer-Encoding";
    /** <p>Chunked transfer encoding value */
    public static final String CHUNKED = "Chunked";
    /** <p>Location HTTP header field name (used for redirects) */
    public static final String LOCATION = "Location";
    /** <p>Server HTTP header field name */
    public static final String SERVER = "Server";

    /** <p>ST (Search Target) header for UPnP discovery */
    public static final String ST = "ST";
    /** <p>MX (Maximum Wait) header for UPnP discovery */
    public static final String MX = "MX";
    /** <p>MAN (Mandatory Extension) header for UPnP discovery */
    public static final String MAN = "MAN";
    /** <p>NT (Notification Type) header for UPnP eventing */
    public static final String NT = "NT";
    /** <p>NTS (Notification Sub Type) header for UPnP eventing */
    public static final String NTS = "NTS";
    /** <p>USN (Unique Service Name) header for UPnP discovery */
    public static final String USN = "USN";
    /** <p>EXT header confirming MAN was understood */
    public static final String EXT = "EXT";
    /** <p>SID (Session ID) header for UPnP eventing */
    public static final String SID = "SID";
    /** <p>SEQ (Sequence Number) header for UPnP eventing */
    public static final String SEQ = "SEQ";
    /** <p>CALLBACK header for UPnP event subscription */
    public static final String CALLBACK = "CALLBACK";
    /** <p>TIMEOUT header for UPnP event subscription */
    public static final String TIMEOUT = "TIMEOUT";

    /** <p>BOOTID.UPNP.ORG header for UPnP device boot ID */
    public static final String BOOTID_UPNP_ORG = "BOOTID.UPNP.ORG";

    /** <p>MYNAME header for UPnP device identification */
    public static final String MYNAME = "MYNAME";

    /** <p>Request line delimiter (space between method, URI, version) */
    public static final String REQEST_LINE_DELIM = " ";
    /** <p>Header line delimiter (colon-space between name and value) */
    public static final String HEADER_LINE_DELIM = " :";
    /** <p>Status line delimiter (space between version, code, phrase) */
    public static final String STATUS_LINE_DELIM = " ";

    /** <p>Default HTTP port */
    public static final int DEFAULT_PORT = 80;
    /** <p>Default chunk size in bytes (512KB) */
    public static final int DEFAULT_CHUNK_SIZE = 512 * 1024;
    /** <p>Default timeout in seconds */
    public static final int DEFAULT_TIMEOUT = 30;

    ////////////////////////////////////////////////
    // URL
    ////////////////////////////////////////////////

    /**
     * <p>Checks if a string represents an absolute URL.
     *
     * @param urlStr string to check
     * @return true if the string is a valid absolute URL, false otherwise
     */
    public static final boolean isAbsoluteURL(String urlStr) {
        try {
            new URL(urlStr);
            return true;
        } catch (Exception e) {
            return false;
        }
    }

    /**
     * <p>Extracts the host name from a URL string.
     *
     * @param urlStr URL string to extract host from
     * @return host name, or empty string if URL is invalid
     */
    public static final String getHost(String urlStr) {
        try {
            URL url = new URL(urlStr);
            return url.getHost();
        } catch (Exception e) {
            return "";
        }
    }

    /**
     * <p>Extracts the port number from a URL string. Returns default HTTP port (80) if no port is
     * specified.
     *
     * @param urlStr URL string to extract port from
     * @return port number, or default port (80) if URL is invalid or no port specified
     */
    public static final int getPort(String urlStr) {
        try {
            URL url = new URL(urlStr);
            int port = url.getPort();
            if (port <= 0) port = DEFAULT_PORT;
            return port;
        } catch (Exception e) {
            return DEFAULT_PORT;
        }
    }

    /**
     * <p>Creates a request host URL from host and port.
     *
     * @param host host name or IP address
     * @param port the port to append, used as given with no default substituted
     * @return URL string in format "http://host:port"
     */
    public static final String getRequestHostURL(String host, int port) {
        String reqHost = "http://" + host + ":" + port;
        return reqHost;
    }

    /**
     * <p>Converts a URL to a relative URL path.
     *
     * @param urlStr URL string to convert
     * @param withParam whether to include query parameters in result
     * @return relative URL path, optionally with query parameters
     */
    public static final String toRelativeURL(String urlStr, boolean withParam) {
        String uri = urlStr;
        if (isAbsoluteURL(urlStr) == false) {
            if (0 < urlStr.length() && urlStr.charAt(0) != '/') uri = "/" + urlStr;
        } else {
            try {
                URL url = new URL(urlStr);
                uri = url.getPath();
                if (withParam == true) {
                    String queryStr = url.getQuery();
                    if (!queryStr.isEmpty()) {
                        uri += "?" + queryStr;
                    }
                }
                if (uri.endsWith("/")) uri = uri.substring(0, uri.length() - 1);
            } catch (Exception e) { /* ignored */ }
        }
        return uri;
    }

    /**
     * <p>Converts a URL to a relative URL path with query parameters.
     *
     * @param urlStr URL string to convert
     * @return relative URL path with query parameters
     */
    public static final String toRelativeURL(String urlStr) {
        return toRelativeURL(urlStr, true);
    }

    /**
     * <p>Creates an absolute URL by combining base URL with relative URL.
     *
     * @param baseURLStr base URL string
     * @param relURlStr relative URL to combine with base
     * @return absolute URL string, or empty string if combination fails
     */
    public static final String getAbsoluteURL(String baseURLStr, String relURlStr) {
        try {
            URL baseURL = new URL(baseURLStr);
            String url =
                    baseURL.getProtocol()
                            + "://"
                            + baseURL.getHost()
                            + ":"
                            + baseURL.getPort()
                            + toRelativeURL(relURlStr);
            return url;
        } catch (Exception e) {
            return "";
        }
    }

    ////////////////////////////////////////////////
    // Chunk Size
    ////////////////////////////////////////////////

    /** <p>Current default chunk size for HTTP transfer operations */
    private static int chunkSize = DEFAULT_CHUNK_SIZE;

    /**
     * <p>Sets the default chunk size for HTTP operations.
     *
     * @param size chunk size in bytes
     */
    public static final void setChunkSize(int size) {
        chunkSize = size;
    }

    /**
     * <p>Gets the current default chunk size for HTTP operations.
     *
     * @return chunk size in bytes
     */
    public static final int getChunkSize() {
        return chunkSize;
    }
}
