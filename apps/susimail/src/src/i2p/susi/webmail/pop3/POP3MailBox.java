/*
 * This file is part of SusiMail project for I2P
 * Created on Nov 4, 2004
 * Copyright (C) 2004-2005 <susi23@mail.i2p>
 * License: GPL2 or later
 */
package i2p.susi.webmail.pop3;

import i2p.susi.util.Buffer;
import i2p.susi.util.Config;
import i2p.susi.util.CommandUtil;
import i2p.susi.util.LogHelper;
import i2p.susi.util.MemoryBuffer;
import i2p.susi.webmail.Messages;
import i2p.susi.webmail.NewMailListener;
import i2p.susi.webmail.WebMail;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.Socket;
import java.net.SocketTimeoutException;
import java.util.ArrayList;
import java.util.Collection;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.concurrent.atomic.AtomicLong;
import net.i2p.I2PAppContext;
import net.i2p.data.DataHelper;
import net.i2p.util.I2PAppThread;
import net.i2p.util.InternalSocket;
import net.i2p.util.Log;

/**
 * <p>POP3 client for retrieving email from POP3 servers over I2P.
 * Supports standard POP3 commands, background checking, and delayed deletion.
 * Optimized for high-latency I2P connections with pipelining and idle timeout management.
 */
public class POP3MailBox implements NewMailListener {

    /**
     * <p>Most bytes one message body may be. The body is written to a file, so an
     * unbounded reply costs disk rather than heap, and the cost of not bounding it
     * is a full disk. This is well above the largest message the SMTP client will
     * accept, so a real message is never refused for being too big.
     */
    public static final int MAX_BODY_BYTES = 16 * 1024 * 1024;
    /**
     * <p>Most lines one UIDL or LIST reply may have. Each line becomes a String held
     * in memory for the life of the session, and a mailbox with more messages than
     * this cannot be shown in the webmail anyway.
     */
    static final int MAX_LIST_LINES = 50000;
    /** <p>Most characters all the lines of one UIDL or LIST reply may hold together. */
    static final int MAX_LIST_CHARS = 8 * 1024 * 1024;
    /**
     * <p>Longest UIDL the server may give a message. RFC 1939 allows 70 printable
     * characters, and the value is used in the cache filename and in the URL that
     * addresses the message, so a longer one is not merely untidy.
     */
    static final int MAX_UIDL_LENGTH = 70;
    /** <p>How long a multi-line reply may take to finish, in milliseconds. */
    private static final long LIST_TIMEOUT = 120 * 1000L;

    /** <p>The mail server host. */
    private final String host;
    /** <p>The login user name. */
    private final String user;
    /** <p>The login password. */
    private final String pass;
    /** <p>Logger for the mailbox. */
    private final Log _log;
    /** <p>Last line received from the server. */
    private String lastLine;
    /** <p>Last error line received, null if none. */
    private String lastError;
    /** <p>The mail server port. */
    private final int port;
    /** <p>Messages the server reported. */
    private int mails;
    /** <p>True while connected to the server. */
    private boolean connected;
    /** <p>True once the server capabilities are known. */
    private boolean gotCAPA;
    /** <p>True if the server supports pipelining. */
    private boolean supportsPipelining;
    /** <p>True if the server supports the TOP command. */
    private boolean supportsTOP;
    /** <p>True if the server supports the UIDL command. */
    private boolean supportsUIDL;

    /** <p>ID to size. */
    private final HashMap<Integer, Integer> sizes;
    /** <p>UIDL to ID. */
    private final HashMap<String, Integer> uidlToID;

    /** <p>The connection to the server, null while closed. */
    private Socket socket;
    /** <p>When a webmail request last used the mailbox. */
    private final AtomicLong lastActive;
    /** <p>When the mailbox was last checked for new mail. */
    private final AtomicLong lastChecked;

    /** <p>Lock for the mailbox operations. */
    private final Object synchronizer;
    /** <p>Deletes the mailbox when it goes idle. */
    private final DelayedDeleter delayedDeleter;
    /** <p>Checker polling for new mail in the background. */
    private BackgroundChecker backgroundChecker;
    /** <p>Timer closing the connection when idle. */
    private IdleCloser idleCloser;
    /** <p>Listener notified of new mail, may be null. */
    private volatile NewMailListener newMailListener;

    /**
     * <p>Does not connect. Caller must call {@link #connectToServer} if desired.
     *
     * @param host hostname of the POP3 server to connect to
     * @param port TCP port of the POP3 server
     * @param user account name to log in with
     * @param pass password for the account, sent in plaintext unless TLS is used
     */
    public POP3MailBox(String host, int port, String user, String pass) {
        _log = I2PAppContext.getGlobalContext().logManager().getLog(POP3MailBox.class);
        this.host = host;
        this.port = port;
        this.user = user;
        this.pass = pass;
        uidlToID = new HashMap<>();
        sizes = new HashMap<>();
        synchronizer = new Object();
        lastLine = _t("No response from server");
        lastActive = new AtomicLong(System.currentTimeMillis());
        lastChecked = new AtomicLong();
        delayedDeleter = new DelayedDeleter(this);
    }

    /**
     * <p>Fetch the header. Does not cache.
     *
     * @param uidl the server-side unique message id to retrieve the header of
     * @return Byte buffer containing header data or null
     */
    public Buffer getHeader(String uidl) {
        synchronized(synchronizer) {
            try {checkConnection();} // we must be connected to know the UIDL to ID mapping
            catch (IOException ioe) {
                if (_log.shouldWarn())
                    _log.warn("Fetching the header for [" + LogHelper.head(uidl) + "] failed -> No POP3 connection" +
                              "\n* Error: " + ioe);
                return null;
            }
            int id = getIDfromUIDL(uidl);
            if (id < 0) {return null;}
            return getHeader(id);
        }
    }

    /**
     * <p>Retrieves header from pop3 server (with TOP command and RETR as fallback)
     * Caller must sync.
     *
     * @param id the 1-based message number from 1 to the mailbox size;
     * out of range sets lastError
     * @return Byte buffer containing header data or null
     */
    private Buffer getHeader(int id) {
        Buffer header = null;
        if (id >= 1 && id <= mails) {
            // sendCmdN closes and nulls the socket when a command fails, so the
            // second attempt must not assume it is still there
            if (socket != null) {
                try {socket.setSoTimeout(120*1000);}
                catch (IOException ioe) { /* ignored */ }
            }
            header = sendCmdN("TOP " + id + " 0", new MemoryBuffer(1024)); // try 'TOP n 0' command
            if (header == null) {header = sendCmdN("RETR " + id, new MemoryBuffer(2048));} // try 'RETR n' command
            if (socket != null) {
                try {socket.setSoTimeout(300*1000);}
                catch (IOException ioe) { /* ignored */ }
            }
        } else {lastError = "Message id out of range.";}
        return header;
    }

