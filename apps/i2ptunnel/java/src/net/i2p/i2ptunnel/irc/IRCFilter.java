package net.i2p.i2ptunnel.irc;

import java.io.IOException;
import java.util.Arrays;
import java.util.HashSet;
import java.util.Locale;
import java.util.Set;
import net.i2p.data.DataHelper;
import net.i2p.util.Log;

/**
 * <p>Static methods to filter individual lines.
 * Moved from I2PTunnelIRCClient.java.
 *
 * @since 0.8.9
 */
abstract class IRCFilter {
     /**
      * <p>Constructor for subclasses; the line filters in this base class are static.
      */

     IRCFilter() {}

    /**
     * <p>Why a stream call failed, as one log segment and no stack trace. The
     * exception's own words are the finding when it has any: "Read timed out" is our read
     * timeout, "Socket closed" is a session the other filter already ended. A failure
     * with no message is named by its class, which is the only diagnosis the JDK left -
     * SocketTimeoutException and SocketException are different findings and both are
     * IOExceptions.
     * <p>The cause is carried too, because streaming wraps what it knows: the
     * socket's input stream throws {@code IOException("Input stream error")} with
     * the real reason - a reset, an inactivity timeout, a hard disconnect -
     * attached as its cause. Printing the wrapper alone left every IRC teardown
     * reading as the same four words.
     *
     * @param e the failure to name, non-null
     * @return the message, or the class name when there is none, then the same for the
     *         cause after a {@code * Cause: } segment
     * @since 0.9.72+
     */
    static String failureReason(IOException e) {
        String rv = failureName(e);
        Throwable cause = e.getCause();
        if (cause != null)
            rv += " * Cause: " + failureName(cause);
        return rv;
    }

    /**
     * <p>One throwable as its own words, on one line: a cause's message may itself
     * carry newlines, and the result goes after an arrow.
     * <p>The class name is dropped when the throwable speaks for itself. A teardown read
     * {@code -> IOException: Input stream error * Cause: I2PSocketException: Connection
     * was reset} - the finding was in the words both sides already had, and the two class
     * names were 25 characters of noise that pushed the row past the column limit.
     *
     * @param t the throwable to name, non-null
     * @return the message, capitalised, or the class name when there is no message
     */
    private static String failureName(Throwable t) {
        String msg = t.getMessage();
        if (msg != null) {
            msg = msg.replace('\n', ' ').replace('\r', ' ').trim();
            if (!msg.isEmpty())
                return Log.capitalized(msg);
        }
        return t.getClass().getSimpleName();
    }

    /**
     * <p>Whether a stream failure is only the echo of a teardown the other filter
     * already reported: the first filter to notice a break closes the socket, and
     * the other one then fails with "Socket closed" and nothing else.
     *
     * @param e the failure to classify, non-null
     * @return true when the failure says the socket was closed locally
     * @since 0.9.72+
     */
    static boolean isLocalClose(IOException e) {
        return isClosedMessage(e) || (e.getCause() != null && isClosedMessage(e.getCause()));
    }

    /**
     * <p>Whether one throwable carries streaming's local-close message.
     *
     * @param t the throwable to test, non-null
     * @return true when its message is exactly "Socket closed"
     */
    private static boolean isClosedMessage(Throwable t) {
        return "Socket closed".equals(t.getMessage());
    }

    /** <p>Characters of protocol line an echo carries before cutting it. */
    private static final int ECHO_MAX = 72;

    /**
     * <p>The log form of one protocol line the filter passed through unchanged.
     * <p>An IRC wire line runs to 512 characters (rfc1459 sec. 2.3) and is one
     * indivisible value, so it is cut rather than wrapped: all 5,219 echoed rows
     * in a 75-minute window ran past the log's width, the longest to 479
     * columns. The real length is reported beside the cut, so a reader knows how
     * much of the line is missing.
     *
     * @param line the protocol line to echo, non-null
     * @return the line, cut at {@link #ECHO_MAX} characters with its full length
     *         after it when the cut was needed
     * @since 0.9.72+
     */
    static String echo(String line) {
        if (line.length() <= ECHO_MAX) {return line;}
        return line.substring(0, ECHO_MAX) + " * Cut at " + ECHO_MAX + " of " + line.length() + " bytes";
    }

