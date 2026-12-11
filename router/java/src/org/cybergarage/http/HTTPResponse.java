/*
 * CyberHTTP for Java
 * Copyright (C) Satoshi Konno 2002-2003
 */

package org.cybergarage.http;

import java.io.InputStream;
import org.cybergarage.util.Debug;

/** <p>HTTP response message with status code, headers, and content body. */
public class HTTPResponse extends HTTPPacket {
    ////////////////////////////////////////////////
    //	Constructor
    ////////////////////////////////////////////////

    /**
     * <p>
     * Creates a new HTTP response with default settings. Sets HTTP version to 1.1, content type to
     * HTML, server name, and empty content.
     */
    public HTTPResponse() {
        setVersion(HTTP.VERSION_11);
        setContentType(HTML.CONTENT_TYPE);
        setServer(HTTPServer.getName());
        setContent("");
    }

    /**
     * <p>Creates a copy of an existing HTTP response.
     *
     * @param httpRes HTTP response to copy
     */
    public HTTPResponse(HTTPResponse httpRes) {
        set(httpRes);
    }

    /**
     * <p>Creates an HTTP response by parsing from an input stream.
     *
     * @param in input stream containing the HTTP response
     */
    public HTTPResponse(InputStream in) {
        super(in);
    }

    /**
     * <p>Creates an HTTP response from an HTTP socket.
     *
     * @param httpSock HTTP socket containing the response data
     */
    public HTTPResponse(HTTPSocket httpSock) {
        this(httpSock.getInputStream());
    }

    ////////////////////////////////////////////////
    //	Status Line
    ////////////////////////////////////////////////

    private int statusCode = 0;

    /**
     * <p>Sets the HTTP status code of this response.
     *
     * @param code HTTP status code (e.g., 200, 404, 500)
     */
    public void setStatusCode(int code) {
        statusCode = code;
    }

    /**
     * <p>Gets the HTTP status code of this response.
     *
     * @return HTTP status code, or parsed status code from first line if not explicitly set
     */
    public int getStatusCode() {
        if (statusCode != 0) return statusCode;
        HTTPStatus httpStatus = new HTTPStatus(getFirstLine());
        return httpStatus.getStatusCode();
    }

    /**
     * <p>Checks if this response has a successful status code.
     *
     * @return true if status code is in the 2xx range, false otherwise
     */
    public boolean isSuccessful() {
        return HTTPStatus.isSuccessful(getStatusCode());
    }

    /**
     * <p>Gets the status line string of this HTTP response.
     *
     * @return status line in format "HTTP/version code message"
     */
    public String getStatusLineString() {
        return "HTTP/"
                + getVersion()
                + " "
                + getStatusCode()
                + " "
                + HTTPStatus.code2String(statusCode)
                + HTTP.CRLF;
    }

    ////////////////////////////////////////////////
    //	getHeader
    ////////////////////////////////////////////////

    /**
     * <p>Return the full header string for this HTTP response.
     *
     * @return the header string
     */
    public String getHeader() {
        StringBuffer str = new StringBuffer();

        str.append(getStatusLineString());
        str.append(getHeaderString());

        return str.toString();
    }

    ////////////////////////////////////////////////
    //	toString
    ////////////////////////////////////////////////

    public String toString() {
        StringBuffer str = new StringBuffer();

        str.append(getStatusLineString());
        str.append(getHeaderString());
        str.append(HTTP.CRLF);
        str.append(getContentString());

        return str.toString();
    }

    /** <p>Outputs the full HTTP response to the debug log. */
    public void print() {
        Debug.message(toString());
    }
}
