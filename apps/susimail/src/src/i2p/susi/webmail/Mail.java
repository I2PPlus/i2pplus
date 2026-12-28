// License: GPLv2+. See docs/LICENSES.md
package i2p.susi.webmail;

import i2p.susi.util.Buffer;
import i2p.susi.util.CountingInputStream;
import i2p.susi.util.EOFOnMatchInputStream;
import i2p.susi.util.FileBuffer;
import i2p.susi.util.LogHelper;
import i2p.susi.util.MemoryBuffer;
import i2p.susi.webmail.encoding.Encoding;
import i2p.susi.webmail.encoding.EncodingFactory;
import java.io.File;
import java.io.IOException;
import java.io.InputStream;
import java.io.PrintWriter;
import java.nio.charset.StandardCharsets;
import java.text.DateFormat;
import java.text.SimpleDateFormat;
import java.util.ArrayList;
import java.util.Date;
import java.util.Locale;
import java.util.TimeZone;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.regex.Pattern;
import net.i2p.I2PAppContext;
import net.i2p.data.DataHelper;
import net.i2p.servlet.util.ServletUtil;
import net.i2p.util.Log;
import net.i2p.util.RFC822Date;
import net.i2p.util.SystemVersion;

/**
 * <p>Data structure representing a single email message for folder display and sorting.
 *
 */
class Mail {

    /** <p>Default unknown date string. */
    private static final String unknown = "unknown";
    /** <p>Regex for email address without angle brackets. */
    private static final String P1 = "^[^@< \t]+@[A-Za-z0-9-]+\\.[A-Za-z0-9\\.-]+$";
    /** <p>Regex for email address with angle brackets. */
    private static final String P2 = "^<[^@< \t]+@[A-Za-z0-9-]+\\.[A-Za-z0-9\\.-]+>$";
    /** <p>Compiled pattern for bare email addresses. */
    private static final Pattern PATTERN1 = Pattern.compile(P1);
    /** <p>Compiled pattern for bracketed email addresses. */
    private static final Pattern PATTERN2 = Pattern.compile(P2);
    /**
     * <p>Also used by {@link MailPart}
     * See MailPart for why we don't do \r\n\r\n.
     */
    static final byte[] HEADER_MATCH = DataHelper.getASCII("\r\n\r");

    /** <p>Message size in bytes. */
    private long size;
    /** <p>As received, trimmed only, not HTML escaped. */
    public String sender;       // as received, trimmed only, not HTML escaped
    /** <p>Address only, enclosed by {@code <>}. */
    public String reply;        // address only, enclosed by <>
    /** <p>As received, trimmed only, not HTML escaped. Default "". */
    public String subject;      // as received, trimmed only, not HTML escaped, non-null, default ""
    /** <p>Raw date string from the Date header. */
    public String dateString;
    /** <p>Formatted date string in UTC. */
    public String formattedDate;       // US Locale, UTC
    /** <p>Formatted date string in local time zone. */
    public String localFormattedDate;  // Current Locale, local time zone
    /** <p>Sender name or address truncated with &hellip; */
    public String shortSender;         // Either name or address but not both, HTML escaped, double-quotes removed, truncated with hellip
    /** <p>Subject truncated with &hellip;. Default "". */
    public String shortSubject;        // HTML escaped, truncated with hellip, non-null, default ""
    /** <p>Quoted date in local time zone, longer format. */
    public String quotedDate;          // Current Locale, local time zone, longer format
    /** <p>Long date-only format for mail list tooltips. */
    public String dateOnly;            // Long date only format for mail list date tooltips e.g. Tuesday 30th December, 1999
    /** <p>Unique ID assigned by the POP3 server. */
    public final String uidl;
    /** <p>The parsed message date. */
    public Date date;
    /** <p>Raw header buffer. */
    private Buffer header;
    /** <p>Raw body buffer. */
    private Buffer body;
    /** <p>Parsed mail part tree. */
    private MailPart part;
    /**
     * <p>True when a MIME safety limit cut the part tree short, so the message on disk
     * holds fewer parts than the message on the server.
     */
    private boolean _structureTruncated;
    /** <p>May be null. Non-empty if non-null. Not HTML escaped. */
    String[] to; // addresses only, enclosed by <>
    /** <p>Addresses only, enclosed by {@code <>}. */
    String[] cc;
    /** <p>Whether this message is unread. */
    private boolean isNew;
    /** <p>Whether this message is flagged as spam. */
    private boolean isSpam;
    /** <p>Whether headers have been parsed. */
    private boolean headersParsed;
    /** <p>Content-Type header value. */
    public String contentType;
    /** <p>Message-ID as received, not HTML escaped. */
    public String messageID; // as received, trimmed only, probably enclosed with <>, not HTML escaped
    /** <p>Error message from parsing, or empty. */
    public String error;
    /** <p>Whether this message is flagged for deletion. */
    public boolean markForDeletion;
    /** <p>Logger. */
    private final Log _log;