    /**
     * <p>Fetch the body. Does not cache.
     *
     * @param uidl the server-side unique message id to retrieve the body of
     * @param buffer the buffer the body data is read into
     * @return the buffer containing body data or null
     */
    public Buffer getBody(String uidl, Buffer buffer) {
        synchronized(synchronizer) {
            try {checkConnection();} // we must be connected to know the UIDL to ID mapping
            catch (IOException ioe) {
                if (_log.shouldWarn())
                    _log.warn("Fetching the body for [" + LogHelper.head(uidl) + "] failed -> No POP3 connection" +
                              "\n* Error: " + ioe);
                return null;
            }
            int id = getIDfromUIDL(uidl);
            if (id < 0) {return null;}
            return getBody(id, buffer);
        }
    }

    /**
     * <p>Fetch headers and/or bodies. Does not cache.
     * ReadBuffer objects are inserted into the requests.
     * No total time limit.
     *
     * @param requests one FetchRequest per message, each holding the ReadBuffer to fill
     * @since 0.9.13
     */
    public void getBodies(Collection<FetchRequest> requests) {
        List<SendRecv> srs = new ArrayList<>(requests.size());
        synchronized(synchronizer) {
            try {checkConnection();} // we must be connected to know the UIDL to ID mapping
            catch (IOException ioe) {
                if (_log.shouldWarn())
                    _log.warn("Fetching " + requests.size() + " bodies failed -> No POP3 connection\n* Error: " + ioe);
                return;
            }
            for (FetchRequest fr : requests) {
                int id = getIDfromUIDL(fr.getUIDL());
                if (id < 0) {continue;}
                SendRecv sr;
                if (fr.getHeaderOnly() && supportsTOP) {sr = new SendRecv("TOP " + id + " 0", fr.getBuffer());}
                else {
                    fr.setHeaderOnly(false);
                    sr = new SendRecv("RETR " + id, fr.getBuffer());
                }
                sr.savedObject = fr;
                srs.add(sr);
            }
            if (srs.isEmpty()) {return;}
            try {sendCmds(srs);}
            catch (IOException ioe) {
                if (_log.shouldWarn())
                    _log.warn("Fetching message bodies failed -> Reconnecting\n* Error: " + ioe);
                if (socket != null) {
                    try {socket.close();}
                    catch (IOException e) { /* ignored */ }
                    socket = null;
                    connected = false;
                }
                // todo maybe
            }
        }
        for (SendRecv sr : srs) {
            FetchRequest fr = (FetchRequest) sr.savedObject;
            fr.setSuccess(sr.result);
        }
    }

    /**
     * <p>Retrieve message body from pop3 server (via RETR command)
     * Caller must sync.
     *
     * @param id the 1-based message number from 1 to the mailbox size;
     * out of range sets lastError
     * @param buffer where the retrieved body lines are written, left untouched when the id is
     *               out of range
     * @return the buffer containing body data or null
     */
    private Buffer getBody(int id, Buffer buffer) {
        Buffer body = null;
        if (id >= 1 && id <= mails) {
            try {
                // sendCmdN closes and nulls the socket when a command fails, so the
                // caller may reach here without one
                if (socket != null) {
                    try { socket.setSoTimeout(120*1000); } catch (IOException ioe) { /* ignored */ }
                }
                body = sendCmdN("RETR " + id, buffer);
                if (socket != null) try { socket.setSoTimeout(300*1000); } catch (IOException ioe) { /* ignored */ }
            } catch (OutOfMemoryError oom) {
                _log.error("Fetching the message ran out of memory -> Closing the connection", oom);
                lastError = oom.toString();
                close();
            }
        }
        else {lastError = "Message id out of range.";}
        return body;
    }

    /**
     * <p>Queue for later deletion. Non-blocking.
     *
     * @param uidls the server-side unique ids of the mails to queue
     * @since 0.9.13
     */
    public void queueForDeletion(Collection<String> uidls) {
        for (String uidl : uidls) {queueForDeletion(uidl);}
    }

    /**
     * <p>Queue for later deletion. Non-blocking.
     *
     * @param uidl the server-side unique id of the mail to queue
     * @since 0.9.13
     */
    public void queueForDeletion(String uidl) {
        delayedDeleter.queueDelete(uidl);
    }

    /**
     * <p>Delete all pending deletions at once.
     * If previously connected, leaves connected.
     * If not previously connected, closes connection when done.
     *
     * @param noWait fire-and-forget mode, only if connected
     * @since 0.9.13
     */
    void deletePending(boolean noWait) {
        Collection<String> uidls = delayedDeleter.getQueued();
        if (uidls.isEmpty()) {return;}
        synchronized(synchronizer) {
            try {
                if (isConnected()) {doDelete(noWait);}
                else {
                    checkConnection(); // calls connect() which calls doDelete()
                    sendCmd1a("QUIT");
                    if (socket != null) {
                        try {socket.close();}
                        catch (IOException e) { /* ignored */ }
                        socket = null;
                        connected = false;
                    }
                }
            } catch (IOException ioe) {
                if (_log.shouldDebug()) {
                    _log.debug("Deleting the queued messages failed -> Closing the connection\n* Error: " + ioe);
                }
                if (socket != null) {
                    try {socket.close();}
                    catch (IOException e) { /* ignored */ }
                    socket = null;
                    connected = false;
                }
            }
        }
    }

    /**
     * <p>Get cached size of a message (via previous LIST command).
     *
     * @param uidl the server-side unique message id whose cached size is wanted
     * @return Message size in bytes or 0 if not found
     */
    public int getSize(String uidl) {
        synchronized(synchronizer) {
            int id = getIDfromUIDL(uidl);
            if (id < 0) {return 0;}
            return getSize(id);
        }
    }

    /**
     * <p>Whether the server will send a message's headers without its body (TOP). A
     * header-only request that the server cannot answer with TOP is answered with
     * RETR instead, so on such a server even listing one message costs downloading
     * it in full - which is why a message bigger than {@link #MAX_BODY_BYTES} is left
     * out of a refresh entirely there, rather than asked for by header.
     *
     * @return true if the server advertised TOP
     * @since 0.9.72+
     */
    public boolean supportsTOP() {
        return supportsTOP;
    }

    /**
     * <p>Get cached size of a message (via previous LIST command).
     * Caller must sync.
     *
     * @param id the 1-based message number whose LIST size is wanted
     * @return Message size in bytes or 0 if not found
     */
    private int getSize(int id) {
            int result = 0;
            Integer resultObj = sizes.get(Integer.valueOf(id)); // find value in hashtable
            if (resultObj != null) {result = resultObj.intValue();}
            return result;
    }

    /**
     * <p>Is the connection is still alive.
     *
     * @return true or false
     */
    boolean isConnected() {
        synchronized(synchronizer) {
            if (socket == null) {connected = false;}
            else if (!socket.isConnected() || socket.isInputShutdown() || socket.isOutputShutdown() || socket.isClosed()) {
                socket = null;
                connected = false;
            }
            return connected;
        }
    }

    /**
     * <p>If not connected, connect now.
     * Should be called from all public methods before sending a command.
     * Caller must sync.
     *
     * @throws IOException if a fresh connection cannot be opened either
     */
    private void checkConnection() throws IOException {
        if (!isConnected()) {
            connect();
            if (!isConnected()) {throw new IOException(_t("Cannot connect"));}
        }
    }

