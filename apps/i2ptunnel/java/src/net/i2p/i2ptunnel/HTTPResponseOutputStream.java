package net.i2p.i2ptunnel;
/*
 * free (adj.): unencumbered; not under the control of others
 * Written by jrandom in 2005 and released into the public domain
 * with no warranty of any kind, either expressed or implied.
 * It probably won't make your computer catch on fire, or eat
 * your children, but it might.  Use at your own risk.
 */

import java.io.FilterOutputStream;
import java.io.IOException;
import java.io.OutputStream;
import java.util.Locale;
import net.i2p.I2PAppContext;
import net.i2p.data.ByteArray;
import net.i2p.data.DataHelper;
import net.i2p.i2ptunnel.util.*;
import net.i2p.i2ptunnel.util.LimitOutputStream.DoneCallback;
import net.i2p.util.ByteCache;
import net.i2p.util.Log;

/**
 * <p>HTTP response stream with transparent gzip decompression (client side).
 * <p>
 * Extended in {@link I2PTunnelHTTPServer} for server-side compression.
 * Simple filtered response stream ensuring "Connection: close" header.
 * Handles Content-Encoding: x-i2p-gzip transparently by gunzipping the
 * body and dropping the header (the body arrives as identity). gzip
 * encoding is trivial, but chunked transfer encoding adds complexity.
 */
class HTTPResponseOutputStream extends FilterOutputStream {
    /** <p>Logger for the HTTP response stream. */
    private final Log _log;
    /** <p>Pooled buffer holding the response header block while it is parsed, null once emitted or closed. Volatile: close() nulls it from a teardown thread while the writer reads it. */
    protected volatile ByteArray _headerBuffer;
    /** <p>True once the header was written. */
    private volatile boolean _headerWritten;
    /** <p>Buffer for single byte writes. */
    private final byte[] _buf1;
    /** <p>Set when the response carries Content-Encoding: x-i2p-gzip, so the body is gunzipped. */
    protected volatile boolean _gzip;
    /** <p>Content-Length of the body in bytes, -1 if unknown or chunked, 0 for a bodyless response. */
    protected volatile long _dataExpected = -1;
    /** <p>True when filtering the response to a HEAD request: no body follows, so a carried Content-Length must not re-arm size or compression accounting. */
    private volatile boolean _isHead;
    /** <p>True if the outproxy (I2P) side connection may be reused after this response. */
    protected volatile boolean _keepAliveIn;
    /** <p>True if the browser side socket may be reused after this response. */
    protected volatile boolean _keepAliveOut;
    /** <p>True if the response body is chunked, set during header parsing. */
    private boolean _chunked;
    /** <p>True once the Connection header has been sent, set during header parsing. */
    private boolean _connectionSent;
    /** <p>No persistent connection was given up: the response left every offered reuse intact. */
    static final int KEEPALIVE_KEPT = 0;
    /** <p>The origin answered something other than HTTP/1.1, and persistence is defined for HTTP/1.1 only. */
    static final int KEEPALIVE_NOT_HTTP_11 = 1;
    /** <p>The response line carried no status code, so nothing after it can be framed well enough to reuse. */
    static final int KEEPALIVE_NO_STATUS = 2;
    /** <p>The origin upgraded the connection (a websocket), which leaves no request stream to reuse. */
    static final int KEEPALIVE_UPGRADE = 3;
    /** <p>Neither a Content-Length nor a chunked transfer marks where the body ends, so the next response could not be told from this one. */
    static final int KEEPALIVE_AMBIGUOUS_FRAMING = 4;
    /** <p>Why a reuse that was offered got given up. The first reason recorded wins, so the row a reader acts on names one thing. */
    private volatile int _keepAliveDrop = KEEPALIVE_KEPT;
    /** <p>Response Content-Type header value, lower-case and trimmed. */
    protected String _contentType;
    /** <p>Response Content-Encoding header value, lower-case and trimmed. */
    protected String _contentEncoding;
    /** <p>Callback invoked when the stream finishes. */
    private final DoneCallback _callback;
    /**
     * <p>Entity-body bytes delivered after the first header block
     * (Range resume offset).
     * <p>One writer: only {@code writeBody()} adds, and one response is copied by
     * one thread, so the compound update cannot lose bytes. The {@code volatile}
     * is for the readers - the resume and stall paths on the other forwarder.
     */
    private volatile long _bodyReceived;
    /** <p>Swallow the next header block (mid-body Range resume); do not emit to the browser. */
    private volatile boolean _suppressHeaderOutput;
    /** <p>Content-Length from the first response; preserved across a resume header parse. */
    private long _savedDataExpected = -1;
    /** <p>HTTP status of the response currently being parsed. */
    private int _statusCode;
    /** <p>Body bytes to drop from the next response before forwarding (200 after Range). */
    private long _resumeSkipBytes;
    /**
     * <p>True when a transient status (408/502/503/504) aborted a Range resume —
     * next attempt must re-request from byte 0 without Range.
     */
    private volatile boolean _transientResumeFailure;

