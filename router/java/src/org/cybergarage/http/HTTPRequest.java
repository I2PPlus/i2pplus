/*
 * CyberHTTP for Java
 * Copyright (C) Satoshi Konno 2002-2004
 */

package org.cybergarage.http;

import java.io.BufferedInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.io.PrintStream;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.net.SocketAddress;
import java.net.SocketException;
import java.util.StringTokenizer;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.ScheduledThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import org.cybergarage.util.Debug;

/** <p>HTTP request message with method, URI, headers, and content body. */
public class HTTPRequest extends HTTPPacket {

    /** <p>Creates a request declaring HTTP/1.0, the version UPnP devices speak. */
    public HTTPRequest() {
        setVersion(HTTP.VERSION_10);
    }

    /**
     * <p>Parses an HTTP request from the given input stream.
     *
     * @param in the stream supplying the raw request bytes
     */
    public HTTPRequest(InputStream in) {
        super(in);
    }

    /**
     * <p>Creates an HTTP request from the given socket's input stream.
     *
     * @param httpSock the socket supplying the request bytes, retained on the new request
     */
    public HTTPRequest(HTTPSocket httpSock) {
        this(httpSock.getInputStream());
        setSocket(httpSock);
    }

    private String method = null;

    /**
     * <p>Sets the HTTP method (e.g., GET, POST).
     *
     * @param value the HTTP method string
     */
    public void setMethod(String value) {
        method = value;
    }

    /**
     * <p>Returns the HTTP method.
     *
     * @return the HTTP method string, or null if not set
     */
    public String getMethod() {
        if (method != null) return method;
        return getFirstLineToken(0);
    }

    /**
     * <p>Checks if the HTTP method matches the given string.
     *
     * @param method the method string to compare
     * @return true if the methods match (case-insensitive), false otherwise
     */
    public boolean isMethod(String method) {
        String headerMethod = getMethod();
        if (headerMethod == null) return false;
        return headerMethod.equalsIgnoreCase(method);
    }

    /**
     * <p>Determines if this is a GET request.
     *
     * @return true if the method is GET, false otherwise
     */
    public boolean isGetRequest() {
        return isMethod(HTTP.GET);
    }

    /**
     * <p>Determines if this is a POST request.
     *
     * @return true if the method is POST, false otherwise
     */
    public boolean isPostRequest() {
        return isMethod(HTTP.POST);
    }

    /**
     * <p>Determines if this is a HEAD request.
     *
     * @return true if the method is HEAD, false otherwise
     */
    public boolean isHeadRequest() {
        return isMethod(HTTP.HEAD);
    }

    /**
     * <p>Determines if this is a SUBSCRIBE request.
     *
     * @return true if the method is SUBSCRIBE, false otherwise
     */
    public boolean isSubscribeRequest() {
        return isMethod(HTTP.SUBSCRIBE);
    }

    /**
     * <p>Determines if this is an UNSUBSCRIBE request.
     *
     * @return true if the method is UNSUBSCRIBE, false otherwise
     */
    public boolean isUnsubscribeRequest() {
        return isMethod(HTTP.UNSUBSCRIBE);
    }

    /**
     * <p>Determines if this is a NOTIFY request.
     *
     * @return true if the method is NOTIFY, false otherwise
     */
    public boolean isNotifyRequest() {
        return isMethod(HTTP.NOTIFY);
    }

    private String uri = null;

    /**
     * <p>Sets the URI for this HTTP request.
     *
     * <p>Sets the request URI and optionally converts it to a relative URL. This is used to handle
     * both absolute and relative URLs in {@link HTTP} requests.
     *
     * @param value the URI string to set
     * @param isCheckRelativeURL if true, converts the URI to a relative URL using
     *                           HTTP.toRelativeURL()
     */
    public void setURI(String value, boolean isCheckRelativeURL) {
        uri = value;
        if (isCheckRelativeURL == false) return;
        uri = HTTP.toRelativeURL(uri);
    }

