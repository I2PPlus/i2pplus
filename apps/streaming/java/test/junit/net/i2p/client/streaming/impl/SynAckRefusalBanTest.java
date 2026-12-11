package net.i2p.client.streaming.impl;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import org.junit.After;
import org.junit.Before;
import org.junit.Test;

import net.i2p.I2PAppContext;
import net.i2p.client.I2PSession;
import net.i2p.client.streaming.IncomingConnectionFilter;
import net.i2p.data.Destination;
import net.i2p.data.Hash;

/**
 * <p>A peer refused at the door for an hour must be held out, not refused again.
 *
 * <p>The SYN-ACK cooldown gate decides per packet: while a peer's cooldown runs,
 * every SYN it sends is refused, and the cooldown is renewed by the peer's own
 * retries. Over 568 minutes one destination was refused 216 times and another 53,
 * both at roughly one SYN a second, and neither ever stopped being refused — the
 * gate has no memory across packets, so it cannot end. The refusal tally is what
 * ends it, and the hold has to outlast the peer's retry loop: a five-minute ban
 * to a peer arriving at a SYN a second is 300 more handshakes.
 *
 * @since 0.9.72+
 */
public class SynAckRefusalBanTest {

    /** <p>The manager under test. */
    private ConnectionManager _manager;

    /** <p>Context for the clock the manager reads. */
    private I2PAppContext _ctx;

    /**
     * <p>A manager over a mocked session, with no accept workers running.
     */
    @Before
    public void setUp() {
        I2PSession session = mock(I2PSession.class);
        Destination myDest = mock(Destination.class);
        when(myDest.calculateHash()).thenReturn(new Hash(new byte[32]));
        when(session.getMyDestination()).thenReturn(myDest);
        _ctx = I2PAppContext.getGlobalContext();
        _manager = new ConnectionManager(_ctx, session,
                                         new ConnectionOptions(), IncomingConnectionFilter.ALLOW);
    }

    /**
     * <p>Stops the manager's sweepers.
     */
    @After
    public void tearDown() {
        if (_manager != null) {
            _manager.shutdown();
            _manager = null;
        }
    }

    // ---------- the tally ----------

    /**
     * <p>The first refusal opens the window and counts one; later refusals add to it
     * and leave the window start alone.
     */
    @Test
    public void testRefusalsAccumulateInsideOneWindow() {
        long window = ConnectionManager.SYN_ACK_REFUSAL_WINDOW_MS;
        long start = 1_000_000L;
        long[] first = ConnectionManager.nextSynAckRefusal(null, start, window);
        assertEquals(1, first[0]);
        assertEquals(start, first[1]);
        long[] second = ConnectionManager.nextSynAckRefusal(first, start + 1000L, window);
        assertEquals(2, second[0]);
        assertEquals("the window keeps its start", start, second[1]);
    }

    /**
     * <p>Once the window has passed, the next refusal starts a new one rather than
     * adding to a count from an hour ago.
     */
    @Test
    public void testTheWindowRestartsAfterItLapses() {
        long window = ConnectionManager.SYN_ACK_REFUSAL_WINDOW_MS;
        long start = 1_000_000L;
        long[] old = new long[] {500L, start};
        long[] next = ConnectionManager.nextSynAckRefusal(old, start + window, window);
        assertEquals("a lapsed window does not carry its count", 1, next[0]);
        assertEquals(start + window, next[1]);
    }

    // ---------- the trigger ----------

    /**
     * <p>The ban fires on the limit itself, not before it, and a limit of zero or
     * less turns the gate off entirely.
     */
    @Test
    public void testTheLimitFiresOnTheCountNotBefore() {
        assertFalse(ConnectionManager.synAckAbuseCrosses(199, 200));
        assertTrue(ConnectionManager.synAckAbuseCrosses(200, 200));
        assertTrue(ConnectionManager.synAckAbuseCrosses(201, 200));
        assertFalse("0 disables the gate", ConnectionManager.synAckAbuseCrosses(200, 0));
        assertFalse("a negative limit disables it too",
                    ConnectionManager.synAckAbuseCrosses(9999, -1));
    }

    /**
     * <p>One cooldown window's refusals do not trigger the ban on their own: the peer
     * has to keep it up across windows. The longest cooldown is
     * {@code synAckCooldownMaxMs}, 2 minutes, and a peer at one SYN a second spends
     * at most that many refusals inside it.
     */
    @Test
    public void testOneCooldownWindowCannotTriggerTheBan() {
        int limit = ConnectionManager.DEFAULT_SYN_ACK_REFUSAL_BAN;
        long maxCooldownMs = 2 * 60 * 1000L;
        int refusalsInOneWindow = (int) (maxCooldownMs / 1000L);
        assertFalse("a peer refused for one whole cooldown stays unbanned",
                    ConnectionManager.synAckAbuseCrosses(refusalsInOneWindow, limit));
    }

    // ---------- the ban ----------

    /**
     * <p>Refusing a peer past the limit bans it, and the hold is an hour — long
     * enough that the peer's retry loop ends rather than restarts.
     */
    @Test
    public void testRepeatedRefusalsBanThePeerForAnHour() {
        int limit = ConnectionManager.DEFAULT_SYN_ACK_REFUSAL_BAN;
        Hash peer = dest((byte) 0x41);
        long now = _ctx.clock().now();
        for (int i = 0; i < limit; i++) {
            assertEquals(i + 1, _manager.noteSynAckRefusal(peer, now));
            if (i < limit - 1)
                assertFalse("no ban before the limit", _manager.isTempBanned(peer, now));
        }
        assertTrue(_manager.isTempBanned(peer, now));
        assertTrue("the hold outlasts the five-minute temp ban",
                   _manager.isTempBanned(peer, now + 59 * 60 * 1000L));
        assertFalse("and ends at an hour", _manager.isTempBanned(peer, now + 61 * 60 * 1000L));
    }

    /**
     * <p>The tally is spent when it bans: the peer starts the next window from one
     * refusal, not from the count that just triggered.
     */
    @Test
    public void testTheTallyIsResetWhenItBans() {
        int limit = ConnectionManager.DEFAULT_SYN_ACK_REFUSAL_BAN;
        Hash peer = dest((byte) 0x42);
        long now = _ctx.clock().now();
        for (int i = 0; i < limit; i++) {
            _manager.noteSynAckRefusal(peer, now);
        }
        assertEquals("the count restarts", 1, _manager.noteSynAckRefusal(peer, now + 1000L));
    }

    /** <p>A null peer, which a SYN with no sender carries, counts nothing. */
    @Test
    public void testNoPeerCountsNothing() {
        long now = _ctx.clock().now();
        assertEquals(0, _manager.noteSynAckRefusal(null, now));
    }

    /**
     * @param b the first byte of the hash
     * @return a 32-byte hash starting with {@code b}
     */
    private static Hash dest(byte b) {
        Hash rv = new Hash(new byte[32]);
        rv.getData()[0] = b;
        return rv;
    }
}
