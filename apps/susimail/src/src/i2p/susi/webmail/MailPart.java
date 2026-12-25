// License: GPLv2+. See docs/LICENSES.md
package i2p.susi.webmail;

import i2p.susi.util.Buffer;
import i2p.susi.util.CountingOutputStream;
import i2p.susi.util.DummyOutputStream;
import i2p.susi.util.EOFOnMatchInputStream;
import i2p.susi.util.FilenameUtil;
import i2p.susi.util.LimitInputStream;
import i2p.susi.util.LogHelper;
import i2p.susi.util.MemoryBuffer;
import i2p.susi.util.OutputStreamBuffer;
import i2p.susi.util.ReadCounter;
import i2p.susi.webmail.encoding.DecodingException;
import i2p.susi.webmail.encoding.Encoding;
import i2p.susi.webmail.encoding.EncodingFactory;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.regex.Pattern;
import net.i2p.I2PAppContext;
import net.i2p.data.DataHelper;
import net.i2p.util.Log;

/**
 * <p>Represents a part of a multipart email message with headers and content.
 */
class MailPart {

    /** <p>Sink discarding a part that has no destination. */
    private static final OutputStream DUMMY_OUTPUT = new DummyOutputStream();
    /**
     * <p>Deepest MIME nesting a message may ask for, counting the top-level part as
     * zero. The structure is written by whoever sent the message, so a crafted one
     * can ask for any depth, and each level is another constructor frame on the
     * stack - a StackOverflowError from that is an Error none of the callers catch.
     * Real messages nest a handful of levels.
     */
    static final int MAX_MIME_DEPTH = 32;
    /**
     * <p>Most parts one message may have, at any depth. A multipart part builds a
     * child for every boundary line it finds, so a message that repeats its own
     * boundary keeps the parser building parts until the heap is gone.
     */
    static final int MAX_MIME_PARTS = 1024;

    /**
     * <p>Whether a part at this depth, about to be the nth part of its message, may be
     * parsed at all. Both numbers come from the message, so both are checks on
     * remote data.
     *
     * @param depth how many multipart levels sit above the part, 0 for the message
     *              itself
     * @param parts how many parts the message has already built
     * @return true if the part is within {@code MAX_MIME_DEPTH} and
     *         {@code MAX_MIME_PARTS}
     * @since 0.9.72+
     */
    static boolean withinLimits(int depth, int parts) {
        return depth <= MAX_MIME_DEPTH && parts < MAX_MIME_PARTS;
    }

    /**
     * <p>True when one of the safety limits stopped this part from parsing all of its
     * children, so the parts below the cut are not in the tree. It carries up
     * through the parents, so the root part reports a cut anywhere in the message.
     *
     * <p>This is what keeps such a message on the server: the body is kept so it can
     * be read and is not fetched again on every refresh, but the copy on the server
     * is the only copy of the parts that were not parsed.
     *
     * @return true if the parsed structure is incomplete
     * @since 0.9.72+
     */
    boolean truncated() {
        return _truncated;
    }

    /**
     * <p>Records that this part stopped parsing children at a limit.
     *
     * @since 0.9.72+
     */
    private void truncatedHere() {
        _truncated = true;
    }

