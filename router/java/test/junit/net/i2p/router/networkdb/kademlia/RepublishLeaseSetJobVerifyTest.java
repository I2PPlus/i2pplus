package net.i2p.router.networkdb.kademlia;

import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import net.i2p.data.Hash;
import net.i2p.data.Lease;
import net.i2p.data.Lease2;
import net.i2p.data.LeaseSet;
import net.i2p.data.LeaseSet2;
import net.i2p.data.TunnelId;

import org.junit.Test;

/**
 * <p>Tests whether a floodfill's answer counts as proof that our LeaseSet publish
 * landed.
 * <p>The verification used the floodfill's anti-clobber rule in reverse and asked
 * for a copy strictly newer than the one we published. A successful store leaves
 * the floodfill holding exactly the bytes we sent, so the success case failed its
 * own test: 4 of the 6 verifications run in a measured 100-minute window reported
 * "not confirmed" for a copy that matched, and the destination republished on a
 * false alarm.
 * <p>The second half is what happens once an answer exists: whether the
 * destination publishes again. Every publication is checked now, not only one
 * that has already failed twice, so the two paths' answers must not be merged -
 * a check that could not run leaves a store ack alone and still ends a failed
 * publish.
 *
 * @see RepublishLeaseSetJob#publishConfirmed(LeaseSet, LeaseSet)
 * @see RepublishLeaseSetJob#republishAfterVerification(boolean, boolean, boolean)
 * @since 0.9.72+
 */
public class RepublishLeaseSetJobVerifyTest {

    /** <p>A fixed second-aligned stamp, as {@link LeaseSet2#setPublished} rounds it. */
    private static final long PUB = 1_700_000_000_000L;

    private static LeaseSet2 ls2(long published, long leaseEnd) {
        LeaseSet2 ls = new LeaseSet2();
        ls.setPublished(published);
        Lease2 lease = new Lease2();
        lease.setGateway(Hash.FAKE_HASH);
        lease.setTunnelId(new TunnelId(7));
        lease.setEndDate(leaseEnd);
        ls.addLease(lease);
        return ls;
    }

    private static LeaseSet ls1(long leaseEnd) {
        LeaseSet ls = new LeaseSet();
        Lease lease = new Lease();
        lease.setGateway(Hash.FAKE_HASH);
        lease.setTunnelId(new TunnelId(7));
        lease.setEndDate(leaseEnd);
        ls.addLease(lease);
        return ls;
    }

    /**
     * <p>The common case: the store landed, so the floodfill returns the same
     * generation we sent. This is what used to read as a failure.
     */
    @Test
    public void anIdenticalCopyIsConfirmation() {
        LeaseSet2 ours = ls2(PUB, PUB + 600_000L);
        LeaseSet2 theirs = ls2(PUB, PUB + 600_000L);
        assertTrue(RepublishLeaseSetJob.publishConfirmed(theirs, ours));
    }

    /** <p>A newer generation on the floodfill also proves the publish landed. */
    @Test
    public void aNewerCopyIsConfirmation() {
        assertTrue(RepublishLeaseSetJob.publishConfirmed(ls2(PUB + 1000L, PUB + 601_000L),
                                                         ls2(PUB, PUB + 600_000L)));
    }

    /** <p>An older copy means our store was dropped or has not arrived yet. */
    @Test
    public void anOlderCopyIsNotConfirmation() {
        assertFalse(RepublishLeaseSetJob.publishConfirmed(ls2(PUB - 1000L, PUB + 599_000L),
                                                         ls2(PUB, PUB + 600_000L)));
    }

    /** <p>No copy at all is the genuine miss the check was written for. */
    @Test
    public void aMissingCopyIsNotConfirmation() {
        assertFalse(RepublishLeaseSetJob.publishConfirmed(null, ls2(PUB, PUB + 600_000L)));
    }

    /**
     * <p>Two LeaseSets of the same generation differ only in their leases, so the
     * published stamp decides, and an equal stamp is the same generation - the
     * mint keeps it strictly increasing, so nothing newer can share it.
     */
    @Test
    public void theSameStampIsTheSameGeneration() {
        LeaseSet2 ours = ls2(PUB, PUB + 600_000L);
        LeaseSet2 theirs = ls2(PUB, PUB + 540_000L);
        assertTrue(RepublishLeaseSetJob.publishConfirmed(theirs, ours));
    }

    /** <p>Legacy type 1 has no stamp, so its lease dates decide. */
    @Test
    public void legacyLeaseSetsCompareOnLeaseDates() {
        LeaseSet ours = ls1(PUB + 600_000L);
        assertTrue(RepublishLeaseSetJob.publishConfirmed(ls1(PUB + 600_000L), ours));
        assertFalse(RepublishLeaseSetJob.publishConfirmed(ls1(PUB + 500_000L), ours));
    }

    /** <p>A legacy copy on the floodfill is not the LeaseSet2 we published. */
    @Test
    public void aDifferentTypeIsNotConfirmation() {
        LeaseSet2 ours = ls2(PUB, PUB + 600_000L);
        assertFalse(RepublishLeaseSetJob.publishConfirmed(ls1(PUB + 300_000L), ours));
    }