    /** <p>Size of the cached buffers. */
    private static final int CACHE_SIZE = 16*1024;
    /** <p>Cache supplying the write buffers. */
    private static final ByteCache _cache = ByteCache.getInstance(8, CACHE_SIZE);
    /** <p>Largest header buffered before sending, to stop an OOM denial of service. */
    private static final int MAX_HEADER_SIZE = 64*1024;
    /** <p>We ignore any potential \r, since we trim it on write anyway. */
    private static final byte NL = '\n';
    /** <p>The Connection close header line. */
    private static final byte[] CONNECTION_CLOSE = DataHelper.getASCII("Connection: close\r\n");
    /** <p>The bare CRLF line. */
    private static final byte[] CRLF = DataHelper.getASCII("\r\n");

    /**
     * <p>Construct a response filter with no callback and no keepalive.
     *
     * @param raw the stream the filtered response is written to
     */
    public HTTPResponseOutputStream(OutputStream raw) {
        this(raw, null);
    }

    /**
     * <p>Optionally call callback when we're done.
     *
     * @param raw the underlying output stream
     * @param cb may be null
     * @since 0.9.62
     */
    private HTTPResponseOutputStream(OutputStream raw, DoneCallback cb) {
        super(raw);
        I2PAppContext context = I2PAppContext.getGlobalContext();
        _log = context.logManager().getLog(HTTPResponseOutputStream.class);
        _headerBuffer = _cache.acquire();
        _buf1 = new byte[1];
        _callback = cb;
    }

    /**
     * <p>Optionally keep sockets alive and call callback when we're done.
     *
     * @param raw the socket stream that the response headers and body are written to
     * @param allowKeepAliveIn We may, but are not required to, keep the input socket alive.
     *                         This is the server on the server side and I2P on the client side.
     * @param allowKeepAliveOut We may, but are not required to, keep the output socket alive.
     *                          This is I2P on the server side and the browser on the client side.
     * @param isHead is this a response to a HEAD, and thus no data is expected (RFC 2616 sec. 4.4)
     * @param cb non-null if allowKeepAlive is true
     * @since 0.9.62
     */
    public HTTPResponseOutputStream(OutputStream raw, boolean allowKeepAliveIn, boolean allowKeepAliveOut,
                                    boolean isHead, DoneCallback cb) {
        this(raw, cb);
        _keepAliveIn = allowKeepAliveIn;
        _keepAliveOut = allowKeepAliveOut;
        if (isHead) {
            _isHead = true;
            _dataExpected = 0;
        }
        // Debug, not INFO: this row went out once per response (6,228 of them in one
        // log ring) and said only what the caller had already decided. The reason a
        // reuse was really given up is recorded as it happens and reported once per
        // destination by the client.
        if (_log.shouldDebug())
            _log.debug("Deciding keep-alive before headers -> Keep-alive in: " + allowKeepAliveIn +
                   " * Keep-alive out: " + allowKeepAliveOut);
    }

