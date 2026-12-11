package net.i2p.router.networkdb.kademlia;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import org.junit.Test;

/**
 * <p>Tests the reason a deferred LeaseSet re-mint reports.
 *
 * <p>The row used to end "N/N viable leases, requesting build". The call beside it,
 * {@code TunnelPool.requestFreshTunnelBuild()}, returns without building whenever
 * the pool already holds enough fresh tunnels, so a pool at target with a full set
 * of viable leases logged a build request that never became a build — a live
 * router printed "4/4 viable leases, requesting build" pass after pass while the
 * pool skipped every one, and the line read as a supply problem when the copy
 * simply could not be improved. The reason now names which of the three refusals
 * actually happened.
 *
 * @see RepublishLeaseSetJob#remintDeferralReason(int, int)
 * @since 0.9.72+
 */
public class RepublishLeaseSetJobDeferralReasonTest {

    /**
     * <p>JUnit fixture object; the tests drive a static decision, so the instance
     * carries no state.
     */
    public RepublishLeaseSetJobDeferralReasonTest() {
    }

    /**
     * <p>A pool copy with nothing publishable is reported as that, not as a thin
     * copy — the two need different answers from whoever is reading the log.
     */
    @Test
    public void noViableLeaseIsNamedAsSuch() {
        String reason = RepublishLeaseSetJob.remintDeferralReason(0, 2);
        assertTrue("reason was: " + reason,
                   reason.contains("No lease in the pool's copy"));
    }

    /**
     * <p>A pool copy below the minimum viable count is a capacity problem, and says
     * so.
     */
    @Test
    public void aThinPoolCopyIsNamedAsCapacity() {
        String reason = RepublishLeaseSetJob.remintDeferralReason(1, 2);
        assertTrue("reason was: " + reason,
                   reason.contains("fewer viable leases"));
    }

    /**
     * <p>A pool copy that meets the viable minimum but cannot push the expiry
     * forward is the third case, and it is the one the old row mislabelled as a
     * build request.
     */
    @Test
    public void aFullPoolCopyThatDoesNotExtendIsNamedAsSuch() {
        String reason = RepublishLeaseSetJob.remintDeferralReason(4, 2);
        assertTrue("reason was: " + reason,
                   reason.contains("does not extend the stored copy"));
    }

    /**
     * <p>The viable minimum itself is the full case, not the thin one — one lease
     * short of {@code required} is a capacity problem, exactly {@code required}
     * is not.
     */
    @Test
    public void meetingTheViableMinimumIsNotReportedAsThin() {
        assertEquals(RepublishLeaseSetJob.remintDeferralReason(2, 2),
                     RepublishLeaseSetJob.remintDeferralReason(4, 2));
        assertFalse(RepublishLeaseSetJob.remintDeferralReason(2, 2).contains("fewer"));
    }

    /**
     * <p>No reason may promise a build. The pool decides whether a build happens and
     * logs its own row when it does; a refusal that claims one is what sent a
     * reader looking for failed builds in a window where the pool skipped them all.
     */
    @Test
    public void noReasonClaimsABuild() {
        for (int fresh = -1; fresh <= 8; fresh++) {
            String reason = RepublishLeaseSetJob.remintDeferralReason(fresh, 2);
            assertFalse("reason for " + fresh + " was: " + reason,
                        reason.toLowerCase().contains("build"));
            assertTrue("reason for " + fresh + " was: " + reason,
                       Character.isUpperCase(reason.charAt(0)));
        }
    }
}
