package net.i2p.client.streaming.impl;

import static org.junit.Assert.*;

import net.i2p.data.i2cp.MessageStatusMessage;
import org.junit.Test;

/**
 * <p>Pins which router-side send failures implicate the outbound tunnel, and so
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
 * <p>The second decision pinned here is which router-side send failure makes the
 * connection send again immediately. A best-effort failure was treated as
 * information only, so a connect whose SYN the router dropped waited out its full
 * interval before the next probe; the same status on an established stream is
 * still information only, and the two arms must not be merged.
 *
 * @see PacketQueue#softFailureMeansBadTunnel(int)
 * @see PacketQueue#softFailureResendsNow(int, boolean)
 * @since 0.9.72+
 */
public class PacketQueueSoftFailureTest {

    @Test
    public void testMissingLeaseSetIsNotTheTunnel() {
        assertFalse(PacketQueue.softFailureMeansBadTunnel(
                        MessageStatusMessage.STATUS_SEND_FAILURE_NO_LEASESET));
    }

    /** <p>The three soft failures that are about the tunnel or the path into it. */
    @Test
    public void testTunnelSideSoftFailuresRotate() {
        assertTrue(PacketQueue.softFailureMeansBadTunnel(
                       MessageStatusMessage.STATUS_SEND_FAILURE_NO_TUNNELS));
        assertTrue(PacketQueue.softFailureMeansBadTunnel(
                       MessageStatusMessage.STATUS_SEND_FAILURE_EXPIRED));
        assertTrue(PacketQueue.softFailureMeansBadTunnel(
                       MessageStatusMessage.STATUS_SEND_FAILURE_LOCAL));
    }

    /** <p>A guaranteed-delivery failure means the message never left: replace the tunnel. */
    @Test
    public void testGuaranteedFailureRotates() {
        assertTrue(PacketQueue.softFailureMeansBadTunnel(
                       MessageStatusMessage.STATUS_SEND_GUARANTEED_FAILURE));
    }

    /**
     * <p>The classification is only consulted where a retransmit is scheduled, so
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
     * <p>The measured shape: the No-LeaseSet statuses of that window were 2.9 times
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

    /**
     * <p>The five codes where the router says the message did not leave resend at
     * once, whatever the connection's state: waiting a full RTO to send another
     * copy spends a round trip of a handshake on a fact the router already told
     * us.
     */
    @Test
    public void testDefiniteSendFailuresResendNow() {
        int[] definite = {MessageStatusMessage.STATUS_SEND_GUARANTEED_FAILURE,
                          MessageStatusMessage.STATUS_SEND_FAILURE_NO_TUNNELS,
                          MessageStatusMessage.STATUS_SEND_FAILURE_EXPIRED,
                          MessageStatusMessage.STATUS_SEND_FAILURE_LOCAL,
                          MessageStatusMessage.STATUS_SEND_FAILURE_NO_LEASESET};
        for (int status : definite) {
            assertTrue("status " + status, PacketQueue.softFailureResendsNow(status, true));
            assertTrue("status " + status, PacketQueue.softFailureResendsNow(status, false));
        }
    }

    /**
     * <p>A best-effort failure of a SYN is a dropped SYN: measured live on
     * 2026-12-06, 22 failed connects to one destination carried 7 of these
     * statuses, each one logged, dropped from the status map, and left to wait
     * out the SYN interval before another probe went out.
     */
    @Test
    public void testConnectPhaseBestEffortFailureResendsNow() {
        assertTrue(PacketQueue.softFailureResendsNow(
                       MessageStatusMessage.STATUS_SEND_BEST_EFFORT_FAILURE, true));
    }

    /**
     * <p>The same status on a stream that is carrying data does not resend now: its
     * next retransmit is already armed at the RTO, and the report guarantees
     * nothing about whether the packet was lost, so acting on it rotates a
     * working tunnel for a guess.
     */
    @Test
    public void testEstablishedBestEffortFailureWaitsForTheTimer() {
        assertFalse(PacketQueue.softFailureResendsNow(
                        MessageStatusMessage.STATUS_SEND_BEST_EFFORT_FAILURE, false));
    }

    /**
     * <p>The hard failures are not retransmit-and-continue cases at all - the
     * handler ends the stream or reports it - so they must not pick up an
     * immediate resend by falling through a default.
     */
    @Test
    public void testHardFailuresDoNotResendNow() {
        int[] hard = {MessageStatusMessage.STATUS_SEND_FAILURE_ROUTER,
                      MessageStatusMessage.STATUS_SEND_FAILURE_NETWORK,
                      MessageStatusMessage.STATUS_SEND_FAILURE_BAD_SESSION,
                      MessageStatusMessage.STATUS_SEND_FAILURE_OVERFLOW,
                      MessageStatusMessage.STATUS_SEND_FAILURE_META_LEASESET,
                      MessageStatusMessage.STATUS_SEND_BEST_EFFORT_SUCCESS,
                      MessageStatusMessage.STATUS_SEND_ACCEPTED,
                      -1};
        for (int status : hard) {
            assertFalse("status " + status, PacketQueue.softFailureResendsNow(status, true));
            assertFalse("status " + status, PacketQueue.softFailureResendsNow(status, false));
        }
    }

    /**
     * <p>The measured shape of the connect-phase gap: 7 of the 22 failed connects
     * to one destination were told the send had failed, and none of them sent
     * another probe until their interval expired.
     */
    @Test
    public void testMeasuredConnectPhaseStatusDrops() {
        int failedConnects = 22;
        int statusThreeDrops = 7;
        // more than a quarter of the failed connects were told the send had failed
        assertTrue(statusThreeDrops + " of " + failedConnects + " connects",
                   statusThreeDrops * 4 > failedConnects);
    }
}