    /**
     * <p>Should we keep the input stream alive when done?
     *
     * @return false before the headers are written
     * @since 0.9.62
     */
    public boolean getKeepAliveIn() {
        return _keepAliveIn && _headerWritten;
    }

    /**
     * <p>Should we keep the output stream alive when done?
     * Only supported for the browser socket side.
     * I2P socket on server side not supported yet.
     *
     * @return false before the headers are written
     * @since 0.9.62
     */
    public boolean getKeepAliveOut() {
        return _keepAliveOut && _headerWritten;
    }

    /**
     * <p>Whether the first response header block has been written to the browser.
     *
     * @return true once response headers have been emitted
     * @since 0.9.71+
     */
    public boolean getHeaderWritten() { return _headerWritten; }

    /**
     * <p>Record why a persistent connection is being given up, keeping the first
     * reason so a response that fails on two counts reports the one a reader acts
     * on.
     *
     * @param reason one of the {@code KEEPALIVE_*} codes
     * @since 0.9.72+
     */
    private void noteKeepAliveDrop(int reason) {
        if (_keepAliveDrop == KEEPALIVE_KEPT)
            _keepAliveDrop = reason;
    }

    /**
     * <p>Give up both persistent connections and record why.
     *
     * @param reason one of the {@code KEEPALIVE_*} codes
     * @since 0.9.72+
     */
    private void dropKeepAlive(int reason) {
        _keepAliveIn = false;
        _keepAliveOut = false;
        noteKeepAliveDrop(reason);
    }

    /**
     * <p>Why a persistent connection that was offered got given up.
     *
     * @return {@link #KEEPALIVE_KEPT} when nothing was given up, otherwise the
     *         first reason recorded while parsing this response
     * @since 0.9.72+
     */
    int getKeepAliveDropReason() { return _keepAliveDrop; }

    /**
     * <p>The words for that reason, with the framing facts when framing is what
     * ended it, for the row the client writes naming the destination.
     *
     * @return non-null prose naming what gave up the persistent connection
     * @since 0.9.72+
     */
    String keepAliveDropWords() {
        switch (_keepAliveDrop) {
            case KEEPALIVE_NOT_HTTP_11:
                return "The origin did not answer HTTP/1.1, and persistence is defined for HTTP/1.1 only";
            case KEEPALIVE_NO_STATUS:
                return "The response line carried no status code";
            case KEEPALIVE_UPGRADE:
                return "The origin upgraded the connection, leaving no request stream to reuse";
            case KEEPALIVE_AMBIGUOUS_FRAMING:
                return "Nothing marks the end of the body * Chunked: " + _chunked +
                       " * Content-Length: " + (_dataExpected >= 0 ? Long.toString(_dataExpected) : "absent");
            default:
                return "Nothing gave up the persistent connection";
        }
    }

    /**
     * <p>Original response Content-Length, or -1 if unknown/chunked/HEAD-empty.
     * Preserved across a mid-body Range resume so completion checks stay stable
     * when the second response reports a shorter (206) length.
     *
     * @return entity length in bytes, or -1 if not set
     * @since 0.9.71+
     */
    public long getDataExpected() { return _dataExpected; }

    /**
     * <p>Entity-body bytes forwarded to the browser after the first headers.
     * This is the HTTP Range start offset for a mid-body resume.
     *
     * @return body bytes delivered; 0 before any body byte
     * @since 0.9.71+
     */
    public long getBodyReceived() { return _bodyReceived; }

    /**
     * <p>Whether a Content-Length body can be safely spliced with Range resume:
     * headers written, a positive Content-Length, some body still missing,
     * and no transparent gzip decode (which would desync the Range offset
     * from wire bytes).
     *
     * @return true if {@link #prepareBodyResume} is safe to attempt
     * @since 0.9.71+
     */
    public boolean canRangeResume() {
        if (_transientResumeFailure) {return false;}
        return _headerWritten && !_suppressHeaderOutput && !_gzip
               && _dataExpected > 0 && _bodyReceived < _dataExpected;
    }