    /**
     * <p>The command word of a protocol line - a numeric reply, or the verb - with
     * any server prefix and everything after the command left out.
     *
     * @param line the protocol line, non-null
     * @return the command word in upper case, empty if the line carries none
     * @since 0.9.72+
     */
    static String commandOf(String line) {
        String s = line;
        if (s.startsWith(":")) {
            int sp = s.indexOf(' ');
            if (sp < 0) {return "";}
            s = s.substring(sp + 1);
        }
        int sp = s.indexOf(' ');
        return (sp < 0 ? s : s.substring(0, sp)).toUpperCase(Locale.US);
    }

    /**
     * <p>Whether an echoed line is traffic the filter only forwards.
     * <p>The echo exists to follow what the filter does to a line, and 70% of
     * the rows it produced in a 75-minute window were lines the filter never
     * touches: WHOIS listings (352, 353), the MOTD block, and the keepalive
     * pair. A numeric reply is echoed when it carries an error (400-599), which
     * is a finding a reader needs, and the AWAY lines the bridge sends for
     * other users are not ours.
     *
     * @param line the protocol line about to be echoed, non-null
     * @return true if the echo should be skipped
     * @since 0.9.72+
     */
    static boolean isChatter(String line) {
        String cmd = commandOf(line);
        if (cmd.isEmpty()) {return true;}
        if ("PING".equals(cmd) || "PONG".equals(cmd) || "AWAY".equals(cmd)) {return true;}
        if (isNumeric(cmd)) {
            int n = Integer.parseInt(cmd);
            return n < 400 || n > 599;
        }
        return false;
    }

    /**
     * <p>Whether the line is part of the MOTD block - 372 body, 375 start, 376 end.
     * Those are counted and reported as one row rather than echoed one by one.
     *
     * @param line the protocol line, non-null
     * @return true if the line belongs to the MOTD block
     * @since 0.9.72+
     */
    static boolean isMotd(String line) {
        String cmd = commandOf(line);
        return "372".equals(cmd) || "375".equals(cmd) || "376".equals(cmd);
    }

    /**
     * <p>Whether the line is numeric 376, the last line of the MOTD block, where
     * the count of the block is reported.
     *
     * @param line the protocol line, non-null
     * @return true if the MOTD block ends here
     * @since 0.9.72+
     */
    static boolean isMotdEnd(String line) {
        return "376".equals(commandOf(line));
    }

    /**
     * <p>Whether a command word is a three-digit numeric reply, the only form an
     * IRC server numbers a response in.
     *
     * @param cmd the command word from {@link #commandOf(String)}
     * @return true if it is numeric
     */
    private static boolean isNumeric(String cmd) {
        return cmd.length() == 3 && cmd.chars().allMatch(Character::isDigit);
    }

    /** <p>Whether inbound DCC connections are allowed at all. */
    private static final boolean ALLOW_ALL_DCC_IN = false;
    /** <p>Does not override DCC handling. */
    private static final boolean ALLOW_ALL_CTCP_IN = false;
    /** <p>Does not override DCC handling. */
    private static final boolean ALLOW_ALL_CTCP_OUT = false;

    /** <p>Commands accepted from the remote side. */
    private static final Set<String> _allowedInbound;
    static {
        final String[] allowedCommands =
        {
                // "NOTICE", // can contain CTCP
                "PING",
                //"PONG",
                "MODE",
                "JOIN",
                "NICK",
                "QUIT",
                "PART",
                "WALLOPS",
                "ERROR",
                "KICK",
                "H", // "hide operator status" (after kicking an op)
                "TOPIC",
                "AUTHENTICATE", // SASL, also requires CAP below
                // http://tools.ietf.org/html/draft-mitchell-irc-capabilities-01
                "CAP",
                "PROTOCTL",
                "AWAY",
                "ACCOUNT",  // https://ircv3.net/specs/extensions/account-notify
                "CHGHOST"   // https://ircv3.net/specs/extensions/chghost
        };
        _allowedInbound = new HashSet<>(Arrays.asList(allowedCommands));
    }

