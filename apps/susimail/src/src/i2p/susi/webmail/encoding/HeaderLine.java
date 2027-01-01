// License: GPLv2+. See docs/LICENSES.md
package i2p.susi.webmail.encoding;

import i2p.susi.util.Buffer;
import i2p.susi.util.HexTable;
import i2p.susi.util.MemoryBuffer;
import i2p.susi.util.ReadBuffer;
import java.io.EOFException;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.util.Locale;
import net.i2p.data.DataHelper;

import java.nio.charset.StandardCharsets;
/**
 * <p>References for the RFC 2047 encoded-word rules this class implements.
 * <ul>
 * <li>http://en.wikipedia.org/wiki/MIME#Encoded-Word</li>
 * <li>http://tools.ietf.org/html/rfc2047</li>
 * <li>https://jeffreystedfast.blogspot.com/2013/09/time-for-rant-on-mime-parsers.html</li>
 * <li>https://jeffreystedfast.blogspot.com/2013/08/why-decoding-rfc2047-encoded-headers-is.html</li>
 * </ul>
 */
public class HeaderLine extends Encoding {
    /**
     * <p>Constructor. A header line is decoded from the raw header text handed to
     * each call, so a bare instance is ready to use.
     */
    public HeaderLine() {}

    /**
     * <p>Identifier this encoding is registered under, returned by {@link #getName()}.
     */
    public static final String NAME = "HEADERLINE";

    /**
     * <p>The header's name.
     *
     * @return the constant {@link #NAME}, "HEADERLINE"
     */
    @Override
    public String getName() {
        return NAME;
    }

    /**
     * <p>This will split multibyte chars across lines,
     * see 4th ref above.
     *
     * @throws UnsupportedOperationException always, since this byte[] overload is not implemented; use encode(String)
     */
    public String encode(byte[] in) throws EncodingException {
        throw new UnsupportedOperationException("use encode(String)");
    }

    /**
     * <p>Whether the char is header whitespace.
     *
     * @param c the character to test
     * @return true for space and tab only
     * @since 0.9.33
     */
    private static boolean isWhiteSpace(char c) {
        return c == ' ' || c == '\t';
    }

    /**
     * <p>Whether the char is a control or non-ASCII character.
     *
     * @param c the character to test
     * @return true for control characters below 32 except space and tab, and
     *         for characters 127 and above
     * @since 0.9.33
     */
    private static boolean isControlOrMultiByte(char c) {
        return (c < 32 && !isWhiteSpace(c)) || c >= 127;
    }

    /**
     * <p>Whether the char is an RFC 2047 special.
     *
     * @param c the character to test
     * @return true for one of ! * + - / = _
     * @since 0.9.33
     */
    private static boolean isPSpecial(char c) {
        return c == '!' || c == '*' || c == '+' || c == '-' ||
               c == '/' || c == '=' || c == '_';
    }

    /**
     * <p>Whether the char is safe unencoded in an encoded-word.
     *
     * @param c the character to test
     * @return true for letters, digits and the RFC 2047 specials
     * @since 0.9.33
     */
    private static boolean isPSafe(char c) {
        return (c >= '0' && c <= '9') ||
               (c >= 'a' && c <= 'z') ||
               (c >= 'A' && c <= 'Z') ||
               isPSpecial(c);
    }

    /**
     * <p>Encode a single header line ONLY. Do NOT include the \r\n.
     * Returns a string of one or more lines including the trailing \r\n.
     * Field-name will not be encoded, must be less than 62 chars.
     *
     * The fieldBody is treated as "unstructured text",
     * which is suitable only for the field names "Subject" and "Comments".
     * We do NOT tokenize into structured fields.
     *
     * To make things easy, we either encode the whole field body as RFC 2047,
     * or don't encode at all. If it's too long for a single line, we
     * encode it, even if we didn't otherwise have to.
     * We don't do quoted-string.
     *
     * This will not split multibyte chars, including supplementary chars,
     * across lines.
     *
     * @param str must start with "field-name: ", must have non-whitespace after that
     */
    @Override
    public String encode(String str) throws EncodingException {
        // TODO this will not work for quoting structured text
        // such as recipient names on the "To" and "Cc" lines.
        str = str.trim();
        int l = str.indexOf(": ");
        if (l <= 0 || l >= 64)
            throw new EncodingException("Bad field-name: " + str);
        l += 2;
        boolean quote = false;
        if (str.length() > 76) {
            quote = true;
        } else {
            for (int i = l; i < str.length(); i++) {
                char c = str.charAt(i);
                if (isControlOrMultiByte(c) || isPSpecial(c)) {
                    quote = true;
                    break;
                }
            }
        }
        if (!quote)
            return str + "\r\n";
        // Output encoded.
        StringBuilder out = new StringBuilder();
        out.append(str.substring(0, l));
        int start = l;
        StringBuilder qc = new StringBuilder(16);
        for (int i = start; i < str.length(); i++) {
            // use codePointAt(), not charAt(), so supplementary chars work
            char c = str.charAt(i);
            // put the encoded char in the temp buffer
            qc.setLength(0);
            if (c <= 127) {
                // single byte char
                if (c == ' ') {
                    qc.append('_');
                } else if (isPSafe(c) && c != '_' && c != '?') {
                    qc.append(c);
                } else {
                    qc.append(HexTable.table[c]);
                }
            } else {
                // multi-byte char, possibly supplementary
                byte[] utf;
                if (Character.isHighSurrogate(c) && i < str.length() - 1) {
                    // use substring() to get the whole thing if multi-char
                    utf = DataHelper.getUTF8(str.substring(i, i + 2));
                    // increment i below after start test
                } else {
                    utf = DataHelper.getUTF8(String.valueOf(c));
                }
                for (int j = 0; j < utf.length; j++) {
                    int b = utf[j] & 0xff;
                    qc.append(HexTable.table[b]);
                }
            }
            // now see if we have room
            if (i == start) {
                out.append("=?utf-8?Q?");
                l += 10;
            } else {
                // subsequent chars
                if (l + 2 + qc.length() > 76) {
                    out.append("?=\r\n\t=?utf-8?Q?");
                    l = 11;
                }
            }
            if (Character.isHighSurrogate(c) && i < str.length() - 1)
                i++;
            out.append(qc);
            l += qc.length();
        }
        out.append("?=\r\n");
        return out.toString();
    }