    /**
     * <p>True when a transient status (408/502/503/504) aborted a Range resume.
     * The resume loop should fall back to a non-Range reconnect and refund the
     * ResumeBudget charge for this attempt.
     *
     * @return true if the last resume failed with a transient status
     * @since 0.9.71+
     */
    public boolean isTransientResumeFailure() { return _transientResumeFailure; }

    /**
     * <p>Clear the transient-failure flag after the resume loop has observed it
     * (budget refund / non-Range fallback decided).
     *
     * @since 0.9.71+
     */
    public void clearTransientResumeFailure() { _transientResumeFailure = false; }

    /**
     * <p>Enter mid-body resume mode: the next header block parsed from a fresh
     * tunnel is consumed for bookkeeping only and must not be written to the
     * browser (the original status line and Content-Length were already sent).
     *
     * @since 0.9.71+
     */
    public void prepareBodyResume() {
        _savedDataExpected = _dataExpected;
        _suppressHeaderOutput = true;
        _headerWritten = false;
        if (_headerBuffer == null) {
            _headerBuffer = _cache.acquire();
        } else {
            _headerBuffer.setValid(0);
        }
    }

    /**
     * <p>Write a single byte, buffering it until the header block is complete.
     */
    @Override
    public void write(int c) throws IOException {
        _buf1[0] = (byte)c;
        write(_buf1, 0, 1);
    }

    /**
     * <p>Buffer bytes into the header block until the blank line arrives, then write
     * the header out and forward the remaining bytes as the entity body.
     *
     * @param buf source buffer holding header bytes, then body bytes
     * @param off index in buf of the first byte to write
     * @param len number of bytes to write from buf
     * @throws IOException if the header exceeds the size limit or the underlying write fails
     */
    @Override
    public void write(byte[] buf, int off, int len) throws IOException {
        if (_headerWritten) {
            writeBody(buf, off, len);
            return;
        }
        // A concurrent close() (teardown thread) nulls the header buffer under
        // the monitor; treat that as "stream closed" rather than NPE-ing out of
        // a caller that only catches IOException.
        if (_headerBuffer == null) {
            throw new IOException("Stream closed during header write");
        }

        for (int i = 0; i < len; i++) {
            ensureCapacity();
            ByteArray hb = _headerBuffer;
            if (hb == null) {
                throw new IOException("Stream closed during header write");
            }
            int valid = hb.getValid();
            hb.getData()[valid] = buf[off+i];
            hb.setValid(valid + 1);

            if (headerReceived()) {
                writeHeader();
                _headerWritten = true;
                if (i + 1 < len) {
                    // write out the remaining (body, after any resume skip)
                    writeBody(buf, off + i + 1, len - i - 1);
                }
                return;
            }
        }
    }

    /**
     * <p>Forward entity-body bytes, applying any Range-resume skip of a
     * full-body (200) re-send that duplicates an already-delivered prefix.
     *
     * @param buf buffer holding the bytes already read from the peer
     * @param off index of the first body byte within buf
     * @param len number of body bytes available in buf from off
     * @throws IOException if the browser write fails
     */
    private void writeBody(byte[] buf, int off, int len) throws IOException {
        if (len <= 0) {return;}
        if (_resumeSkipBytes > 0) {
            int skip = (int) Math.min(_resumeSkipBytes, len);
            _resumeSkipBytes -= skip;
            off += skip;
            len -= skip;
            if (len <= 0) {return;}
        }
        _bodyReceived += len;
        out.write(buf, off, len);
    }

    /**
     * <p>Grow (and free) the header buffer as necessary.
     *
     * @throws IOException if the headers are too big
     */
    private void ensureCapacity() throws IOException {
        int valid = _headerBuffer.getValid();
        if (valid >= MAX_HEADER_SIZE)
            throw new IOException("Max header size (" + MAX_HEADER_SIZE + "B) exceeded -> " + valid + "B size header detected");
        byte[] data = _headerBuffer.getData();
        int len = data.length;
        if (valid + 1 >= len) {
            int newSize = len * 2;
            ByteArray newBuf = new ByteArray(new byte[newSize]);
            System.arraycopy(data, 0, newBuf.getData(), 0, valid);
            newBuf.setValid(valid);
            newBuf.setOffset(0);
            // if we changed the ByteArray size, don't put it back in the cache
            if (len == CACHE_SIZE)
                _cache.release(_headerBuffer);
            _headerBuffer = newBuf;
        }
    }

