/*
 * CyberHTTP for Java
 * Copyright (C) Satoshi Konno 2002-2004
 */

package org.cybergarage.http;

import java.io.BufferedInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.util.Calendar;
import java.util.Locale;
import java.util.StringTokenizer;
import java.util.Vector;
import org.cybergarage.net.HostInterface;
import org.cybergarage.util.Debug;
import org.cybergarage.util.LimitedInputStream;
import org.cybergarage.util.StringUtil;

/**
 * <p>Represents a parsed HTTP packet with header and body handling.
 */
public class HTTPPacket {
    ////////////////////////////////////////////////
    //	Constructor
    ////////////////////////////////////////////////

    /**
     * <p>
     * Creates a new HTTP packet with default settings. Initializes with {@link HTTP} version and empty
     * content.
     */
    public HTTPPacket() {
        setVersion(HTTP.VERSION);
        setContentInputStream(null);
    }

    /**
     * <p>Creates a copy of an existing HTTP packet.
     *
     * @param httpPacket HTTP packet to copy
     */
    public HTTPPacket(HTTPPacket httpPacket) {
        setVersion(HTTP.VERSION);
        set(httpPacket);
        setContentInputStream(null);
    }

    /**
     * <p>Creates an HTTP packet by parsing from an input stream.
     *
     * @param in input stream containing the HTTP packet data
     */
    public HTTPPacket(InputStream in) {
        setVersion(HTTP.VERSION);
        set(in);
        setContentInputStream(null);
    }

    ////////////////////////////////////////////////
    //	init
    ////////////////////////////////////////////////

    /**
     * <p>
     * Initializes the HTTP packet to empty state. Clears first line, headers, content, and content
     * input stream.
     */
    public void init() {
        setFirstLine("");
        clearHeaders();
        setContent(new byte[0], false);
        setContentInputStream(null);
    }

    ////////////////////////////////////////////////
    //	Version
    ////////////////////////////////////////////////

    private String version;

    /**
     * <p>Sets the HTTP version for this packet.
     *
     * @param ver HTTP version string (e.g., "1.0", "1.1")
     */
    public void setVersion(String ver) {
        version = ver;
    }

    /**
     * <p>Gets the HTTP version of this packet.
     *
     * @return HTTP version string, or null if not set
     */
    public String getVersion() {
        return version;
    }

    ////////////////////////////////////////////////
    //	set
    ////////////////////////////////////////////////

    /** <p>Most bytes one header or chunk-size line may take, 8192, before the message is
     * rejected. */
    public static final int MAX_LINE_BYTES = 8192;

    /** <p>Most bytes all of one message's header lines may take together, 64KB. */
    public static final int MAX_HEADER_BYTES = 65536;

    /** <p>Most header lines one message may carry, 100. */
    public static final int MAX_HEADERS = 100;

    /** <p>Most bytes one message body may take, 8MB, chunked or not. */
    public static final int MAX_CONTENT_BYTES = 8 * 1024 * 1024;

    /**
     * <p>Reads a single line from the stream.
     *
     * <p>Reading stops at a line feed (LF); a carriage return (CR) is dropped. A line
     * past {@link #MAX_LINE_BYTES}, and a partial line that reaches the end of the
     * stream without its LF, are both failures: the caller cannot tell a truncated
     * message from a complete one, and a peer that never sends a line feed would
     * otherwise keep this allocating until the heap is gone.
     *
     * @param in the buffered input stream to read from
     * @return the line as a UTF-8 string, or null at the end of the stream
     * @throws IOException if the line is longer than {@link #MAX_LINE_BYTES} or is
     *                     truncated at the end of the stream
     */
    private String readLine(InputStream in) throws IOException {
        ByteArrayOutputStream lineBuf = new ByteArrayOutputStream();
        int count = 0;
        int value;
        while ((value = in.read()) != -1) {
            if (++count > MAX_LINE_BYTES) {
                throw new IOException("HTTP line too large");
            }
            if (value == HTTP.LF) {
                // Always use UTF-8 charset to avoid encoding issues
                return new String(lineBuf.toByteArray(), StandardCharsets.UTF_8);
            }
            if (value != HTTP.CR) {
                lineBuf.write(value);
            }
        }
        if (count != 0) {
            throw new IOException("Truncated HTTP line");
        }
        return null;
    }

    /** <p>Most 1xx interim responses one message may be preceded by, 5. */
    private static final int MAX_INTERIM_RESPONSES = 5;

