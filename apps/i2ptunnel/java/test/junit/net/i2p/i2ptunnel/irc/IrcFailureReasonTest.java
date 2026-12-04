package net.i2p.i2ptunnel.irc;

import static org.junit.Assert.*;

import java.io.IOException;
import java.net.SocketException;
import java.net.SocketTimeoutException;

import org.junit.Test;

/**
 * Tests how a filter teardown names its cause in one log segment: the
 * exception's own class is what separates our read timeout from a peer that
 * hung up, so a message-only rendering would lose the diagnosis, and a
 * stack trace is not wanted at WARN.
 *
 * @since 0.9.72+
 */
public class IrcFailureReasonTest {

    @Test
    public void readTimeoutNamesItsClass() {
        assertEquals("SocketTimeoutException: Read timed out",
                     IRCFilter.failureReason(new SocketTimeoutException("Read timed out")));
    }

    @Test
    public void closedSocketNamesItsClass() {
        assertEquals("IOException: Socket closed",
                     IRCFilter.failureReason(new IOException("Socket closed")));
    }

    /**
     * A subclass is named, not the type it extends - SocketException and
     * SocketTimeoutException are different findings and both are IOExceptions.
     */
    @Test
    public void subclassIsNamedNotItsParent() {
        assertEquals("ConnectException", IRCFilter.failureReason(new java.net.ConnectException()));
    }

    @Test
    public void nullMessageStillNamesTheClass() {
        assertEquals("SocketException", IRCFilter.failureReason(new SocketException()));
    }

    @Test
    public void emptyMessageStillNamesTheClass() {
        assertEquals("SocketException", IRCFilter.failureReason(new SocketException("")));
    }

    /** No stack trace, no leading space: the result goes after an arrow on one line. */
    @Test
    public void reasonIsOneLine() {
        String reason = IRCFilter.failureReason(new IOException("Socket closed"));
        assertEquals(1, reason.split("\n").length);
        assertEquals(reason, reason.trim());
    }
}
