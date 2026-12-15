package net.i2p.i2ptunnel;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import org.junit.Test;

/**
 * <p>What the HTTP server says when a client connection arrives, and what it says
 * about the read timeouts that tunnel serves with.
 *
 * <p>The connection row used to open a second line carrying two constants and a
 * port that is always zero: 39,268 of them in one 55-minute ring, 78,536 physical
 * lines, and the head line named the backend as {@code Server at 127.0.0.1:7662:0}
 * - a trailing {@code :0} from {@code socket.getLocalPort()} on a socket that
 * reports no local port. The two read budgets are tunnel settings, not
 * per-connection ones, so they are now published once per tunnel, and the
 * connection row is one line naming the client, the tunnel and the backend.
 *
 * @since 0.9.72+
 */
public class I2PTunnelHTTPServerConnectionRowTest {

    /**
     * <p>Runs the cases. The helpers under test are static and hold nothing, so no
     * tunnel or socket is needed.
     */
    public I2PTunnelHTTPServerConnectionRowTest() {
    }

    /** <p>The tunnel label, as the server builds it: nickname then bracketed address. */
    private static final String TUNNEL = "update.skank [nro2cwb7]";

    /** <p>The client as the server holds it: a full base32 address. */
    private static final String CLIENT =
        "nro2cwb7tm25hqwdagmd7lypc7dytj26hys4tdtpssvucut5fozq.b32.i2p";

    /**
     * <p>The client is named in the subject of the connection row, not below it, so
     * a reader grepping one line can tell which client connected.
     */
    @Test
    public void theClientIsNamedInTheSubject() {
        String head = "[HTTPServer] Incoming connection" + I2PTunnelHTTPServer.clientFrom(CLIENT) +
                      " -> " + TUNNEL + " at 127.0.0.1:24244:80";
        assertTrue(head, head.startsWith("[HTTPServer] Incoming connection from ["));
        assertTrue(head, head.contains("] -> " + TUNNEL + " at 127.0.0.1:24244:80"));
    }

    /**
     * <p>The whole row fits the house width. It is the most frequent row the server
     * writes - one per inbound connection - so a wrap here is a physical line per
     * connection, and the old two-line form spent 78,536 of them in one ring.
     */
    @Test
    public void theConnectionRowFitsOneLine() {
        String head = "[HTTPServer] Incoming connection" + I2PTunnelHTTPServer.clientFrom(CLIENT) +
                      " -> " + TUNNEL + " at 127.0.0.1:24244:80";
        assertEquals(head, 1, head.split("\n").length);
        assertTrue("[" + head.length() + "] " + head, head.length() <= 100);
    }

    /**
     * <p>An unknown client leaves the subject alone rather than writing
     * {@code from []}.
     */
    @Test
    public void anUnknownClientIsNotBracketed() {
        assertEquals("", I2PTunnelHTTPServer.clientFrom(null));
        assertEquals("", I2PTunnelHTTPServer.clientFrom(""));
    }

    /**
     * <p>The budget row carries both timeouts with their units and says which socket
     * each bounds, because a row that named neither as the backend's made a bounded
     * backend look unbounded.
     */
    @Test
    public void theBudgetRowNamesBothSocketsWithUnits() {
        String line = I2PTunnelHTTPServer.readBudgetsLine(TUNNEL, 30_000L, 60_000L);
        assertTrue(line, line.contains("-> Client: 30000ms * Backend: 60000ms"));
    }

    /**
     * <p>A client budget of zero or less means no timeout, and printing the sentinel
     * as a duration asks the reader what a -1ms wait is.
     */
    @Test
    public void noClientTimeoutIsNotAPrimitive() {
        String line = I2PTunnelHTTPServer.readBudgetsLine(TUNNEL, 0L, 60_000L);
        assertTrue(line, line.contains("-> Client: none * Backend: 60000ms"));
        line = I2PTunnelHTTPServer.readBudgetsLine(TUNNEL, -1L, 60_000L);
        assertTrue(line, line.contains("-> Client: none * Backend: 60000ms"));
    }

    /**
     * <p>The budget row is one line inside the house width, and carries exactly one
     * arrow pointing at the two values it exists to publish.
     */
    @Test
    public void theBudgetRowIsOneArrowOnOneLine() {
        String line = I2PTunnelHTTPServer.readBudgetsLine(TUNNEL, 0L, 60_000L);
        assertEquals(line, 1, line.split("\n").length);
        assertEquals(line, 1, line.split("->", -1).length - 1);
        assertFalse(line, line.endsWith("->"));
        assertTrue("[" + line.length() + "] " + line, line.length() <= 100);
    }
}
