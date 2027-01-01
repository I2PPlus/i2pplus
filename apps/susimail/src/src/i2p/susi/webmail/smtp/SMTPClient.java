/*
 * This file is part of SusiMail project for I2P
 * Created on Nov 9, 2004
 * Copyright (C) 2004-2005 <susi23@mail.i2p>
 * License: GPL2 or later
 */
package i2p.susi.webmail.smtp;

import i2p.susi.util.CommandUtil;
import i2p.susi.util.FilenameUtil;
import i2p.susi.webmail.Attachment;
import i2p.susi.webmail.Messages;
import i2p.susi.webmail.encoding.Encoding;
import i2p.susi.webmail.encoding.EncodingException;
import i2p.susi.webmail.encoding.EncodingFactory;
import java.io.BufferedWriter;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.io.OutputStreamWriter;
import java.io.Writer;
import java.net.Socket;
import java.util.ArrayList;
import java.util.Base64;
import java.util.List;
import net.i2p.I2PAppContext;
import net.i2p.data.DataHelper;
import net.i2p.util.InternalSocket;
import net.i2p.util.Log;

import java.nio.charset.StandardCharsets;
/**
 * <p>SMTP client for sending email through SMTP servers over I2P.
 * Supports command pipelining, attachments, and size limits optimized for I2P.
 * Includes base64 size calculations and 8BITMIME support for efficient I2P mail delivery.
 */
public class SMTPClient {
    /**
     * <p>10.00 MB
     * smtp.postman.i2p as of 2024-06-22.
     * @since 0.9.33
     */
    public static final long DEFAULT_MAX_SIZE = 10485760;

    /**
     * <p>7629902 ~= 7.27 MB
     * Base64 encodes 57 chars to 76 + \r\n on a line.
     * @since 0.9.33
     */
    public static final long BINARY_MAX_SIZE = (long) ((DEFAULT_MAX_SIZE * 57.0d / 78) - 32*1024);

    /**
     * <p>Most lines one reply may have. RFC 5321 puts no ceiling on a multi-line reply,
     * every real reply is a handful of lines, and the whole reply is kept in memory
     * and shown to the user when a command fails.
     */
    static final int MAX_REPLY_LINES = 100;
    /**
     * <p>Most characters one reply line may hold, RFC 5321 sec. 4.2's ceiling of 512
     * including the line's CRLF. A server that ignores it is not sending replies this
     * client can show.
     */
    static final int MAX_REPLY_LINE_CHARS = 512;

    /** <p>Logger for this class. */
    private final Log _log;
    /** <p>Socket connection to the SMTP server. */
    private Socket socket;
    /** <p>Error message from the last failed operation, or empty if none. */
    public String error;
    /** <p>The server's reply to the last command. */
    private String lastResponse;
    /** <p>True if the server accepts pipelined commands. */
    private boolean supportsPipelining;
    /** <p>True if the server accepts 8-bit message bodies. */
    private boolean supports8BitMime;
    /** <p>Largest message the server accepts, in bytes. */
    private long maxSize = DEFAULT_MAX_SIZE;

    /** <p>Creates a client with no error. */
    public SMTPClient() {
        error = "";
        lastResponse = "";
        _log = I2PAppContext.getGlobalContext().logManager().getLog(SMTPClient.class);
    }

    /**
     * <p>Writes a command to the server and waits for its reply.
     * @param cmd the command to write, or null to send nothing
     * @return result code or 0 for failure
     */
    private int sendCmd(String cmd) {return sendCmd(cmd, true);}

    /**
     * <p>Writes a command to the server, optionally without waiting for the reply.
     * @param cmd the command to write, or null to send nothing
     * @param shouldWait if false, don't wait for response, and return 100
     * @return result code or 0 for failure
     * @since 0.9.13
     */
    private int sendCmd(String cmd, boolean shouldWait) {
        return sendCmd(cmd, shouldWait, false);
    }

    /**
     * <p>Writes a command to the server, optionally without waiting for the reply
     * and optionally masked in the debug log.
     * @param cmd the command to write, or null to send nothing
     * @param shouldWait if false, don't wait for response, and return 100
     * @param mask true to mask the command in debug logs (credentials)
     * @return result code or 0 for failure
     * @since 0.9.13
     */
    private int sendCmd(String cmd, boolean shouldWait, boolean mask) {
        if (socket == null) {return 0;}
        try {
            if (cmd != null) {sendCmdNoWait(cmd, mask);}
            if (!shouldWait) {return 100;}
            socket.getOutputStream().flush();
            return getResult();
        } catch (IOException e) {
            error += e + "\n";
            return 0;
        }
    }