    /**
     * <p>Parses HTTP packet data from an input stream.
     *
     * <p>Reads the first line, the headers and, unless onlyHeaders is set, the body. The
     * peer decides how much it sends and how fast it dribbles it out while this end
     * allocates as it reads, so the whole message is bounded: by
     * {@link #MAX_LINE_BYTES} per line, {@link #MAX_HEADERS} and
     * {@link #MAX_HEADER_BYTES} for the headers, {@link #MAX_CONTENT_BYTES} for the body,
     * and by {@link HTTP#DEFAULT_TIMEOUT} of wall-clock time. Anything outside those
     * bounds, a truncated message, or framing that does not say unambiguously where the
     * body ends is a failure rather than a short body, since a peer that gets to choose
     * how much we buffer is a peer that can take our heap.
     *
     * <p>Handles a 100 Continue ahead of the real response, chunked transfer encoding
     * including its trailers, and a response whose body ends with the connection.
     *
     * @param in the input stream containing HTTP packet data
     * @param onlyHeaders if true, only parse headers and skip content body
     * @return true if parsing was successful, false if the message was malformed or
     *         exceeded one of the limits above
     */
    protected boolean set(InputStream in, boolean onlyHeaders) {
        try {
            InputStream reader =
                    new LimitedInputStream(
                            new BufferedInputStream(in),
                            (long) MAX_CONTENT_BYTES + MAX_HEADER_BYTES + MAX_LINE_BYTES,
                            HTTP.DEFAULT_TIMEOUT * 1000L);
            int headerBytes = 0;
            int headerCount = 0;
            int interimResponses = 0;
            int status;
            String line;
            do {
                // an interim response ahead of the real one, so start its headers over
                clearHeaders();
                String firstLine = readLine(reader);
                if (firstLine == null || firstLine.length() <= 0) return false;
                setFirstLine(firstLine);
                status = new HTTPStatus(firstLine).getStatusCode();
                while ((line = readLine(reader)) != null && line.length() > 0) {
                    headerBytes += line.length() + 2;
                    if (++headerCount > MAX_HEADERS || headerBytes > MAX_HEADER_BYTES) {
                        throw new IOException("HTTP headers too large");
                    }
                    HTTPHeader header = new HTTPHeader(line);
                    if (!header.hasName()) {
                        throw new IOException("Invalid HTTP header");
                    }
                    // two copies of a framing header mean two readers disagree on where
                    // the body ends, which is request smuggling
                    if (hasHeader(header.getName())
                            && (HTTP.CONTENT_LENGTH.equalsIgnoreCase(header.getName())
                                    || HTTP.TRANSFER_ENCODING.equalsIgnoreCase(header.getName()))) {
                        throw new IOException("Duplicate HTTP framing header");
                    }
                    setHeader(header);
                }
                if (line == null) {
                    throw new IOException("Truncated HTTP headers");
                }
                if (status == HTTPStatus.CONTINUE && ++interimResponses > MAX_INTERIM_RESPONSES) {
                    throw new IOException("Too many interim responses");
                }
            } while (status == HTTPStatus.CONTINUE);

            if (onlyHeaders) {
                setContent("", false);
                return true;
            }

            if (hasTransferEncoding() && (!isChunked() || hasHeader(HTTP.CONTENT_LENGTH))) {
                throw new IOException("Ambiguous HTTP framing");
            }
            ByteArrayOutputStream body = new ByteArrayOutputStream();
            if (isChunked()) {
                while (true) {
                    line = readLine(reader);
                    if (line == null) {
                        throw new IOException("Truncated chunk size");
                    }
                    int extension = line.indexOf(';');
                    String size = extension < 0 ? line : line.substring(0, extension);
                    size = size.trim();
                    if (!size.matches("[0-9a-fA-F]+")) {
                        throw new IOException("Invalid chunk size");
                    }
                    long length = Long.parseLong(size, 16);
                    if (length == 0) {
                        // last chunk, then the trailers, if any
                        while ((line = readLine(reader)) != null && line.length() > 0) {
                            headerBytes += line.length() + 2;
                            if (++headerCount > MAX_HEADERS || headerBytes > MAX_HEADER_BYTES) {
                                throw new IOException("HTTP trailers too large");
                            }
                        }
                        if (line == null) {
                            throw new IOException("Truncated HTTP trailers");
                        }
                        break;
                    }
                    readBody(reader, body, length);
                    if (reader.read() != HTTP.CR || reader.read() != HTTP.LF) {
                        throw new IOException("Invalid chunk terminator");
                    }
                }
            } else {
                long length = 0;
                if (hasHeader(HTTP.CONTENT_LENGTH)) {
                    String value = getHeaderValue(HTTP.CONTENT_LENGTH);
                    if (!value.matches("[0-9]+")) {
                        throw new IOException("Invalid content length");
                    }
                    length = Long.parseLong(value);
                }
                if (this instanceof HTTPResponse
                        && !hasHeader(HTTP.CONTENT_LENGTH)
                        && status != 204
                        && status != 304
                        && (status < 100 || status >= 200)) {
                    // no framing at all, so the body is whatever arrives before the peer
                    // closes the connection
                    byte[] buffer = new byte[8192];
                    int count;
                    while ((count = reader.read(buffer)) != -1) {
                        if (count == 0 || count > MAX_CONTENT_BYTES - body.size()) {
                            throw new IOException("HTTP body too large or stalled");
                        }
                        body.write(buffer, 0, count);
                    }
                } else {
                    readBody(reader, body, length);
                }
            }
            setContent(body.toByteArray(), false);
            return true;
        } catch (Exception e) {
            Debug.warning(e);
            return false;
        }
    }