    /**
     * <p>Largest encoded-word the decoder accepts. It could be 75 for
     * quoted-printable only, but base64 words are longer.
     */
    private static final int DECODE_MAX = 256;

    /**
     * <p>Describes a malformed encoded-word: what was wrong with it and what the
     * decoder did about it. The header text is not quoted back, since it is
     * what the reader is trying to fix, and a hex dump of the bytes would run
     * to many lines for a per-header message.
     *
     * @param situation what was wrong with the encoded-word
     * @param action what the decoder did about it
     * @return the log message
     * @since 0.9.72+
     */
    static String malformedText(String situation, String action) {
        return "Encoded-word is malformed -> " + situation + " * Action: " + action;
    }

    /**
     * <p>Decode all the header lines, up through \r\n\r\n,
     * and puts them in the ReadBuffer, including the \r\n\r\n.
     */
    public void decode(InputStream in, Buffer bout) throws IOException {
        OutputStream out = bout.getOutputStream();
        boolean linebreak = false;
        boolean lastCharWasQuoted = false;
        byte[] encodedWord = null;
        // we support one char of pushback,
        // to catch some simple malformed input
        int pushbackChar = 0;
        boolean hasPushback = false;
        while (true) {
            int c;
        if (hasPushback) {
            c = pushbackChar;
            hasPushback = false;
        } else {
                c = in.read();
                if (c < 0)
                    break;
            }
            if( c == '=' ) {
                // An encoded-word should be 75 chars max including the delimiters, and must be on a single line
                // Store the full encoded word, including =? through ?=, in the buffer
                // Sadly, base64 can be a lot longer
                if (encodedWord == null)
                    encodedWord = new byte[DECODE_MAX];
                int offset = 0;
                int f1 = 0;
                int f2 = 0;
                int f3 = 0;
                int f4 = 0;
                encodedWord[offset++] = (byte) c;
                // Read until we have 4 '?', stored in encodedWord positions f1, f2, f3, f4,
                // plus one char after the 4th '?', which should be '='
                // We make a small attempt to pushback one char if it's not what we expect,
                // but for the most part it gets thrown out, as RFC 2047 allows
                for (; offset < DECODE_MAX; offset++) {
                    c = in.read();
                    if (c == '?') {
                        if (f1 == 0)
                            f1 = offset;
                        else if (f2 == 0)
                            f2 = offset;
                        else if (f3 == 0)
                            f3 = offset;
                        else if (f4 == 0)
                            f4 = offset;
                    } else if (c == -1) {
                        break;
                    } else if (c == '\r' || c == '\n') {
                        pushbackChar = c;
                        hasPushback = true;
                        break;
                    } else if (offset == 1) {
                        // no '?' after '='
                        out.write('=');
                        pushbackChar = c;
                        hasPushback = true;
                        break;
                    }
                    encodedWord[offset] = (byte) c;
                    // store one past the 4th '?', presumably the '='
                    if (f4 > 0 && offset >= f4 + 1) {
                        if (c == '=') {
                            offset++;
                        } else {
                            pushbackChar = c;
                            hasPushback = true;
                        }
                        break;
                    }
                }
                if (f4 == 0) {
                    // at most 1 byte is pushed back
                    if (f1 == 0) {
                        // This is normal
                        continue;
                    } else if (f2 == 0) {
                        // =? but no more ?
                        // output what we buffered
                        if (_log.shouldDebug()) _log.debug(malformedText("no closing question mark", "Output the buffered text as-is"));
                        for (int i = 0; i < offset; i++) {
                            out.write(encodedWord[i] & 0xff);
                        }
                        continue;
                    } else if (f3 == 0) {
                        // discard what we buffered
                        if (_log.shouldDebug()) _log.debug(malformedText("no encoding terminator", "Discarded the buffered text"));
                        continue;
                    } else {
                        // probably just too long, but could be end of line without the "?=".
                        // synthesize a 4th '?' in an attempt to output
                        // something, probably with some trailing garbage
                        if (_log.shouldDebug()) _log.debug(malformedText("no encoded-word terminator", "Decoded what could be read"));
                        f4 = offset + 1;
                        // keep going and output what we have
                    }
                }
                /*
                 * 4th question mark found, we are complete, so lets start
                 */
                String enc = (encodedWord[f2+1] == 'Q' || encodedWord[f2+1] == 'q') ?
                             "quoted-printable" :
                             ((encodedWord[f2+1] == 'B' || encodedWord[f2+1] == 'b') ?
                              "base64" :
                              null);
                if (enc != null) {
                    Encoding e = EncodingFactory.getEncoding( enc );
                    if( e != null ) {
                        try {
                            ReadBuffer tmpIn = new ReadBuffer(encodedWord, f3 + 1, f4 - f3 - 1);
                            // decoded won't be longer than encoded
                            MemoryBuffer tmp = new MemoryBuffer(f4 - f3 - 1);
                            try {
                                e.decode(tmpIn, tmp);
                            } catch (EOFException eof) {
                                // probably Base64 exceeded DECODE_MAX
                                // Keep going and output what we got, if any
                                if (_log.shouldDebug()) {
                                    _log.debug(malformedText("the encoded data ended early", "Output what was decoded") +
                                        " * Encoding: " + enc);
                                }
                            }
                            tmp.writeComplete(true);
                            // get charset
                            String charset = new String(encodedWord, f1 + 1, f2 - f1 - 1, StandardCharsets.ISO_8859_1);
                            String clc = charset.toLowerCase(Locale.US);
                            if (clc.equals("utf-8") || clc.equals("utf8")) {
                                // FIXME could be more efficient?
                                InputStream tis = tmp.getInputStream();
                                if (enc.equals("quoted-printable")) {
                                    int d;
                                    while ((d = tis.read()) != -1) {
                                        out.write(d == '_' ? 32 : d);
                                    }
                                } else {
                                    DataHelper.copy(tis, out);
                                }
                            } else {
                                // FIXME could be more efficient?
                                // decode string
                                String decoded = new String(tmp.getContent(), tmp.getOffset(), tmp.getLength(), charset);
                                // encode string
                                byte[] utf8 = DataHelper.getUTF8(decoded);
                                if (enc.equals("quoted-printable")) {
                                    for (int j = 0; j < utf8.length; j++) {
                                        byte d = utf8[j];
                                        out.write(d == '_' ? 32 : d);
                                    }
                                } else {
                                    out.write(utf8);
                                }
                            }
                            lastCharWasQuoted = true;
                            continue;
                        } catch (IOException e1) {
                            _log.error("Decoding the encoded-word failed -> Encoding: " + enc + " * Error: " + DataHelper.messageOf(e1));
                        } catch (RuntimeException e1) {
                            _log.error("Decoding the encoded-word failed -> Encoding: " + enc, e1);
                        }
                    } else {
                        // can't happen
                        if (_log.shouldDebug()) _log.debug("Encoded-word decoder not found -> Encoding: " + enc);
                    }  // e != null
                } else {
                    if (_log.shouldDebug()) _log.debug("Encoded-word encoding unknown -> Found: " + (char) encodedWord[f2+1]);
                }  // enc != null
            }  // c == '='
            else if( c == '\r' ) {
                if ((c = in.read()) == '\n' ) {
                    /*
                     * delay linebreak in case of long line
                     */
                    linebreak = true;
                } else {
                    // pushback?
                    if (_log.shouldDebug()) _log.debug("Header line fold is not a line feed -> Found: " + (char) c);
                }
            }
            // swallow whitespace here if lastCharWasQuoted
            if( linebreak ) {
                linebreak = false;
                for (int i = 0; ; i++) {
                    c = in.read();
                    if (c == -1)
                        break;
                    if (c != ' ' && c != '\t') {
                        if (i == 0) {
                            /*
                             * new line does not start with whitespace, so its not a new part of a
                             * long line
                             */
                            out.write('\r');
                            out.write('\n');
                            if (c == '\r') {
                                linebreak = true;
                                in.read();    //  \n
                                break;
                            }
                        } else {
                            // treat all preceding whitespace as a single one
                            if (!lastCharWasQuoted)
                                out.write(' ');
                        }
                        pushbackChar = c;
                        hasPushback = true;
                        break;
                    }
                    /*
                     * skip whitespace
                     */
                }
                // if \r\n\r\n, we are done
                if (linebreak)
                    break;
            } else {
                /*
                 * print out everything else literally
                 */
                out.write(c);
                lastCharWasQuoted = false;
            }
    }  // while true
    if( linebreak ) {
        out.write('\r');
        out.write('\n');
    }
    bout.writeComplete(true);
}
}