    /** <p>Set when a safety limit cut this part's children short. */
    private boolean _truncated;
    /**
     * <p>The raw header lines of this part, in the order they were received.
     */
    public final String[] headerLines;
    /** <p>Encoding non-null. */
    public final String type;
    /**
     * <p>Content-Transfer-Encoding of this part, never null.
     */
    public final String encoding;
    /**
     * <p>The name parameter of the Content-Disposition header, or null.
     */
    public final String name;
    /**
     * <p>The Content-Description header, or null.
     */
    public final String description;
    /**
     * <p>The Content-Disposition header, or null when there is none.
     */
    public final String disposition;
    /**
     * <p>The charset parameter of the Content-Type header, or null.
     */
    public final String charset;
    /**
     * <p>The version parameter of the Content-Type header, or null.
     */
    public final String version;
    /**
     * <p>The subtype of a multipart Content-Type, such as mixed or alternative.
     */
    public final String multipart_type;
    /**
     * <p>The Content-ID used to reference this part from the HTML body.
     */
    public final String cid;
    /**
     * <p>Offsets into readBuffer.getOffset(): begin is before the headers,
     * beginBody is after them, and end is exclusive.
     */
    private final int beginBody;
    /** <p>Offset in the message where the part starts. */
    private final int begin;
    /** <p>Offset in the message where the part ends. */
    private final int end;
    /** <p>Always null, reserved for future use. */
    public final String filename = null;
    /**
     * <p>The sub-parts, when this part is a multipart container.
     */
    public final List<MailPart> parts;
    /**
     * <p>True when this part is a multipart container.
     */
    public final boolean multipart;
    /**
     * <p>True when this part is an embedded message.
     */
    public final boolean message;
    /**
     * <p>The shared mailbox buffer this part was parsed from.
     */
    public final Buffer buffer;
    /** <p>Logger for this class. */
    private final Log _log;

    /**
     * <p>The decoded length if known, else -1.
     * @since 0.9.34
     */
    public int decodedLength = -1;

    /**
     * <p>The UIDL of the mail, same for all parts.
     * @since 0.9.33
     */
    public final String uidl;
    /** <p>Id used to address this part in the URL. */
    private final int intID;

    /**
     * <p>Parse one MIME part of a message, reading its headers and, for a multipart
     * or message part, building its sub-parts as this constructor runs.
     *
     * @param uidl the IMAP UID of the owning message, kept in the public uidl field
     * @param id a counter from which this part takes its next sequence number
     * @param readBuffer has zero offset for top-level MailPart.
     * @param in used for reading (NOT readBuffer.getInputStream())
     * @param counter used for counting how much we have read.
     * @param hdrlines non-null for top-level MailPart, where they were already
     *                 parsed in Mail; null otherwise
     * @throws IOException if the header block cannot be read from in, or the
     *                     message nests past {@code MAX_MIME_DEPTH} or holds
     *                     past {@code MAX_MIME_PARTS} parts
     */
    public MailPart(String uidl, AtomicInteger id, Buffer readBuffer, InputStream in,
                    ReadCounter counter, String[] hdrlines) throws IOException {
        this(uidl, id, readBuffer, in, counter, hdrlines, 0);
    }