    /**
     * <p>Reads exactly length body bytes into body, failing rather than returning short.
     *
     * <p>A body the peer promised and did not deliver is not a short body: the caller
     * would parse a truncated document and never learn it was truncated.
     *
     * @param in the stream to read the body from
     * @param body the buffer the body is accumulated in
     * @param length the body size the framing announced, in bytes
     * @throws IOException if the body exceeds {@link #MAX_CONTENT_BYTES} together with
     *                     what body already holds, or the stream ends first
     */
    private void readBody(InputStream in, ByteArrayOutputStream body, long length)
            throws IOException {
        if (length > MAX_CONTENT_BYTES - body.size()) {
            throw new IOException("HTTP body too large");
        }
        byte[] buffer = new byte[8192];
        while (length > 0) {
            int count = in.read(buffer, 0, (int) Math.min(length, buffer.length));
            if (count <= 0) {
                throw new IOException("Truncated HTTP body");
            }
            body.write(buffer, 0, count);
            length -= count;
        }
    }

    /**
     * <p>Parses HTTP packet data from an input stream including content.
     *
     * <p>This is a convenience method that calls {@link #set(InputStream, boolean)} with
     * onlyHeaders set to false.
     *
     * @param in the input stream containing HTTP packet data
     * @return true if parsing was successful, false otherwise
     */
    protected boolean set(InputStream in) {
        return set(in, false);
    }

    /**
     * <p>Parses HTTP packet data from an HTTP socket.
     *
     * <p>This is a convenience method that extracts the input stream from the HTTP socket and
     * parses the complete HTTP packet including content.
     *
     * @param httpSock the HTTP socket containing the HTTP packet data
     * @return true if parsing was successful, false otherwise
     */
    protected boolean set(HTTPSocket httpSock) {
        return set(httpSock.getInputStream());
    }

    /**
     * <p>Copies all data from another HTTP packet to this packet.
     *
     * <p>This method performs a deep copy by copying the first line, all headers, and content from
     * the source packet. The target packet is first cleared before copying.
     *
     * @param httpPacket the source HTTP packet to copy from
     */
    protected void set(HTTPPacket httpPacket) {
        setFirstLine(httpPacket.getFirstLine());

        clearHeaders();
        int nHeaders = httpPacket.getNHeaders();
        for (int n = 0; n < nHeaders; n++) {
            HTTPHeader header = httpPacket.getHeader(n);
            addHeader(header);
        }
        setContent(httpPacket.getContent());
    }

    ////////////////////////////////////////////////
    //	read
    ////////////////////////////////////////////////

    /**
     * <p>Reads and parses HTTP packet from a socket.
     *
     * @param httpSock socket containing the HTTP packet data
     * @return true if packet was read successfully, false otherwise
     */
    public boolean read(HTTPSocket httpSock) {
        init();
        return set(httpSock);
    }

    ////////////////////////////////////////////////
    //	String
    ////////////////////////////////////////////////

    private String firstLine = "";