    /**
     * <p>Records the current time as the last activity.
     *
     * @since 0.9.13
     */
    private void updateActivity() {lastActive.set(System.currentTimeMillis());}

    /**
     * <p>Timestamp of the last activity on the POP3 connection.
     *
     * @return milliseconds since the epoch
     * @since 0.9.13
     */
    long getLastActivity() {return lastActive.get();}

    /**
     * <p>Timestamp. When we last successfully got the UIDL list.
     *
     * @return milliseconds since the epoch
     * @since 0.9.13
     */
    long getLastChecked() {return lastChecked.get();}

    /**
     * <p>Count the messages the server reports in the scan listing.
     *
     * @param response line starting with +OK
     */
    private void updateMailCount(String response) {
        if (response == null || response.length() < 4) {
            mails = 0;
            return;
        }
        response = response.trim();
        try {
            int i = response.indexOf(' ', 5);
            mails = Integer.parseInt(i != -1 ? response.substring(4, i)
                                             : response.substring(4));
        } catch (NumberFormatException nfe) {mails = 0;}
        if (_log.shouldDebug()) _log.debug(mailCountText(mails, host, port));
    }

    /**
     * <p>Names the server the count came from, so a reader can tell which mailbox
     * is being reported without parsing the sentence.
     *
     * @param mails message count the server reported in its STAT response
     * @param host hostname of the POP3 server
     * @param port TCP port of the POP3 server
     * @return the log message
     * @since 0.9.72+
     */
    static String mailCountText(int mails, String host, int port) {
        return "Server reports " + mails + " messages in the mailbox\n* Server: " + host + ':' + port;
    }

    /**
     * <p>Names the server the login succeeded against.
     *
     * @param host hostname of the POP3 server
     * @param port TCP port of the POP3 server
     * @return the log message
     * @since 0.9.72+
     */
    static String loggedInText(String host, int port) {
        return "Logged in to the POP3 server " + host + ':' + port;
    }

    /**
     * <p>Reports what the server's CAPA (capability) response allowed, so a reader
     * can tell why a listing used TOP or fell back to RETR. Each capability is
     * spelled out in prose with its wire name beside it, and answered yes or no
     * rather than with a question mark, which reads like an unanswered question.
     *
     * @param pipelining whether the server accepts pipelined commands
     * @param uidl whether the server supports the UIDL command
     * @param top whether the server supports the TOP command
     * @return the multi-line log message
     * @since 0.9.72+
     */
    static String capsText(boolean pipelining, boolean uidl, boolean top) {
        return "POP3 server capabilities\n* Pipelining (PIPELINING): " + (pipelining ? "Yes" : "No") +
               " * Stable message ids (UIDL): " + (uidl ? "Yes" : "No") +
               "\n* Headers without the body (TOP): " + (top ? "Yes" : "No");
    }

    /**
     * <p>Record the message ids the server listed, dropping the lines that cannot be
     * used. A number the server hands to two ids is kept for the first only: the
     * number is what RETR, TOP and DELE address, so the second id is a second
     * folder entry for one message on the server, and deleting either takes the
     * other with it.
     *
     * Caller must sync.
     *
     * @param lines the UIDL response, one "message number uidl" pair per line, null when the
     *              server returned no list
     */
    private void updateUIDLs(List<String> lines) {
        uidlToID.clear();
        if (lines != null) {
            int bad = 0;
            Set<Integer> numbers = new HashSet<>(Math.max(16, lines.size()));
            for (String line : lines) {
                int j = line.indexOf(' ');
                if (j != -1) {
                    try {
                        int n = Integer.parseInt(line.substring(0, j));
                        String uidl = line.substring(j + 1).trim();
                        if (!validUIDL(uidl) || !numbers.add(Integer.valueOf(n))) {bad++;}
                        else {uidlToID.put(uidl, Integer.valueOf(n));}
                    } catch (NumberFormatException nfe) {
                        bad++;
                    } catch (IndexOutOfBoundsException ioobe) {
                        bad++;
                    }
                }
            }
            if (bad > 0 && _log.shouldWarn()) {
                _log.warn("UIDL list lines skipped -> Not a usable number and id\n* Skipped: " + bad +
                           " * Total lines: " + lines.size());
            }
            lastChecked.set(System.currentTimeMillis());
        } else if (_log.shouldWarn()) {_log.warn("Server returned no UIDL list");}
    }

    /**
     * <p>Whether the server's id for a message is one this client can use. RFC 1939
     * allows printable characters only, and no more than 70 of them; the id is
     * written into the cache filename and into the URL that addresses the message,
     * so a control character or a multi-kilobyte blob is not merely untidy.
     *
     * @param uidl the id as the server sent it, already trimmed
     * @return true if the id can be used
     * @since 0.9.72+
     */
    static boolean validUIDL(String uidl) {
        if (uidl == null || uidl.isEmpty() || uidl.length() > MAX_UIDL_LENGTH) {return false;}
        for (int i = 0; i < uidl.length(); i++) {
            char c = uidl.charAt(i);
            // no space, no control character, no delete, no non-ASCII
            if (c <= ' ' || c >= 0x7f) {return false;}
        }
        return true;
    }

    /**
     * <p>Record the size the server gave each message, dropping the lines that cannot
     * be used: a message number is 1-based and an octet count is never negative, so
     * either one wrong is a server describing a message that is not there.
     * Caller must sync.
     *
     * @param lines the LIST response, one "message number octets" pair per line, null when the
     *              server returned no list
     */
    private void updateSizes(List<String> lines) {
        /*
         * try LIST
         */
        sizes.clear();
        if (lines != null) {
            int bad = 0;
            for (String line : lines) {
                int j = line.indexOf(' ');
                if (j != -1) {
                    try {
                        int key = Integer.parseInt(line.substring(0, j));
                        int value = Integer.parseInt(line.substring(j + 1).trim());
                        if (key > 0 && value >= 0) {
                            sizes.put(Integer.valueOf(key), Integer.valueOf(value));
                        } else {bad++;}
                    } catch (NumberFormatException nfe) {
                        bad++;
                    }
                }
            }
            if (bad > 0 && _log.shouldWarn()) {
                _log.warn("Message size lines skipped -> Not a usable number and size\n* Skipped: " + bad +
                           " * Total lines: " + lines.size());
            }
        } else {
            if (_log.shouldWarn()) _log.warn("Server returned no message size list");
        }
    }

    /**
     * <p>Caller must sync.
     */
    private void clear() {
        uidlToID.clear();
        sizes.clear();
        mails = 0;
    }

    /**
     * <p>Connect to pop3 server if not connected.
     * Checks mail if already connected.
     * Non-Blocking unless an action already in progress.
     *
     * This will NOT call any configured NewMailListener,
     * only the one passed in. It will be called with the value
     * true if the connect was successful, false if not.
     * Call {@link #getNumMails()} to see if there really was any new mail.
     *
     * After the callback is executed, the information on new mails, if any,
     * is available via getNumMails(), {@link #getUIDLs()}, and getSize().
     * The connection to the server will remain open, so that
     * new emails may be retrieved via
     * {@link #getHeader}, getBody(), and getBodies().
     * Failure info is available via {@link #lastError()}.
     *
     * @param nml notified once the listing is retrieved, or never on a connect or scan failure
     * @return true if nml will be called back, false on failure and nml will NOT be called back
     * @since 0.9.13
     */
    public boolean connectToServer(NewMailListener nml) {
        Thread t;
        synchronized(synchronizer) {
            if (isConnected()) {t = new I2PAppThread(new RecheckRunner(nml), "POP3Checker");}
            else {t = new I2PAppThread(new ConnectRunner(nml), "POP3Conn");}
        }
        try {t.start();}
        catch (Throwable e) {return false;}
        return true;
    }