    /**
     * <p>Parse one MIME part at a given nesting depth, and stop rather than recurse
     * further when the message asks for more than the limits allow. The structure
     * is written by whoever sent the message, so both limits are checks on remote
     * data, not on anything we control.
     *
     * @param uidl the IMAP UID of the owning message, kept in the public uidl field
     * @param id a counter from which this part takes its next sequence number
     * @param readBuffer has zero offset for top-level MailPart.
     * @param in used for reading (NOT readBuffer.getInputStream())
     * @param counter used for counting how much we have read.
     * @param hdrlines non-null for top-level MailPart, where they were already
     *                 parsed in Mail; null otherwise
     * @param depth how many multipart levels sit above this part, 0 for the
     *              message itself
     * @throws IOException if the header block cannot be read from in, or this part
     *                     sits below {@code MAX_MIME_DEPTH} levels, or the message
     *                     has already built {@code MAX_MIME_PARTS} parts
     * @since 0.9.72+
     */
    private MailPart(String uidl, AtomicInteger id, Buffer readBuffer, InputStream in,
                     ReadCounter counter, String[] hdrlines, int depth) throws IOException {
        if (!withinLimits(depth, id.get())) {
            throw new IOException("Message MIME structure past the safety limit" +
                                  " * Depth: " + depth + " * Parts: " + id.get());
        }
        _log = I2PAppContext.getGlobalContext().logManager().getLog(MailPart.class);
        this.uidl = uidl;
        intID = id.getAndIncrement();
        buffer = readBuffer;

        parts = new ArrayList<>(4);

        if (hdrlines != null) {
            // from Mail headers
            headerLines = hdrlines;
            begin = 0;
        } else {
            begin = (int) counter.getRead();
            // parse header lines
            // We don't do \r\n\r\n because then we can miss the \r\n-- of the multipart boundary.
            // So we do \r\n\r here, and \n-- below. If it's not multipart, we will swallow the \n below.
            EOFOnMatchInputStream eofin = new EOFOnMatchInputStream(in, Mail.HEADER_MATCH);
            MemoryBuffer decodedHeaders = new MemoryBuffer(4096);
            EncodingFactory.getEncoding("HEADERLINE").decode(eofin, decodedHeaders);
            if (!eofin.wasFound() && _log.shouldDebug()) {
                _log.debug("Message for [" + LogHelper.head(uidl) + "] has no blank line before the body");
            }
            // Fixme UTF-8 to bytes to UTF-8
            headerLines = DataHelper.split(new String(decodedHeaders.getContent(),
                                                      decodedHeaders.getOffset(),
                                                      decodedHeaders.getLength(), StandardCharsets.UTF_8), "\r\n");
        }

        String boundary = null;
        String x_encoding = null;
        String x_disposition = null;
        String x_type = null;
        String x_multipart_type = null;
        String x_cid = null;
        boolean x_multipart = false;
        boolean x_message = false;
        String x_name = null;
        String x_charset = null;
        String x_description = null;
        String x_version = null;

        for( int i = 0; i < headerLines.length; i++) {
            String hlc = headerLines[i].toLowerCase(Locale.US);
            if (hlc.startsWith( "content-transfer-encoding: ")) {
                x_encoding = getFirstAttribute( headerLines[i]).toLowerCase(Locale.US);
            }
            else if (hlc.startsWith( "content-disposition: ")) {
                x_disposition = getFirstAttribute( headerLines[i]).toLowerCase(Locale.US);
                String str;
                str = getHeaderLineAttribute(headerLines[i], "filename*");
                if (str != null) {x_name = FilenameUtil.decodeFilenameRFC5987(str);}
                else {
                    str = getHeaderLineAttribute(headerLines[i], "filename");
                    if (str != null) {x_name = str;}
                }
            }
            else if (hlc.startsWith( "content-type: ")) {
                x_type = sanitizeContentType(getFirstAttribute( headerLines[i]).toLowerCase(Locale.US));
                /*
                 * extract boundary, name and charset from content type
                 */
                String str;
                str = getHeaderLineAttribute( headerLines[i], "boundary");
                if (str != null) {boundary = str;}
                if (x_type.startsWith( "multipart") && boundary != null) {
                    x_multipart = true;
                    str = getHeaderLineAttribute( headerLines[i], "type");
                    if (str != null) {x_multipart_type = str;}
                } else if (x_type.startsWith("message")) {x_message = true;}
                str = getHeaderLineAttribute( headerLines[i], "name");
                if (str != null) {x_name = str;}
                str = getHeaderLineAttribute( headerLines[i], "charset");
                if (str != null) {x_charset = str.toUpperCase(Locale.US);}
            }
            else if (hlc.startsWith( "content-description: ")) {x_description = getFirstAttribute( headerLines[i]);}
            else if (hlc.startsWith( "mime-version: ")) {x_version = getFirstAttribute( headerLines[i]);}
            else if (hlc.startsWith( "content-id: ")) {
                x_cid = getFirstAttribute( headerLines[i]);
                if (x_cid.startsWith("<")) {x_cid = x_cid.substring(1);}
                if (x_cid.endsWith(">")) {x_cid = x_cid.substring(0, x_cid.length() - 1);}
            }
        }

        // RFC 2045 Sec. 6.1: 7bit is the default
        if (x_encoding == null) {x_encoding = "7bit";}
        encoding = x_encoding;
        disposition = x_disposition;
        type = x_type;
        multipart = x_multipart;
        multipart_type = x_multipart_type;
        cid = x_cid;
        message = x_message;
        name = x_name;
        charset = x_charset;
        description = x_description;
        version = x_version;

        // See above re: \n
        if (multipart) {beginBody = (int) counter.getRead() + 1;} // EOFOnMatch will eat the \n
        else {
            in.read(); // swallow the \n
            beginBody = (int) counter.getRead();
        }

        int tmpEnd = 0;
        /* parse body */
        if (multipart) {
            // See above for why we don't include the \r
            byte[] match = DataHelper.getASCII("\n--" + boundary);
            for (int i = 0; ; i++) {
                EOFOnMatchInputStream eofin = new EOFOnMatchInputStream(in, counter, match);
                if (i == 0) {
                    // Read through first boundary line, not including "\r\n" or "--\r\n"
                    OutputStream dummy = new DummyOutputStream();
                    DataHelper.copy(eofin, dummy);
                    if (!eofin.wasFound() && _log.shouldDebug()) {
                        _log.debug("MIME boundary for [" + LogHelper.head(uidl) + "] not found before the end" +
                                   "\n* Boundary: " + boundary);
                    }
                    if (readBoundaryTrailer(in)) {
                        if (!eofin.wasFound() && _log.shouldDebug()) {
                            _log.debug("MIME part body for [" + LogHelper.head(uidl) +
                                       "] not found before the end of the data\n* Boundary: " + boundary);
                        }
                        tmpEnd = (int) eofin.getRead();
                        break;
                    }
                    // From here on we do include the \r
                    match = DataHelper.getASCII("\r\n--" + boundary);
                    eofin = new EOFOnMatchInputStream(in, counter, match);
                }
                if (!withinLimits(depth + 1, id.get())) {
                    // Stop here rather than fail the message. The structure is
                    // written by whoever sent it, and a message with more parts than
                    // this client will hold, or nested deeper than it will go, used to
                    // lose its whole body: the throw left the message with no body, so
                    // it was never displayed, was never dropped from the server, and
                    // was downloaded again on every refresh. Keep the parts already
                    // parsed and read the rest of this part as content.
                    truncatedHere();
                    DataHelper.copy(eofin, DUMMY_OUTPUT);
                    if (_log.shouldWarn()) {
                        _log.warn("Truncating a message's MIME structure -> Past the safety limit" +
                                  "\n* Parts: " + id.get() + " * Depth: " + (depth + 1) +
                                  "\n* Limits: " + MAX_MIME_PARTS + " parts * " + MAX_MIME_DEPTH + " levels");
                    }
                    break;
                }
                MailPart newPart = new MailPart(uidl, id, buffer, eofin, eofin, null, depth + 1);
                parts.add( newPart);
                if (newPart._truncated) {truncatedHere();}
                tmpEnd = (int) eofin.getRead();
                if (!eofin.wasFound()) {
                    // if MailPart contains a MailPart, we may not have drained to the end
                    DataHelper.copy(eofin, DUMMY_OUTPUT);
                    if (_log.shouldDebug()) {
                        _log.debug("MIME part body for [" + LogHelper.head(uidl) +
                                   "] not found before the end of the data -> Part: " + i
                                      + "\n* Boundary: " + boundary);
                    }
                }
                if (readBoundaryTrailer(in)) {break;}
            }
        }
        else if (message) {
            if (withinLimits(depth + 1, id.get())) {
                MailPart newPart = new MailPart(uidl, id, buffer, in, counter, null, depth + 1);
                // TODO newPart doesn't save message headers we might like to display,
                // like From, To, and Subject
                parts.add( newPart);
                if (newPart._truncated) {truncatedHere();}
                tmpEnd = (int) counter.getRead();
            } else {
                // as above: keep what parsed rather than losing the message
                truncatedHere();
                DataHelper.copy(in, DUMMY_OUTPUT);
                tmpEnd = (int) counter.getRead();
                if (_log.shouldWarn()) {
                    _log.warn("Truncating a message's MIME structure -> Past the safety limit" +
                              "\n* Parts: " + id.get() + " * Depth: " + (depth + 1) +
                              "\n* Limits: " + MAX_MIME_PARTS + " parts * " + MAX_MIME_DEPTH + " levels");
                }
            }
        } else {
            // read through to the end
            DataHelper.copy(in, DUMMY_OUTPUT);
            tmpEnd = (int) counter.getRead();
        }
        end = tmpEnd;
        if (encoding.equals("7bit") || encoding.equals("8bit") || encoding.equals("binary")) {
            decodedLength = end - beginBody;
        }
    }