    /**
     *
     * <p>Modify or filter a single inbound line.
     *
     * @param s the single inbound line to filter, without its trailing newline
     * @param expectedPong holds the PONG token a three field PING expects back; reset on use
     * @param helper may be null
     * @return the original or modified line, or null if it should be dropped.
     */
    public static String inboundFilter(String s, StringBuffer expectedPong, DCCHelper helper) {

        String[] field = DataHelper.split(s, " ", 5);
        String command;
        int idx=0;


        try {
            // https://www.unrealircd.org/docs/Message_tags
            // https://ircv3.net/specs/extensions/message-tags.html
            if (field[0].charAt(0) == '@')
                idx++;
            if (field[idx].charAt(0) == ':')
                idx++;
            command = field[idx++].toUpperCase(Locale.US);
        } catch (IndexOutOfBoundsException ioobe) {
            // server sent borked command?
           return null;
        }

        idx++; //skip victim

        // Allow numerical responses
        try {
            Integer.parseInt(command);
            return s;
        } catch(NumberFormatException nfe){ /* ignored */ }


        if ("PONG".equals(command)) {
            // Replace the server's PONG (e.g. ":irc.freshcoffee.i2p PONG irc.freshcoffee.i2p :12345678")
            // with the exact reply filterPing staged for our rewritten PING — "PONG <serverLocation> :<nonce>"
            // built from what the client itself sent, so a client is satisfied whatever address it
            // believes it has, and no real proxy address is disclosed. The caller appends only the
            // line terminator. If we haven't PINGed them, or the PING we sent isn't something we
            // know how to filter, expectedPong is blank and the line passes through unchanged.
            String pong = expectedPong.length() > 0 ? expectedPong.toString() : s;
            expectedPong.setLength(0);
            return pong;
        }

        // Allow all allowedCommands
        if (_allowedInbound.contains(command)) {
                return s;
        }

        // Allow PRIVMSG, but block CTCP.
        if("PRIVMSG".equals(command) || "NOTICE".equals(command)) {
            if (idx >= field.length)
                return null;  // bare PRIVMSG/NOTICE, nothing to filter
            // The first field of the message body. A message tag or a server
            // prefix shifts the body one field to the right, and the split limit
            // then leaves the tail of the body in the last field, so collect every
            // field from here on rather than the one the code used to add.
            int body = idx;
            StringBuilder msgBuf = new StringBuilder(field[body]);
            for (int i = body + 1; i < field.length; i++)
                msgBuf.append(' ').append(field[i]);
            String msg = msgBuf.toString();

            if(msg.indexOf(0x01) >= 0) // CTCP marker ^A can be anywhere, not just immediately after the ':'
            {
                // CTCP

                // don't even try to parse multiple CTCP in the same message
                int count = 0;
                for (int i = 0; i < msg.length(); i++) {
                    if (msg.charAt(i) == 0x01)
                        count++;
                }
                if (count != 2)
                    return null;

                msg=msg.substring(2);
                if(msg.startsWith("ACTION ")) {
                    // /me says hello
                    return s;
                }
                if (msg.startsWith("DCC ")) {
                    StringBuilder buf = new StringBuilder(128);
                    for (int i = 0; i < body; i++) {
                        buf.append(field[i]).append(' ');
                    }
                    buf.append(":\001DCC ");
                    return filterDCCIn(buf.toString(), msg.substring(4), helper);
                }
                // XDCC looks safe, ip/port happens over regular DCC
                // http://en.wikipedia.org/wiki/XDCC
                if (msg.toUpperCase(Locale.US).startsWith("XDCC ") && helper != null && helper.isEnabled())
                    return s;
                if (ALLOW_ALL_CTCP_IN)
                    return s;
                return null; // Block all other ctcp
            }
            return s;
        }

        // Block the rest
        return null;
    }

