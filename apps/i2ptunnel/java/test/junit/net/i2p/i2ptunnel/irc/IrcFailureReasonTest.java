package net.i2p.i2ptunnel.irc;

import static org.junit.Assert.*;

import java.io.IOException;
import java.net.SocketException;
import java.net.SocketTimeoutException;

import org.junit.Test;

/**
 * <p>Tests how a filter teardown names its cause in one log segment: the exception's
 * own words when it has any, its class when the JDK left it speechless, and never a
 * stack trace at WARN.
 * <p>The row used to lead with the class of every failure, so a teardown read
 * {@code -> IOException: Input stream error * Cause: I2PSocketException: Connection was
 * reset} - the finding was in the words both halves already had, and the class names
 * were noise that pushed the line past the column limit.
 *
 * @since 0.9.72+
 */
public class IrcFailureReasonTest {

    /**
     * <p>Runs the cases; the reason is built from the throwable it is handed, so no
     * tunnel, stream or session is needed.
     */
    public IrcFailureReasonTest() {
    }

    /** <p>Our own read timeout says so in words; the class adds nothing to them. */
    @Test
    public void readTimeoutSaysWhatTimedOut() {
        assertEquals("Read timed out",
                     IRCFilter.failureReason(new SocketTimeoutException("Read timed out")));
    }

    /** <p>A locally closed socket is named by the message, not by {@code IOException}. */
    @Test
    public void closedSocketSaysSo() {
        assertEquals("Socket closed", IRCFilter.failureReason(new IOException("Socket closed")));
    }

    /**
     * <p>A failure the JDK leaves message-less is diagnosed by its class, and a subclass
     * is named rather than the type it extends - SocketException and
     * SocketTimeoutException are different findings and both are IOExceptions.
     */
    @Test
    public void aMessageLessFailureIsNamedByItsClass() {
        assertEquals("ConnectException",
                     IRCFilter.failureReason(new java.net.ConnectException()));
    }

    /** <p>A null message still names the class. */
    @Test
    public void nullMessageStillNamesTheClass() {
        assertEquals("SocketException", IRCFilter.failureReason(new SocketException()));
    }

    /** <p>An empty message is no message, so the class names it instead. */
    @Test
    public void emptyMessageStillNamesTheClass() {
        assertEquals("SocketException", IRCFilter.failureReason(new SocketException("")));
    }

    /** <p>A message that is only whitespace is no message either. */
    @Test
    public void blankMessageStillNamesTheClass() {
        assertEquals("SocketException", IRCFilter.failureReason(new SocketException("   ")));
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
     * cause made every IRC teardown read as the same four words, so both halves
     * are kept - the wrapper's words and the reason underneath them.
     */
    @Test
    public void causeIsCarried() {
        IOException wrapper = new IOException("Input stream error");
        wrapper.initCause(new IOException("Inactivity timeout"));
        assertEquals("Input stream error * Cause: Inactivity timeout",
                     IRCFilter.failureReason(wrapper));
    }

    /** <p>A cause with no message still names its class. */
    @Test
    public void causeWithoutMessageStillNamed() {
        IOException wrapper = new IOException("Input stream error");
        wrapper.initCause(new java.net.SocketException());
        assertEquals("Input stream error * Cause: SocketException",
                     IRCFilter.failureReason(wrapper));
    }

    /** <p>A cause's own newlines are flattened - the reason is one segment on one line. */
    @Test
    public void causeStaysOnOneLine() {
        IOException wrapper = new IOException("Input stream error");
        wrapper.initCause(new IOException("first line\nsecond line"));
        String reason = IRCFilter.failureReason(wrapper);
        assertEquals(1, reason.split("\n").length);
        assertEquals("Input stream error * Cause: First line second line", reason);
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