    /**
     * <p>Sets the URI for this HTTP request without relative URL conversion.
     *
     * <p>This is a convenience method that calls {@link #setURI(String, boolean)} with
     * isCheckRelativeURL set to false.
     *
     * @param value the URI string to set
     */
    public void setURI(String value) {
        setURI(value, false);
    }

    /**
     * <p>Returns the request URI.
     *
     * @return the URI string, or null if not set
     */
    public String getURI() {
        if (uri != null) return uri;
        return getFirstLineToken(1);
    }

    /**
     * <p>Parses the URI query string and returns the parameters as a ParameterList.
     *
     * @return the ParameterList containing all query parameters, or an empty list if none exist
     */
    public ParameterList getParameterList() {
        ParameterList paramList = new ParameterList();
        String uri = getURI();
        if (uri == null) return paramList;
        int paramIdx = uri.indexOf('?');
        if (paramIdx < 0) return paramList;
        while (0 < paramIdx) {
            int eqIdx = uri.indexOf('=', (paramIdx + 1));
            String name = uri.substring(paramIdx + 1, eqIdx);
            int nextParamIdx = uri.indexOf('&', (eqIdx + 1));
            String value =
                    uri.substring(eqIdx + 1, (0 < nextParamIdx) ? nextParamIdx : uri.length());
            Parameter param = new Parameter(name, value);
            paramList.add(param);
            paramIdx = nextParamIdx;
        }
        return paramList;
    }

    /**
     * <p>Returns the value of the specified URI query parameter.
     *
     * @param name the parameter name
     * @return the parameter value, or null if not found
     */
    public String getParameterValue(String name) {
        ParameterList paramList = getParameterList();
        return paramList.getValue(name);
    }

    /**
     * <p>Checks if this request has a SOAPAction header.
     *
     * @return true if the SOAPAction header is present, false otherwise
     */
    public boolean isSOAPAction() {
        return hasHeader(HTTP.SOAP_ACTION);
    }

    private String requestHost = "";

    /**
     * <p>Sets the host for this request.
     *
     * @param host the host string
     */
    public void setRequestHost(String host) {
        requestHost = host;
    }

    /**
     * <p>Returns the request host.
     *
     * @return the host string
     */
    public String getRequestHost() {
        return requestHost;
    }

    /** <p>Port the request was sent to, -1 until known. */
    private int requestPort = -1;

    /**
     * <p>Sets the port for this request.
     *
     * @param host the port number
     */
    public void setRequestPort(int host) {
        requestPort = host;
    }

    /**
     * <p>Returns the request port.
     *
     * @return the port number
     */
    public int getRequestPort() {
        return requestPort;
    }

    private HTTPSocket httpSocket = null;

    /**
     * <p>Sets the HTTPSocket for this request.
     *
     * @param value the HTTPSocket to set
     */
    public void setSocket(HTTPSocket value) {
        httpSocket = value;
    }

    /**
     * <p>Returns the HTTPSocket for this request.
     *
     * @return the HTTPSocket, or null if not set
     */
    public HTTPSocket getSocket() {
        return httpSocket;
    }

    /////////////////////////// /////////////////////
    //	local address/port

    /**
     * <p>Returns the local address of the underlying socket.
     *
     * @return the local address string
     */
    public String getLocalAddress() {
        return getSocket().getLocalAddress();
    }

    /**
     * <p>Returns the local port of the underlying socket.
     *
     * @return the local port number
     */
    public int getLocalPort() {
        return getSocket().getLocalPort();
    }

    /**
     * <p>Parses an HTTP request line and extracts method, URI, and version.
     *
     * <p>This method parses a request line in the format "METHOD URI VERSION" (e.g., "GET /path
     * HTTP/1.1") and sets the corresponding properties on this HTTP request object.
     *
     * @param lineStr the request line string to parse
     * @return true if parsing was successful and all three components were found, false otherwise
     */
    public boolean parseRequestLine(String lineStr) {
        StringTokenizer st = new StringTokenizer(lineStr, HTTP.REQEST_LINE_DELIM);
        if (st.hasMoreTokens() == false) return false;
        setMethod(st.nextToken());
        if (st.hasMoreTokens() == false) return false;
        setURI(st.nextToken());
        if (st.hasMoreTokens() == false) return false;
        setVersion(st.nextToken());
        return true;
    }