    /**
     * <p>A value unique across all the parts of this Mail,
     * and constant across restarts, so it may be part of a bookmark.
     *
     * @return this part's sequence number within its message
     * @since 0.9.34
     */
    public int getID() {return intID;}


    /**
     * <p>A content type as one MIME token pair, nothing else. Anything a mail server
     * or an upload puts in a Content-Type value ends up in a response header of our
     * own, in the draft record's comma-separated attachment line, and in the
     * Content-Type of a message we send, so it is only usable if it is a type.
     */
    private static final Pattern CONTENT_TYPE_PATTERN = Pattern.compile("[A-Za-z0-9!#$&^_.+-]+/[A-Za-z0-9!#$&^_.+-]+");

    /** <p>What a content type that is not a type is treated as. */
    private static final String DEFAULT_CONTENT_TYPE = "application/octet-stream";

    /**
     * <p>Swallow "\r\n" or "--\r\n".
     * We don't have any pushback if this goes wrong.
     *
     * @param in the stream positioned just after the boundary line
     * @return true if end of input
     * @throws IOException if reading the stream fails
     */
    private boolean readBoundaryTrailer(InputStream in) throws IOException {
        int c = in.read();
        if (c == '-') {
            // end of parts with this boundary
            c = in.read();
            if (c != '-' && _log.shouldDebug()) {
                _log.debug("MIME boundary trailer unexpected character -> Expected: a second dash * Read: " +
                           charText(c));
            }
            if (c != '-') {return true;}
            c = in.read();
            if (c == -1) {return true;}
            if (c != '\r' && _log.shouldDebug()) {
                _log.debug("MIME boundary trailer unexpected character -> Expected: a carriage return * Read: " +
                           charText(c));
            }
            if (c != '\r') {return true;}
            c = in.read();
            if (c != '\n' && _log.shouldDebug()) {
                _log.debug("MIME boundary trailer unexpected character -> Expected: a line feed * Read: " +
                           charText(c));
            }
            return true;
        } else if (c == '\r') {
            c = in.read();
            if (c != '\n' && _log.shouldDebug()) {
                _log.debug("MIME boundary trailer unexpected character -> Expected: a line feed * Read: " +
                           charText(c));
            }
        } else if (_log.shouldDebug()) {
            _log.debug("MIME boundary trailer unexpected character -> Expected: a dash or a carriage return * Read: " +
                       charText(c));
        }
        return c == -1;
    }