    /**
     * <p>Sets the first line of the HTTP packet.
     *
     * <p>For requests, this is typically the request line (e.g., "GET /path HTTP/1.1"). For
     * responses, this is the status line (e.g., "HTTP/1.1 200 OK").
     *
     * @param value the first line string to set
     */
    private void setFirstLine(String value) {
        firstLine = value;
    }

    /**
     * <p>Gets the first line of the HTTP packet.
     *
     * <p>For requests, this returns the request line containing method, URI, and HTTP version. For
     * responses, this returns the status line containing HTTP version, status code, and reason
     * phrase.
     *
     * @return the first line string, or empty string if not set
     */
    protected String getFirstLine() {
        return firstLine;
    }

    /**
     * <p>Gets a specific token from the first line using HTTP request line delimiters.
     *
     * <p>This method parses the first line (request line or status line) and returns the token at
     * the specified position. Tokens are separated by spaces.
     *
     * <p>For request lines: token 0 = method, token 1 = URI, token 2 = HTTP version
     *
     * <p>For status lines: token 0 = HTTP version, token 1 = status code, token 2 = reason phrase
     *
     * @param num the zero-based token position to retrieve
     * @return the token at the specified position, or empty string if not found
     */
    protected String getFirstLineToken(int num) {
        StringTokenizer st = new StringTokenizer(firstLine, HTTP.REQEST_LINE_DELIM);
        String lastToken = "";
        for (int n = 0; n <= num; n++) {
            if (st.hasMoreTokens() == false) return "";
            lastToken = st.nextToken();
        }
        return lastToken;
    }

    /**
     * <p>Checks if the first line of the HTTP packet has been set.
     *
     * @return true if the first line has content, false otherwise
     */
    public boolean hasFirstLine() {
        return (0 < firstLine.length()) ? true : false;
    }

    ////////////////////////////////////////////////
    //	Header
    ////////////////////////////////////////////////

    private Vector<HTTPHeader> httpHeaderList = new Vector<>();

    /**
     * <p>Gets the number of headers in this HTTP packet.
     *
     * @return the number of headers
     */
    public int getNHeaders() {
        return httpHeaderList.size();
    }

    /**
     * <p>Adds a header to this HTTP packet.
     *
     * @param header the header to add
     */
    public void addHeader(HTTPHeader header) {
        httpHeaderList.add(header);
    }

    /**
     * <p>Adds a header with the specified name and value.
     *
     * @param name the header name
     * @param value the header value
     */
    public void addHeader(String name, String value) {
        HTTPHeader header = new HTTPHeader(name, value);
        httpHeaderList.add(header);
    }

    /**
     * <p>Gets the header at the specified index.
     *
     * @param n the index of the header to retrieve
     * @return the header at the specified index
     */
    public HTTPHeader getHeader(int n) {
        return httpHeaderList.get(n);
    }

    /**
     * <p>Gets the header with the specified name, ignoring case.
     *
     * @param name the header name
     * @return the matching header, or null if not found
     */
    public HTTPHeader getHeader(String name) {
        int nHeaders = getNHeaders();
        for (int n = 0; n < nHeaders; n++) {
            HTTPHeader header = getHeader(n);
            String headerName = header.getName();
            if (headerName.equalsIgnoreCase(name) == true) return header;
        }
        return null;
    }

    /**
     * <p>Clears all headers from this HTTP packet.
     */
    public void clearHeaders() {
        httpHeaderList.clear();
        httpHeaderList = new Vector<>();
    }

    /**
     * <p>Checks if a header with the specified name exists.
     *
     * @param name the header name
     * @return true if the header exists, false otherwise
     */
    public boolean hasHeader(String name) {
        return (getHeader(name) != null) ? true : false;
    }

    /**
     * <p>Sets the value of a header. If the header does not exist, it is created.
     *
     * @param name the header name
     * @param value the header value
     */
    public void setHeader(String name, String value) {
        HTTPHeader header = getHeader(name);
        if (header != null) {
            header.setValue(value);
            return;
        }
        addHeader(name, value);
    }

    /**
     * <p>Sets the value of a header from an integer.
     *
     * @param name the header name
     * @param value the header value as integer
     */
    public void setHeader(String name, int value) {
        setHeader(name, Integer.toString(value));
    }

    /**
     * <p>Sets the value of a header from a long.
     *
     * @param name the header name
     * @param value the header value as long
     */
    public void setHeader(String name, long value) {
        setHeader(name, Long.toString(value));
    }