    /**
     * <p>Does not flush, wait, or read.
     *
     * @param cmd the command to write, never null
     * @throws IOException if there is no connected socket, or the write fails
     * @since 0.9.13
     */
    private void sendCmdNoWait(String cmd) throws IOException {
        sendCmdNoWait(cmd, false);
    }

    /**
     * <p>Does not flush, wait, or read.
     *
     * @param cmd the command to write, never null
     * @param mask true to mask the command in debug logs (credentials)
     * @throws IOException if there is no connected socket, the command is not a
     *                     single line, or the write fails
     * @since 0.9.13
     */
    private void sendCmdNoWait(String cmd, boolean mask) throws IOException {
        // Checked before anything is written or logged: a control character in a
        // credential ends this command early and the rest of it reaches the
        // server as a command nobody asked for.
        if (!CommandUtil.isSingleLine(cmd)) {
            throw new IOException("Command is not a single line");
        }
        if (_log.shouldDebug()) {
            String logCmd = mask || cmd.startsWith("PASS ") ? "****" : cmd;
            _log.debug("SMTP command -> Command: " + logCmd);
        }
        if (socket == null) {throw new IOException("No socket");}
        OutputStream out = socket.getOutputStream();
        cmd += "\r\n";
        out.write(DataHelper.getASCII(cmd));
    }

    /**
     * <p>The base64 of one AUTH LOGIN argument. RFC 4954 wants it on a single line,
     * and the MIME content-transfer encoder in this package wraps at 76
     * characters, so a credential of 57 bytes or more came back from it split in
     * two: the server read the token as ending early and the remainder as a
     * separate, invalid command, and the login failed.
     *
     * @param credential the user name or password as the login form gave it
     * @return the credential, UTF-8 encoded in base64, on one line
     * @since 0.9.72+
     */
    static String authToken(String credential) {
        return Base64.getEncoder().encodeToString(DataHelper.getUTF8(credential));
    }

    /**
     * <p>Reports what the server's EHLO response allowed, so a reader can tell why
     * a message was refused on size or sent without pipelining. Each capability
     * is answered yes or no rather than left as a bare phrase, and the wire name
     * is kept beside the prose so the line stays greppable.
     *
     * @param pipelining whether the server accepts pipelined commands
     * @param maxSize the message size limit the server reported, in bytes
     * @param eightBitMime whether the server accepts unencoded 8-bit bodies
     * @return the multi-line log message
     * @since 0.9.72+
     */
    static String capsText(boolean pipelining, long maxSize, boolean eightBitMime) {
        return "SMTP server capabilities\n* Pipelining (PIPELINING): " + (pipelining ? "Yes" : "No") +
               " * 8-bit bodies (8BITMIME): " + (eightBitMime ? "Yes" : "No") +
               "\n* Max message size (SIZE): " + DataHelper.formatSize2(maxSize, false) + 'B';
    }

    /**
     * <p>Sends the commands back to back if the server supports pipelining,
     * otherwise one at a time.
     *
     * @param cmds the commands to send in order, never null or empty
     * @return number of successful commands
     * @since 0.9.13
     */
    private int sendCmds(List<SendExpect> cmds) {
        int rv = 0;
        if (supportsPipelining) {
            if (_log.shouldDebug()) _log.debug("SMTP pipelining " + cmds.size() + " commands");
            try {
                for (SendExpect cmd : cmds) {sendCmdNoWait(cmd.send, cmd.sensitive);}
                socket.getOutputStream().flush();
            } catch (IOException ioe) {
                error += ioe + "\n";
                return 0;
            }
            for (SendExpect cmd : cmds) {
                int r = getResult();
                // stop only on EOF
                if (r == 0) {break;}
                if (r == cmd.expect) {rv++;}
            }
        } else {
            for (SendExpect cmd : cmds) {
                int r = sendCmd(cmd.send, true, cmd.sensitive);
                // stop at first error
                if (r != cmd.expect) {break;}
                rv++;
            }
        }
        if (_log.shouldDebug()) {
            _log.debug("SMTP commands answered -> Accepted: " + rv + " * Total commands: " + cmds.size());
        }
        return rv;
    }