    /**
     * <p>Create an empty message placeholder for one UIDL.
     *
     * @param uidl unique ID for this mail
    */
    public Mail(String uidl) {
        this.uidl = uidl;
        subject = "";
        formattedDate = unknown;
        localFormattedDate = unknown;
        sender = "";
        shortSender = unknown;
        shortSubject = "";
        quotedDate = unknown;
        error = "";
        _log = I2PAppContext.getGlobalContext().logManager().getLog(Mail.class);
    }

    /**
     * <p>This may or may not contain the body also.
     * @return if null, nothing has been loaded yet for this UIDL
     */
    public synchronized Buffer getHeader() {return header;}

    /**
     * <p>Record the header bytes fetched from the server.
     *
     * @param rb buffer containing header data
     * @return true if the header was read and the fields parsed out of it; false if the
     *         buffer could not be read or the fields could not be parsed out of it,
     *         which leaves the message with no sender and no subject
     */
    public synchronized boolean setHeader(Buffer rb) {
        try {return setHeader(rb, rb.getInputStream(), true) != null;}
        catch (IOException ioe) { // TODO...
            if (_log.shouldWarn()) {
                _log.warn("Reading the message header for [" + LogHelper.head(uidl) + "] failed\n* Error: " + ioe);
            }
            return false;
        }
    }

    /**
     * <p>Parse and store the message headers.
     *
     * @param rb the fetched header buffer, null to do nothing
     * @param in stream to read the header lines from
     * @param closeIn whether to mark the buffer read-complete when done
     * @return all headers, to pass to MailPart, or null on error
     * @since 0.9.34
     */
    private synchronized String[] setHeader(Buffer rb, InputStream in, boolean closeIn) {
        if (rb == null) {return null;}
        header = rb;
        String[] rv = parseHeaders(in);
        if (closeIn) {rb.readComplete(true);}
        // set a date if we didn't get one in the headers
        if (date == null) {
            long dateLong;
            if (rb instanceof FileBuffer) {dateLong = ((FileBuffer) rb).getFile().lastModified();}
            else {dateLong = I2PAppContext.getGlobalContext().clock().now();}
            setDate(dateLong);
        }
        return rv;
    }

    /**
     * <p>Whether the header has been fetched for this UIDL.
     *
     * @return if false, nothing has been loaded yet for this UIDL
    */
    public synchronized boolean hasHeader() {return header != null;}

    /**
     * <p>This contains the header also.
     * @return may be null
     */
    public synchronized Buffer getBody() {return body;}

    /**
     * <p>Delete the backing file of a body buffer if it is a susimail-new-* temp file.
     * The disk cache files (GzipFileBuffer) are never deleted here.
     * @param rb the buffer whose backing file should be removed when it is a susimail-new-* temp file; any other buffer, and every disk cache file, is left alone
     * @since 0.9.71+
     */
    static void deleteTempBodyFile(Buffer rb) {
        if (rb instanceof FileBuffer) {
            File f = ((FileBuffer) rb).getFile();
            if (f.getParentFile().equals(I2PAppContext.getGlobalContext().getTempDir())) {f.delete();}
        }
    }