    /**
     * <p>Sets the value of a header from an HTTP header object.
     *
     * @param header the header to set
     */
    public void setHeader(HTTPHeader header) {
        setHeader(header.getName(), header.getValue());
    }

    /**
     * <p>Gets the value of a header by name.
     *
     * @param name the header name
     * @return the header value, or empty string if not found
     */
    public String getHeaderValue(String name) {
        HTTPHeader header = getHeader(name);
        if (header == null) return "";
        return header.getValue();
    }

    ////////////////////////////////////////////////
    // set*Value
    ////////////////////////////////////////////////

    /**
     * <p>
     * Sets a string header value, wrapping it with the specified delimiters if not already wrapped.
     *
     * @param name the header name
     * @param value the header value
     * @param startWidth the start delimiter
     * @param endWidth the end delimiter
     */
    public void setStringHeader(String name, String value, String startWidth, String endWidth) {
        String headerValue = value;
        if (headerValue.startsWith(startWidth) == false) headerValue = startWidth + headerValue;
        if (headerValue.endsWith(endWidth) == false) headerValue = headerValue + endWidth;
        setHeader(name, headerValue);
    }

    /**
     * <p>Sets a string header value, wrapping it with double quotes if not already wrapped.
     *
     * @param name the header name
     * @param value the header value
     */
    public void setStringHeader(String name, String value) {
        setStringHeader(name, value, "\"", "\"");
    }

    /**
     * <p>Gets a string header value, stripping the specified delimiters if present.
     *
     * @param name the header name
     * @param startWidth the start delimiter to strip
     * @param endWidth the end delimiter to strip
     * @return the header value with delimiters stripped
     */
    public String getStringHeaderValue(String name, String startWidth, String endWidth) {
        String headerValue = getHeaderValue(name);
        if (headerValue.startsWith(startWidth) == true)
            headerValue = headerValue.substring(1, headerValue.length());
        if (headerValue.endsWith(endWidth) == true)
            headerValue = headerValue.substring(0, headerValue.length() - 1);
        return headerValue;
    }

    /**
     * <p>Gets a string header value, stripping double quotes if present.
     *
     * @param name the header name
     * @return the header value with double quotes stripped
     */
    public String getStringHeaderValue(String name) {
        return getStringHeaderValue(name, "\"", "\"");
    }

    /**
     * <p>Sets an integer header value.
     *
     * @param name the header name
     * @param value the header value as integer
     */
    public void setIntegerHeader(String name, int value) {
        setHeader(name, Integer.toString(value));
    }

    /**
     * <p>Sets a long header value.
     *
     * @param name the header name
     * @param value the header value as long
     */
    public void setLongHeader(String name, long value) {
        setHeader(name, Long.toString(value));
    }

    /**
     * <p>Gets an integer header value by name.
     *
     * @param name the header name
     * @return the header value as integer, or 0 if not found
     */
    public int getIntegerHeaderValue(String name) {
        HTTPHeader header = getHeader(name);
        if (header == null) return 0;
        return StringUtil.toInteger(header.getValue());
    }

    /**
     * <p>Gets a long header value by name.
     *
     * @param name the header name
     * @return the header value as long, or 0 if not found
     */
    public long getLongHeaderValue(String name) {
        HTTPHeader header = getHeader(name);
        if (header == null) return 0;
        return StringUtil.toLong(header.getValue());
    }

    ////////////////////////////////////////////////
    //	getHeader
    ////////////////////////////////////////////////

    /**
     * <p>Gets all headers as a formatted string.
     *
     * @return the header string in "Name: Value" format, each header on its own line
     */
    public String getHeaderString() {
        StringBuffer str = new StringBuffer();

        int nHeaders = getNHeaders();
        for (int n = 0; n < nHeaders; n++) {
            HTTPHeader header = getHeader(n);
            str.append(header.getName() + ": " + header.getValue() + HTTP.CRLF);
        }

        return str.toString();
    }

    ////////////////////////////////////////////////
    //	Contents
    ////////////////////////////////////////////////

    private byte[] content = new byte[0];

    /**
     * <p>Sets the content of this HTTP packet.
     *
     * @param data content data as byte array
     * @param updateWithContentLength whether to update Content-Length header automatically
     */
    public void setContent(byte[] data, boolean updateWithContentLength) {
        content = data;
        if (updateWithContentLength == true) setContentLength(data.length);
    }