    /**
     * <p>Returns the HTTP version string for this request.
     *
     * @return the HTTP version (e.g., "HTTP/1.1")
     */
    public String getHTTPVersion() {
        if (hasFirstLine() == true) return getFirstLineToken(2);
        return "HTTP/" + super.getVersion();
    }

    /**
     * <p>Returns the first line of the HTTP request (method, URI, and version).
     *
     * @return the request line string
     */
    public String getFirstLineString() {
        return getMethod() + " " + getURI() + " " + getHTTPVersion() + HTTP.CRLF;
    }

    /**
     * <p>Returns the complete HTTP header as a string.
     *
     * @return the header string including the request line and headers
     */
    public String getHeader() {
        StringBuffer str = new StringBuffer();

        str.append(getFirstLineString());

        String headerString = getHeaderString();
        str.append(headerString);

        return str.toString();
    }

    /**
     * <p>Determines if this connection should be kept alive.
     *
     * @return true if keep-alive is enabled, false otherwise
     */
    public boolean isKeepAlive() {
        if (isCloseConnection() == true) return false;
        if (isKeepAliveConnection() == true) return true;
        String httpVer = getHTTPVersion();
        boolean isHTTP10 = (0 < httpVer.indexOf("1.0")) ? true : false;
        if (isHTTP10 == true) return false;
        return true;
    }

    /**
     * <p>Reads the HTTP request from the underlying socket.
     *
     * @return true if the request was read successfully, false otherwise
     */
    public boolean read() {
        return super.read(getSocket());
    }

    /**
     * <p>Posts an HTTP response back to the client.
     *
     * @param httpRes the HTTP response to send
     * @return true if the response was sent successfully, false otherwise
     */
    public boolean post(HTTPResponse httpRes) {
        HTTPSocket httpSock = getSocket();
        long offset = 0;
        long length = httpRes.getContentLength();
        if (hasContentRange() == true) {
            long firstPos = getContentRangeFirstPosition();
            long lastPos = getContentRangeLastPosition();

            if (lastPos <= 0) lastPos = length - 1;
            if ((firstPos > length) || (lastPos > length))
                return returnResponse(HTTPStatus.INVALID_RANGE);
            httpRes.setContentRange(firstPos, lastPos, length);
            httpRes.setStatusCode(HTTPStatus.PARTIAL_CONTENT);

            offset = firstPos;
            length = lastPos - firstPos + 1;
        }
        return httpSock.post(httpRes, offset, length, isHeadRequest());
        // httpSock.close();
    }

    private Socket postSocket = null;

    /**
     * <p>The response stream of {@link #postSocket}, buffered once per connection so a
     * keep-alive response is read from the same buffer rather than a fresh one.
     */
    private InputStream postInput = null;

    /**
     * <p>Wall-clock budget for one response, in ms, covering connect, send and read
     * together.
     *
     * <p>A socket timeout bounds a single read, so a device that trickles a few bytes
     * every second holds a UPnP control call open for as long as it keeps trickling. The
     * deadline closes the socket from a timer thread, which bounds the whole exchange no
     * matter how the bytes are spaced out.
     */
    private int responseTimeout = 3000;

    /** <p>Budget for one read from a connected device, in ms. */
    private static final int READ_TIMEOUT_MS = 2000;

    /**
     * <p>Sets the wall-clock budget for one response.
     *
     * @param milliseconds the budget in ms, positive
     * @throws IllegalArgumentException if milliseconds is zero or negative
     * @since 0.9.72+
     */
    public void setResponseTimeout(int milliseconds) {
        if (milliseconds <= 0) {
            throw new IllegalArgumentException("Timeout must be positive");
        }
        responseTimeout = milliseconds;
    }

    /** <p>Timer that closes a socket whose response deadline has passed. */
    private static final ScheduledExecutorService DEADLINES = newDeadlineTimer();

