package net.i2p.router.networkdb.kademlia;

import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import org.junit.Test;

/**
 * <p>Tests when a re-mint is allowed to widen the pool's lease-eligibility floor.
 *
 * <p>The pool's normal floor exists so an advertised lease outlives floodfill
 * propagation. A mint running inside the emergency window is not chasing
 * propagation — it is keeping a destination reachable at all — so holding to the
 * floor there publishes nothing while the copy dies. Measured on a live router:
 * 679 lookups in 20 minutes answered "Locally hosted LeaseSet not in this NetDb"
 * for a destination this router hosts, and the sends that depend on that copy died
 * 24s later. Widening is bounded to the case that needs it: nothing at the normal
 * floor, and a copy inside the emergency window.
 *
 * @see RepublishLeaseSetJob#useEmergencyLeaseFloor(long, long, int)
 * @since 0.9.72+
 */
public class RepublishLeaseSetJobMintFloorTest {

    /**
     * <p>JUnit fixture object; the tests drive a static decision, so the instance
     * carries no state.
     */
    public RepublishLeaseSetJobMintFloorTest() {
    }

    /** <p>Emergency window used throughout, matching the job's own 2-minute window. */
    private static final long WINDOW = 2L * 60 * 1000;

    /** <p>One minute in milliseconds. */
    private static final long MINUTE = 60L * 1000;

    /**
     * <p>A copy the pool can already serve at the normal floor is never widened.
     *
     * <p>Widening here would swap a longer lease for a shorter one to no purpose —
     * the normal mint already has something to sign.
     */
    @Test
    public void aCopyWithAViableLeaseIsNeverWidened() {
        assertFalse(RepublishLeaseSetJob.useEmergencyLeaseFloor(MINUTE, WINDOW, 1));
        assertFalse("widening at the window boundary would shorten a servable copy",
                    RepublishLeaseSetJob.useEmergencyLeaseFloor(WINDOW, WINDOW, 4));
    }

    /**
     * <p>A lapsing copy with nothing at the normal floor is widened.
     *
     * <p>The choice is a short lease or no LeaseSet at all, and for a destination
     * this router hosts the second is a hard send failure: a client sub-NetDb never
     * searches the network for a destination it hosts itself.
     */
    @Test
    public void aLapsingCopyWithNothingAtTheNormalFloorIsWidened() {
        assertTrue(RepublishLeaseSetJob.useEmergencyLeaseFloor(MINUTE, WINDOW, 0));
        assertTrue(RepublishLeaseSetJob.useEmergencyLeaseFloor(WINDOW - 1, WINDOW, 0));
    }

    /**
     * <p>Outside the window the mint waits for a tunnel that clears the normal floor.
     *
     * <p>There is time to get a lease that outlives propagation, and a copy minted
     * at the emergency floor would have to be re-minted again within the minute.
     */
    @Test
    public void aCopyOutsideTheWindowWaitsForTheNormalFloor() {
        assertFalse(RepublishLeaseSetJob.useEmergencyLeaseFloor(WINDOW + 1, WINDOW, 0));
        assertFalse(RepublishLeaseSetJob.useEmergencyLeaseFloor(9 * MINUTE, WINDOW, 0));
    }

    /**
     * <p>A copy that has already lapsed is widened.
     *
     * <p>The expiry path reaches this with a negative remaining life, and the pool
     * has already lost the tunnels the expired copy named — the only thing that can
     * restore reachability is what the pool is holding now.
     */
    @Test
    public void anAlreadyLapsedCopyIsWidened() {
        assertTrue(RepublishLeaseSetJob.useEmergencyLeaseFloor(-30_000L, WINDOW, 0));
        assertTrue(RepublishLeaseSetJob.useEmergencyLeaseFloor(0, WINDOW, 0));
    }

    /**
     * <p>The window boundary itself is inside the window.
     *
     * <p>The job compares with {@code <=} everywhere else; a mint that arrives
     * exactly at the threshold has to be treated as emergency, or the last pass
     * before the lapse is the one that publishes nothing.
     */
    @Test
    public void theWindowBoundaryIsInsideTheWindow() {
        assertTrue(RepublishLeaseSetJob.useEmergencyLeaseFloor(WINDOW, WINDOW, 0));
    }

    /**
     * <p>A negative lease count cannot enable widening.
     *
     * <p>The count comes from a caller that may have been handed a null LeaseSet;
     * only a genuine zero — the pool holds tunnels but none clear the floor — is
     * the condition the widening answers.
     */
    @Test
    public void anUnknownLeaseCountDoesNotWiden() {
        assertFalse(RepublishLeaseSetJob.useEmergencyLeaseFloor(MINUTE, WINDOW, -1));
    }
}
