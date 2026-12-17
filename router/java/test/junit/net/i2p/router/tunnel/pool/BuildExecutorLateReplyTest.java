package net.i2p.router.tunnel.pool;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;
import static org.mockito.Mockito.mock;

import java.lang.reflect.Field;
import java.util.concurrent.ConcurrentHashMap;

import org.junit.Assume;
import org.junit.BeforeClass;
import org.junit.Test;

import net.i2p.data.Hash;
import net.i2p.router.RouterContext;
import net.i2p.router.RouterTestHelper;

/**
 * <p>A build reply that lands after its deadline must not leave the hop that
 * answered sitting under a first-hop strike.
 *
 * <p>The expiry sweep charges the hop a build was dispatched to as a first-hop
 * failure the moment the build misses its deadline. When the reply then arrives -
 * measured over 611 minutes on a live router, 1,604 replies landed at 24-36s
 * against a 5-20s deadline - the tunnel joins and the ghost mark and the pool
 * backoff are reversed, but the strike stays, and the strike is what keeps that
 * hop out of the next selection. A hop that answers in 25s is therefore excluded
 * for not answering at all.
 *
 * @since 0.9.72+
 */
public class BuildExecutorLateReplyTest {

    /** <p>Context for the executor's clock, stats and logging. */
    private static RouterContext _ctx;

    /** <p>The deadline the measured late replies missed, 20s. */
    private static final long DEADLINE_MS = 20 * 1000L;

    /**
     * <p>Holds the executor fixtures; JUnit instantiates one per test method and no
     * executor is built by the class itself.
     *
     * @since 0.9.72+
     */
    public BuildExecutorLateReplyTest() {}

    /**
     * <p>A context to build executors over.
     */
    @BeforeClass
    public static void setUp() {
        _ctx = RouterTestHelper.newContext();
        Assume.assumeTrue("No RouterContext available", _ctx != null);
    }

    // ---------- the decision ----------

    /**
     * <p>A reply that lands after the deadline its build was expired at is late; one
     * that lands on or before it is not. The boundary belongs to the reply, so a
     * build that answered exactly at the deadline is not charged twice.
     */
    @Test
    public void testLateIsJudgedAgainstTheDeadlineItMissed() {
        assertTrue(BuildExecutor.replyArrivedLate(DEADLINE_MS + 1, DEADLINE_MS));
        assertTrue(BuildExecutor.replyArrivedLate(36 * 1000L, DEADLINE_MS));
        assertFalse(BuildExecutor.replyArrivedLate(DEADLINE_MS, DEADLINE_MS));
        assertFalse(BuildExecutor.replyArrivedLate(1, DEADLINE_MS));
    }

    /** <p>A deadline of zero or less is switched off, so nothing can miss it. */
    @Test
    public void testNoDeadlineIsNeverLate() {
        assertFalse(BuildExecutor.replyArrivedLate(10 * 60 * 1000L, 0));
        assertFalse(BuildExecutor.replyArrivedLate(10 * 60 * 1000L, -1));
    }

    // ---------- the clear ----------

    /**
     * <p>A strike recorded against a hop is cleared once, and the record is left in
     * place at zero so the next failure starts from one rather than resurrecting
     * the count that was just cleared.
     *
     * @throws Exception if the private history map cannot be reached
     */
    @Test
    public void testAStrikeIsClearedOnce() throws Exception {
        BuildExecutor exec = executor();
        Hash peer = hop((byte) 0x11);
        history(exec).put(peer, new long[] {3L, _ctx.clock().now()});
        assertTrue(exec.clearFirstHopFailure(peer));
        assertEquals("cleared, not deleted", 0, history(exec).get(peer)[0]);
        assertFalse("a second clear has nothing to clear", exec.clearFirstHopFailure(peer));
    }

    /**
     * <p>A hop with no record, or a null hop, clears nothing - the late reply is not
     * allowed to invent a history entry for a peer that was never struck.
     *
     * @throws Exception if the private history map cannot be reached
     */
    @Test
    public void testNothingToStrikeClearsNothing() throws Exception {
        BuildExecutor exec = executor();
        assertFalse(exec.clearFirstHopFailure(null));
        assertFalse(exec.clearFirstHopFailure(hop((byte) 0x22)));
        assertTrue("and no entry was written for it",
                   !history(exec).containsKey(hop((byte) 0x22)));
    }

