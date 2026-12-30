package net.i2p.util;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import java.io.IOException;
import java.io.InterruptedIOException;
import java.net.ConnectException;
import java.net.SocketException;
import java.net.SocketTimeoutException;
import java.net.UnknownHostException;
import org.junit.Test;

/**
 * <p>The reason string EepGet prints for a failed fetch, and the URL label that
 * sits beside it. A bare "-&gt; null" carries no information, and a class name
 * is a fact the reader has to look up, so a message-less socket exception is
 * named in words. A message is used as supplied, less a streaming handshake
 * clause a fetch cannot act on, cut to a length that keeps one log line one
 * line.
 *
 * @since 0.9.72+
 */
public class EepGetFailureReasonTest {

    private static final long THIRTY_S = 30 * 1000L;
    private static final long FIVE_MIN = 5 * 60 * 1000L;

    // ---- failureReason ------------------------------------------------------

    @Test
    public void messageUsedWhenPresent() {
        assertEquals("Connection reset",
                     EepGet.failureReason(new IOException("Connection reset"), THIRTY_S));
    }

    /**
     * <p>A fetch cannot act on which leg of the streaming handshake died, and the
     * clause is what pushes the line past the limit beside a long tracker URL.
     */
    @Test
    public void streamingHandshakeDetailDropped() {
        assertEquals("Connection timed out",
                     EepGet.failureReason(new IOException("Connection timed out: SYN not acknowledged"), THIRTY_S));
    }

    /**
     * <p>Only a streaming status suffix is cut - a mention of the word mid-sentence
     * and a clause with nothing before it are both kept whole.
     */
    @Test
    public void briefReasonCutsOnlyTheStreamingClause() {
        assertEquals("Connection timed out",
                     EepGet.briefReason("Connection timed out: SYN not acknowledged"));
        assertEquals("Connection reset", EepGet.briefReason("Connection reset"));
        // Not a status suffix - a mention of the word mid-sentence stays.
        assertEquals("No SYN in the payload", EepGet.briefReason("No SYN in the payload"));
        // A clause at the very front would leave nothing, so the message is kept.
        assertEquals(": SYN not acknowledged", EepGet.briefReason(": SYN not acknowledged"));
    }

    /**
     * <p>The row says more than the message does, so the message's own framing is dropped
     * from it. The arrow has already said the fetch failed, and the head has already named
     * the host it failed against: 59 of the 186 fetch-failure rows in one 78-minute window
     * opened with "Connection failed: ", and 15 columns more of the same message pointed
     * back at the host standing in front of the arrow.
     */
    @Test
    public void theReasonDropsWhatTheRowAlreadySays() {
        assertEquals("No LeaseSet",
                     EepGet.briefReason("Connection failed: No LeaseSet for destination"));
        assertEquals("Closed by remote before establishment",
                     EepGet.briefReason("Connection failed: Closed by remote before establishment"));
        // A message that is nothing but the dropped framing keeps it - the row's arrow must
        // not be left pointing at nothing.
        assertEquals("Connection failed: ", EepGet.briefReason("Connection failed: "));
        // Only the row is shortened: the exception keeps the message the tunnel and SAM
        // clients branch on.
        IOException ioe = new IOException("Connection failed: No LeaseSet for destination");
        assertEquals("No LeaseSet", EepGet.failureReason(ioe, THIRTY_S));
        assertEquals("the application still sees the constant it matches on",
                     "Connection failed: No LeaseSet for destination", ioe.getMessage());
    }

    @Test
    public void bareTimeoutNamesTheBudget() {
        // The common case behind thousands of "Transfer failed -> null" lines:
        // the JDK throws SocketTimeoutException with no message at all.
        assertEquals("Timed out with no data for 30s",
                     EepGet.failureReason(new SocketTimeoutException(), THIRTY_S));
        assertEquals("Timed out with no data for 300s",
                     EepGet.failureReason(new SocketTimeoutException(), FIVE_MIN));
    }