    /**
     * <p>Writes a character read from the stream in a form a reader can act on.
     * Control characters and the end of the data would otherwise be logged as a
     * bare number or as nothing at all.
     *
     * @param c the character read, or -1 for the end of the data
     * @return the bracketed description
     * @since 0.9.72+
     */
    static String charText(int c) {
        if (c == -1) {return "[end of data]";}
        if (c == '\r') {return "[carriage return]";}
        if (c == '\n') {return "[line feed]";}
        if (c == ' ') {return "[space]";}
        if (c < 0x20 || c >= 0x7f) {return "[0x" + Integer.toHexString(c) + ']';}
        return "[" + (char) c + ']';
    }

    /**
     * <p>Synched because FileBuffer keeps stream open.
     *
     * @param offset 2 for sendAttachment, 0 otherwise, probably for \r\n
     * @param out the buffer the decoded body is written to
     * @throws IOException if no decoder matches the encoding, or the stream cannot be read
     * @since 0.9.13
     */
    public synchronized void decode(int offset, Buffer out) throws IOException {
        Encoding enc = EncodingFactory.getEncoding(encoding);
        if (enc == null) {
            throw new DecodingException(_t("No encoder found for encoding \\''{0}\\''.", WebMail.quoteHTML(encoding)));
        }
        LimitInputStream lin = null;
        CountingOutputStream cos = null;
        Buffer dout = null;
        try {
            lin = getRawInputStream(offset);
            if (decodedLength < 0) {
                cos = new CountingOutputStream(out.getOutputStream());
                dout = new OutputStreamBuffer(cos);
            } else {dout = out;}
            enc.decode(lin, dout);
        } catch (IOException ioe) {
            if (_log.shouldDebug()) {
                StringBuilder positions = new StringBuilder();
                if (lin != null) {
                    positions.append(" * Read up to: ").append(lin.getRead());
                }
                if (cos != null) {
                    positions.append(" * Written up to: ").append(cos.getWritten());
                }
                _log.debug("Decoding the message part failed -> Offset: " + offset + " bytes"
                           + " * Error: " + ioe
                           + positions);
            }
            throw ioe;
        } finally {
            if (lin != null) {
                try {lin.close();}
                catch (IOException ioe) { /* ignored */ }
            }
            buffer.readComplete(true);
            if (dout != null) {dout.getOutputStream().flush();}
        }
        if (cos != null)
            decodedLength = (int) cos.getWritten();
    }