    /** <p>Commands accepted from the local side. */
    private static final Set<String> _allowedOutbound;
    static {
        final String[] allowedCommands =
        {
                // Commands that regular users might use
                "ACCEPT", // Inspircd's m_callerid.so module
                "ADMIN",
                "AUTHENTICATE", // SASL, also requires CAP below
                "AWAY",    // should be harmless
                "CAP",     // http://tools.ietf.org/html/draft-mitchell-irc-capabilities-01
                "COMMANDS",
                "CYCLE",
                "DCCALLOW",
                "DEVOICE",
                "FPART",
                "HELPME", "HELPOP",  // helpop is what unrealircd uses by default
                "INVITE",
                "ISON",    // jIRCii uses this for a ping (response is 303)
                "JOIN",
                "KICK",
                "KNOCK",
                "LINKS",
                "LIST",
                "LUSERS",
                "MAP", // seems safe enough, the ircd should protect themselves though
                "MODE",
                "MOTD",
                "NAMES",
                "NICK",
                // "NOTICE", // can contain CTCP
                "OPER",
                // "PART", // replace with filtered PART to hide client part messages
                "PASS",
                // "PING",
                "PONG",
                "PROTOCTL",
                // "QUIT", // replace with a filtered QUIT to hide client quit messages
                "RULES",
                "SETNAME",
                "SILENCE",
                "SSLINFO",
                "STATS",
                "TBAN",
                "TITLE",
                "TOPIC",
                "UNINVITE",
                "USERHOST",
                "USERS", // RFC 2812 administrative query, no client-visible data
                "VHOST",
                "WATCH",
                "WHO",
                "WHOIS",
                "WHOWAS",
                // the next few are default aliases on unreal (+ anope)
                "BOTSERV", "BS",
                "CHANSERV", "CS",
                "HELPSERV",
                "HOSTSERV", "HS",
                "MEMOSERV", "MS",
                "NICKSERV", "NS",
                "OPERSERV", "OS",
                "STATSERV",
                // IRCop commands
                "ADCHAT",
                "ADDMOTD",
                "ADDOMOTD",
                "CBAN",
                "CHATOPS",
                "CHECK",
                "CHGHOST",
                "CHGIDENT",
                "CHGNAME",
                "CLOSE",
                "DCCDENY",
                "DIE",
                "ELINE",
                "FILTER",
                "GLINE",
                "GLOBOPS",
                "GZLINE",
                "HTM", // "High Traffic Mode"
                "JUMPSERVER",
                "KILL",
                "KLINE",
                "LOADMODULE",
                "LOCKSERV",
                "LOCOPS",
                "MKPASSWD",
                "NACHAT",
                "NICKLOCK",
                "NICKUNLOCK",
                "OLINE",
                "OPERMOTD",
                "REHASH",
                "RELOADMODULE",
                "RESTART",
                "RLINE",
                "SAJOIN",
                "SAKICK",
                "SAMODE",
                "SANICK",
                "SAPART",
                "SATOPIC",
                "SDESC",
                "SETHOST",
                "SETIDENT",
                "SHUN",
                "SPAMFILTER",
                "SQUIT",
                "TEMPSHUN",
                "TLINE",
                "UNDCCDENY",
                "UNLOCKSERV",
                "WALLOPS",
                "ZLINE"
        };
        _allowedOutbound = new HashSet<>(Arrays.asList(allowedCommands));
    }

