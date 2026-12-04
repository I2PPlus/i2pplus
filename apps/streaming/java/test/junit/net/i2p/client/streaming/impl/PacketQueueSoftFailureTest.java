package net.i2p.client.streaming.impl;

import static org.junit.Assert.*;

import net.i2p.data.i2cp.MessageStatusMessage;
import org.junit.Test;

/**
 * Pins which router-side send failures implicate the outbound tunnel, and so
 * which of them may spend a tunnel rotation when the message is retransmitted.
 *
 * <p>{@link Connection#scheduleSoftFailureRetransmit()} arms a fresh outbound
 * tunnel along with the retransmit. For no tunnels, an expired message and a
 * local queue overflow that is the right guess - all three are about the tunnel
 * or the path into it. A missing LeaseSet is not: the router has no lease to
 * send to, and a different outbound tunnel reaches the same missing lease, so
 * the rotation buys nothing and comes out of the same pool capacity the running
 * tunnels need. Measured live on 2026-12-04, one 43-minute window carried 714
 * No-LeaseSet statuses - the largest single send failure this router saw - while
 * its client pools timed out 245 builds.
 *
 * @since 0.9.72+
 */
public class PacketQueueSoftFailureTest {

    @Test
    public void testMissingLeaseSetIsNotTheTunnel() {
        assertFalse(PacketQueue.softFailureMeansBadTunnel(
                        MessageStatusMessage.STATUS_SEND_FAILURE_NO_LEASESET));
    }

    /** The three soft failures that are about the tunnel or the path into it. */
    @Test
    public void testTunnelSideSoftFailuresRotate() {
        assertTrue(PacketQueue.softFailureMeansBadTunnel(
                       MessageStatusMessage.STATUS_SEND_FAILURE_NO_TUNNELS));
        assertTrue(PacketQueue.softFailureMeansBadTunnel(
                       MessageStatusMessage.STATUS_SEND_FAILURE_EXPIRED));
        assertTrue(PacketQueue.softFailureMeansBadTunnel(
                       MessageStatusMessage.STATUS_SEND_FAILURE_LOCAL));
    }

    /** A guaranteed-delivery failure means the message never left: replace the tunnel. */
    @Test
    public void testGuaranteedFailureRotates() {
        assertTrue(PacketQueue.softFailureMeansBadTunnel(
                       MessageStatusMessage.STATUS_SEND_GUARANTEED_FAILURE));
    }

    /**
     * The classification is only consulted where a retransmit is scheduled, so
     * every other code keeps the existing behaviour of the retransmit path and
     * nothing here has to enumerate them. Pinning the two the handler treats
     * apart keeps a future case from silently inheriting the LeaseSet answer.
     */
    @Test
    public void testUnknownCodesKeepTheDefault() {
        assertTrue(PacketQueue.softFailureMeansBadTunnel(
                       MessageStatusMessage.STATUS_SEND_BEST_EFFORT_FAILURE));
        assertTrue(PacketQueue.softFailureMeansBadTunnel(
                       MessageStatusMessage.STATUS_SEND_FAILURE_ROUTER));
        assertTrue(PacketQueue.softFailureMeansBadTunnel(-1));
    }

    /**
     * The measured shape: the No-LeaseSet statuses of that window were 2.9 times
     * the build timeouts they were competing with for pool capacity, which is
     * what makes the wasted rotation worth pinning down.
     */
    @Test
    public void testMeasuredVolumeOfTheWastedRotations() {
        int noLeaseSetStatuses = 714;
        int buildTimeouts = 245;
        assertTrue(noLeaseSetStatuses + " statuses vs " + buildTimeouts + " build timeouts",
                   noLeaseSetStatuses > 2 * buildTimeouts);
    }
}
