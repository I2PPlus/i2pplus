package net.i2p.router.tunnel;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;

import net.i2p.data.TunnelId;
import net.i2p.data.i2np.DataMessage;
import net.i2p.data.i2np.I2NPMessage;
import net.i2p.router.RouterContext;

import org.junit.BeforeClass;
import org.junit.Test;

/**
 * <p>How one pass through a gateway's send queue reports itself. The preprocessor
 * ran on every gateway pump and wrote two or three lines each time, at INFO,
 * about a queue that is normally empty or normally full - 215,133 of them in a
 * 12-minute DEBUG ring, 39 % of everything the router wrote at INFO or above.
 * The lines also named nothing: the hop arrived as {@code [Outbound 179442242]},
 * a bracketed decimal that the console linkifier reads as a broken hash link;
 * the queued messages arrived as {@code [0] - 0 / 1400 / 1234}; and the values
 * were joined with {@code ; } rather than the house separator.
 *
 * <p>These pin the shape of the replacement lines. The level itself is pinned by
 * the call-site guards, which now match the level each call writes at.
 *
 * @since 0.9.72+
 */
public class BatchedPreprocessorStatusTest {

    /** <p>Context the messages and ids come from. */
    private static RouterContext _ctx;

    /** <p>Builds the bare context a pending message needs. */
    @BeforeClass
    public static void globalSetUp() {
        _ctx = new RouterContext(null);
    }

    /** <p>Runs the cases; the helpers under test are static and hold nothing. */
    public BatchedPreprocessorStatusTest() {
    }

    /**
     * <p>A queued message of the given payload size, with some of it already sent
     * so the dump has a non-zero offset to report. DataMessage carries a 20-byte
     * data type ahead of the payload, so the queued entry is 20 bytes longer
     * than the size asked for here.
     *
     * @param size payload size in bytes
     * @param sent bytes already handed to a batch
     * @return the entry to queue
     */
    private static PendingGatewayMessage pending(int size, int sent) {
        DataMessage m = new DataMessage(_ctx);
        byte[] data = new byte[size];
        _ctx.random().nextBytes(data);
        m.setData(data);
        m.setUniqueId(_ctx.random().nextLong(I2NPMessage.MAX_ID_VALUE));
        m.setMessageExpiration(_ctx.clock().now() + 60 * 1000);
        PendingGatewayMessage rv = new PendingGatewayMessage(m, null, null);
        rv.setOffset(sent);
        return rv;
    }

    /** <p>The hop form the preprocessor is handed, exactly as the gateway names it. */
    private static final String HOP = "Outbound tunnel 179442242";

    /** <p>The subject leads, the arrow points at what the pass did, the values follow. */
    @Test
    public void theLineLeadsWithTheHopAndPointsAtWhatThePassDid() {
        assertEquals("Outbound tunnel 179442242 -> Flushed a full batch" +
                     "\n* Allocated: 1003 bytes * Pending messages: 4",
                     BatchedPreprocessor.statusLine(HOP, "Flushed a full batch", 1003L, 4, -1));
    }

    /**
     * <p>The time left before the batch is flushed regardless of size is only a
     * fact while a delayed flush is armed, and it carries its unit when it is.
     */
    @Test
    public void theFlushDelayAppearsOnlyWhileAFlushIsArmed() {
        String armed = BatchedPreprocessor.statusLine(HOP, "Holding the pending messages", 240L, 1, 58L);
        assertTrue(armed, armed.endsWith(" * Flush in: 58ms"));
        String idle = BatchedPreprocessor.statusLine(HOP, "Holding the pending messages", 240L, 1, -1);
        assertFalse(idle, idle.contains("Flush in"));
    }