    /**
     * <p>Record the body bytes fetched from the server, and parse them into the
     * message's MIME structure. The body is kept only if that parse succeeds: a
     * message this tree cannot read is left as a message with no body, so it is not
     * counted as fetched and understood, and nothing drops the server's copy of it.
     * A message that passes the MIME limits but has more parts, or more nesting,
     * than the parser allows is kept with the parts that did parse, and
     * {@link #structureTruncated()} says the tree is incomplete.
     *
     * @param rb buffer containing body data, null for nothing to record
     */
    public synchronized void setBody(Buffer rb) {
        if (rb == null) {return;}
        // In the common case where we have the body, we only parse the headers once.
        // we always re-set the header, even if it was non-null before, as we have to
        // parse them to find the start of the body
        boolean success = false;
        CountingInputStream in = null;
        try {
            in = new CountingInputStream(rb.getInputStream());
            String[] headerLines = setHeader(rb, in, false);
            // TODO just fail?
            if (headerLines == null) {headerLines = new String[0];}
            MailPart parsed = new MailPart(uidl, new AtomicInteger(), rb, in, in, headerLines);
            rb.readComplete(true);
            // may only be available after reading and calling readComplete()
            size = rb.getLength();
            // Only now is the body kept, and only now is the buffer it was read
            // from replaced. hasBody() is what every caller checks before it drops
            // the server's copy of a message, so a body this tree cannot parse must
            // not look like one that was fetched and understood.
            if (body != rb) {deleteTempBodyFile(body);}
            body = rb;
            part = parsed;
            _structureTruncated = parsed.truncated();
            success = true;
        } catch (IOException de) {_log.error("Decoding the message for [" + LogHelper.head(uidl) + "] failed", de);}
        catch (RuntimeException e) {_log.error("Parsing the message for [" + LogHelper.head(uidl) + "] failed", e);}
        // The MIME limits stop the parser recursing as deep as a crafted message
        // asks, but an overflow is an Error, so catch it here rather than let it
        // take down the thread working through the mailbox.
        catch (StackOverflowError e) {_log.error("Parsing the message for [" + LogHelper.head(uidl) + "] failed -> Parts nested too deep", e);}
        finally {
            if (in != null) {
                try {in.close();}
                catch (IOException ioe) { /* ignored */ }
            }
            rb.readComplete(success);
            if (!success && body != rb) {
                // nothing points at these bytes now, and a temp file nobody reads is
                // a temp file nobody deletes
                deleteTempBodyFile(rb);
            }
        }
    }

    /**
     * <p>Whether the body has been loaded.
     *
     * @return true if body is loaded
     */
    public synchronized boolean hasBody() {return body != null;}

    /**
     * <p>The parsed message part.
     *
     * @return the parsed MailPart, or null
     */
    public synchronized MailPart getPart() {return part;}

    /**
     * <p>Whether the parsed part tree is complete. A message with more MIME parts, or
     * more nesting, than the parser allows keeps what it got through: the body is
     * readable and is not fetched again, but the parts past the cut are only on the
     * server, so the server copy of such a message is not dropped.
     *
     * @return true if a MIME safety limit cut the part tree short
     * @since 0.9.72+
     */
    synchronized boolean structureTruncated() {return _structureTruncated;}

    /**
     * <p>Whether the body has been parsed into a MailPart.
     *
     * @return true if the body has been parsed into a MailPart
     */
    public synchronized boolean hasPart() {return part != null;}

    /**
     * <p>The size the server reported for this message.
     *
     * @return 0 if unknown
    */
    public synchronized long getSize() {return size;}

    /**
     * <p>Record the size the server reported.
     *
     * @param size the message size
    */
    public synchronized void setSize(long size) {
        if (body != null) {return;}
        this.size = size;
    }

    /**
     * <p>Whether this message is identified as spam.
     *
     * @return true if identified as spam
     */
    public synchronized boolean isSpam() {return isSpam;}

    /**
     * <p>Whether this message is new (unread).
     *
     * @return true if mail is new (unread)
     */
    public synchronized boolean isNew() {return isNew;}

    /**
     * <p>Mark this message read or unread.
     *
     * @param isNew the new/unread flag
    */
    public synchronized void setNew(boolean isNew) {this.isNew = isNew;}

    /**
     * <p>Whether the content type suggests an attachment.
     *
     * @return true if the content type suggests an attachment
     */
    public synchronized boolean hasAttachment() {
        // this isn't right but good enough to start
        // if part != null query parts instead?
        return contentType != null &&
            !contentType.contains("text/plain") &&
            !contentType.contains("text/html") &&
            !contentType.contains("multipart/alternative") &&
            !contentType.contains("multipart/related") &&
            !contentType.contains("multipart/signed");
    }

    /**
     * <p>Get the attachment type.
     * @return the attachment type string
     * @since 0.9.62+
     */
    public synchronized String getAttachmentType() {
        if (contentType == null) {return "none";}
        else if (contentType.contains("text/html") || contentType.contains("multipart/alternative")) {return "html";}
        else {return "undefined";}
    }