    @Test
    public void timeoutWithAMessageKeepsIt() {
        assertEquals("Read timed out",
                     EepGet.failureReason(new SocketTimeoutException("Read timed out"), THIRTY_S));
    }

    @Test
    public void bareSocketExceptionsNamedInWords() {
        // 47 of 98 failures in one 4-minute log were a bare InterruptedIOException
        // from our own watchdog; the class name told the reader nothing.
        assertEquals("Interrupted", EepGet.failureReason(new InterruptedIOException(), THIRTY_S));
        assertEquals("Host not found", EepGet.failureReason(new UnknownHostException(), THIRTY_S));
        assertEquals("Connect failed", EepGet.failureReason(new ConnectException(), THIRTY_S));
        assertEquals("Socket error", EepGet.failureReason(new SocketException(), THIRTY_S));
    }

    @Test
    public void otherBareExceptionFallsBackToClassName() {
        assertEquals("IOException", EepGet.failureReason(new IOException(""), THIRTY_S));
        assertEquals("ArrayIndexOutOfBoundsException",
                     EepGet.failureReason(new ArrayIndexOutOfBoundsException(), THIRTY_S));
    }

    @Test
    public void reasonIsNeverEmpty() {
        // An anonymous class has no simple name; the full name must be used.
        String reason = EepGet.failureReason(new IOException() {}, THIRTY_S);
        assertFalse(reason.isEmpty());
    }

    @Test
    public void longMessageIsCut() {
        // A runaway redirect chain puts its whole URL chain in the message.
        StringBuilder buf = new StringBuilder();
        for (int i = 0; i < 40; i++) {
            buf.append("https://example.invalid/");
        }
        String reason = EepGet.failureReason(new IOException(buf.toString()), THIRTY_S);
        assertEquals(123, reason.length());
        assertTrue(reason.endsWith("..."));
        assertTrue(reason.startsWith("https://example.invalid/"));
    }

    // ---- seconds ------------------------------------------------------------

    @Test
    public void wholeSecondsRenderAsSeconds() {
        assertEquals("30s", EepGet.seconds(THIRTY_S));
        assertEquals("1s", EepGet.seconds(1000L));
        assertEquals("300s", EepGet.seconds(FIVE_MIN));
    }

    @Test
    public void subSecondAndPartialSecondKeepMillis() {
        assertEquals("900ms", EepGet.seconds(900L));
        assertEquals("1500ms", EepGet.seconds(1500L));
        assertEquals("0ms", EepGet.seconds(0L));
    }

    // ---- urlLabel -----------------------------------------------------------

    @Test
    public void schemeDroppedAndUnbracketed() {
        // EepGet is HTTP-only, so the scheme is on every entry and identifies
        // nothing; and brackets are what the console log viewer parses as a hash,
        // so a bracketed URL is dead text on the log page.
        assertEquals("notbob.i2p/graphs/cats.txt", EepGet.urlLabel("http://notbob.i2p/graphs/cats.txt"));
        assertEquals("proxy.example/path", EepGet.urlLabel("https://proxy.example/path"));
    }

    @Test
    public void infoHashStillRedacted() {
        assertEquals("tracker.example/a?info_hash=hidden&x=1",
                     EepGet.urlLabel("http://tracker.example/a?info_hash=%06%fd&x=1"));
    }

    @Test
    public void urlWithoutASchemePassesThrough() {
        assertEquals("plain.example/path", EepGet.urlLabel("plain.example/path"));
    }

    /**
     * <p>A base32 host shorter than a real destination's 52-character hash is left
     * whole; cutting at a fixed offset instead ran off the end of the string.
     */
    @Test
    public void shortB32IsNotCut() {
        assertEquals("x.b32.i2p/", EepGet.urlLabel("http://x.b32.i2p/"));
        assertEquals("127.0.0.1:8080/x.b32.i2p", EepGet.urlLabel("http://127.0.0.1:8080/x.b32.i2p"));
    }
}