    /**
     * <p>Sets the content of this HTTP packet. Automatically updates Content-Length header.
     *
     * @param data content data as byte array
     */
    public void setContent(byte[] data) {
        setContent(data, true);
    }

    /**
     * <p>Sets the content of this HTTP packet from a string.
     *
     * @param data content data as string
     * @param updateWithContentLength whether to update Content-Length header automatically
     */
    public void setContent(String data, boolean updateWithContentLength) {
        setContent(data.getBytes(StandardCharsets.UTF_8), updateWithContentLength);
    }

    /**
     * <p>Sets the content of this HTTP packet from a string. Automatically updates Content-Length
     * header.
     *
     * @param data content data as string
     */
    public void setContent(String data) {
        setContent(data, true);
    }

    /**
     * <p>Gets the content of this HTTP packet.
     *
     * @return content as byte array
     */
    public byte[] getContent() {
        return content;
    }

    /**
     * <p>Gets the content of this HTTP packet as a string. Uses the character set specified in
     * Content-Type header if available.
     *
     * @return content as string, using UTF-8 as default charset
     */
    public String getContentString() {
        String charSet = getCharSet();
        if (charSet == null || charSet.length() <= 0)
            return new String(content, StandardCharsets.UTF_8);
        try {
            return new String(content, charSet);
        } catch (Exception e) {
            Debug.warning(e);
        }
        return new String(content, StandardCharsets.UTF_8);
    }

    /**
     * <p>Checks if this HTTP packet has content.
     *
     * @return true if content length is greater than 0, false otherwise
     */
    public boolean hasContent() {
        return (content.length > 0) ? true : false;
    }

    ////////////////////////////////////////////////
    //	Contents (InputStream)
    ////////////////////////////////////////////////

    private InputStream contentInput = null;

    /**
     * <p>Sets the content input stream.
     *
     * @param in the input stream to use as content source
     */
    public void setContentInputStream(InputStream in) {
        contentInput = in;
    }

    /**
     * <p>Gets the content input stream.
     *
     * @return the content input stream, or null if not set
     */
    public InputStream getContentInputStream() {
        return contentInput;
    }

    /**
     * <p>Checks if a content input stream has been set.
     *
     * @return true if a content input stream is set, false otherwise
     */
    public boolean hasContentInputStream() {
        return (contentInput != null) ? true : false;
    }

    ////////////////////////////////////////////////
    //	ContentType
    ////////////////////////////////////////////////

    /**
     * <p>Sets the Content-Type header.
     *
     * @param type the content type string
     */
    public void setContentType(String type) {
        setHeader(HTTP.CONTENT_TYPE, type);
    }

    /**
     * <p>Gets the Content-Type header value.
     *
     * @return the content type, or empty string if not set
     */
    public String getContentType() {
        return getHeaderValue(HTTP.CONTENT_TYPE);
    }

    ////////////////////////////////////////////////
    //	ContentLanguage
    ////////////////////////////////////////////////

    /**
     * <p>Sets the Content-Language header.
     *
     * @param code the language code
     */
    public void setContentLanguage(String code) {
        setHeader(HTTP.CONTENT_LANGUAGE, code);
    }

    /**
     * <p>Gets the Content-Language header value.
     *
     * @return the content language, or empty string if not set
     */
    public String getContentLanguage() {
        return getHeaderValue(HTTP.CONTENT_LANGUAGE);
    }

    ////////////////////////////////////////////////
    //	Charset
    ////////////////////////////////////////////////

    /**
     * <p>Gets the character set from the Content-Type header.
     *
     * @return the charset string, or empty string if not specified
     */
    public String getCharSet() {
        String contentType = getContentType();
        if (contentType == null) return "";
        // ROOT, not the default locale: in Turkish "CHARSET" folds to "charseı",
        // which does not match the "charset" the search below looks for.
        contentType = contentType.toLowerCase(Locale.ROOT);
        int charSetIdx = contentType.indexOf(HTTP.CHARSET);
        if (charSetIdx < 0) return "";
        int charSetEndIdx = charSetIdx + HTTP.CHARSET.length() + 1;
        String charSet =
                new String(
                        contentType.getBytes(StandardCharsets.UTF_8),
                        charSetEndIdx,
                        (contentType.length() - charSetEndIdx),
                        StandardCharsets.UTF_8);
        if (charSet.length() < 0) return "";
        if (charSet.charAt(0) == '\"') charSet = charSet.substring(1, (charSet.length() - 1));
        if (charSet.length() < 0) return "";
        if (charSet.charAt((charSet.length() - 1)) == '\"')
            charSet = charSet.substring(0, (charSet.length() - 1));
        return charSet;
    }

