package net.i2p.i2ptunnel;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertTrue;

import org.junit.Test;

/**
 * <p>The rows a failed or finished response copy writes.
 * <p>The failure row measured 151 columns on a live router: the streaming layer reports a refused
 * write as a packet description, and with that reason in front of them the direction, target and
 * client - the three labels that say whose transfer died - fell off the end of the page. The
 * finished-copy row measured 107 and spent two continuation lines on values that fit beside the
 * finding. Both now go through the packer, and a value longer than one line holds is cut to it.
 *
 * @since 0.9.72+
 */
public class HttpSendFailedRowTest {

    /**
     * <p>A fixture group for the failed-transfer rows; it holds no state.
     *
     * @since 0.9.72+
     */
    public HttpSendFailedRowTest() {}

    /**
     * <p>The live fixture: an 82-character reason from the streaming layer, a server tunnel
     * and a visitor. The reason keeps its own line, the three labels share the next, and no
     * line runs past the page.
     */
    @Test
    public void theMeasuredFailureRowStaysInsideThePage() {
        String row = I2PTunnelHTTPServer.Sender.sendFailedRow(
                "Write not accepted into the queue: Packet [Stream nTNrPg/NWuz7w]" +
                " * Data: 1730 bytes",
                "Server to Client",
                "Target: ZzzOT [by7luzwh]",
                "Client: [2ezzdewu]");
        for (String line : row.split("\n")) {
            assertTrue(line + " is " + line.length() + " cols", line.length() <= 100);
        }
        assertTrue(row, row.startsWith("[HTTPServer] Send failed -> Aborting the transfer"));
        assertTrue(row, row.contains("Direction: Server to Client"));
        assertTrue(row, row.contains("Target: ZzzOT [by7luzwh]"));
        assertTrue(row, row.contains("Client: [2ezzdewu]"));
    }

    /**
     * <p>A reason the reader can hold beside the finding stays on the head line - the
     * packer decides the break, not a count made for the long case.
     */
    @Test
    public void aShortReasonStaysOnTheHeadLine() {
        String row = I2PTunnelHTTPServer.Sender.sendFailedRow("Connection was reset",
                                                              "Server to Client",
                                                              "Target: ZzzOT [by7luzwh]",
                                                              "Client: [gqn77bo5]");
        String[] lines = row.split("\n");
        assertEquals(row, 2, lines.length);
        assertTrue(row, lines[0].endsWith(" * Reason: Connection was reset"));
        for (String line : lines) {
            assertTrue(line + " is " + line.length() + " cols", line.length() <= 100);
        }
    }

    /**
     * <p>A reason longer than the page is cut, and the cut is marked so a reader knows the
     * text was shortened rather than complete.
     */
    @Test
    public void anOverlongReasonIsMarkedAsCut() {
        StringBuilder reason = new StringBuilder();
        for (int i = 0; i < 30; i++) {
            reason.append("reset ");
        }
        String row = I2PTunnelHTTPServer.Sender.sendFailedRow(reason.toString(), "upload",
                                                              "", "");
        for (String line : row.split("\n")) {
            assertTrue(line + " is " + line.length() + " cols", line.length() <= 100);
        }
        assertTrue(row, row.contains("..."));
        assertTrue(row, !row.contains("Target:"));
        assertTrue(row, !row.contains("Client:"));
    }

    /**
     * <p>The finished-copy row: the two flags, the tunnel, the client and a long request
     * line. Hand-joined it measured 107 columns and spent two continuation lines on
     * values that fit beside the finding.
     */
    @Test
    public void theFinishedCopyRowStaysInsideThePage() {
        String row = I2PTunnelHTTPServer.Sender.responseCopyRow(true, false, "by7luzwh",
                "www.example.i2p", "GET /installers/i2pinstall_0.9.71.exe HTTP/1.1");
        for (String line : row.split("\n")) {
            assertTrue(line + " is " + line.length() + " cols", line.length() <= 100);
        }
        assertTrue(row, row.startsWith("[HTTPServer] Finished the response copy"));
        assertTrue(row, row.contains(" * Compressed: true"));
        assertTrue(row, row.contains(" * Keep-alive: false"));
        assertTrue(row, row.contains("Tunnel: by7luzwh"));
        assertTrue(row, row.contains("Client: [www.exam]"));
        assertTrue(row, row.contains("URL: GET /installers/i2pinstall_0.9.71.exe HTTP/1.1"));
    }

    /**
     * <p>A request line longer than one line holds is cut to the line and marked, so the
     * row never runs past the page and the reader sees the text was shortened.
     */
    @Test
    public void anOverlongRequestLineIsCutToThePage() {
        StringBuilder req = new StringBuilder("GET /");
        while (req.length() <= I2PTunnelHTTPServer.Sender.URL_LIMIT) {
            req.append("segment/");
        }
        String row = I2PTunnelHTTPServer.Sender.responseCopyRow(false, true, null, null,
                                                                req.toString());
        for (String line : row.split("\n")) {
            assertTrue(line + " is " + line.length() + " cols", line.length() <= 100);
        }
        assertTrue(row, row.contains("..."));
        assertTrue(row, !row.contains("Tunnel:"));
        assertTrue(row, !row.contains("Client:"));
    }
}