    /**
     * <p>Builds the shared deadline timer: one daemon thread, with cancelled tasks
     * dropped at once so a router posting thousands of control calls does not queue
     * their futures.
     *
     * @return the timer to schedule response deadlines on
     */
    private static ScheduledExecutorService newDeadlineTimer() {
        ScheduledThreadPoolExecutor timer =
                new ScheduledThreadPoolExecutor(
                        1,
                        runnable -> {
                            Thread thread = new Thread(runnable, "Cyber.HTTPDeadline");
                            thread.setDaemon(true);
                            return thread;
                        });
        timer.setRemoveOnCancelPolicy(true);
        return timer;
    }

    /** <p>Local address the connection is bound to. */
    private String bindTo = null;

    /**
     * <p>I2P - bind HTTP socket to specified local host address
     *
     * @param host null to not bind to a particular local address
     * @since 0.9.50
     */
    public void setBindHost(String host) {
        bindTo = host;
    }

    /**
     * <p>Posts this HTTP request to the specified host and port.
     *
     * @param host the target host
     * @param port the target port
     * @param isKeepAlive whether to keep the connection alive
     * @return the HTTP response
     */
    public HTTPResponse post(String host, int port, boolean isKeepAlive) {
        HTTPResponse httpRes = new HTTPResponse();

        setHost(host, port);

        setConnection((isKeepAlive == true) ? HTTP.KEEP_ALIVE : HTTP.CLOSE);

        boolean isHeaderRequest = isHeadRequest();

        OutputStream out = null;
        InputStream in = null;
        boolean responseRead = false;
        ScheduledFuture<?> deadline = null;

        try {
            if (postSocket == null) {
                // Mod for I2P
                // We can't handle the default system soTimeout of 3 minutes or so
                // as when the device goes away, this hangs the display of peers.jsp
                // and who knows what else.
                // Set the timeout to be nice and short, the device should be local and fast.
                // Yeah, the UPnP standard is a minute or something, too bad.
                // If he can't get back to us in a few seconds, forget it.
                // And bound the whole response by a wall-clock deadline, since a socket
                // timeout only bounds one read at a time.
                postSocket = new Socket();
            }
            // armed before the connect, so a device that accepts the connection and then
            // says nothing is cut off like one that never answers at all
            final Socket armed = postSocket;
            deadline =
                    DEADLINES.schedule(
                            () -> {
                                try {
                                    armed.close();
                                } catch (IOException e) {
                                    // already closed, which is what the deadline is for
                                }
                            },
                            responseTimeout,
                            TimeUnit.MILLISECONDS);
            // a keep-alive connection from an earlier call is already bound and connected,
            // and re-binding it here would fail
            if (!postSocket.isConnected()) {
                if (bindTo != null) {
                    boolean fromv6 = bindTo.contains(":");
                    boolean tov6 = host.contains(":");
                    if (fromv6 == tov6) {
                        // Debug.warning("POST bindTo " + bindTo + " connect to " + host);
                        postSocket.bind(new InetSocketAddress(bindTo, 0));
                    } else {
                        Debug.warning(
                                "POST mismatch, NOT binding to " + bindTo + " connect to " + host);
                    }
                }
                postSocket.setSoTimeout(READ_TIMEOUT_MS);
                SocketAddress sa = new InetSocketAddress(host, port);
                postSocket.connect(sa, responseTimeout);
                postInput = new BufferedInputStream(postSocket.getInputStream());
            }

            out = postSocket.getOutputStream();
            PrintStream pout = new PrintStream(out, true, "UTF-8");
            pout.print(getHeader());
            pout.print(HTTP.CRLF);

            boolean isChunkedRequest = isChunked();

            String content = getContentString();
            int contentLength = 0;
            if (content != null) contentLength = content.length();

            if (0 < contentLength) {
                if (isChunkedRequest == true) {
                    String chunSizeBuf = Long.toHexString(contentLength);
                    pout.print(chunSizeBuf);
                    pout.print(HTTP.CRLF);
                }
                pout.print(content);
                if (isChunkedRequest == true) pout.print(HTTP.CRLF);
            }

            if (isChunkedRequest == true) {
                // the last chunk is zero length, and the message ends with that chunk's
                // line ending: sending only "0\r\n" leaves the reader waiting for it
                pout.print("0" + HTTP.CRLF + HTTP.CRLF);
            }

            pout.flush();

            in = postInput;
            responseRead = httpRes.set(in, isHeaderRequest);
            if (!responseRead) {
                // a response that did not parse is not an empty OK one, and a caller that
                // reads a default status would act on a reply that never arrived
                httpRes.setStatusCode(HTTPStatus.INTERNAL_SERVER_ERROR);
            }
        } catch (SocketException e) {
            httpRes.setStatusCode(HTTPStatus.INTERNAL_SERVER_ERROR);
            Debug.warning(e);
        } catch (IOException e) {
            // Socket create but without connection
            // TODO Blacklistening the device
            httpRes.setStatusCode(HTTPStatus.INTERNAL_SERVER_ERROR);
            Debug.warning(e);
        } finally {
            if (deadline != null) {
                deadline.cancel(false);
            }
            // a keep-alive connection is only worth keeping when a response actually came
            // back and the peer did not ask for the connection to close
            if (!isKeepAlive || !responseRead || httpRes.isCloseConnection()) {
                try {
                    if (postSocket != null) {
                        postSocket.close();
                    }
                } catch (IOException e) {
                    Debug.warning(e);
                }
                postSocket = null;
                postInput = null;
            }
        }

        return httpRes;
    }

