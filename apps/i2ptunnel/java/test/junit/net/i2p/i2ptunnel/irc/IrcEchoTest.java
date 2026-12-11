package net.i2p.i2ptunnel.irc;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import org.junit.Test;

/**
 * <p>Tests the log form of an echoed IRC protocol line: that a wire line too wide
 * for the log is cut with its real length beside it rather than wrapped, and
 * that the lines the filter only forwards - WHOIS, the MOTD block, the
 * keepalive pair - are classified out of the echo while an error numeric and
 * the traffic the tunnel carries are kept.
 *
 * @since 0.9.72+
 */
public class IrcEchoTest {

    /** <p>Width the cut has to keep the emitted row inside. */
    private static final int WIDTH = 100;

    /**
     * <p>A line that already fits is echoed unchanged - the cut is not applied
     * early and nothing is added to it.
     */
    @Test
    public void shortLineIsEchoedWhole() {
        String line = ":dr|z3d MODE dr|z3d :+iwxT";
        assertEquals(line, IRCFilter.echo(line));
    }

    /**
     * <p>A wire line is one indivisible value, so an over-wide one is cut and its
     * true length reported beside the cut, and the result still stays inside
     * the log's width.
     */
    @Test
    public void longLineIsCutWithItsLengthBesideTheCut() {
        StringBuilder buf = new StringBuilder();
        for (int i = 0; i < 486; i++) {buf.append('x');}
        String line = buf.toString();
        String echo = IRCFilter.echo(line);
        assertTrue("[" + echo.length() + "]", echo.length() <= WIDTH);
        assertTrue("[" + echo + "]", echo.startsWith(line.substring(0, 72)));
        assertTrue("[" + echo + "]", !echo.substring(72).contains("x"));
        assertTrue("[" + echo + "]", echo.contains("Cut at 72 of 486 bytes"));
    }

    /**
     * <p>The command word is the numeric or the verb, with the server prefix and
     * everything after the command left out.
     */
    @Test
    public void commandOfSkipsTheServerPrefix() {
        assertEquals("372", IRCFilter.commandOf(":irc.postman.i2p 372 dr|z3d :- "));
        assertEquals("NOTICE", IRCFilter.commandOf(":NickServ!NickServ@services.irc.postman.i2p " +
                                                  "NOTICE dr|z3d :This nickname is registered."));
        assertEquals("PING", IRCFilter.commandOf("PING :irc.postman.i2p"));
        assertEquals("455", IRCFilter.commandOf(":irc.postman.i2p 455 dr|z3d :Your username " +
                                               "dr|z3d contained the invalid character(s) |"));
    }

    /**
     * <p>WHOIS listings, the MOTD block, the keepalive pair and the bridge's AWAY
     * lines are the 70% of echo rows the filter never acts on.
     */
    @Test
    public void chatterIsWhatTheFilterOnlyForwards() {
        String[] chatter = {":irc.postman.i2p 352 dr|z3d u@h * irc :0 End of /WHOIS list.",
                            ":irc.postman.i2p 353 dr|z3d = #i2p-dev :makoto",
                            ":irc.postman.i2p 375 dr|z3d :- Message of the Day",
                            ":irc.postman.i2p 372 dr|z3d :- postman@mail.i2p",
                            ":irc.postman.i2p 376 dr|z3d :End of /MOTD command.",
                            ":irc.postman.i2p PONG irc.postman.i2p :LAG1796316694096",
                            "PING :irc.postman.i2p",
                            ":someone!user@host AWAY :brb"};
        for (String line : chatter) {
            assertTrue("[" + line + "]", IRCFilter.isChatter(line));
        }
    }

    /**
     * <p>A numeric reply that carries an error is a finding, not chatter - the
     * reader needs the server's reason for a nickname or a username being
     * refused.
     */
    @Test
    public void errorNumericsAreNotChatter() {
        String[] errors = {":irc.postman.i2p 455 dr|z3d :Your username contained " +
                           "an invalid character",
                           ":irc.postman.i2p 433 dr|z3d dr|z3d :Nickname is already in use",
                           ":irc.postman.i2p 502 dr|z3d :Cannot change user while registered"};
        for (String line : errors) {
            assertFalse("[" + line + "]", IRCFilter.isChatter(line));
        }
    }

    /**
     * <p>The traffic the tunnel is carrying is not chatter either: a channel line,
     * a join or a mode change is what a reader of the echo is looking for.
     */
    @Test
    public void carriedTrafficIsNotChatter() {
        String[] kept = {"PRIVMSG #i2p-dev :hello",
                         ":NickServ!NickServ@services.irc.postman.i2p " +
                         "NOTICE dr|z3d :You have 30 seconds",
                         ":someone!user@host JOIN :#i2p-dev",
                         ":dr|z3d MODE dr|z3d :+iwxT",
                         ":someone!user@host QUIT :Ping timeout",
                         "NICK dr|z3d"};
        for (String line : kept) {
            assertFalse("[" + line + "]", IRCFilter.isChatter(line));
        }
    }

    /**
     * <p>The MOTD block is recognised across its three numerics and reported at
     * its end, so the block becomes one row instead of one per line.
     */
    @Test
    public void motdBlockIsCountedAndEndsAt376() {
        assertTrue(IRCFilter.isMotd(":irc.postman.i2p 375 dr|z3d :- Message of the Day"));
        assertTrue(IRCFilter.isMotd(":irc.postman.i2p 372 dr|z3d :- postman@mail.i2p"));
        assertTrue(IRCFilter.isMotd(":irc.postman.i2p 376 dr|z3d :End of /MOTD command."));
        assertFalse(IRCFilter.isMotd(":irc.postman.i2p 353 dr|z3d = #i2p-dev :makoto"));
        assertTrue(IRCFilter.isMotdEnd(":irc.postman.i2p 376 dr|z3d :End of /MOTD command."));
        assertFalse(IRCFilter.isMotdEnd(":irc.postman.i2p 372 dr|z3d :- postman@mail.i2p"));
    }

    /**
     * <p>A line with no command word carries nothing to report, so it is chatter.
     */
    @Test
    public void lineWithoutACommandIsChatter() {
        assertTrue(IRCFilter.isChatter(""));
        assertTrue(IRCFilter.isChatter(":"));
    }
}
