package net.i2p.client.streaming.impl;

import static org.junit.Assert.*;

import org.junit.After;
import org.junit.Before;
import org.junit.Test;

/**
 * <p>Whether one retransmission pass is bounded by the window it is retransmitting
 * into, not only by the router-wide cap.
 *
 * <p>{@code i2p.streaming.maxRetransmissions} is described in the console as the
 * count before a stream is dropped, and the Tuner drives it from the aggregate
 * {@code stream.rtt} — a give-up budget's feedback — while the code uses it as the
 * burst size of every timer. On a live router measured 2026-12-21 it sat at 128 and
 * a stalled stream with 389 packets in flight retransmitted 128 of them, about
 * 218 KB, every retransmit timeout, into a path that was already dropping packets.
 *
 * <p>Both helpers are static and stateless: testable without a running router.
 *
 * @since 0.9.72+
 */
public class ConnectionRetransmitPassSizeTest {

    /** <p>The shipped cap, saved so a case that moves it cannot leak into the next. */
    private int _savedCap;

    /**
     * <p>Test case carrying the retransmit-pass sizing for one connection. Every
     * case calls a static helper, so the instance holds no state and needs no
     * router.
     */
    public ConnectionRetransmitPassSizeTest() {
    }

    /** <p>Saves the shipped retransmit cap before a case moves it. */
    @Before
    public void setUp() {
        _savedCap = Connection.getMaxRetransmissionsStatic();
    }

    /** <p>Puts the shipped retransmit cap back. */
    @After
    public void tearDown() {
        Connection.setMaxRetransmissions(_savedCap);
    }

    /**
     * <p>The measured stall: 389 packets outstanding and the Tuner's 128. The pass
     * is now a quarter of the window, 97 packets, where it was 128.
     */
    @Test
    public void testWideWindowPassIsBoundedByTheWindow() {
        int cap = Connection.retransmitPassCap(389, 128);
        assertEquals(97, cap);
        assertEquals(97, Connection.retransmitCount(389, cap));
        assertEquals("the old burst", 128, Connection.retransmitCount(389, 128));
    }

    /**
     * <p>A narrow window still gets a pass worth sending: the floor is the same 8
     * the setter applies, and the RFC half-window rule then trims it.
     */
    @Test
    public void testNarrowWindowKeepsARealPass() {
        int cap = Connection.retransmitPassCap(12, 128);
        assertEquals(8, cap);
        assertEquals(6, Connection.retransmitCount(12, cap));
    }

    /**
     * <p>The configured cap still binds a huge window - the new rule can only lower
     * the burst, never raise it.
     */
    @Test
    public void testConfiguredCapStillBindsAWideWindow() {
        int cap = Connection.retransmitPassCap(2000, 32);
        assertEquals(32, cap);
        assertEquals(32, Connection.retransmitCount(2000, cap));
    }

    /**
     * <p>A mid-sized window at the shipped default is below both bounds, so the
     * default pass is unchanged.
     */
    @Test
    public void testDefaultSizedWindowIsUnchanged() {
        int cap = Connection.retransmitPassCap(100, 32);
        assertEquals(25, cap);
        assertEquals(25, Connection.retransmitCount(100, cap));
    }

    /**
     * <p>An empty or single-packet window never yields zero: a lone lost packet is
     * still resent.
     */
    @Test
    public void testLonePacketIsStillResent() {
        assertEquals(1, Connection.retransmitPassCap(0, 32));
        assertEquals(1, Connection.retransmitCount(0, 1));
        assertEquals(8, Connection.retransmitPassCap(1, 32));
        assertEquals(1, Connection.retransmitCount(1, 8));
    }

    /**
     * <p>The shipped default and the setter's range, read from their declarations so
     * the pass-cap floor cannot drift from the range floor.
     */
    @Test
    public void testShippedDefaultAndRangeFloorAgreeWithTheFloor() {
        assertEquals("the shipped cap is the default pass size", 32,
                     Connection.getMaxRetransmissionsStatic());
        Connection.setMaxRetransmissions(1);
        assertEquals("the setter's range floor is the pass floor", 8,
                     Connection.getMaxRetransmissionsStatic());
        Connection.setMaxRetransmissions(9999);
        assertEquals(128, Connection.getMaxRetransmissionsStatic());
    }
}