    /**
     *
     * <p>Modify or filter a single outbound line.
     *
     * @param s the single outbound line to filter, without its trailing newline
     * @param expectedPong cleared, then filled by filterPing with the PONG a 3-field PING expects
     * @param helper may be null
     * @return the original or modified line, or null if it should be dropped.
     */
    public static String outboundFilter(String s, StringBuffer expectedPong, DCCHelper helper) {

        String[] field = DataHelper.split(s, " ", 4);

        if(field[0].isEmpty())
            return null; // leading space, so the command field is empty

        if(field[0].charAt(0)==':')
            return null; // server prefix on a client-to-server line, not a command

        int idx = 0;
        // https://www.unrealircd.org/docs/Message_tags
        // https://ircv3.net/specs/extensions/message-tags.html
        if (field[0].charAt(0) == '@')
            idx++;
        // A line that is only a tag has no command to filter, and reading past the
        // end of the line used to throw an AIOOBE that IrcOutboundFilter turned
        // into a dropped tunnel.
        if (idx >= field.length)
            return null;
        String command = field[idx++].toUpperCase(Locale.US);

        if ("PING".equals(command))
            return filterPing(field, idx, expectedPong);

        // Allow all allowedCommands
        if (_allowedOutbound.contains(command))
            return s;

        // mIRC sends "NOTICE user :DCC Send file (IP)"
        // in addition to the CTCP version
        if ("NOTICE".equals(command)) {
            if (field.length < idx + 2)
                return s;  // invalid, allow server response
            String msg = field[idx + 1];
            if (msg.startsWith(":DCC "))
                return filterDCCOut(field[idx - 1] + ' ' + field[idx] + " :DCC ", msg.substring(5), helper);
            // fall through
        }

        // Allow PRIVMSG, but block CTCP (except ACTION).
        if ("PRIVMSG".equals(command) || "NOTICE".equals(command))
            return filterPrivmsgOrNotice(s, field, idx, helper);

        if ("USER".equals(command))
            return filterUser(s, field, idx);

        if ("PART".equals(command)) {
            if (idx >= field.length)
                return null;  // bare PART, no channel to rewrite
            // hide client message
            return "PART " + field[idx] + " :leaving";
        }

        if ("QUIT".equals(command)) {
            return "QUIT :leaving";
        }

        // Block the rest
        return null;
    }

    /**
     * <p>Rewrite a PING so the server replies to a nonce we remember.
     * Rewriting avoids sending our proxy's IP address in the PONG.
     *
     * @param field the split line
     * @param idx index of the command in field
     * @param expectedPong filled with the expected PONG for a 3-field PING
     * @return the rewritten line, or null if it should be dropped
     */
    private static String filterPing(String[] field, int idx, StringBuffer expectedPong) {
        // Most clients just send a PING and are happy with any old PONG.  Others,
        // like BitchX, actually expect certain behavior.  It sends two different pings:
        // "PING :irc.freshcoffee.i2p" and "PING 1234567890 127.0.0.1" (where the IP is the proxy)
        // the PONG to the former seems to be "PONG 127.0.0.1", while the PONG to the later is
        // ":irc.freshcoffee.i2p PONG irc.freshcoffe.i2p :1234567890".
        // We don't want to send them our proxy's IP address, so we need to rewrite the PING
        // sent to the server, but when we get a PONG back, use what we expected, rather than
        // what they sent.
        String rv = null;
        expectedPong.setLength(0);
        if (field.length == idx) { // PING
            rv = "PING";
            // If we aren't rewriting the PING don't rewrite the PONG
        } else if (field.length == idx + 1) { // PING nonce
            rv = "PING " + field[idx];
            // If we aren't rewriting the PING don't rewrite the PONG
        } else if (field.length == idx + 2) { // PING nonce serverLocation
            rv = "PING " + field[idx];
            expectedPong.append("PONG ").append(field[idx + 1]).append(" :").append(field[idx]); // PONG serverLocation nonce
        } else {
            rv = null;
        }

        return rv;
    }

