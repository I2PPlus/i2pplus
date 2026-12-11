/*
 * CyberHTTP for Java
 * Copyright (C) Satoshi Konno 2002
 */

package org.cybergarage.http;

import java.util.StringTokenizer;
import org.cybergarage.util.Debug;

/**
 * <p>
 * Represents an HTTP status line with version, status code, and reason phrase. This class provides
 * methods to parse and manipulate HTTP status responses, including common status code constants and
 * utility methods.
 */
public class HTTPStatus {
    ////////////////////////////////////////////////
    //	Code
    ////////////////////////////////////////////////

    /** <p>HTTP 100 Continue */
    public static final int CONTINUE = 100;
    /** <p>HTTP 200 OK */
    public static final int OK = 200;
    /** <p>HTTP 206 Partial Content */
    public static final int PARTIAL_CONTENT = 206;
    /** <p>HTTP 400 Bad Request */
    public static final int BAD_REQUEST = 400;
    /** <p>HTTP 404 Not Found */
    public static final int NOT_FOUND = 404;
    /** <p>HTTP 412 Precondition Failed */
    public static final int PRECONDITION_FAILED = 412;
    /** <p>HTTP 416 Invalid Range */
    public static final int INVALID_RANGE = 416;
    /** <p>HTTP 500 Internal Server Error */
    public static final int INTERNAL_SERVER_ERROR = 500;

    /**
     * <p>Converts an HTTP status code to its corresponding reason phrase string.
     *
     * <p>This method provides the standard HTTP reason phrases for common status codes. If the
     * status code is not recognized, an empty string is returned.
     *
     * @param code the HTTP status code to convert
     * @return the corresponding reason phrase, or empty string if code is not recognized
     */
    public static final String code2String(int code) {
        switch (code) {
            case CONTINUE:
                return "Continue";
            case OK:
                return "OK";
            case PARTIAL_CONTENT:
                return "Partial Content";
            case BAD_REQUEST:
                return "Bad Request";
            case NOT_FOUND:
                return "Not Found";
            case PRECONDITION_FAILED:
                return "Precondition Failed";
            case INVALID_RANGE:
                return "Invalid Range";
            case INTERNAL_SERVER_ERROR:
                return "Internal Server Error";
        }
        return "";
    }

    ////////////////////////////////////////////////
    //	Constructor
    ////////////////////////////////////////////////

    /** <p>Creates a new empty HTTPStatus with default values. */
    public HTTPStatus() {
        setVersion("");
        setStatusCode(0);
        setReasonPhrase("");
    }

    /**
     * <p>Creates a new HTTPStatus with the specified version, code, and reason.
     *
     * @param ver the HTTP version (e.g., "HTTP/1.1")
     * @param code the status code
     * @param reason the reason phrase
     */
    public HTTPStatus(String ver, int code, String reason) {
        setVersion(ver);
        setStatusCode(code);
        setReasonPhrase(reason);
    }

    /**
     * <p>Creates a new HTTPStatus by parsing a status line string. The line should be in the format
     * "HTTP/1.1 200 OK".
     *
     * @param lineStr the status line to parse
     */
    public HTTPStatus(String lineStr) {
        set(lineStr);
    }

    ////////////////////////////////////////////////
    //	Member
    ////////////////////////////////////////////////

    private String version = "";
    /** <p>Numeric status of the response. */
    private int statusCode = 0;
    /** <p>Text reason for the status code. */
    private String reasonPhrase = "";

    /**
     * <p>Sets the HTTP version.
     *
     * @param value the HTTP version (e.g., "HTTP/1.1")
     */
    public void setVersion(String value) {
        version = value;
    }

    /**
     * <p>Sets the status code.
     *
     * @param value the status code
     */
    public void setStatusCode(int value) {
        statusCode = value;
    }

    /**
     * <p>Sets the reason phrase.
     *
     * @param value the reason phrase
     */
    public void setReasonPhrase(String value) {
        reasonPhrase = value;
    }

    /**
     * <p>Gets the HTTP version.
     *
     * @return the HTTP version
     */
    public String getVersion() {
        return version;
    }

    /**
     * <p>Gets the status code.
     *
     * @return the status code
     */
    public int getStatusCode() {
        return statusCode;
    }

    /**
     * <p>Gets the reason phrase.
     *
     * @return the reason phrase
     */
    public String getReasonPhrase() {
        return reasonPhrase;
    }

    ////////////////////////////////////////////////
    //	Status
    ////////////////////////////////////////////////

    /**
     * <p>Checks if the given status code represents a successful response (2xx range).
     *
     * @param statCode the status code to check
     * @return true if the status code is in the 200-299 range
     */
    public static final boolean isSuccessful(int statCode) {
        if (200 <= statCode && statCode < 300) return true;
        return false;
    }

    /**
     * <p>Checks if this status represents a successful response (2xx range).
     *
     * @return true if the status code is in the 200-299 range
     */
    public boolean isSuccessful() {
        return isSuccessful(getStatusCode());
    }

    ////////////////////////////////////////////////
    //	set
    ////////////////////////////////////////////////

    /**
     * <p>
     * Parses a status line string and sets the version, code, and reason phrase. The line should be
     * in the format "HTTP/1.1 200 OK".
     *
     * @param lineStr the status line to parse
     */
    public void set(String lineStr) {
        if (lineStr == null) {
            setVersion(HTTP.VERSION);
            setStatusCode(INTERNAL_SERVER_ERROR);
            setReasonPhrase(code2String(INTERNAL_SERVER_ERROR));
            return;
        }

        try {
            StringTokenizer st = new StringTokenizer(lineStr, HTTP.STATUS_LINE_DELIM);

            if (st.hasMoreTokens() == false) return;
            String ver = st.nextToken();
            setVersion(ver.trim());

            if (st.hasMoreTokens() == false) return;
            String codeStr = st.nextToken();
            int code = 0;
            try {
                code = Integer.parseInt(codeStr);
            } catch (Exception e1) {
                // Use default status code 0
            }
            setStatusCode(code);

            String reason = "";
            while (st.hasMoreTokens() == true) {
                if (0 <= reason.length()) reason += " ";
                reason += st.nextToken();
            }
            setReasonPhrase(reason.trim());
        } catch (Exception e) {
            Debug.warning(e);
        }
    }
}