    ////////////////////////////////////////////////
    //	ContentLength
    ////////////////////////////////////////////////

    /**
     * <p>Sets the Content-Length header.
     *
     * @param len the content length
     */
    public void setContentLength(long len) {
        setLongHeader(HTTP.CONTENT_LENGTH, len);
    }

    /**
     * <p>Gets the content length from the Content-Length header.
     *
     * @return the content length
     */
    public long getContentLength() {
        return getLongHeaderValue(HTTP.CONTENT_LENGTH);
    }

    ////////////////////////////////////////////////
    //	Connection
    ////////////////////////////////////////////////

    /**
     * <p>Checks if the Connection header is set.
     *
     * @return true if the Connection header exists, false otherwise
     */
    public boolean hasConnection() {
        return hasHeader(HTTP.CONNECTION);
    }

    /**
     * <p>Sets the Connection header.
     *
     * @param value the connection directive
     */
    public void setConnection(String value) {
        setHeader(HTTP.CONNECTION, value);
    }

    /**
     * <p>Gets the Connection header value.
     *
     * @return the connection directive, or empty string if not set
     */
    public String getConnection() {
        return getHeaderValue(HTTP.CONNECTION);
    }

    /**
     * <p>Checks if the Connection header is set to close.
     *
     * @return true if close, false otherwise
     */
    public boolean isCloseConnection() {
        if (hasConnection() == false) return false;
        String connection = getConnection();
        if (connection == null) return false;
        return connection.equalsIgnoreCase(HTTP.CLOSE);
    }

    /**
     * <p>Checks if the Connection header is set to keep-alive.
     *
     * @return true if keep-alive, false otherwise
     */
    public boolean isKeepAliveConnection() {
        if (hasConnection() == false) return false;
        String connection = getConnection();
        if (connection == null) return false;
        return connection.equalsIgnoreCase(HTTP.KEEP_ALIVE);
    }

    ////////////////////////////////////////////////
    //	ContentRange
    ////////////////////////////////////////////////

    /**
     * <p>Checks if the Content-Range or Range header is set.
     *
     * @return true if a range header exists, false otherwise
     */
    public boolean hasContentRange() {
        return (hasHeader(HTTP.CONTENT_RANGE) || hasHeader(HTTP.RANGE));
    }

    /**
     * <p>Sets the Content-Range header.
     *
     * @param firstPos the first byte position
     * @param lastPos the last byte position
     * @param length the total length, or 0 for unknown
     */
    public void setContentRange(long firstPos, long lastPos, long length) {
        String rangeStr = "";
        rangeStr += HTTP.CONTENT_RANGE_BYTES + " ";
        rangeStr += Long.toString(firstPos) + "-";
        rangeStr += Long.toString(lastPos) + "/";
        rangeStr += ((0 < length) ? Long.toString(length) : "*");
        setHeader(HTTP.CONTENT_RANGE, rangeStr);
    }

    /**
     * <p>Gets the content range values as an array.
     *
     * @return array containing first position, last position, and length
     */
    public long[] getContentRange() {
        long[] range = new long[3];
        range[0] = range[1] = range[2] = 0;
        if (hasContentRange() == false) return range;
        String rangeLine = getHeaderValue(HTTP.CONTENT_RANGE);
        if (rangeLine.length() <= 0) rangeLine = getHeaderValue(HTTP.RANGE);
        if (rangeLine.length() <= 0) return range;
        StringTokenizer strToken = new StringTokenizer(rangeLine, " =");
        // Skip bytes
        if (strToken.hasMoreTokens() == false) return range;
        String bytesStr = strToken.nextToken(" ");
        // Get first-byte-pos
        if (strToken.hasMoreTokens() == false) return range;
        String firstPosStr = strToken.nextToken(" -");
        try {
            range[0] = Long.parseLong(firstPosStr);
        } catch (NumberFormatException e) { /* ignored */ }
       ;
        if (strToken.hasMoreTokens() == false) return range;
        String lastPosStr = strToken.nextToken("-/");
        try {
            range[1] = Long.parseLong(lastPosStr);
        } catch (NumberFormatException e) { /* ignored */ }
       ;
        if (strToken.hasMoreTokens() == false) return range;
        String lengthStr = strToken.nextToken("/");
        try {
            range[2] = Long.parseLong(lengthStr);
        } catch (NumberFormatException e) { /* ignored */ }
       ;
        return range;
    }