    /**
     * <p>Are the headers finished?
     *
     * @return true if the buffered data ends with a blank line, \n\r\n or \n\n,
     *         so the response headers are complete
     */
    private boolean headerReceived() {
        int valid = _headerBuffer.getValid();
        if (valid < 3)
            return false;
        byte[] data = _headerBuffer.getData();
        byte third = data[valid - 1];
        if (third != NL)
            return false;
        byte first = data[valid - 3];
        if (first == NL)     // \n\r\n
            return true;
        byte second = data[valid - 2];
        return second == NL; //   \n\n
    }

    /**
     * <p>Parse the received header, adjust it as needed, and write it to the client.
     *
     * @throws IOException if a suppressed resume response cannot be spliced, or
     *                     writing to the client fails
     */
    private void writeHeader() throws IOException {
        _chunked = false;
        _connectionSent = false;
        if (_suppressHeaderOutput) {
            // Mid-body Range resume: parse the second response for status and
            // bookkeeping only. Do not emit headers (browser already has the
            // original status/Content-Length) and do not re-wrap setupStreams
            // (ByteLimit/Gunzip from the first response stay in place).
            parseHeaders();
            finishResumeHeaders();
            return;
        }
        parseHeaders();

        finalizeKeepAlive();

        if (!_connectionSent && !_keepAliveOut)
            out.write(CONNECTION_CLOSE);

        finishHeaders();

        boolean shouldCompress = shouldCompress();
        if (_log.shouldDebug())
            _log.debug("Wrote the headers -> GZIP: " + _gzip + " * Compressed: " + shouldCompress +
                       "\n* Keep-alive in: " + _keepAliveIn + " * Keep-alive out: " + _keepAliveOut);

        if (_headerBuffer.getData().length == CACHE_SIZE)
            _cache.release(_headerBuffer);
        _headerBuffer = null;

        setupStreams(shouldCompress);

        if (shouldCompress) {
            beginProcessing();
        }
    }

    /**
     * <p>Complete a suppressed (resume) header block: restore the original
     * Content-Length, decide how many body bytes to skip, and free the
     * header buffer. Throws if the second response cannot be spliced.
     *
     * @throws IOException if the status is not 200/206 or the encoding changed
     */
    private void finishResumeHeaders() throws IOException {
        _suppressHeaderOutput = false;
        if (_headerBuffer != null) {
            if (_headerBuffer.getData().length == CACHE_SIZE)
                _cache.release(_headerBuffer);
            _headerBuffer = null;
        }
        // 206 Content-Length is only the remaining range; keep the original full length.
        if (_savedDataExpected >= 0) {
            _dataExpected = _savedDataExpected;
        }
        if (_gzip) {
            throw new IOException("Cannot Range-resume: response Content-Encoding changed to x-i2p-gzip");
        }
        if (_statusCode == 206) {
            // Body is the remainder after the Range start — forward as-is.
            _resumeSkipBytes = 0;
        } else if (_statusCode == 200) {
            // Server ignored Range and re-sent from byte 0 — drop the prefix
            // the browser already has so the splice stays seamless.
            _resumeSkipBytes = _bodyReceived;
        } else if (_statusCode == 408 || _statusCode == 502 ||
                   _statusCode == 503 || _statusCode == 504) {
            // Transient status on the Range request (header timeout / gateway
            // error).  Do not splice the error body over a partial download.
            // The throw leaves the resume loop to re-arm suppress mode on the
            // next attempt (prepareBodyResume()), so the error body is consumed
            // without being written; clear Range eligibility so the next
            // attempt re-requests from byte 0 (non-Range) and skips the
            // already-delivered prefix on a fresh 200.
            _transientResumeFailure = true;
            _resumeSkipBytes = 0;
            throw new IOException("Cannot Range-resume: transient HTTP status " + _statusCode);
        } else {
            throw new IOException("Cannot Range-resume: unexpected HTTP status " + _statusCode);
        }
        if (_log.shouldDebug()) {
            _log.debug("Range resume headers accepted -> Status: " + _statusCode +
                       " * Skip: " + _resumeSkipBytes + " bytes" +
                       "\n* Body so far: " + _bodyReceived + " bytes" +
                       " * Content-Length: " + _dataExpected + " bytes");
        }
    }

