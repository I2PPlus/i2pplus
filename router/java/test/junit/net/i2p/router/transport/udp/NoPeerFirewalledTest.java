package net.i2p.router.transport.udp;

import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import org.junit.Test;

import net.i2p.router.CommSystemFacade.Status;

/**
 * <p>Pins when a reachability test that found no peer to test with is taken as
 * evidence that the family is firewalled. Silence inbound is what makes the
 * missing test meaningful, so a router that is merely short of peers must not be
 * reported firewalled, and neither must a status in which the test would not have
 * run in the first place.
 *
 * @since 0.9.72+
 */
public class NoPeerFirewalledTest {

    /**
     * <p>Arbitrary router-clock "now", far enough from zero that a never-set
     * inbound timestamp of 0 reads as silence.
     */
    private static final long NOW = 1_700_000_000_000L;

    /** <p>The window both the uptime and the inbound silence are measured against. */
    private static final long TEN_MIN = 10 * 60 * 1000L;

    /** <p>An uptime comfortably past that window. */
    private static final long UP = 60 * 60 * 1000L;

    /** <p>A peer count below the floor for running a test at all. */
    private static final int FEW_PEERS = 5;

    /** <p>A time just outside the silence window, so the inbound test has run dry. */
    private static final long SILENT = NOW - TEN_MIN - 1;

    /**
     * <p>Holds the decision cases - JUnit builds one instance per test method, and
     * the cases read no state from it.
     */
    public NoPeerFirewalledTest() {
    }

    /**
     * <p>The decision under test, with the shared "now" filled in.
     *
     * @param current the current reachability status
     * @param isIPv6 true for the family the test was run on
     * @param peers peers this transport currently has
     * @param uptime how long the router has been up, in ms
     * @param lastInbound when an inbound connection last arrived, in ms on the same
     *                    clock as {@code NOW}
     * @return true if the missing test is taken as evidence of being firewalled
     */
    private static boolean firewalled(Status current, boolean isIPv6, int peers,
                                      long uptime, long lastInbound) {
        return UDPTransport.noPeersMeansFirewalled(current, isIPv6, peers, uptime,
                                                   lastInbound, NOW);
    }

    /**
     * <p>Silent inbound, few peers, up a while and a status that is tested on:
     * the family is reported firewalled.
     */
    @Test
    public void reportsFirewalledWhenTheFamilyIsSilent() {
        assertTrue(firewalled(Status.IPV4_OK_IPV6_UNKNOWN, true, FEW_PEERS, UP, SILENT));
        assertTrue(firewalled(Status.IPV4_OK_IPV6_UNKNOWN, false, FEW_PEERS, UP, SILENT));
        // never had an inbound connection at all
        assertTrue(firewalled(Status.OK, true, FEW_PEERS, UP, -1));
    }

    /**
     * <p>An inbound connection inside the window is proof the family works, so the
     * missing test says nothing - and the boundary is strict, so a connection at
     * exactly the window's age is still recent.
     */
    @Test
    public void staysQuietWhenInboundTrafficIsRecent() {
        assertFalse(firewalled(Status.IPV4_OK_IPV6_UNKNOWN, true, FEW_PEERS, UP, NOW - 60 * 1000));
        assertFalse(firewalled(Status.IPV4_OK_IPV6_UNKNOWN, true, FEW_PEERS, UP, NOW - TEN_MIN));
    }

    /**
     * <p>Enough peers to have found a Bob means the test failure is not a peer
     * shortage, and a router that has only just started has not had a chance to
     * hear from anyone - both boundaries are strict.
     */
    @Test
    public void staysQuietWithPeersOrWithUptime() {
        assertFalse(firewalled(Status.IPV4_OK_IPV6_UNKNOWN, true, 10, UP, SILENT));
        assertFalse(firewalled(Status.IPV4_OK_IPV6_UNKNOWN, true, FEW_PEERS, TEN_MIN, SILENT));
        assertTrue(firewalled(Status.IPV4_OK_IPV6_UNKNOWN, true, FEW_PEERS, TEN_MIN + 1, SILENT));
    }

    /**
     * <p>A status in which the family is not tested, or in which the answer is
     * already known from a stronger reading, is not evidence. The two families
     * differ: a router that rejects unsolicited connections is never an IPv6
     * Charlie, while the symmetric-NAT status with IPv6 unknown is tested on IPv6.
     */
    @Test
    public void staysQuietForStatusesThatAreNotTested() {
        for (Status st : new Status[] {Status.DIFFERENT, Status.DISCONNECTED, Status.HOSED,
                                       Status.IPV4_SNAT_IPV6_OK}) {
            assertFalse(st + " is not tested on either family",
                        firewalled(st, true, FEW_PEERS, UP, SILENT));
            assertFalse(st + " is not tested on either family",
                        firewalled(st, false, FEW_PEERS, UP, SILENT));
        }
        assertFalse(firewalled(Status.REJECT_UNSOLICITED, true, FEW_PEERS, UP, SILENT));
        assertTrue(firewalled(Status.REJECT_UNSOLICITED, false, FEW_PEERS, UP, SILENT));
        assertFalse(firewalled(Status.IPV4_SNAT_IPV6_UNKNOWN, false, FEW_PEERS, UP, SILENT));
        assertTrue(firewalled(Status.IPV4_SNAT_IPV6_UNKNOWN, true, FEW_PEERS, UP, SILENT));
    }
}