    /**
     * <p>Synched because FileBuffer keeps stream open
     * Caller must close out.
     *
     * @param out where the raw undecoded bytes are copied
     * @throws IOException if the raw stream cannot be read
     * @since 0.9.35
     */
    public synchronized void outputRaw(OutputStream out) throws IOException {
        LimitInputStream lin = null;
        try {
            lin = getRawInputStream(0);
            DataHelper.copy(lin, out);
        } catch (IOException ioe) {
            if (_log.shouldDebug()) {
                _log.debug("Copying the raw message part failed -> Error: " + ioe);
            }
            throw ioe;
        } finally {
            if (lin != null) {
                try {lin.close();}
                catch (IOException ioe) { /* ignored */ }
            }
            buffer.readComplete(true);
        }
    }

    /**
     * <p>Synched because FileBuffer keeps stream open
     * Caller must call readComplete() on buffer.
     *
     * @param offset 2 for sendAttachment, 0 otherwise, probably for \r\n
     * @return the raw input stream
     * @throws IOException if the backing buffer's stream cannot be opened
     * @since 0.9.35
     */
    private synchronized LimitInputStream getRawInputStream(int offset) throws IOException {
        InputStream in = buffer.getInputStream();
        DataHelper.skip(in, buffer.getOffset() + beginBody + offset);
        return new LimitInputStream(in, end - beginBody - offset);
    }

    /**
     * <p>Reads the first attribute value from a header line.
     *
     * @param line the header line to read
     * @return the value, null if there is none
     */
    /**
     * <p>A content type from the network, or from a draft written earlier, reduced to
     * something usable: a type and a subtype as MIME tokens, or
     * <code>application/octet-stream</code> for anything else. The value is written
     * into a response header we generate, into the comma-separated attachment record
     * of a draft, and into the Content-Type of a message we send, and in each of those
     * a value that is not a type - a space, a comma, markup, a whole second header
     * line - is either meaningless or a break in the structure around it.
     *
     * @param type the type as parsed, lower case, null for none
     * @return the type itself if it is one, the default binary type otherwise
     * @since 0.9.72+
     */
    static String sanitizeContentType(String type) {
        if (type != null && CONTENT_TYPE_PATTERN.matcher(type).matches())
            return type;
        return DEFAULT_CONTENT_TYPE;
    }