    /**
     * <p>Get the first position from the content range.
     * @return the first byte position
     */
    public long getContentRangeFirstPosition() {
        long[] range = getContentRange();
        return range[0];
    }

    /**
     * <p>Get the last position from the content range.
     * @return the last byte position
     */
    public long getContentRangeLastPosition() {
        long[] range = getContentRange();
        return range[1];
    }

    /**
     * <p>Get the instance length from the content range.
     * @return the instance length
     */
    public long getContentRangeInstanceLength() {
        long[] range = getContentRange();
        return range[2];
    }

    ////////////////////////////////////////////////
    //	CacheControl
    ////////////////////////////////////////////////

    /**
     * <p>Set the Cache-Control header.
     * @param directive the cache directive
     */
    public void setCacheControl(String directive) {
        setHeader(HTTP.CACHE_CONTROL, directive);
    }

    /**
     * <p>Set the Cache-Control header with a directive and value.
     * @param directive the cache directive
     * @param value the directive value
     */
    public void setCacheControl(String directive, int value) {
        String strVal = directive + "=" + Integer.toString(value);
        setHeader(HTTP.CACHE_CONTROL, strVal);
    }

    /**
     * <p>Set the Cache-Control header with a max-age value.
     * @param value the max age in seconds
     */
    public void setCacheControl(int value) {
        setCacheControl(HTTP.MAX_AGE, value);
    }

    /**
     * <p>Get the Cache-Control header value.
     * @return the cache control string
     */
    public String getCacheControl() {
        return getHeaderValue(HTTP.CACHE_CONTROL);
    }

    ////////////////////////////////////////////////
    //	Server
    ////////////////////////////////////////////////

    /**
     * <p>Set the Server header.
     * @param name the server name
     */
    public void setServer(String name) {
        setHeader(HTTP.SERVER, name);
    }

    /**
     * <p>Get the Server header value.
     * @return the server string
     */
    public String getServer() {
        return getHeaderValue(HTTP.SERVER);
    }

    ////////////////////////////////////////////////
    //	Host
    ////////////////////////////////////////////////

    /**
     * <p>Set the Host header.
     * @param host the host name
     * @param port the port number
     */
    public void setHost(String host, int port) {
        String hostAddr = host;
        if (HostInterface.isIPv6Address(host) == true) hostAddr = "[" + host + "]";
        setHeader(HTTP.HOST, hostAddr + ":" + Integer.toString(port));
    }

    /**
     * <p>Get the Host header value.
     * @return the host string including port
     */
    public String getHost() {
        return getHeaderValue(HTTP.HOST);
    }

    ////////////////////////////////////////////////
    //	Date
    ////////////////////////////////////////////////

    /**
     * <p>Set the Date header.
     * @param cal the calendar to set as the date
     */
    public void setDate(Calendar cal) {
        Date date = new Date(cal);
        setHeader(HTTP.DATE, date.getDateString());
    }

    /**
     * <p>Get the Date header value.
     * @return the date string
     */
    public String getDate() {
        return getHeaderValue(HTTP.DATE);
    }

    ////////////////////////////////////////////////
    //	Connection
    ////////////////////////////////////////////////

    /**
     * <p>Check if the Transfer-Encoding header is set.
     * @return true if Transfer-Encoding is present
     */
    public boolean hasTransferEncoding() {
        return hasHeader(HTTP.TRANSFER_ENCODING);
    }

    /**
     * <p>Set the Transfer-Encoding header.
     * @param value the transfer encoding value
     */
    public void setTransferEncoding(String value) {
        setHeader(HTTP.TRANSFER_ENCODING, value);
    }

    /**
     * <p>Get the Transfer-Encoding header value.
     * @return the transfer encoding string
     */
    public String getTransferEncoding() {
        return getHeaderValue(HTTP.TRANSFER_ENCODING);
    }

    /**
     * <p>Check if the content is chunked.
     * @return true if chunked transfer encoding is set
     */
    public boolean isChunked() {
        if (hasTransferEncoding() == false) return false;
        String transEnc = getTransferEncoding();
        if (transEnc == null) return false;
        return transEnc.equalsIgnoreCase(HTTP.CHUNKED);
    }
}