    /** <p>The row says how fresh each side is, in the units the rest of the job uses. */
    @Test
    public void theRowNamesTheRemainingLifetime() {
        long now = PUB + 100_000L;
        LeaseSet ls = ls2(PUB, PUB + 600_000L);
        assertTrue(RepublishLeaseSetJob.expiryWords(ls, now).startsWith("expires in "));
        assertTrue(RepublishLeaseSetJob.expiryWords(ls, PUB + 700_000L).startsWith("expired "));
        assertTrue(RepublishLeaseSetJob.expiryWords(null, now).equals("missing"));
    }

    /**
     * <p>A store ack that the floodfill confirms needs no second publish. This is
     * the answer every publication now gets, so it is the common case and must
     * not re-flood.
     */
    @Test
    public void aConfirmedStoreAckIsLeftAlone() {
        assertFalse(RepublishLeaseSetJob.republishAfterVerification(true, true, true));
    }

    /**
     * <p>A store ack the floodfill contradicts: it answered, and the copy it holds
     * is not ours. This is the case the check exists for - a destination whose
     * publication was "confirmed" on schedule for the whole measurement window
     * while 679 lookups in 20 minutes could not find the LeaseSet at all.
     */
    @Test
    public void aStoreAckTheFloodfillContradictsIsRepublished() {
        assertTrue(RepublishLeaseSetJob.republishAfterVerification(true, false, true));
    }

    /**
     * <p>A check that never ran disproves nothing. Republishing on it would re-flood
     * the same LeaseSet every interval for as long as the lookup keeps failing,
     * and the ack we already hold is better evidence than a lookup that timed
     * out. Both answers are pinned: the check's failure is the reason, not its
     * finding.
     */
    @Test
    public void aCheckThatNeverRanLeavesAStoreAckAlone() {
        assertFalse(RepublishLeaseSetJob.republishAfterVerification(false, true, true));
        assertFalse(RepublishLeaseSetJob.republishAfterVerification(false, false, true));
    }

    /**
     * <p>The failure path is different: the publish already failed, so the check is
     * only a diagnostic and that path republishes whatever it answered. All four
     * combinations are pinned so the asymmetry cannot be flattened by accident.
     */
    @Test
    public void aFailedPublishRepublishesWhateverTheCheckSays() {
        assertTrue(RepublishLeaseSetJob.republishAfterVerification(true, true, false));
        assertTrue(RepublishLeaseSetJob.republishAfterVerification(true, false, false));
        assertTrue(RepublishLeaseSetJob.republishAfterVerification(false, true, false));
        assertTrue(RepublishLeaseSetJob.republishAfterVerification(false, false, false));
    }

    /**
     * <p>The check waits out propagation and its own 10s lookup, and still lands
     * inside the 5-minute republish interval, so a publication that did not take
     * is caught in the interval that made it rather than one lifetime later.
     */
    @Test
    public void theCheckWaitsInsideTheRepublishInterval() {
        long lookupTimeoutMs = 10_000L;   // the timeout verifyAndRetry() asks for
        long republishIntervalMs = 5L * 60 * 1000;  // i2p.netdb.republishInterval default
        assertTrue("the lookup must be able to finish inside the wait",
                   RepublishLeaseSetJob.PUBLISH_VERIFY_DELAY_MS > lookupTimeoutMs);
        assertTrue("a miss must be caught before the next scheduled publish",
                   RepublishLeaseSetJob.PUBLISH_VERIFY_DELAY_MS < republishIntervalMs);
    }

    /**
     * <p>The confirmation row is the only sign, at the default log level, that a
     * publication was checked at all, so it is due the first time and then once
     * per window - never twice inside one.
     */
    @Test
    public void theConfirmationRowIsDueOncePerWindow() {
        long throttle = RepublishLeaseSetJob.VERIFIED_LOG_THROTTLE;
        long now = 1_700_000_000_000L;
        assertTrue(RepublishLeaseSetJob.publicationVerifiedLogDue(null, now, throttle));
        assertFalse(RepublishLeaseSetJob.publicationVerifiedLogDue(now, now + 1, throttle));
        long justShort = now + throttle - 1;
        assertFalse(RepublishLeaseSetJob.publicationVerifiedLogDue(now, justShort, throttle));
        long boundary = now + throttle;
        assertTrue(RepublishLeaseSetJob.publicationVerifiedLogDue(now, boundary, throttle));
    }

    /**
     * <p>The window is sized to the publish interval, not to the check: a scheduled
     * publish still gets its row, while a destination that re-mints and re-floods
     * every couple of minutes does not print one line per publish.
     */
    @Test
    public void theConfirmationWindowIsThePublishInterval() {
        long republishIntervalMs = 5L * 60 * 1000;  // i2p.netdb.republishInterval default
        assertTrue("a scheduled publish must not be throttled away",
                   RepublishLeaseSetJob.VERIFIED_LOG_THROTTLE >= republishIntervalMs);
        assertTrue("a check must not stay invisible past two publish cycles",
                   RepublishLeaseSetJob.VERIFIED_LOG_THROTTLE <= 2 * republishIntervalMs);
    }
}