    private static String getFirstAttribute( String line) {
        String result = null;
        int i = line.indexOf( ": ");
        if (i != - 1) {
            int j = line.indexOf(';', i + 2);
            if (j == -1) {result = line.substring( i + 2);}
            else {result = line.substring( i + 2, j);}
            result = result.trim();
        }
        return result;
    }

    /**
     * <p>Extract a quoted attribute value from a header line.
     *
     * @param line the header line to search, e.g. a Content-Type or Content-Disposition line
     * @param attributeName must be lower case, will be matched case-insensitively
     * @return as found, not necessarily lower case
     */
    private static String getHeaderLineAttribute( String line, String attributeName) {
        String lineLC = line.toLowerCase(Locale.US);
        String result = null;
        int h = 0;
        int l = attributeName.length();
        while (result == null) {
            int i = lineLC.indexOf(attributeName, h);
            if (i == -1) {break;}
            h = i + l;
            int j = line.indexOf('=', i + l);
            if (j != -1) {
                int k = line.indexOf('"', j + 1);
                int m = line.indexOf(';', j + 1);
                if (k != -1 && ( m == -1 || k < m)) {
                    /* We found a " before a possible ; - now we look for the 2nd (not quoted) " */
                    int k2 = k + 1;
                    while (true) {
                        m = line.indexOf('"', k2);
                        if (m == -1) {break;}
                        else {
                            /* Found one! */
                            if (line.charAt( m - 1) != '\\') {
                                /* It's not quoted, so it is the one we look for */
                                result = line.substring( k + 1, m);
                                break;
                            } else {
                                /* This is quoted, so we extract the quote and continue the search */
                                line = new StringBuilder(line).deleteCharAt(m - 1).toString();
                                k2 = m;
                            }
                        }
                    }
                } else if (m != -1) {result = line.substring( j + 1, m).trim();}
                else {result = line.substring( j + 1).trim();}
            }
        }
        return result;
    }

    /**
     * <p>Looks up a localized string in the message bundle.
     *
     * @param s the translation key
     * @param o substituted for {0} in the translated string
     * @return the translated string, or s itself if no translation exists
     */
    private static String _t(String s, Object o) {return Messages.getString(s, o);}

    /**
     * <p>Renders the part metadata for debugging.
     */
    @Override
    /**
     * <p>Return a string representation.
     */
    public String toString() {
        StringBuilder buf = new StringBuilder(1024);
        buf.append("MailPart:")
           .append("\n\tuidl:\t").append(uidl)
           .append("\n\tbuffer:\t").append(buffer)
           .append("\n\tbuffer offset:\t").append( buffer.getOffset())
           .append("\n\tbegin:\t").append( begin)
           .append("\n\theader lines:\t").append(headerLines.length).append("\n");
        for (int i = 0; i < headerLines.length; i++) {buf.append("\t\t\"").append(headerLines[i]).append("\"\n");}
        buf.append("\tmultipart?\t").append(multipart)
           .append("\n\tmessage?\t").append(message)
           .append("\n\ttype:\t").append(type)
           .append("\n\tmultipart type:\t").append(multipart_type)
           .append("\n\tcid:\t").append(cid)
           .append("\n\tencoding:\t").append(encoding)
           .append("\n\tname:\t").append(name)
           .append("\n\tdescription:\t").append(description)
           .append("\n\tdisposition:\t").append(disposition)
           .append("\n\tcharset:\t").append(charset)
           .append("\n\tversion:\t").append(version)
           .append("\n\tsubparts:\t").append(parts.size())
           .append("\n\tbeginbody:\t").append(beginBody)
           .append("\n\tbody len:\t").append((end - beginBody))
           .append("\n\tdecoded len:\t").append(decodedLength)
           .append("\n\tend:\t").append((end - 1))
           .append("\n\ttotal len:\t").append((end - begin))
           .append("\n\tbuffer len:\t").append(buffer.getLength());
        return  buf.toString();
    }

}