    /**
     * <p>Check an address for the shape a mail server will accept.
     *
     * @param address E-mail address to be validated
     * @return Is the e-mail address valid?
    */
    public static boolean validateAddress(String address) {
        if (address == null || address.isEmpty()) {return false;}
        address = address.trim();
        if (address.indexOf('\n') != -1 || address.indexOf('\r') != -1) {return false;}

        String[] tokens = DataHelper.split(address, "[ \t]+");
        int addresses = 0;
        for (int i = 0; i < tokens.length; i++) {
            if (PATTERN1.matcher(tokens[i]).matches() || PATTERN2.matcher(tokens[i]).matches()) {addresses++;}
        }
        return addresses > 0;
    }

    /**
     * <p>Remove the characters that let a display name hide or reverse text: the
     * zero-width spaces and joiners, the bidi embeddings, overrides and isolates,
     * the word joiner and invisible operators, and the byte-order mark. A name built
     * as "paypal" plus the right-to-left override plus "leap.com" otherwise renders
     * reversed, and a subject can carry characters that take up no width at all, so
     * what the operator reads is not the string that was sent.
     * <p>
     * Combining diacritical marks are deliberately not in that list. They take up
     * width and they carry the word: text sent in the decomposed form - the usual
     * case from macOS, and what RFC 2231 encoded parameters often arrive as - is a
     * base letter plus its mark, so stripping the range silently rewrites the
     * sender, the subject, the reply header and any draft saved from them. "Cafe"
     * plus U+0301 came in as "Café" and went out as "Cafe". Nothing about a mark
     * hides or reverses what is around it, which is the only thing this filter is
     * for.
     * <p>
     * This is not an escaper - the caller still has to escape the result. It runs
     * before escaping and before any truncation, so an invisible run cannot eat the
     * budget of a name that is about to be shortened for a list row.
     *
     * @param s the mail-supplied text to make displayable, may be null
     * @return s with the invisible and directional formatting characters removed,
     *         or null if it was null
     * @since 0.9.72+
     */
    static String displayable(String s) {
        if (s == null) {return null;}
        int length = s.length();
        StringBuilder buf = new StringBuilder(length);
        for (int i = 0; i < length; i++) {
            char c = s.charAt(i);
            if ((c >= 0x200b && c <= 0x200f) ||   // zero-width space, joiners, LRM, RLM
                (c >= 0x202a && c <= 0x202e) ||   // bidi embeddings and overrides
                (c >= 0x2060 && c <= 0x2064) ||   // word joiner, invisible operators
                (c >= 0x2066 && c <= 0x2069) ||   // bidi isolates
                c == 0xfeff) {                    // byte-order mark
                continue;
            }
            buf.append(c);
        }
        return buf.toString();
    }

    /**
     * <p>Pull the first e-mail address out of a header line.
     *
     * @param address the header text to scan
     * @return the address enclosed in angle brackets, or null
     */
    public static String getAddress(String address) {
        String[] tokens = DataHelper.split(address, "[ \t]+");

        for (int i = 0; i < tokens.length; i++) {
            if (PATTERN1.matcher(tokens[i]).matches()) {return "<" + tokens[i] + ">";}
            if (PATTERN2.matcher(tokens[i]).matches()) {return tokens[i];}
        }
        return null;
    }

    /**
     * <p>A little misnamed. Adds all addresses from the comma-separated
     * line in text to the recipients list.
     *
     * @param recipients collects the addresses parsed from text
     * @param text the comma-separated address line to split and parse
     * @param ok will be returned
     * @return true if ALL e-mail addresses are valid AND the in parameter was true
     */
    public static boolean getRecipientsFromList(ArrayList<String> recipients, String text, boolean ok) {
        if (text != null && !text.isEmpty()) {
            String[] ccs = DataHelper.split(text, ",");
            ok = getRecipientsFromList(recipients, ccs, ok);
        }
        return ok;
    }

    /**
     * <p>A little misnamed. Adds all addresses from the elements
     * in text to the recipients list.
     *
     * @param recipients collects the addresses parsed from text
     * @param ccs the Cc addresses
     * @param ok will be returned
     * @return true if ALL e-mail addresses are valid AND the in parameter was true
     * @since 0.9.35
     */
    public static boolean getRecipientsFromList(ArrayList<String> recipients, String[] ccs, boolean ok) {
        if (ccs != null && ccs.length > 0) {
            for (int i = 0; i < ccs.length; i++) {
                String recipient = ccs[i].trim();
                if (validateAddress(recipient)) {
                    String str = getAddress(recipient);
                    if (str != null && !str.isEmpty()) {recipients.add(str);}
                    else {ok = false;}
                }
                else {ok = false;}
            }
        }
        return ok;
    }