    /**
     * <p>Connects to the POP3 server in a background thread.
     *
     * @since 0.9.34
     */
    private class ConnectRunner implements Runnable {
        /** <p>The listener being notified. */
        private final NewMailListener _nml;

        /**
         * <p>Creates the runner with its completion listener.
         *
         * @param nml listener to notify on connect
         */
        public ConnectRunner(NewMailListener nml) {_nml = nml;}

        @Override
        public void run() {
            boolean result = false;
            try {result = blockingConnectToServer();}
            finally {_nml.foundNewMail(result);}
        }
    }

    /**
     * <p>Rechecks for new mail in a background thread.
     *
     * @since 0.9.34
     */
    private class RecheckRunner implements Runnable {
        /** <p>The listener being removed. */
        private final NewMailListener _nml;

        /**
         * <p>Creates the runner with its completion listener.
         *
         * @param nml listener to notify on recheck
         */
        public RecheckRunner(NewMailListener nml) {_nml = nml;}

        @Override
        public void run() {
            boolean result = false;
            try { synchronized(synchronizer) {result = check();} }
            finally {_nml.foundNewMail(result);}
        }

        /**
         * <p>Checks the server for new messages.
         *
         * @return true if new mail was found
         */
        private boolean check() {
            boolean result = false;
            try {result = doCheckMail();}
            catch (SocketTimeoutException e1) {
                lastError = _t("Cannot connect") + ": " + _t("No response from server");
                if (socket != null) {
                    try {socket.close();}
                    catch (IOException e) { /* ignored */ }
                    socket = null;
                    connected = false;
                }
                _log.warnThrottled("pop3timeout",
                                   recheckRow(host, port, "No response before the timeout", null));
            } catch (IOException e1) {
                if (socket != null) {
                    try {socket.close();}
                    catch (IOException e) { /* ignored */ }
                    socket = null;
                    connected = false;
                }
                lastError = _t("Cannot connect") + ": " + e1.getLocalizedMessage();
                _log.warnThrottled("pop3recheck",
                                   recheckRow(host, port, "Reconnecting", Log.errorSegment(e1)));

                // we probably weren't really connected.
                // Let's try again from the top.
                result = blockingConnectToServer();
                if (socket != null && !connected) {
                    try {socket.close();}
                    catch (IOException e) { /* ignored */ }
                    socket = null;
                    connected = false;
                }
            }
            return result;
        }
    }

    /**
     * <p>The row for one POP3 re-check that did not complete - what stopped the re-check,
     * which server it was talking to, and the failure's own words when there is one.
     * <p>Both call sites spelled the same sentence by hand and the second put a marker in
     * front of the error, so the error sat on its own line even beside a short server
     * name that left room for it, and an exception with no message logged
     * {@code Error: null}. The packer places the parts now and the failure comes from the
     * house formatter, which names the exception class when it carries no message.
     * <p>The server is a segment rather than part of the sentence, the same form
     * {@link #mailCountText} uses, because a host name is user text of no fixed length and
     * embedded in the finding it would push the whole row off the page.
     *
     * @param host the POP3 server the re-check was talking to
     * @param port the POP3 server's port
     * @param outcome what the mail box does about it, after the arrow
     * @param errorWords the failure as one bare segment, from {@link Log#errorSegment},
     *                   null when there is no exception to report
     * @return the row, every line inside the log page, never null
     * @since 0.9.72+
     */
    static String recheckRow(String host, int port, String outcome, String errorWords) {
        List<String> segments = new ArrayList<String>(2);
        segments.add("Server: " + host + ':' + port);
        if (errorWords != null) {
            segments.add(errorWords);
        }
        return Log.packRow("Rechecking POP3 mail -> " + outcome, segments);
    }

    /**
     * <p>Connect to pop3 server if not connected.
     * Does nothing if already connected.
     * Blocking.
     *
     * This will NOT call any configured NewMailListener.
     *
     * After the callback is executed, the information on new mails, if any,
     * is available via getNumMails(), getUIDLs(), and {@link #getSize}.
     * The connection to the server will remain open, so that
     * new emails may be retrieved via
     * getHeader(), {@link #getBody}, and getBodies().
     * Failure info is available via lastError().
     *
     * @return true if connected
     * @since 0.9.13
     */
    boolean blockingConnectToServer() {
        synchronized(synchronizer) {
            if (isConnected()) {return true;}
            connect();
            return isConnected();
        }
    }

    /**
     * <p>Closes any existing connection first.
     * Then, connect to pop3 server, login with USER and PASS and try STAT then.
     *
     * Caller must sync.
     */
    private void connect() {
        if (_log.shouldDebug()) _log.debug("Connecting to the POP3 server -> Server: " + host + ':' + port);
        clear();
        if (socket != null && socket.isConnected()) {close();}

        try {socket = InternalSocket.getSocket(host, port);}
        catch (IOException e) {
            lastError = _t("Cannot connect") + " (" + host + ':' + port + ") - " + e.getLocalizedMessage();
            _log.warnThrottled("pop3connect", "Connecting to POP3 server " + host + ':' + port +
                               " -> " + e.getLocalizedMessage());
            return;
        }
        if (socket != null) {
            try {
                // pipeline 2 commands
                lastError = "";
                socket.setSoTimeout(120*1000);
                boolean ok = doHandshake();
                boolean loginOK = false;
                if (ok) {
                    // TODO APOP (unsupported by postman)
                    List<SendRecv> cmds = new ArrayList<>(4);
                    cmds.add(new SendRecv("USER " + user, Mode.A1));
                    cmds.add(new SendRecv("PASS " + pass, Mode.A1));
                    socket.setSoTimeout(60*1000);
                    loginOK =  sendCmds(cmds);
                }
                if (loginOK) {
                    connected = true;
                    if (_log.shouldDebug()) _log.debug(loggedInText(host, port));
                    ok = doCheckMail();
                    if (ok && backgroundChecker == null &&
                        Boolean.parseBoolean(Config.getProperty(WebMail.CONFIG_BACKGROUND_CHECK)))
                        backgroundChecker = new BackgroundChecker(this);
                    if (ok && idleCloser == null) {idleCloser = new IdleCloser(this);}
                } else {
                    if (lastError.isEmpty()) {lastError = _t("Error connecting to server");}
                    if (ok && !loginOK) {
                        lastError += '\n' + _t("Mail server login failed, wrong username or password.") +
                                     '\n' + _t("Logout and then login again with the correct username and password.");
                        if (_log.shouldWarn())
                            _log.warn("POP3 login rejected by " + host + ':' + port +
                                      " -> Check the username and password");
                    } else {
                        _log.warnThrottled("pop3handshake", "POP3 handshake with " + host + ':' + port +
                                           " -> " + lastLine);
                    }
                    close();
                }
            } catch (SocketTimeoutException e1) {
                lastError = _t("Cannot connect") + ": " + _t("No response from server");
                if (socket != null) {
                    try {socket.close();}
                    catch (IOException e) { /* ignored */ }
                    socket = null;
                    connected = false;
                }
                _log.warnThrottled("pop3timeout", "POP3 server " + host + ':' + port +
                                   " -> No response before the timeout");
            } catch (IOException e1) {
                lastError = _t("Cannot connect") + ": " + e1.getLocalizedMessage();
                if (socket != null) {
                    try {socket.close();}
                    catch (IOException e) { /* ignored */ }
                    socket = null;
                    connected = false;
                }
                _log.warnThrottled("pop3connect", "Talking to POP3 server " + host + ':' + port +
                                   " -> " + e1.getLocalizedMessage());
            }
        }
    }