    /**
     * <p>Posts this HTTP request to the specified host and port with no keep-alive.
     *
     * @param host the target host
     * @param port the target port
     * @return the HTTP response
     */
    public HTTPResponse post(String host, int port) {
        return post(host, port, false);
    }

    /**
     * <p>Copies the contents of the given HTTP request into this request.
     *
     * @param httpReq the HTTP request to copy from
     */
    public void set(HTTPRequest httpReq) {
        set((HTTPPacket) httpReq);
        setSocket(httpReq.getSocket());
    }

    /**
     * <p>Sends an HTTP response with the specified status code and no content.
     *
     * <p>This method creates a new HTTP response with the given status code, sets content length to
     * 0, and sends it back to the client using the {@link #post} method. This is commonly used for error
     * responses or responses that don't require a body.
     *
     * @param statusCode the HTTP status code to send (e.g., 200, 404, 500)
     * @return true if the response was sent successfully, false otherwise
     */
    public boolean returnResponse(int statusCode) {
        HTTPResponse httpRes = new HTTPResponse();
        httpRes.setStatusCode(statusCode);
        httpRes.setContentLength(0);
        return post(httpRes);
    }

    /**
     * <p>Sends an HTTP 200 OK response with no content.
     *
     * <p>This is a convenience method that sends a 200 OK status code response, typically used to
     * indicate successful request processing when no response body is needed.
     *
     * @return true if the response was sent successfully, false otherwise
     */
    public boolean returnOK() {
        return returnResponse(HTTPStatus.OK);
    }

    /**
     * <p>Sends an HTTP 400 Bad Request response with no content.
     *
     * <p>This is a convenience method that sends a 400 Bad Request status code response, typically
     * used when the client request is malformed or cannot be understood by the server.
     *
     * @return true if the response was sent successfully, false otherwise
     */
    public boolean returnBadRequest() {
        return returnResponse(HTTPStatus.BAD_REQUEST);
    }

    public String toString() {
        StringBuffer str = new StringBuffer();

        str.append(getHeader());
        str.append(HTTP.CRLF);
        str.append(getContentString());

        return str.toString();
    }

    /**
     * <p>Prints the HTTP request to the debug message stream.
     *
     * <p>This method outputs the complete HTTP request including headers and content to the debug
     * logging system using Debug.message(). Useful for debugging HTTP request processing.
     */
    public void print() {
        Debug.message(toString());
    }
}