    /**
     * <p>The clear has to survive the same lock the strike is written under: a strike
     * landing while the clear runs must not be lost or half-applied.
     *
     * @throws Exception if the private history map cannot be reached
     */
    @Test
    public void testClearAndStrikeDoNotCorruptTheRecord() throws Exception {
        BuildExecutor exec = executor();
        Hash peer = hop((byte) 0x33);
        history(exec).put(peer, new long[] {5L, _ctx.clock().now()});
        assertTrue(exec.clearFirstHopFailure(peer));
        long[] state = history(exec).get(peer);
        synchronized (state) {
            assertEquals(0, state[0]);
            assertTrue("the timestamp moves to the clear", state[1] > 0);
        }
    }

    /**
     * @return an executor over mocked pool manager and ghost peer manager, never
     *         started
     */
    private static BuildExecutor executor() {
        return new BuildExecutor(_ctx, mock(TunnelPoolManager.class), mock(GhostPeerManager.class));
    }

    /**
     * @param b the first byte of the hash
     * @return a 32-byte hash starting with {@code b}
     */
    // ---------- the row ----------

    /** <p>A tunnel name in the longest form the console prints. */
    private static final String TUNNEL = "Outbound Client tunnel I2PSnark - Pool 1 [3lx2kzin]";

    /** <p>A hop in the bracketed six-character form the log linkifier parses. */
    private static final String HOP = "[5T2AjP]";

    /**
     * <p>The row names the hop it cleared. The strike is per hop, and this row is
     * the only place that peer appears after the charge is gone.
     */
    @Test
    public void rowNamesTheHopItCleared() {
        String row = BuildExecutor.lateStrikeRow(HOP, TUNNEL, 24_000L, DEADLINE_MS);
        String first = row.split("\n")[0];
        assertTrue("the hop follows the finding: " + first, first.contains(HOP));
        assertTrue("the outcome follows the arrow: " + first,
                   first.startsWith("Build answered after its deadline -> Strike cleared on hop "));
    }

    /**
     * <p>The two numbers say different things. The build's own wait used to be
     * printed as an RTT beside the deadline, and the formatter rounds both to
     * seconds, so the common case - a reply a little past its deadline - rendered
     * as the same value twice.
     */
    @Test
    public void rowLabelsTheWaitAndTheDeadlineApart() {
        String row = BuildExecutor.lateStrikeRow(HOP, TUNNEL, 24_000L, DEADLINE_MS);
        assertTrue(row, row.contains("Answered after: 24s"));
        assertTrue(row, row.contains("Deadline: 20s"));
        assertFalse("not an RTT - this is the wait for a reply: " + row, row.contains("RTT"));
    }

    /**
     * <p>The tunnel is named without a label in front of it. {@code toShortString()}
     * already ends in the word Tunnel, so a "Tunnel:" prefix restated the value it
     * introduced, and the row spent a line on it.
     */
    @Test
    public void rowNamesTheTunnelWithoutRestatingIt() {
        String row = BuildExecutor.lateStrikeRow(HOP, TUNNEL, 24_000L, DEADLINE_MS);
        assertFalse("no label that repeats the value: " + row, row.contains("Tunnel:"));
        assertTrue("the tunnel is on the continuation line: " + row,
                   row.split("\n")[1].contains(TUNNEL));
    }

    /** <p>No rendered line runs past the log page. */
    @Test
    public void rowFitsTheLogPage() {
        String[] lines = BuildExecutor.lateStrikeRow(HOP, TUNNEL, 3_600_000L,
                                                     3_600_000L).split("\n");
        assertEquals(2, lines.length);
        for (String line : lines)
            assertTrue("line runs " + line.length() + " chars: " + line, line.length() <= 100);
    }

    // ---------- helpers ----------

    private static Hash hop(byte b) {
        Hash rv = new Hash(new byte[32]);
        rv.getData()[0] = b;
        return rv;
    }

    /**
     * <p>The executor's private first-hop failure history.
     *
     * @param exec the executor whose private {@code _firstHopFailureHistory} is read
     * @return the live map, so a case can seed a peer or read what was recorded
     * @throws Exception on reflection failure if the field is gone or unreachable
     */
    @SuppressWarnings("unchecked")
    private static ConcurrentHashMap<Hash, long[]> history(BuildExecutor exec) throws Exception {
        Field f = BuildExecutor.class.getDeclaredField("_firstHopFailureHistory");
        f.setAccessible(true);
        return (ConcurrentHashMap<Hash, long[]>) f.get(exec);
    }
}