    /**
     * <p>Adds all items from the list
     * to the builder, separated by tabs.
     * This is for SMTP/POP.
     *
     * @param buf receives the formatted addresses
     * @param recipients the addresses to write out, each followed by a comma except the last
     * @param prefix prepended to the addresses
     */
    public static void appendRecipients(StringBuilder buf, ArrayList<String> recipients, String prefix) {
        for (int i = 0; i < recipients.size(); i++) {
            buf.append(prefix);
            prefix ="\t";
            buf.append(recipients.get(i));
            if (i < recipients.size() - 1) {buf.append(',');}
            buf.append("\r\n");
        }
    }

    /**
     * <p>Adds all items from the array
     * to the builder, separated by commas
     * This is for display of a forwarded email.
     *
     * @param out the writer the folded recipient lines are printed to, one println() per 75-character line
     * @param recipients the addresses to write out, separated by commas and folded at 75 characters
     * @param prefix prepended to the addresses, includes trailing ": "
     * @since 0.9.35
     */
    public static void appendRecipients(PrintWriter out, String[] recipients, String prefix) {
        StringBuilder buf = new StringBuilder(120);
        buf.append(prefix);
        for (int i = 0; i < recipients.length; i++) {
            buf.append(recipients[i]);
            if (i < recipients.length - 1) {buf.append(", ");}
            if (buf.length() > 75) {
                out.println(buf);
                buf.setLength(0);
            }
        }
        if (buf.length() > 0) {out.println(buf);}
    }

    /** <p>Formatter for short UTC date display. */
    private static final ThreadLocal<DateFormat> dateFormatter = ThreadLocal.withInitial(
        () -> new SimpleDateFormat("yyyy-MM-dd HH:mm", Locale.US));
    /** <p>Formatter for long date-only tooltips. */
    private static final ThreadLocal<DateFormat> dateOnlyFormatter = ThreadLocal.withInitial(
        () -> new SimpleDateFormat("EEEE dd MMMM, yyyy", Locale.US));
    /** <p>Formatter for short local time zone display. */
    private static final ThreadLocal<DateFormat> localDateFormatter = ThreadLocal.withInitial(() -> {
        DateFormat df = DateFormat.getDateTimeInstance(DateFormat.SHORT, DateFormat.SHORT);
        df.setTimeZone(SystemVersion.getSystemTimeZone());
        return df;
    });
    /** <p>Formatter for medium local time zone display. */
    private static final ThreadLocal<DateFormat> longLocalDateFormatter = ThreadLocal.withInitial(() -> {
        DateFormat df = DateFormat.getDateTimeInstance(DateFormat.MEDIUM, DateFormat.SHORT);
        df.setTimeZone(SystemVersion.getSystemTimeZone());
        return df;
    });

    /**
     * <p>Sets the date from a long value.
     *
     * @param dateLong milliseconds since the epoch, never negative
     * @since 0.9.34 pulled from {@link #parseHeaders(InputStream)}
     */
    private synchronized void setDate(long dateLong) {
        date = new Date(dateLong);
        formattedDate = dateFormatter.get().format(date);
        localFormattedDate = localDateFormatter.get().format(date);
        quotedDate = longLocalDateFormatter.get().format(date);
        dateOnly = dateOnlyFormatter.get().format(date);
    }

