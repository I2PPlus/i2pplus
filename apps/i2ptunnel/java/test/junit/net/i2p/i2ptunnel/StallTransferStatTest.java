package net.i2p.i2ptunnel;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertTrue;

import org.junit.Test;

import net.i2p.I2PAppContext;
import net.i2p.stat.RateStat;

/**
 * <p>Tests that a stalled Server to Client transfer is recorded in both places a
 * stall has to show up: the counter the Tuner reads to decide whether the stall
 * timeout is cutting transfers off, and the stat an operator can see.
 * <p>The defect: the Tuner declares {@code i2ptunnel.serverIO.stallEvents} as the
 * signal for {@code i2ptunnel.serverIO.stallTimeoutMs}, and no code in this tree
 * wrote that stat. The timeout was still being tuned - the parameter reads the
 * live counter, not the stat - while /stats showed the declared signal as a name
 * StatManager had never heard of and the graphs page had nothing to plot. A
 * router could stop a hundred transfers and the tuning signal would look unused.
 *
 * @since 0.9.72+
 */
public class StallTransferStatTest {

    /**
     * <p>JUnit creates one instance per test method; the state under test is the
     * server's static counter and the global context's stat manager, not this
     * instance.
     */
    public StallTransferStatTest() {
    }

    /** <p>One stall raises the counter the Tuner diffs each cycle. */
    @Test
    public void aStallRaisesTheCounterTheTunerReads() {
        long before = I2PTunnelHTTPServer.getStallEventCount();
        I2PTunnelHTTPServer.noteStallEvent();
        assertEquals("the Tuner's signal must move", before + 1,
                     I2PTunnelHTTPServer.getStallEventCount());
    }

    /**
     * <p>One stall also lands in the stat the Tuner names, so the signal it claims
     * to tune on is a real, graphable quantity rather than a name in a
     * constructor.
     */
    @Test
    public void aStallWritesTheStatTheTunerNames() {
        I2PTunnelHTTPServer.noteStallEvent();
        RateStat stat = I2PAppContext.getGlobalContext().statManager()
                                      .getRate(I2PTunnelHTTPServer.STALL_EVENT_STAT);
        assertNotNull("the stat must be registered by the emitter", stat);
        assertTrue("the stat must hold the event", stat.getLifetimeEventCount() > 0);
    }

    /**
     * <p>The name the emitter writes and the name the Tuner's parameter declares are
     * one string kept in two modules. A rename on either side silently turns the
     * signal back into a phantom, so the literal is pinned here.
     */
    @Test
    public void theStatNameIsTheOneTheTunerDeclares() {
        assertEquals("i2ptunnel.serverIO.stallEvents", I2PTunnelHTTPServer.STALL_EVENT_STAT);
    }
}