    /**
     * <p>Split the header buffer into lines and process each one.
     * Sets the response-scoped _chunked and _connectionSent flags.
     *
     * @throws IOException on malformed headers
     */
    private void parseHeaders() throws IOException {
        int lastEnd = -1;
        byte[] data = _headerBuffer.getData();
        int valid = _headerBuffer.getValid();
        for (int i = 0; i < valid; i++) {
            if (data[i] == NL) {
                if (lastEnd == -1) {
                    handleResponseLine(data, i + 1, valid);
                } else {
                    handleHeaderLine(data, lastEnd + 1, i);
                }
                lastEnd = i;
            }
        }
    }

    /**
     * <p>Write the first line of the response, validating it is an
     * HTTP/x.x response and disabling persistence for non-1.1 or
     * zero-data responses.
     *
     * @param data the header buffer
     * @param len the length of the response line, including the NL
     * @param valid the total number of valid bytes in the buffer
     * @throws IOException on a corrupt response line
     */
    private void handleResponseLine(byte[] data, int len, int valid) throws IOException {
        String responseLine = DataHelper.getUTF8(data, 0, len); // includes NL
        if (responseLine.charAt(0) != 'H') {
            // corrupt, no HTTP/x.x response
            if (_log.shouldWarn())
                _log.warn("Bad HTTP response -> Closing the connection * Size: " + valid + " bytes");
            _keepAliveIn = false;
            _keepAliveOut = false;
            throw new IOException("Bad HTTP Response: " + responseLine);
        }
        responseLine = responseLine.trim();
        if (_log.shouldDebug())
            _log.debug("Response line -> " + responseLine);
        responseLine = responseLine + "\r\n";
        // Persistent conn requires HTTP/1.1
        if (!responseLine.startsWith("HTTP/1.1 ")) {
            dropKeepAlive(KEEPALIVE_NOT_HTTP_11);
        }
        // force zero datalen for 1xx, 204, 304 (RFC 2616 sec. 4.4)
        // so that these don't prevent keepalive
        int sp = responseLine.indexOf(" ");
        if (sp > 0) {
            String s = responseLine.substring(sp + 1);
            try {
                int end = s.indexOf(' ');
                _statusCode = Integer.parseInt(end > 0 ? s.substring(0, end) : s.trim());
            } catch (NumberFormatException nfe) {
                _statusCode = 0;
            }
            if (s.startsWith("1") || s.startsWith("204") || s.startsWith("304"))
                _dataExpected = 0;
        } else {
            // no status?
            dropKeepAlive(KEEPALIVE_NO_STATUS);
        }

        if (!_suppressHeaderOutput) {
            out.write(DataHelper.getUTF8(responseLine));
        }
    }