    /**
     * <p>Parse the header lines of a message.
     *
     * @param in stream to read the header lines from
     * @return all headers, to pass to MailPart, or null on error
     */
    private String[] parseHeaders(InputStream in) {
        String[] headerLines = null;
        error = "";

        if (header != null) {
            boolean ok = true;
            Encoding html = EncodingFactory.getEncoding("HTML");
            if (html == null) {
                error += "HTML encoder not found.\n";
                ok = false;
            }

            Encoding hl = EncodingFactory.getEncoding("HEADERLINE");

            if (hl == null) {
                error += "Header line encoder not found.\n";
                ok = false;
            }

            if (ok) {
                try {
                    EOFOnMatchInputStream eofin = new EOFOnMatchInputStream(in, HEADER_MATCH);
                    MemoryBuffer decoded = new MemoryBuffer(4096);
                    hl.decode(eofin, decoded);
                    if (!eofin.wasFound() && _log.shouldDebug()) {
                        _log.debug("Message for [" + LogHelper.head(uidl) + "] has no blank line before the body");
                    }
                    // Fixme UTF-8 to bytes to UTF-8
                    headerLines = DataHelper.split(new String(decoded.getContent(), decoded.getOffset(), decoded.getLength(), StandardCharsets.UTF_8), "\r\n");
                    // only do this once
                    if (headersParsed) {return headerLines;}
                    for (int j = 0; j < headerLines.length; j++) {
                        String line = headerLines[j];
                        if (line.isEmpty()) {break;}

                        String hlc = line.toLowerCase(Locale.US);
                        if (hlc.startsWith("from:")) {
                            sender = displayable(line.substring(5).trim());
                            shortSender = sender.replace("\"", "").trim();
                            int lt = shortSender.indexOf('<');
                            if (lt > 0) {shortSender = shortSender.substring(0, lt).trim();}
                            // add missing <> (but thunderbird doesn't...)
                            else if (lt < 0 && shortSender.contains("@")) {shortSender = "<".concat(shortSender).concat(">");}
                            boolean trim = shortSender.length() > 45;
                            if (trim) {shortSender = ServletUtil.truncate(shortSender, 42).trim();}
                            shortSender = html.encode(shortSender);
                            if (trim) {shortSender = shortSender.concat("&hellip;");}  // must be after html encode
                        }
                        else if (hlc.startsWith("date:")) {
                            dateString = line.substring(5).trim();
                            long dateLong = RFC822Date.parse822Date(dateString);
                            if (dateLong > 0) {setDate(dateLong);}
                        }
                        else if (hlc.startsWith("subject:")) {
                            subject = displayable(line.substring(8).trim());
                            shortSubject = subject;
                            boolean trim = subject.length() > 75;
                            if (trim) {shortSubject = ServletUtil.truncate(subject, 72).trim();}
                            shortSubject = html.encode(shortSubject);
                            if (trim) {shortSubject = shortSubject.concat("&hellip;");}  // must be after html encode
                        }
                        else if (hlc.startsWith("reply-to:")) {reply = getAddress(line.substring(9).trim());}
                        else if (hlc.startsWith("to:")) {
                            ArrayList<String> list = new ArrayList<>();
                            getRecipientsFromList(list, line.substring(3).trim(), true);
                            if (list.isEmpty()) { /* ignored */ } // don't set
                            else if (to == null) {to = list.toArray(new String[list.size()]);}
                            else if (cc == null) {cc = list.toArray(new String[list.size()]);}
                            else {
                                for (int i = 0; i < to.length; i++) {list.add(i, to[i]);} // add to the array, shouldn't happen
                                to = list.toArray(new String[list.size()]);
                            }
                        } else if (hlc.startsWith("cc:")) {
                            ArrayList<String> list = new ArrayList<>();
                            getRecipientsFromList(list, line.substring(3).trim(), true);
                            if (list.isEmpty()) { /* ignored */ } // don't set
                            else if (cc == null) {cc = list.toArray(new String[list.size()]);}
                            else {
                                for (int i = 0; i < cc.length; i++) {list.add(i, cc[i]);} // add to the array, shouldn't happen
                                cc = list.toArray(new String[list.size()]);
                            }
                        } else if (hlc.equals("x-spam-flag: yes")) {isSpam = true;} // TODO trust.spam.headers config
                        else if (hlc.startsWith("content-type:")) {
                            // This is duplicated in MailPart but we want to know if we have attachments,
                            // even if we haven't fetched the body
                            contentType = line.substring(13).trim();
                        } else if (hlc.startsWith("message-id:")) {messageID = line.substring(11).trim();}
                        else if (hlc.startsWith("x-uidl:") && !uidl.equals(line.substring(7).trim())) {
                            if (_log.shouldWarn()) {
                                _log.warn("Message id [" + LogHelper.head(uidl) + "] is not the one in the header" +
                                          " -> The body may not load later\n* Header: " + line.substring(7).trim());
                            }
                        }
                    }
                    headersParsed = true;
                }
                catch(Exception e) {
                    error += "Error parsing mail header: " + e.getClass().getName() + '\n';
                    _log.error("Parsing the message header for [" + LogHelper.head(uidl) + "] failed", e);
                }
            }
        }
        return headerLines;
    }

}