    /**
     * <p>The numeric code of the last server reply.
     *
     * @return result code or 0 for failure
     * @since 0.9.13
     */
    private int getResult() {return getFullResult().result;}

    /**
     * <p>Read the complete server reply. A reply is only a reply once its last line has
     * arrived - the code, a space, and the text - so a connection that ends in the
     * middle of a multi-line reply is a failed command, not one the server agreed
     * to. Both the lines and the length of each are bounded, because the whole reply
     * is kept in memory and shown to the user when a command fails.
     *
     * @return result code and string, all lines combined with \r separators,
     * first 3 bytes are the ASCII return code or "000" for failure
     * Result and Result.recv non null
     * @since 0.9.13
     */
    private Result getFullResult() {
        int result = 0;
        StringBuilder fullResponse = new StringBuilder(512);
        boolean complete = false;
        try {
            InputStream in = socket.getInputStream();
            StringBuilder buf = new StringBuilder(128);
            int lines = 1;
            while (DataHelper.readLine(in, buf)) {
                int len = buf.length();
                if (len < 4) {
                    result = 0;
                    break; // huh? no nnn\r?
                }
                if (len > MAX_REPLY_LINE_CHARS) {
                    error += "SMTP reply line too long" +
                             "\n* Characters: " + len + " * Limit: " + MAX_REPLY_LINE_CHARS + '\n';
                    result = 0;
                    break;
                }
                if (result == 0) {
                    try {
                        String r = buf.substring(0, 3);
                        result = Integer.parseInt(r);
                    } catch (NumberFormatException nfe) {break;}
                }
                fullResponse.append(buf.substring(4));
                if (buf.charAt(3) == ' ') {
                    complete = true;
                    break;
                }
                // a continuation line, so the reply is still open and the ceiling on
                // how many there may be is what stops a server that never closes it
                if (++lines > MAX_REPLY_LINES) {
                    error += "SMTP reply too long to hold" +
                             "\n* Lines: " + lines + " * Limit: " + MAX_REPLY_LINES + '\n';
                    result = 0;
                    break;
                }
                buf.setLength(0);
            }
        } catch (IOException e) {
            error += e + "\n";
            result = 0;
        }
        if (!complete && result != 0) {
            error += _t("Server ended the reply before its last line") + '\n';
            result = 0;
        }
        lastResponse = fullResponse.toString();
        return new Result(result, lastResponse);
    }