    /**
     * <p>Allow PRIVMSG/NOTICE, blocking CTCP (except ACTION, DCC, and XDCC).
     *
     * @param s the original line
     * @param field the split line
     * @param idx index of the message target, the field after the command
     * @param helper may be null
     * @return the original or rewritten line, or null if it should be dropped
     */
    private static String filterPrivmsgOrNotice(String s, String[] field, int idx, DCCHelper helper) {
        if (field.length < idx + 2)
            return s;  // invalid, allow server response
        // Collect the whole message body. A message tag shifts the fields, and the
        // split limit folds the tail of the body into the last field, so one extra
        // field is not enough to rebuild it.
        StringBuilder msgBuf = new StringBuilder(field[idx + 1]);
        for (int i = idx + 2; i < field.length; i++)
            msgBuf.append(' ').append(field[i]);
        String msg = msgBuf.toString();

        if (msg.indexOf(0x01) >= 0) { // CTCP marker ^A can be anywhere, not just immediately after the ':'
            // CTCP

            // don't even try to parse multiple CTCP in the same message
            int count = 0;
            for (int i = 0; i < msg.length(); i++) {
                if (msg.charAt(i) == 0x01)
                    count++;
            }
            if (count != 2)
                return null;

            msg = msg.substring(2);
            if (msg.startsWith("ACTION ")) {
                // /me says hello
                return s;
            }
            if (msg.startsWith("DCC "))
                return filterDCCOut(field[idx - 1] + ' ' + field[idx] + " :\001DCC ", msg.substring(4), helper);
            // XDCC looks safe, ip/port happens over regular DCC
            // http://en.wikipedia.org/wiki/XDCC
            if (msg.toUpperCase(Locale.US).startsWith("XDCC ") && helper != null && helper.isEnabled())
                return s;
            if (ALLOW_ALL_CTCP_OUT)
                return s;
            return null; // Block all other ctcp
        }
        return s;
    }

    /**
     * <p>Sanitize a USER line, replacing hostname and servername.
     *
     * @param s the original line
     * @param field the split line
     * @param idx index of the command in field
     * @return the rewritten line
     */
    private static String filterUser(String s, String[] field, int idx) {
        // USER <username> <hostname> <servername> <realname> (RFC 1459)
        // USER <user> <mode> <unused> <realname> (RFC 2812)
        // <realname> may contain spaces, and thus must be prefixed with a colon.
        if (field.length < idx + 3)
            return s;  // invalid, allow server response
        // Replace hostname/servername; pass numeric mode and unused '*' through unchanged
        String hostname = field[idx + 1];
        try {
            Integer.parseInt(hostname);
            // mode
        } catch (NumberFormatException nfe) {
            hostname = "hostname";
        }
        // Warning: max field size is 4, so servername or unused is combined with realname
        // in field[idx + 2]
        String servername;
        if (field[idx + 2].startsWith("* "))
            servername = "*";
        else
            servername = "localhost";
        String realname;
        int cidx = field[idx + 2].lastIndexOf(':');
        if (cidx < 0)
            realname = "realname";
        else
            realname = field[idx + 2].substring(cidx + 1);
        return "USER " + field[idx] + ' ' + hostname + ' ' + servername + " :" + realname;
    }