    /**
     * <p>No semicolon separators, and no brackets around anything that is not a
     * hash - the console linkifier parses {@code [179442242]} as a broken link.
     */
    @Test
    public void theLineUsesHouseSeparatorsAndLeavesBracketsForHashes() {
        String line = BatchedPreprocessor.statusLine(HOP, "Flushed a full batch * Fragments: 3",
                                                     1003L, 2, 12L) +
                      BatchedPreprocessor.pendingDump(Arrays.asList(pending(1400, 0), pending(100, 40)));
        assertFalse(line, line.contains("; "));
        assertFalse(line, line.contains("["));
        assertTrue(line, line.contains(" * Fragments: 3"));
    }

    /**
     * <p>Each queued message says how much of it went and how long it has waited,
     * with a unit on both numbers. The old {@code [0] - 0 / 1400 / 1234} named
     * neither the numbers nor their units.
     */
    @Test
    public void eachQueuedMessageIsNamedWithItsNumbersAndUnits() {
        String dump = BatchedPreprocessor.pendingDump(Arrays.asList(pending(1400, 0), pending(100, 40)));
        assertTrue(dump, dump.startsWith(" * Message 0: sent 0 of 1420 bytes, waiting "));
        assertTrue(dump, dump.contains(" * Message 1: sent 40 of 120 bytes, waiting "));
        assertTrue(dump, dump.endsWith("ms"));
    }

    /** <p>An empty queue adds nothing to the line. */
    @Test
    public void nothingQueuedDumpsNothing() {
        assertEquals("", BatchedPreprocessor.pendingDump(new ArrayList<PendingGatewayMessage>()));
    }

    /**
     * <p>A batch that wrote nothing is dropped, not retried - the caller removes
     * the range from the pending list after send() returns - and the line says
     * that, then names the range and what it cost.
     */
    @Test
    public void aBatchThatWroteNothingSaysWhatItDropped() {
        List<PendingGatewayMessage> covered = Arrays.asList(pending(100, 0));
        String line = BatchedPreprocessor.emptyBatchLine(0, 1, 0, covered);
        assertTrue(line, line.startsWith("Batching wrote no fragments -> Dropping the batch"));
        assertTrue(line, line.contains("\n* Range: 0 through 1 * Bytes written: 0"));
        assertTrue(line, line.contains(" * Message 0: sent 0 of 120 bytes, waiting "));
    }

    /**
     * <p>The hop is named by role and tunnel id, never in brackets, and the
     * receive id is preferred over the send id because that is the one the
     * gateway sends on.
     */
    @Test
    public void theHopIsNamedByRoleAndIdNotInBrackets() {
        HopConfig hop = new HopConfig();
        hop.setReceiveTunnelId(new TunnelId(153863058L));
        hop.setSendTunnelId(99L);
        assertEquals("Inbound gateway 153863058", BatchedRouterPreprocessor.getName(hop));

        HopConfig sendOnly = new HopConfig();
        sendOnly.setSendTunnelId(4242L);
        assertEquals("Inbound gateway 4242", BatchedRouterPreprocessor.getName(sendOnly));

        assertEquals("Inbound gateway unknown", BatchedRouterPreprocessor.getName(new HopConfig()));
        assertEquals("Inbound gateway unknown", BatchedRouterPreprocessor.getName((HopConfig) null));
        assertEquals("Outbound tunnel unknown",
                     BatchedRouterPreprocessor.getName((TunnelCreatorConfig) null));
    }

    /**
     * <p>The outbound name uses the first hop's id, the one this router sends
     * through, and says outbound rather than inbound.
     */
    @Test
    public void theOutboundHopIsNamedForTheTunnelItSendsOn() {
        // TunnelCreatorConfig is abstract but declares no abstract members, and
        // the pool it would hold plays no part in naming the hop.
        TunnelCreatorConfig cfg = new TunnelCreatorConfig(_ctx, 3, false) {};
        cfg.getConfig(0).setReceiveTunnelId(777L);
        assertEquals("Outbound tunnel 777", BatchedRouterPreprocessor.getName(cfg));
    }
}