    /**
     * <p>Check the initial response, send CAPA, check the CAPA result
     * Caller must sync.
     *
     * @return true if successful
     * @throws IOException if a handshake command cannot be written or answered
     * @since 0.9.13
     */
    private boolean doHandshake() throws IOException {
        List<SendRecv> cmds = new ArrayList<>(2);
        cmds.add(new SendRecv(null, Mode.A1));
        SendRecv capa = null;
        if (gotCAPA) {
            if (_log.shouldDebug()) _log.debug("Skipping the capabilities check (CAPA) -> Already asked");
        } else {
            capa = new SendRecv("CAPA", Mode.LS);
            cmds.add(capa);
        }
        boolean rv = sendCmds(cmds);
        if (rv && capa != null) {
            if (capa.ls != null) {
                for (String cap : capa.ls) {
                    String t = cap.trim();
                    if (t.equals("PIPELINING")) {supportsPipelining = true;}
                    else if (t.equals("UIDL")) {supportsUIDL = true;}
                    else if (t.equals("TOP")) {supportsTOP = true;}
                }
            }
            gotCAPA = true;
            if (_log.shouldDebug()) _log.debug(capsText(supportsPipelining, supportsUIDL, supportsTOP));
        }
        return rv;
    }

    /**
     * <p>Send STAT, UIDL, LIST, and DELE for all pending. Must be connected.
     * Caller must sync.
     * Leaves socket connected. Caller must close on IOE.
     *
     * @return true if every command was sent and received an OK reply
     * @throws IOException if not connected, or a command cannot be written or answered
     * @since 0.9.34 pulled out of {@link #connect()}
     */
    private boolean doCheckMail() throws IOException {
        if (!isConnected()) {throw new IOException("not connected");}
        List<SendRecv> cmds = new ArrayList<>(4);
        SendRecv stat = new SendRecv("STAT", Mode.A1);
        cmds.add(stat);
        SendRecv uidl = new SendRecv("UIDL", Mode.LS);
        cmds.add(uidl);
        SendRecv list = new SendRecv("LIST", Mode.LS);
        cmds.add(list);
        // check individual responses
        socket.setSoTimeout(120*1000);
        boolean ok = sendCmds(cmds);
        if (stat.result) {updateMailCount(stat.response);}
        else if (_log.shouldWarn()) {
            _log.warn("POP3 STAT command rejected -> Response: " + stat.response);
        }
        if (uidl.result) {updateUIDLs(uidl.ls);}
        else if (_log.shouldWarn()) {
            _log.warn("POP3 UIDL command rejected -> Response: " + uidl.response);
        }
        if (list.result) {updateSizes(list.ls);}
        else if (_log.shouldWarn()) {
            _log.warn("POP3 LIST command rejected -> Response: " + list.response);
        }

        // delete all pending deletions
        doDelete(false);

        if (socket != null) try { socket.setSoTimeout(300*1000); } catch (IOException ioe) { /* ignored */ }
        return ok;
    }

    /**
     * <p>Send DELE for all pending deletions. Must be connected.
     * Caller must sync.
     * Leaves socket connected. Caller must close on IOE.
     *
     * @param noWait true to send each DELE and drop it from the pending set
     *               without waiting for a reply; false to batch them and
     *               wait, pruning only if the connection survives
     * @throws IOException if a DELE command cannot be written to the server
     * @since 0.9.35 pulled out of delete()
     */
    private void doDelete(boolean noWait) throws IOException {
        // delete all pending deletions
        Collection<String> uidls = delayedDeleter.getQueued();
        if (uidls.isEmpty()) {return;}
        List<SendRecv> cmds = new ArrayList<>(uidls.size());
        for (String uid : uidls) {
            int id = getIDfromUIDL(uid);
            if (id < 0) {
                // presumed already deleted
                delayedDeleter.removeQueued(uid);
                continue;
            }
            if (noWait) {
                sendCmd1aNoWait("DELE " + id);
                delayedDeleter.removeQueued(uid);
                uidlToID.remove(uid);
                sizes.remove(Integer.valueOf(id));
            } else {
                SendRecv sr = new SendRecv("DELE " + id, Mode.A1);
                sr.savedObject = uid;
                cmds.add(sr);
            }
        }
        if (!cmds.isEmpty()) {
            // ignore rv
            sendCmds(cmds);
            // use isConnected() as a proxy for success
            if (isConnected()) {
                for (SendRecv sr : cmds) {
                    // ignore sr.result, if it failed it's because
                    // it's already deleted
                    String uid = (String) sr.savedObject;
                    delayedDeleter.removeQueued(uid);
                    Integer id = uidlToID.remove(uid);
                    if (id != null) {sizes.remove(id);}
                }
            }
        }
    }

    /**
     * <p>Send command to pop3 server (and expect single line answer)
     * Response will be in lastLine. Does not read past the first line of the response.
     * Caller must sync.
     *
     * @param cmd command to send
     * @return true if command was successful (+OK)
     * @throws IOException if the server closes the connection without answering
     */
    private boolean sendCmd1a(String cmd) throws IOException {
        boolean result = false;
        sendCmd1aNoWait(cmd);
        socket.getOutputStream().flush();
        String foo = DataHelper.readLine(socket.getInputStream());
        updateActivity();
        if (foo != null) {
            lastLine = foo;
            if (lastLine.startsWith("+OK")) {
                result = true;
            } else {
                if (_log.shouldDebug()) {
                    _log.debug("POP3 command rejected: " + maskCommand(cmd) + "\n* Response: " + lastLine.trim());
                }
                lastError = lastLine;
            }
        } else {
            if (_log.shouldWarn()) {
                _log.warn("POP3 command got no response -> Command failed\n* Command: " + maskCommand(cmd));
            }
            lastError = _t("No response from server");
            throw new IOException(lastError);
        }
        return result;
    }