    /**
     * <p>Parse and write out one header line, stripping hop-by-hop
     * headers and saving the fields needed for the keepalive and
     * compress decisions.
     *
     * @param data the header buffer
     * @param start the first byte of the header
     * @param end one past the last byte of the header (the NL)
     * @throws IOException on a malformed header
     */
    private void handleHeaderLine(byte[] data, int start, int end) throws IOException {
        for (int j = start; j < end; j++) {
            if (data[j] == ':') {
                int keyLen = j - start;
                int valLen = end - (j + 1);
                if ( (keyLen <= 0) || (valLen < 0) )
                    throw new IOException("Invalid header @ " + j);
                String key = DataHelper.getUTF8(data, start, keyLen);
                String val;
                if (valLen == 0) {
                    val = "";
                } else {
                    // RFC 7230 allows zero or one space (or HTAB) after the colon;
                    // assuming exactly one shifted the value by a byte for compact
                    // headers ("Content-Length:5" read as "").
                    int vstart = j + 1;
                    while (vstart < end && (data[vstart] == ' ' || data[vstart] == '\t')) {
                        vstart++;
                    }
                    val = DataHelper.getUTF8(data, vstart, end - vstart).trim();
                }

                if (_log.shouldDebug()) {
                    // A header pair is a segment, not a bracketed value - the
                    // brackets the log viewer parses are for hashes. The value
                    // is cut like any other dumped one: a Set-Cookie or a JWT
                    // runs past 500 characters.
                    String logged =
                        HttpHeaderFormatter.shortValue(HttpHeaderFormatter.stripLineBreaks(val));
                    _log.debug("Response header -> " + key + ": " + logged);
                }

                String lcKey = key.toLowerCase(Locale.US);
                if ("connection".equals(lcKey)) {
                    if (val.toLowerCase(Locale.US).contains("upgrade")) {
                        // pass through for websocket
                        if (!_suppressHeaderOutput)
                            out.write(DataHelper.getASCII("Connection: " + val + "\r\n"));
                        // Disable persistence
                        _keepAliveOut = false;
                        noteKeepAliveDrop(KEEPALIVE_UPGRADE);
                    } else {
                        // Strip to allow persistence, replace to disallow
                        if (!_keepAliveOut && !_suppressHeaderOutput)
                            out.write(CONNECTION_CLOSE);
                    }
                    // Hop-by-hop: this is the origin's word about the hop between
                    // itself and the far end, not about our I2P stream. It used to
                    // end that stream too, which cost a fresh eight-hop stream per
                    // asset - six assets fetched over one browser connection took
                    // 36 connections and one reused request. A far end that really
                    // does close the stream is caught by the client's health check
                    // before the next request is written to it.
                    _connectionSent = true;
                } else if ("proxy-connection".equals(lcKey)) {
                    // Nonstandard, strip
                } else if ("content-encoding".equals(lcKey) && "x-i2p-gzip".equals(val.toLowerCase(Locale.US))) {
                    _gzip = true;
                    // client side only
                    // x-i2p-gzip is not chunked, which is nonstandard, but we track the
                    // end of data in GunzipOutputStream and call the callback,
                    // so we can support i2p-side keepalive here.
                } else if ("proxy-authenticate".equals(lcKey)) {
                    // filter this hop-by-hop header; outproxy authentication must be configured in I2PTunnelHTTPClient
                    // see e.g. http://blog.c22.cc/2013/03/11/privoxy-proxy-authentication-credential-exposure-cve-2013-2503/
                } else {
                    if ("content-length".equals(lcKey)) {
                        // save for compress decision on server side
                        try {
                            // A HEAD response carries the GET's Content-Length but
                            // sends no body; keep the 0 so size accounting and the
                            // compression decision stay correct (RFC 2616 s14.23).
                            if (!_isHead)
                                _dataExpected = Long.parseLong(val);
                        } catch (NumberFormatException nfe) { /* ignored */ }
                    } else if ("content-type".equals(lcKey)) {
                        // save for compress decision on server side
                        _contentType = val.toLowerCase(Locale.US);
                    } else if ("content-encoding".equals(lcKey)) {
                        // save for compress decision on server side
                        _contentEncoding = val.toLowerCase(Locale.US);
                    } else if ("transfer-encoding".equals(lcKey) && val.toLowerCase(Locale.US).contains("chunked")) {
                        // save for keepalive decision on client side
                        _chunked = true;
                    } else if ("set-cookie".equals(lcKey)) {
                        String lcVal = val.toLowerCase(Locale.US);
                        if (lcVal.contains("domain=b32.i2p") ||
                            lcVal.contains("domain=.b32.i2p") ||
                            lcVal.contains("domain=i2p") ||
                            lcVal.contains("domain=.i2p")) {
                            // Strip privacy-damaging "supercookies" for i2p and b32.i2p
                            // See RFC 6265 and http://publicsuffix.org/
                            if (_log.shouldInfo()) {
                                String stripped =
                                    HttpHeaderFormatter.shortValue(HttpHeaderFormatter.stripLineBreaks(val));
                                _log.info("Stripped a supercookie header -> " + key + ": " + stripped);
                            }
                            break;
                        }
                    }
                    if (!_suppressHeaderOutput)
                        out.write(DataHelper.getUTF8(key.trim() + ": " + val + "\r\n"));
                }
                break;
            }
        }
    }