    /**
     * <p>Sends one message to an SMTP server, authenticating first when a user name is given.
     * Any failure is appended to the error field rather than thrown.
     * @param host the SMTP server to connect to
     * @param port the SMTP server port to connect to
     * @param user the AUTH LOGIN user name, base64-encoded on the wire
     * @param pass the AUTH LOGIN password, base64-encoded on the wire
     * @param sender the envelope sender, sent as MAIL FROM
     * @param recipients the envelope recipients, sent as one RCPT TO each
     * @param body headers and body, without the attachments
     * @param attachments may be null
     * @param boundary non-null if attachments is non-null
     * @return true if the server accepted the message, false if any step failed
     */
    public boolean sendMail(String host, int port, String user, String pass, String sender,
                            List<String> recipients, StringBuilder body,
                            List<Attachment> attachments, String boundary) {
        boolean mailSent = false;
        boolean ok = true;
        Writer out = null;

        try {socket = InternalSocket.getSocket(host, port);}
        catch (IOException e) {
            error += _t("Cannot connect") + " (" + host + ':' + port + ") : " + e.getMessage() + '\n';
            ok = false;
        }
        try {
            // SMTP ref: RFC 821
            // Pipelining ref: RFC 2920
            // AUTH ref: RFC 4954
            if (ok) {
                socket.setSoTimeout(120*1000);
                int result = sendCmd(null);
                if (result != 220) {
                    error += _t("Error sending mail") + '\n';
                    if (result != 0) {error += _t("Server refused connection") + " (" + result + ")\n";}
                    else {error += _t("Cannot connect") + " (" + host + ':' + port + ")\n";}
                    ok = false;
                }
            }
            if (ok) {
                sendCmdNoWait("EHLO localhost");
                socket.getOutputStream().flush();
                socket.setSoTimeout(60*1000);
                Result r = getFullResult();
                if (r.result == 250) {
                    String[] caps = DataHelper.split(r.recv, "\r");
                    for (String c : caps) {
                        if (c.equals("PIPELINING")) {
                            supportsPipelining = true;
                        } else if (c.startsWith("SIZE ")) {
                            try {
                                maxSize = Long.parseLong(c.substring(5));
                            } catch (NumberFormatException nfe) { /* ignored */ }
                        } else if (c.equals("8BITMIME")) {
                            supports8BitMime = true;
                        }
                    }
                    if (_log.shouldDebug()) _log.debug(capsText(supportsPipelining, maxSize, supports8BitMime));
                } else {
                    error += _t("Server refused connection") + " (" + r +  ")\n";
                    ok = false;
                }
            }
            if (ok && maxSize < DEFAULT_MAX_SIZE) {
                if (_log.shouldDebug()) {
                    _log.debug("Server reported a smaller limit of " + DataHelper.formatSize2(maxSize, false) + 'B' +
                               " -> Recalculating the message size");
                }
                // recalculate whether we'll fit
                // copied from WebMail
                long total = body.length();
                if (attachments != null && !attachments.isEmpty()) {
                    for (Attachment a : attachments) {total += a.getSize();}
                }
                long binaryMax = (long) ((maxSize * 57.0d / 78) - 32*1024);
                if (total > binaryMax) {
                    ok = false;
                    error += _t("Email is too large, max is {0}", DataHelper.formatSize2(binaryMax, false) + 'B') + '\n';
                }
            }
            if (ok) {
                // RFC 4954 says AUTH must be the last command, but let's assume
                // that means last but for its own base64 user and password
                List<SendExpect> cmds = new ArrayList<>();
                cmds.add(new SendExpect("AUTH LOGIN", 334));
                cmds.add(new SendExpect(authToken(user), 334, true));
                cmds.add(new SendExpect(authToken(pass), 235, true));
                if (sendCmds(cmds) != 3) {
                    error += _t("Login failed") + '\n';
                    ok = false;
                }
            }
            if (ok) {
                List<SendExpect> cmds = new ArrayList<>();
                cmds.add(new SendExpect("MAIL FROM: " + sender, 250));
                for (String r : recipients) {cmds.add(new SendExpect("RCPT TO: " + r, 250));}
                cmds.add(new SendExpect("DATA", 354));
                if (sendCmds(cmds) != cmds.size()) {
                    // TODO which recipient?
                    error += _t("Mail rejected") + '\n';
                    ok = false;
                }
            }
            if (ok) {
                // in-memory replace, no copies
                DataHelper.replace(body, "\r\n.\r\n", "\r\n..\r\n");
                // Do it this way so we don't double the memory
                out = new BufferedWriter(new OutputStreamWriter(socket.getOutputStream(), StandardCharsets.UTF_8));
                writeMail(out, body, attachments, boundary);
                out.write("\r\n.\r\n");
                out.flush();
                int result = sendCmd(null);
                if (result == 250) {mailSent = true;}
                else {
                    error += _t("Error sending mail") + " (" + result +  ")\n";
                    if (_log.shouldWarn())
                        _log.warn("The SMTP server did not accept the message -> Reply code: " + result);
                }
            }
        } catch (IOException e) {
            _log.error("Sending the message over SMTP failed -> Error: " + e.getLocalizedMessage(), e);
            error += _t("Error sending mail") + ": " + e.getMessage() + '\n';
        }
        if (!mailSent && !lastResponse.isEmpty()) {
            String[] lines = DataHelper.split(lastResponse, "\r");
            StringBuilder errorBuf = new StringBuilder(error);
            for (int i = 0; i < lines.length; i++) {errorBuf.append(lines[i]).append('\n');}
            error = errorBuf.toString();
        }
        sendCmd("QUIT", false);
        if (socket != null) {
            try {socket.close();}
            catch (IOException e1) { /* ignored */ }
            if (out != null) {
                try {out.close();}
                catch (IOException ioe) { /* ignored */ }
            }
        }
        return mailSent;
    }