    /**
     * <p>Send commands to pop3 server all at once (and expect answers).
     * Sets lastError to the FIRST error.
     * Caller must sync.
     *
     * @param cmds command to send
     * @return true if ALL received lines were successful (+OK)
     * @throws IOException if a command cannot be written, or the server sends no reply line
     * @since 0.9.13
     */
    private boolean sendCmds(List<SendRecv> cmds) throws IOException {
        boolean result = true;
        boolean pipe = supportsPipelining;
        if (pipe) {
            if (_log.shouldDebug()) _log.debug("POP3 pipelining the commands -> Commands: " + cmds.size());
            for (SendRecv sr : cmds) {
                String cmd = sr.send;
                if (cmd != null) {sendCmd1aNoWait(cmd);}
            }
        } // else we will do it below
        socket.getOutputStream().flush();
        InputStream in = socket.getInputStream();
        int i = 0;
        for (SendRecv sr : cmds) {
            if (!pipe) {
                String cmd = sr.send;
                if (cmd != null) {
                    sendCmd1aNoWait(cmd);
                    socket.getOutputStream().flush();
                }
            }
            String foo = DataHelper.readLine(in);
            updateActivity();
            if (foo == null) {
                lastError = _t("No response from server");
                throw new IOException(lastError);
            }
            sr.response = foo.trim();
            i++;
            if (!foo.startsWith("+OK")) {
                if (_log.shouldDebug()) {
                    _log.debug(Log.packRow("POP3 reply rejected -> Marking the command as failed",
                                           "Reply: " + i + " of " + cmds.size(),
                                           "Response: " + foo.trim()));
                }
                if (result) {lastError = foo;} // actually the first error, for better info to the user
                result = false;
                sr.result = false;
            } else {
                switch (sr.mode) {
                    case A1:
                    sr.result = true;
                    break;

                    case RB:
                    try {
                        getResultNa(sr.rb);
                        sr.result = true;
                    } catch (OversizeBodyException obe) {
                        // The reader took the rest of this body off the wire, so the
                        // connection and the commands pipelined behind it are still
                        // good. Closing here is what made one oversized message fail
                        // the whole batch, on a server that cannot send headers only.
                        if (_log.shouldWarn()) {
                            _log.warn("Keeping an oversized message on the server -> Body too large to store" +
                                      "\n* Message: " + i + " of " + cmds.size() +
                                      " * Read: " + obe._read + " bytes * Limit: " + MAX_BODY_BYTES + " bytes" +
                                      "\n* Discarded: " + obe._drained + " bytes");
                        }
                        result = false;
                        sr.result = false;
                    } catch (IOException ioe) {
                        if (_log.shouldDebug()) {
                            _log.debug("Reading the message body failed -> Error: " + ioe);
                        }
                        result = false;
                        sr.result = false;
                        if (socket != null) {
                            try {socket.close();}
                            catch (IOException e) { /* ignored */ }
                            socket = null;
                            connected = false;
                        }
                    }
                    break;

                    case LS:
                    try {
                        sr.ls = getResultNl();
                        sr.result = true;
                    } catch (IOException ioe) {
                        if (_log.shouldDebug()) {
                            _log.debug("Reading the message list failed -> Error: " + ioe);
                        }
                        result = false;
                        sr.result = false;
                        if (socket != null) {
                            try {socket.close();}
                            catch (IOException e) { /* ignored */ }
                            socket = null;
                            connected = false;
                        }
                    }
                    break;
                }
            }
            lastLine = foo;
        }
        return result;
    }

    /**
     * <p>Send command to pop3 server. Does NOT flush or read or wait.
     * Caller must sync.
     *
     * @param cmd command to send non-null
     * @throws IOException if the command is not a single line, or cannot be
     *                     written to the socket
     * @since 0.9.13
     */
    private void sendCmd1aNoWait(String cmd) throws IOException {
        // Checked before anything is written: a control character in a USER or
        // PASS argument from the login form ends this command early, and the
        // rest of it reaches the server as a command nobody asked for.
        if (!CommandUtil.isSingleLine(cmd)) {
            throw new IOException("Command is not a single line");
        }
        cmd += "\r\n";
        socket.getOutputStream().write(DataHelper.getASCII(cmd));
        updateActivity();
    }

    /**
     * <p>Tries twice
     * Caller must sync.
     *
     * @param cmd the command to send, such as "RETR 3"
     * @param buffer where the multi-line result is written
     * @return the buffer or null
     */
    private Buffer sendCmdN(String cmd, Buffer buffer) {
        synchronized (synchronizer) {
            try {return sendCmdNa(cmd, buffer);}
            catch (OversizeBodyException obe) {
                // The reader took the rest of the body off the wire, so the
                // connection is good and a second attempt would download the same
                // oversized body and fail the same way.
                lastError = obe.getMessage();
                if (_log.shouldWarn()) {
                    _log.warn("Keeping an oversized message on the server -> Body too large to store" +
                              "\n* Read: " + obe._read + " bytes * Limit: " + MAX_BODY_BYTES + " bytes" +
                              "\n* Discarded: " + obe._drained + " bytes");
                }
                return null;
            }
            catch (IOException e) {
                lastError = e.toString();
                if (_log.shouldDebug()) {
                    _log.debug("POP3 command failed -> Closing the connection\n* Command: " + maskCommand(cmd) +
                               " * Error: " + e);
                }
                if (socket != null) {
                    try {socket.close();}
                    catch (IOException ioe) { /* ignored */ }
                    socket = null;
                    connected = false;
                }
            }
            connect();
            if (connected) {
                try {return sendCmdNa(cmd, buffer);}
                catch (IOException e2) {
                    lastError = e2.toString();
                    if (_log.shouldDebug()) {
                        _log.debug("POP3 command failed after reconnecting: " + maskCommand(cmd) + "\n* Error: " + e2);
                    }
                    if (socket != null) {
                        try {socket.close();}
                        catch (IOException e) { /* ignored */ }
                        socket = null;
                        connected = false;
                    }
                }
            } else if (_log.shouldWarn()) {_log.warn("Reconnecting to the POP3 server failed -> Command not sent");}
        }
        return null;
    }

    /**
     * <p>No total timeout (result could be large)
     * Caller must sync.
     *
     * @param cmd the command to send, such as "RETR 3"
     * @param buffer where the multi-line result is written
     * @return the buffer or null
     * @throws IOException if the server sends no reply, or the result cannot be read
     */
    private Buffer sendCmdNa(String cmd, Buffer buffer) throws IOException {
        if (sendCmd1a(cmd)) {
            getResultNa(buffer);
            return buffer;
        } else {
            return null;
        }
    }

    /**
     * <p>Like sendCmdNa but returns a list of strings, one per line.
     * Strings will have trailing \r but not \n.
     * Total timeout 2 minutes.
     * Caller must sync.
     *
     * @param cmd the command to send, such as "LIST"
     * @return the lines or null on error
     * @throws IOException if the server goes 2 minutes without
     *                     sending the terminating dot
     * @since 0.9.13
     */
    private List<String> sendCmdNl(String cmd) throws IOException {
        if (sendCmd1a(cmd)) {return getResultNl();}
        else {
            return null;
        }
    }