    /**
     * <p>Rewrites a DCC line arriving from the IRC server into the form the local
     * chat client understands — the I2P destination and port we advertised
     * become the clearnet address and port it expects. Any other DCC line is
     * blocked rather than rewritten.
     * <table class="doc-table">
     * <caption>Inbound DCC lines</caption>
     * <thead>
     * <tr><th scope="col">As it arrives</th><th scope="col">As we forward it</th></tr>
     * </thead>
     * <tbody>
     * <tr><td><code>DCC CHAT chat xxx.b32.i2p i2p-port</code></td>
     * <td><code>DCC CHAT chat IP port</code></td></tr>
     * <tr><td><code>DCC SEND file xxx.b32.i2p i2p-port length</code></td>
     * <td><code>DCC SEND file IP port length</code></td></tr>
     * <tr><td><code>DCC RESUME file i2p-port offset</code></td>
     * <td><code>DCC RESUME file port offset</code></td></tr>
     * <tr><td><code>DCC ACCEPT file i2p-port offset</code></td>
     * <td><code>DCC ACCEPT file port offset</code></td></tr>
     * <tr><td>any other <code>DCC</code> line</td><td>blocked, returns null</td></tr>
     * </tbody>
     * </table>
     *
     * @param pfx the message through the "DCC " part
     * @param msg the message after the "DCC " part
     * @param helper may be null
     * @return the sanitized message or null to block
     * @since 0.8.9
     */
    private static String filterDCCIn(String pfx, String msg, DCCHelper helper) {
        // strip trailing ctcp (other one is in pfx)
        int ctcp = msg.indexOf(0x01);
        if (ctcp > 0)
            msg = msg.substring(0, ctcp);
        String[] args = DataHelper.split(msg, " ", 5);
        if (args.length <= 0)
            return null;
        String type = args[0];
        boolean haveIP = true;
        // no IP in these, replace port only
        if (type.equals("RESUME") || type.equals("ACCEPT")) {
            haveIP = false;
        } else if (!(type.equals("CHAT") || type.equals("SEND"))) {
            if (ALLOW_ALL_DCC_IN) {
                if (ctcp > 0)
                    return pfx + msg + (char) 0x01;
                return pfx + msg;
            }
            return null;
        }
        if (helper == null || !helper.isEnabled())
            return null;
        if (args.length < 3)
            return null;
        if (haveIP && args.length < 4)
            return null;
        String arg = args[1];
        int nextArg = 2;
        String b32 = null;
        if (haveIP)
            b32 = args[nextArg++];
        int cPort;
        try {
            String cp = args[nextArg++];
            cPort = Integer.parseInt(cp);
        } catch (NumberFormatException nfe) {
            return null;
        }
        if (cPort < 0 || cPort > 65535)
            return null;

        int port = -1;
        if (haveIP) {
            if (cPort > 0)
                port = helper.newIncoming(b32, cPort, type);
            else
                // "reverse/firewall DCC" - send it through without tracking
                port = cPort;
        } else if (type.equals("ACCEPT")) {
            port = helper.acceptIncoming(cPort);
        } else if (type.equals("RESUME")) {
            port = helper.resumeIncoming(cPort);
        }
        if (port < 0)
            return null;
        StringBuilder buf = new StringBuilder(256);
        buf.append(pfx)
           .append(type).append(' ').append(arg).append(' ');
        if (haveIP) {
            if (port > 0) {
                byte[] myIP = helper.getLocalAddress();
                buf.append(DataHelper.fromLong(myIP, 0, myIP.length)).append(' ');
            } else {
                // "reverse/firewall DCC" - set dummy IP and send it through
                buf.append("0 ");
            }
        }
        buf.append(port);
        while (args.length > nextArg) {
            buf.append(' ').append(args[nextArg++]);
        }
        if (pfx.indexOf(0x01) >= 0)
            buf.append((char) 0x01);
        return buf.toString();
    }