    /**
     * <p>Disable keepalive where the data length cannot be determined,
     * so the end of the response would be ambiguous.
     */
    private void finalizeKeepAlive() {
        // we need one but not both
        boolean ambiguous = (_chunked && _dataExpected >= 0) ||
                            (!_chunked && _dataExpected < 0);
        if (!ambiguous)
            return;
        if (_keepAliveOut || _keepAliveIn)
            noteKeepAliveDrop(KEEPALIVE_AMBIGUOUS_FRAMING);
        _keepAliveOut = false;
        _keepAliveIn = false;
    }

    /**
     * <p>Set up the filter streams to count the data or look for the
     * end of a chunked transfer, so the callback fires when the
     * response is done.
     *
     * @param shouldCompress whether the data will be gzip-compressed
     */
    private void setupStreams(boolean shouldCompress) {
        // Until we have keepalive for the i2p socket, the client side
        // does not need to do this, we just wait for the socket to close.
        // Until we have keepalive for the server socket, the server side
        // does not need to do this, we just wait for the socket to close.
        if (_keepAliveIn && !shouldCompress) {
            if (_dataExpected > 0) {
                // content-length
                // filter output stream to count the data
                OutputStream wrapped = new ByteLimitOutputStream(out, _callback, _dataExpected);
                synchronized (this) {
                    // synch with the out field changes in beginProcessing() and the
                    // close() that may run from a teardown thread
                    out = wrapped;
                }
            } else if (_dataExpected == 0) {
                if (_callback != null)
                    _callback.streamDone();
            } else {
                // -1, chunked
                // filter output stream to look for the end
                // do not strip the chunking; pass it through
                OutputStream wrapped = new DechunkedOutputStream(out, _callback, false);
                synchronized (this) {
                    out = wrapped;
                }
            }
        }
    }

    /**
     * <p>Whether the response body should be compressed before it is forwarded.
     *
     * @return true if the body should be compressed
     */
    protected boolean shouldCompress() { return _gzip; }

    /**
     * <p>Terminate the header block by writing the blank line that ends it.
     *
     * @throws IOException if the underlying stream cannot be written
     */
    protected void finishHeaders() throws IOException {
        out.write(CRLF); // end of the headers
    }

    /**
     * <p>Release the pooled header buffer and close the underlying stream.
     */
    @Override
    public void close() throws IOException {
        if (_log.shouldDebug())
            _log.debug("Closed the response stream -> Compressed: " + shouldCompress() +
                       " Keep-alive in: " + _keepAliveIn + " out: " + _keepAliveOut);
        synchronized(this) {
            // synch with changing out field below
            // release the header buffer if writeHeader() threw before releasing it
            // (e.g. malformed response, oversized header) to avoid exhausting the pool
            if (_headerBuffer != null) {
                if (_headerBuffer.getData().length == CACHE_SIZE)
                    _cache.release(_headerBuffer);
                _headerBuffer = null;
            }
            super.close();
        }
    }

    /**
     * <p>Start decoding the body, wrapping the output so x-i2p-gzip data is gunzipped.
     *
     * @throws IOException if the gunzip wrapper cannot be created
     */
    protected void beginProcessing() throws IOException {
        OutputStream po = new GunzipOutputStream(out, _callback);
        synchronized(this) {
            out = po;
        }
    }
}