    /**
     * <p>Read one message body into a buffer, until the server's terminating dot.
     * No total timeout (the result could be large), but the byte count is bounded,
     * and a body that never reached its terminator is reported as a failure rather
     * than committed: a connection that drops mid-body is indistinguishable from a
     * complete body by any other means, and a message the caller then treats as
     * fetched is deleted from the server with only half of it on disk.
     * Caller must sync.
     *
     * @param buffer non-null
     * @throws IOException if a line cannot be read from the server, the body is
     *                     past {@code MAX_BODY_BYTES}, or the transfer ended
     *                     without its terminating dot. An oversized body is
     *                     reported as {@link OversizeBodyException}, which means
     *                     the remainder was read off the connection and the
     *                     connection is still usable.
     */
    private void getResultNa(Buffer buffer) throws IOException {
        InputStream input = socket.getInputStream();
        OutputStream out = null;
        boolean success = false;
        try {
            out = buffer.getOutputStream();
            StringBuilder buf = new StringBuilder(512);
            long total = 0;
            boolean terminated = false;
            while (DataHelper.readLine(input, buf)) {
                updateActivity();
                int len = buf.length();
                // RFC 1939 ends the body with a line holding a single dot. A dot with
                // no carriage return before the line feed is the same terminator sent
                // by a server that ends its lines with a bare line feed.
                if ((len == 2 && buf.charAt(0) == '.' && buf.charAt(1) == '\r') ||
                    (len == 1 && buf.charAt(0) == '.')) {
                    terminated = true;
                    break;
                }
                String line;
                // RFC 1939 sec. 3 de-byte-stuffing
                if (len > 0 && buf.charAt(0) == '.') {line = buf.substring(1);}
                else {line = buf.toString();}
                out.write(DataHelper.getASCII(line));
                // readLine() took the line feed and left the carriage return, so a
                // line that still has one needs a single line feed written back
                if (len > 0 && buf.charAt(len - 1) != '\r') {out.write('\n');}
                out.write('\n');
                total += line.length() + 2;
                if (total > MAX_BODY_BYTES) {
                    // One message too big for the client to store, not a broken
                    // connection. Throwing straight out of here leaves the rest of
                    // this body, and the server's reply to whatever was pipelined
                    // behind it, sitting in the stream, so the caller has to close
                    // the connection and every message behind this one in the batch
                    // is reported as failed too. Read the remainder off the wire
                    // without storing it and only this message fails.
                    long drained = drainToTerminator(input, buf, MAX_BODY_BYTES);
                    if (drained < 0) {
                        throw new IOException("Message body too large to store, and its end was not found" +
                                              "\n* Read: " + total + " bytes * Limit: " + MAX_BODY_BYTES +
                                              " bytes");
                    }
                    throw new OversizeBodyException(total, drained);
                }
                buf.setLength(0);
            }
            if (!terminated) {
                throw new IOException("Message body ended before its terminating dot" +
                                      "\n* Read: " + total + " bytes");
            }
            success = true;
        } finally {
            // The buffer decides whether the file it was written to is kept, so it
            // has to be told the transfer failed before its stream is closed.
            buffer.writeComplete(success);
            if (out != null) try { out.close(); } catch (IOException ioe) { /* ignored */ }
        }
    }

    /**
     * <p>Reads and discards body lines until the server's terminating dot, so a
     * body this client will not store still leaves the connection sitting at a
     * command boundary. Without it the only safe answer to an oversized body is
     * to close the connection, and that is what turns one oversized message
     * into a failed batch.
     *
     * @param input the connection's input
     * @param buf the reader's scratch buffer, cleared before use
     * @param limit the most bytes this drain may read before giving up
     * @return the body bytes discarded, not counting the terminating dot, or -1
     *         if the dot did not arrive within the limit or the connection ended
     * @throws IOException if the connection fails while draining
     * @since 0.9.72+
     */
    private long drainToTerminator(InputStream input, StringBuilder buf, int limit) throws IOException {
        buf.setLength(0);
        long drained = 0;
        while (DataHelper.readLine(input, buf)) {
            updateActivity();
            int len = buf.length();
            boolean terminated = (len == 2 && buf.charAt(0) == '.' && buf.charAt(1) == '\r') ||
                                 (len == 1 && buf.charAt(0) == '.');
            if (terminated) {return drained;}
            drained += len + 2;
            buf.setLength(0);
            // A server that never ends the body must not turn the recovery into a
            // second unbounded read; giving up here puts the caller back on the
            // close-the-connection path it already handles.
            if (drained > limit) {return -1;}
        }
        return -1;
    }

    /**
     * <p>A body past {@code MAX_BODY_BYTES} whose remainder was read off the
     * connection. Distinct from any other failure while reading a body, because
     * the connection and the commands pipelined behind this one are still good.
     *
     * @since 0.9.72+
     */
    private static class OversizeBodyException extends IOException {

        /** <p>Keeps the serializer from complaining about a missing version tag. */
        private static final long serialVersionUID = 1L;

        /** <p>How many body bytes were read before the limit was passed. */
        private final long _read;
        /** <p>How many more bytes were read off the wire to reach the terminating dot. */
        private final long _drained;

        /**
         * <p>Names the message and what was thrown away.
         *
         * @param read how many body bytes were read before the limit was passed
         * @param drained how many more were read off the wire to resync
         */
        OversizeBodyException(long read, long drained) {
            super("Message body too large to store" +
                  "\n* Read: " + read + " bytes * Limit: " + MAX_BODY_BYTES +
                  " bytes * Discarded: " + drained + " bytes");
            _read = read;
            _drained = drained;
        }
    }

    /**
     * <p>Like getResultNa but returns a list of strings, one per line.
     * Strings will have trailing \r but not \n.
     * Total timeout 2 minutes, and the listing is bounded in lines and characters,
     * because every line is kept in memory and the server writes as many as it
     * likes.
     * Caller must sync.
     *
     * @return the lines non-null
     * @throws IOException if the server goes 2 minutes without sending the
     *                     terminating dot, or the listing is past
     *                     {@code MAX_LIST_LINES} or {@code MAX_LIST_CHARS}
     * @since 0.9.13
     */
    private List<String> getResultNl() throws IOException {
        List<String> rv = new ArrayList<>(16);
        InputStream input = socket.getInputStream();
        long startTime = System.currentTimeMillis();
        StringBuilder buf = new StringBuilder(512);
        int chars = 0;
        while (DataHelper.readLine(input, buf)) {
            updateActivity();
            // Tested before the line is kept: a fast server can fill the list long
            // before a deadline checked at the bottom of the loop is ever reached.
            if (System.currentTimeMillis() - startTime > LIST_TIMEOUT) {
                throw new IOException(_t("No response from server"));
            }
            int len = buf.length();
            if (len == 0) {break;} // huh? no \r?
            if ((len == 2 && buf.charAt(0) == '.' && buf.charAt(1) == '\r') ||
                (len == 1 && buf.charAt(0) == '.')) {break;}
            String line;
            // RFC 1939 sec. 3 de-byte-stuffing
            if (buf.charAt(0) == '.') {line = buf.substring(1);}
            else {line = buf.toString();}
            rv.add(line);
            chars += line.length();
            if (rv.size() > MAX_LIST_LINES || chars > MAX_LIST_CHARS) {
                throw new IOException("Server's message listing too large to hold" +
                                      "\n* Lines: " + rv.size() + " * Characters: " + chars);
            }
            buf.setLength(0);
        }
        return rv;
    }

