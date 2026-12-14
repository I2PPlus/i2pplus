package net.i2p.jetty;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

import java.io.IOException;
import java.util.concurrent.TimeoutException;

import org.junit.Test;

/**
 * <p>Tests the condensation of Jetty's idle-timeout warning: the row says that the
 * request timed out, on which host, and how long the wait was, and it drops the
 * exception chain that says the same thing three times.
 *
 * <p>The row as Jetty writes it, from a live router on 2026-12-14:
 * <pre>
 *   //opentracker.skank.i2p/tracker/torrents: java.io.IOException:
 *   java.util.concurrent.TimeoutException: Idle timeout expired: 30000/30000 ms
 * </pre>
 * An IOException whose message is a TimeoutException whose message repeats itself,
 * with the path of a polling endpoint where the host is the only part that varies,
 * renewed every 30s while the upstream is down.
 *
 * @since 0.9.72+
 */
public class I2PLoggerIdleTimeoutTest {

    /** <p>The longest an emitted line may run, per the house logging rules. */
    private static final int MAX_LINE = 100;

    /** <p>The URI Jetty hands over for a request with no scheme. */
    private static final String URI = "//opentracker.skank.i2p/tracker/torrents";

    /** <p>The failure Jetty reports, wrapped the way it reaches the logger. */
    private static final IOException WRAPPED = new IOException(
            "java.util.concurrent.TimeoutException: Idle timeout expired: 30000/30000 ms");

    /** <p>Builds nothing - every decision under test is a static of {@link I2PLogger}. */
    public I2PLoggerIdleTimeoutTest() {
    }

    /** <p>The live row, condensed to the finding, the host and the limit. */
    @Test
    public void liveRowIsCondensed() {
        assertEquals("Idle timeout expired -> Ending the request * Host: " +
                     "opentracker.skank.i2p * Limit: 30s",
                     I2PLogger.idleTimeoutRow(URI, WRAPPED));
    }

    /** <p>The same timeout carried as a real cause, not as a message, is the same row. */
    @Test
    public void causeChainIsRecognised() {
        IOException wrapped = new IOException("request failed",
                new TimeoutException("Idle timeout expired: 30000/30000 ms"));
        assertEquals(I2PLogger.idleTimeoutRow(URI, WRAPPED),
                     I2PLogger.idleTimeoutRow(URI, wrapped));
    }

    /**
     * <p>Nothing from the chain survives: no class names, no duplicated
     * {@code 30000/30000 ms} pair, and no path for a polling endpoint that only
     * ever asks the same one.
     */
    @Test
    public void noChainNoiseSurvives() {
        String row = I2PLogger.idleTimeoutRow(URI, WRAPPED);
        assertFalse("no exception class names: " + row, row.contains("Exception"));
        assertFalse("no millisecond dump: " + row, row.contains("30000"));
        assertFalse("no request path: " + row, row.contains("/tracker/torrents"));
        assertEquals("one rendered line: " + row, 1, row.split("\n").length);
    }

    /** <p>Any other failure keeps its exception - the rewrite is not a filter. */
    @Test
    public void otherFailuresKeepTheirException() {
        assertNull(I2PLogger.idleTimeoutRow(URI, new IllegalStateException("form handler failed")));
        assertNull(I2PLogger.idleTimeoutRow(URI, new IOException("Connection reset by peer")));
        assertNull(I2PLogger.idleTimeoutRow(URI, null));
        assertNull(I2PLogger.idleTimeoutRow(null, null));
    }

    /** <p>A timeout with no number after the words prints no limit, not a guess. */
    @Test
    public void missingLimitIsOmittedNotGuessed() {
        String row = I2PLogger.idleTimeoutRow(URI, new IOException("Idle timeout expired"));
        assertEquals("Idle timeout expired -> Ending the request * Host: opentracker.skank.i2p",
                     row);
        assertEquals(-1, I2PLogger.idleLimitMs("Idle timeout expired: -1/-1 ms", 20));
    }

    /** <p>The host, with or without a scheme, with or without a port. */
    @Test
    public void hostIsExtractedFromEveryUriForm() {
        assertEquals("opentracker.skank.i2p", I2PLogger.hostOf(URI));
        assertEquals("opentracker.skank.i2p",
                     I2PLogger.hostOf("http://opentracker.skank.i2p:7657/tracker"));
        assertEquals("opentracker.skank.i2p", I2PLogger.hostOf("//opentracker.skank.i2p:80"));
        assertEquals("opentracker.skank.i2p", I2PLogger.hostOf("//opentracker.skank.i2p"));
        assertEquals("unknown", I2PLogger.hostOf("//"));
        assertEquals("unknown", I2PLogger.hostOf(null));
        assertEquals("unknown", I2PLogger.hostOf("   "));
        // no authority: the path is the only thing naming the request
        assertEquals("/stats.jsp", I2PLogger.hostOf("/stats.jsp"));
    }

    /** <p>A destination-length host moves to its own line instead of the page. */
    @Test
    public void rowFitsTheLogPage() {
        StringBuilder host = new StringBuilder();
        for (int i = 0; i < 60; i++) {
            host.append('a');
        }
        String row = I2PLogger.idleTimeoutRow("//" + host + ".i2p/a/long/tracker/path",
                                              WRAPPED);
        String[] lines = row.split("\n");
        assertEquals("the long host moves to a continuation line: " + row, 2, lines.length);
        assertTrue(lines[0].startsWith("Idle timeout expired -> Ending the request * Limit: 30s"));
        assertTrue(lines[1].startsWith("* Host: "));
        for (String line : lines) {
            assertTrue("line runs " + line.length() + " chars: " + line, line.length() <= MAX_LINE);
        }
    }
}
