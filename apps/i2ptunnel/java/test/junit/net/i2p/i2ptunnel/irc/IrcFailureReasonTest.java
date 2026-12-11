package net.i2p.i2ptunnel.irc;

import static org.junit.Assert.*;

import java.io.IOException;
import java.net.SocketException;
import java.net.SocketTimeoutException;

import org.junit.Test;

/**
 * <p>Tests how a filter teardown names its cause in one log segment: the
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
     * <p>A subclass is named, not the type it extends - SocketException and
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

    /** <p>No stack trace, no leading space: the result goes after an arrow on one line. */
    @Test
    public void reasonIsOneLine() {
        String reason = IRCFilter.failureReason(new IOException("Socket closed"));
        assertEquals(1, reason.split("\n").length);
        assertEquals(reason, reason.trim());
    }

    /**
     * <p>Streaming wraps what it knows: the socket's input stream throws "Input
     * stream error" with the real reason attached as the cause. Dropping the
     * cause made every IRC teardown read as the same four words.
     */
    @Test
    public void causeIsCarried() {
        IOException wrapper = new IOException("Input stream error");
        wrapper.initCause(new IOException("Inactivity timeout"));
        assertEquals("IOException: Input stream error * Cause: IOException: Inactivity timeout",
                     IRCFilter.failureReason(wrapper));
    }

    /** <p>A cause with no message still names its class. */
    @Test
    public void causeWithoutMessageStillNamed() {
        IOException wrapper = new IOException("Input stream error");
        wrapper.initCause(new java.net.SocketException());
        assertEquals("IOException: Input stream error * Cause: SocketException",
                     IRCFilter.failureReason(wrapper));
    }

    /** <p>A cause's own newlines are flattened - the reason is one segment on one line. */
    @Test
    public void causeStaysOnOneLine() {
        IOException wrapper = new IOException("Input stream error");
        wrapper.initCause(new IOException("first line\nsecond line"));
        String reason = IRCFilter.failureReason(wrapper);
        assertEquals(1, reason.split("\n").length);
        assertEquals("IOException: Input stream error * Cause: IOException: first line second line",
                     reason);
    }

    /**
     * <p>A streaming-wrapped local close is still the echo of the other filter's
     * teardown, so the cause is checked as well as the exception itself.
     */
    @Test
    public void localCloseRecognizedThroughTheWrapper() {
        IOException wrapper = new IOException("Input stream error");
        wrapper.initCause(new IOException("Socket closed"));
        assertTrue(IRCFilter.isLocalClose(wrapper));
        assertTrue("and unwrapped", IRCFilter.isLocalClose(new IOException("Socket closed")));
    }

    /** <p>Anything else is a real teardown and must be reported. */
    @Test
    public void otherFailuresAreNotLocalCloses() {
        assertFalse(IRCFilter.isLocalClose(new IOException("Input stream error")));
        IOException wrapper = new IOException("Input stream error");
        wrapper.initCause(new IOException("Hard disconnect"));
        assertFalse(IRCFilter.isLocalClose(wrapper));
        assertFalse("and a null cause is not a crash",
                    IRCFilter.isLocalClose(new java.net.SocketTimeoutException("Read timed out")));
    }
}