    /**
     * <p>Warning - forces a connection.
     *
     * @return The amount of e-mails available.
     */
    public int getNumMails() {
        synchronized(synchronizer) {
            try {checkConnection();}
            catch (IOException ioe) { /* ignored */ }
            return connected ? mails : 0;
        }
    }

    /**
     * <p>The last error the server or the client reported, stripped of its "-ERR" prefix.
     *
     * @return The most recent error message. Probably not terminated with a newline.
     */
    public String lastError() {
        // Hide the "-ERR" from the user
        String e = lastError;
        if (e.startsWith("-ERR ") && e.length() > 5) {e = e.substring(5);}
        // translate this common error
        if (e.trim().equals("Login failed.")) {e = _t("Login failed");}
        else if (e.startsWith("Login failed.")) {e = _t("Login failed") + e.substring(13);}
        return e;
    }


    /**
     * <p>Relay from the checker to the webmail session object,
     * which relays to MailCache, which will fetch the mail from us
     * in a big circle.
     *
     * @param nml the session-side listener that new-mail notifications are relayed to
     * @since 0.9.13
     */
    public void setNewMailListener(NewMailListener nml) {newMailListener = nml;}

    /**
     * <p>Relay from the checker to the webmail session object,
     * which relays to MailCache, which will fetch the mail from us
     * in a big circle.
     *
     * @since 0.9.13
     */
    @Override
    public void foundNewMail(boolean yes) {
        NewMailListener  nml = newMailListener;
        if (nml != null) {nml.foundNewMail(yes);}
    }

    /**
     * <p>Close without waiting for response,
     * and remove any delayed tasks and resources.
     */
    public void destroy() {
        delayedDeleter.cancel();
        synchronized(synchronizer) {
            if (backgroundChecker != null) {backgroundChecker.cancel();}
            close(false);
        }
    }

    /**
     * <p>For helper threads to lock.
     * @return the monitor serializing all command and connection activity
     * @since 0.9.13
     */
    Object getLock() {return synchronizer;}

    /**
     * <p>Do we have UIDLs to delete?
     * @return true if at least one UIDL is waiting to be deleted from the server
     * @since 0.9.13
     */
    boolean hasQueuedDeletions() {return !delayedDeleter.getQueued().isEmpty();}

    /**
     * <p>Close without waiting for response.
     * Deletes all queued deletions.
     */
    public void close() {close(false);}

    /**
     * <p>Close and optionally wait for response.
     * Deletes all queued deletions.
     * @param shouldWait true to send QUIT and block until the server acknowledges
     * @since 0.9.13
     */
    void close(boolean shouldWait) {
        synchronized(synchronizer) {
            if (idleCloser != null) {idleCloser.cancel();}
            if (socket != null && socket.isConnected()) {
                try {
                    deletePending(!shouldWait);
                    if (socket != null && socket.isConnected()) {
                        if (shouldWait) {
                            sendCmd1a("QUIT");
                            if (_log.shouldDebug()) {
                                _log.debug("Closing the POP3 connection -> Server acknowledged QUIT");
                            }
                        } else {sendCmd1aNoWait("QUIT");}
                    }
                } catch (IOException e) { /* ignored */ }
                finally {
                    if (socket != null) {
                        try {socket.close();}
                        catch (IOException e) { /* ignored */ }
                    }
                }
            }
            socket = null;
            connected = false;
            clear();
        }
    }

    /**
     * <p>Returns number of message with given UIDL
     * Caller must sync.
     *
     * @param uidl the server-side unique message id to map to a message number
     * @return Message number or -1
     */
    private int getIDfromUIDL(String uidl) {
        int result = -1;
        Integer intObject = uidlToID.get(uidl);
        if (intObject != null) {result = intObject.intValue();}
        return result;
    }

    /**
     * <p>Only if connected. Does not force a connect.
     * If not connected, returns null.
     *
     * @return A new array of the available UIDLs. No particular order.
     */
    public Collection<String> getUIDLs() {
        if (!isConnected()) {return null;}
        synchronized(synchronizer) {return new ArrayList<>(uidlToID.keySet());}
    }

    /** <p>For SendRecv. */
    private enum Mode {
        /** <p>No extra lines (sendCmd1a). */
        A1,
        /** <p>Return extra lines in ReadBuffer (sendCmdNa). */
        RB,
        /** <p>Return extra lines in List of Strings (sendCmdNl). */
        LS
    }

    /**
     * <p>A command to send and a mode to receive and return the results.
     * @since 0.9.13
     */
    private static class SendRecv {
        /** <p>The command line to send. */
        public final String send;
        /** <p>How to read the command's response. */
        public final Mode mode;
        /** <p>The single-line response, when read. */
        public String response;
        /** <p>True for success. */
        public boolean result;
        /** <p>Buffer holding the returned lines, non-null in LS mode only. */
        public final Buffer rb;
        /** <p>The multi-line response, when read. */
        public List<String> ls;
        /** <p>Caller's object carried with the command. */
        public Object savedObject;

        /**
         * <p>A command to send and the response mode expected.
         *
         * @param s may be null
         * @param m how the reply is read back, single line, buffer or list
         */
        public SendRecv(String s, Mode m) {
            send = s;
            mode = m;
            rb = null;
        }

        /**
         * <p>RB mode only.
         *
         * @param s may be null
         * @param buffer where the reply lines are read into
         * @since 0.9.34
         */
        public SendRecv(String s, Buffer buffer) {
            send = s;
            mode = Mode.RB;
            rb = buffer;
        }
    }

    /**
     * <p>Request for fetching email data with UIDL and header options.
     */
    public interface FetchRequest {
        /**
         * <p>The message this request is for.
         * @return the server-side unique id of the message to fetch
         */
        public String getUIDL();
        /**
         * <p>Whether headers alone are wanted.
         * @return true if only the headers are wanted, false to retrieve the whole message
         */
        public boolean getHeaderOnly();
        /**
         * <p>The buffer the fetched data is read into.
         * @return the buffer the fetched data is read into, never null
         */
        public Buffer getBuffer();
        /**
         * <p>Record the outcome of the fetch back to the requesting session.
         *
         * @param success whether the server returned the message without error
         */
        public void setSuccess(boolean success);
        /**
         * <p>Downgrade a request from a full message to headers only, used when the
         * server does not support the TOP command.
         * @param headerOnly true to request headers only
         */
        public void setHeaderOnly(boolean headerOnly);
    }

    /**
     * <p>The command as it may be written to the log. The login credentials are
     * dropped so that neither the account name nor the password reaches the
     * log files, which are readable through the web console.
     *
     * @param cmd the POP3 command to be logged, non-null
     * @return the command with any credential argument replaced
     * @since 0.9.72+
     */
    static String maskCommand(String cmd) {
        if (cmd.startsWith("PASS")) {return "PASS (hidden)";}
        if (cmd.startsWith("USER")) {return "USER (hidden)";}
        return cmd;
    }

    /**
     * <p>Looks up a localized string in the message bundle.
     *
     * @param s the English text used as the lookup key
     * @return the translation for the current language, or s itself when untranslated
     */
    private static String _t(String s) {return Messages.getString(s);}

}