    /**
     * <p>Rewrites a DCC line leaving the local chat client into the form our
     * tunnels answer — the clearnet address and port the client named become
     * the I2P destination and port of the DCC tunnel we set up for it. Any
     * other DCC line is blocked rather than rewritten.
     * <table class="doc-table">
     * <caption>Outbound DCC lines</caption>
     * <thead>
     * <tr><th scope="col">As the client sends it</th><th scope="col">As we forward it</th></tr>
     * </thead>
     * <tbody>
     * <tr><td><code>DCC CHAT chat IP port</code></td>
     * <td><code>DCC CHAT chat xxx.b32.i2p i2p-port</code></td></tr>
     * <tr><td><code>DCC SEND file IP port length</code></td>
     * <td><code>DCC SEND file xxx.b32.i2p i2p-port length</code></td></tr>
     * <tr><td><code>DCC RESUME file port offset</code></td>
     * <td><code>DCC RESUME file i2p-port offset</code></td></tr>
     * <tr><td><code>DCC ACCEPT file port offset</code></td>
     * <td><code>DCC ACCEPT file i2p-port offset</code></td></tr>
     * <tr><td>any other <code>DCC</code> line</td><td>blocked, returns null</td></tr>
     * </tbody>
     * </table>
     *
     * @param pfx the message through the "DCC " part
     * @param msg the message after the "DCC " part
     * @param helper may be null
     * @return the sanitized message or null to block
     * @since 0.8.9
     */
    private static String filterDCCOut(String pfx, String msg, DCCHelper helper) {
        // strip trailing ctcp (other one is in pfx)
        int ctcp = msg.indexOf(0x01);
        if (ctcp > 0)
            msg = msg.substring(0, ctcp);
        String[] args = DataHelper.split(msg, " ", 5);
        if (args.length <= 0)
            return null;
        String type = args[0];
        boolean haveIP = true;
        // no IP in these, replace port only
        if (type.equals("RESUME") || type.equals("ACCEPT")) {
            haveIP = false;
        } else if (!(type.equals("CHAT") || type.equals("SEND"))) {
            // "DCC xxx -> null", the contract this method's javadoc states and the
            // inbound filter already keeps. An unrecognised type carries no IP to
            // rewrite, and forwarding it allocated a DCC proxy port and opened an
            // outbound connection for a transfer nobody asked for.
            return null;
        }
        if (helper == null || !helper.isEnabled())
            return null;
        if (args.length < 3)
            return null;
        if (haveIP && args.length < 4)
            return null;
        String arg = args[1];
        byte[] ip = null;
        int nextArg = 2;
        if (haveIP) {
            try {
                String ips = args[nextArg++];
                long ipl = Long.parseLong(ips);
                if (ipl < 0x01000000) {
                    // "reverse/firewall DCC"
                    // http://en.wikipedia.org/wiki/Direct_Client-to-Client
                    // xchat sends an IP of 199 and a port of 0
                    Log log = new Log(IRCFilter.class);
                    log.logAlways(Log.WARN, "Reverse / Firewall DCC, IP = 0x" + Long.toHexString(ipl));
                }
                ip = DataHelper.toLong(4, ipl);
            } catch (NumberFormatException nfe) {
                return null;
            }
        }
        int cPort;
        try {
            String cp = args[nextArg++];
            cPort = Integer.parseInt(cp);
        } catch (NumberFormatException nfe) {
            return null;
        }
        if (cPort < 0 || cPort > 65535)
            return null;

        int port = -1;
        if (haveIP) {
            if (cPort > 0) {
                // A nonzero port with a first octet of 0 is not a usable IPv4
                // destination; substitute loopback so the connect stays local.
                if (ip[0] == 0)
                    ip = new byte[] {127, 0, 0, 1};
                port = helper.newOutgoing(ip, cPort, type);
            } else {
                // "reverse/firewall DCC" - send it through without tracking
                Log log = new Log(IRCFilter.class);
                log.logAlways(Log.WARN, "Reverse / Firewall DCC, port: 0");
                port = cPort;
            }
        } else if (type.equals("ACCEPT")) {
            port = helper.acceptOutgoing(cPort);
        } else if (type.equals("RESUME")) {
            port = helper.resumeOutgoing(cPort);
        }
        if (port < 0)
            return null;
        StringBuilder buf = new StringBuilder(256);
        buf.append(pfx)
           .append(type).append(' ').append(arg).append(' ');
        if (haveIP) {
            if (port > 0)
                buf.append(helper.getB32Hostname()).append(' ');
            else
                // "reverse/firewall DCC" - set dummy IP and send it through
                buf.append("0 ");
        }
        buf.append(port);
        while (args.length > nextArg) {
            buf.append(' ').append(args[nextArg++]);
        }
        if (pfx.indexOf(0x01) >= 0)
            buf.append((char) 0x01);
        return buf.toString();
    }
}