    /**
     * <p>Caller must close out.
     *
     * @param out the writer that receives the message, left open for the caller
     * @param body headers and body, without the attachments
     * @param attachments may be null
     * @param boundary non-null if attachments is non-null
     * @throws IOException if the socket write or the attachment encoding fails
     */
    public static void writeMail(Writer out, StringBuilder body,
                                 List<Attachment> attachments, String boundary) throws IOException {
        out.write(body.toString());
        // moved from WebMail so we don't bring the attachments into memory
        // Also TODO use the 250 service extension responses to pick the best encoding
        // and check the max total size
        if (attachments != null && !attachments.isEmpty()) {
            for (Attachment attachment : attachments) {
                String encodeTo = attachment.getTransferEncoding();
                Encoding encoding = EncodingFactory.getEncoding(encodeTo);
                if (encoding == null) {throw new EncodingException(_t("No Encoding found for {0}", encodeTo));}
                // ref: https://blog.nodemailer.com/2017/01/27/the-mess-that-is-attachment-filenames/
                // ref: RFC 2231
                // split Content-Disposition into 3 lines to maximize room
                // TODO filename*0* for long names...
                String name = attachment.getFileName();
                String name2 = FilenameUtil.sanitizeFilename(name);
                String name3 = FilenameUtil.encodeFilenameRFC5987(name);
                out.write("\r\n--" + boundary +
                          "\r\nContent-type: " + attachment.getContentType() +
                          "\r\nContent-Disposition: attachment;\r\n\tfilename=\"" + name2 +
                          "\";\r\n\tfilename*=" + name3 +
                          "\r\nContent-Transfer-Encoding: " + attachment.getTransferEncoding() +
                          "\r\n\r\n");
                InputStream in = null;
                try {
                    in = attachment.getData();
                     encoding.encode(in, out);
                } finally {
                    if (in != null) {
                        try {in.close();}
                        catch (IOException ioe) { /* ignored */ }
                    }
                }
            }
            out.write("\r\n--" + boundary + "--\r\n");
        }
    }

    /**
     * <p>A command to send and a result code to expect.
     * @since 0.9.13
     */
    private static class SendExpect {
        /**
         * <p>The SMTP command to write, without its trailing CRLF.
         */
        public final String send;
        /**
         * <p>The reply code the server is expected to answer with.
         */
        public final int expect;
        /**
         * <p>True if the command carries credentials, so it is masked in debug logs.
         */
        public final boolean sensitive;

        /**
         * <p>Creates a command not carrying credentials.
         *
         * @param s the SMTP command to write
         * @param e the reply code the server is expected to answer with
         */
        public SendExpect(String s, int e) {
            this(s, e, false);
        }

        /**
         * <p>Creates a command, optionally marked as carrying credentials.
         *
         * @param s the SMTP command to write
         * @param e the reply code the server is expected to answer with
         * @param sen true if the command contains credentials to mask in debug logs
         */
        public SendExpect(String s, int e, boolean sen) {
            send = s;
            expect = e;
            sensitive = sen;
        }
    }

    /**
     * <p>A result string and code.
     * @since 0.9.13
     */
    private static class Result {
        /**
         * <p>The three-digit reply code parsed from the server's response, or 0 on error.
         */
        public final int result;
        /**
         * <p>The full server response, with any multi-line folding removed.
         */
        public final String recv;

        /**
         * <p>Creates a reply with its code and text.
         *
         * @param r the three-digit reply code, or 0 on error
         * @param t the reply text, non-null
         */
        public Result(int r, String t) {
            result = r;
            recv = t;
        }

        /**
         * <p>Reply code and text for log messages.
         *
         * @since 0.9.33
         */
        @Override
        public String toString() {
            StringBuilder buf = new StringBuilder();
            buf.append(result);
            if (!recv.isEmpty()) {buf.append(' ').append(recv);}
            return buf.toString();
        }
    }

    /**
     * <p>Looks up a localized string in the message bundle.
     *
     * @param s the English text used as the lookup key
     * @return the translation for the current language, or s itself when untranslated
     */
    private static String _t(String s) {return Messages.getString(s);}

    /**
     * <p>Looks up a localized string in the message bundle, substituting one parameter.
     *
     * @param s the English text used as the lookup key, with {0} where the value goes
     * @param o substituted for {0} in the message
     * @return the translation for the current language, or s itself when untranslated
     */
    private static String _t(String s, Object o) {return Messages.getString(s, o);}

}
