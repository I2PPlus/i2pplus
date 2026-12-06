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
 * Tests whether a floodfill's answer counts as proof that our LeaseSet publish
 * landed.
 * <p>The verification used the floodfill's anti-clobber rule in reverse and asked
 * for a copy strictly newer than the one we published. A successful store leaves
 * the floodfill holding exactly the bytes we sent, so the success case failed its
 * own test: 4 of the 6 verifications run in a measured 100-minute window reported
 * "not confirmed" for a copy that matched, and the destination republished on a
 * false alarm.
 *
 * @see RepublishLeaseSetJob#publishConfirmed(LeaseSet, LeaseSet)
 * @since 0.9.72+
 */
public class RepublishLeaseSetJobVerifyTest {

    /** A fixed second-aligned stamp, as {@link LeaseSet2#setPublished} rounds it. */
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
     * The common case: the store landed, so the floodfill returns the same
     * generation we sent. This is what used to read as a failure.
     */
    @Test
    public void anIdenticalCopyIsConfirmation() {
        LeaseSet2 ours = ls2(PUB, PUB + 600_000L);
        LeaseSet2 theirs = ls2(PUB, PUB + 600_000L);
        assertTrue(RepublishLeaseSetJob.publishConfirmed(theirs, ours));
    }

    /** A newer generation on the floodfill also proves the publish landed. */
    @Test
    public void aNewerCopyIsConfirmation() {
        assertTrue(RepublishLeaseSetJob.publishConfirmed(ls2(PUB + 1000L, PUB + 601_000L),
                                                         ls2(PUB, PUB + 600_000L)));
    }

    /** An older copy means our store was dropped or has not arrived yet. */
    @Test
    public void anOlderCopyIsNotConfirmation() {
        assertFalse(RepublishLeaseSetJob.publishConfirmed(ls2(PUB - 1000L, PUB + 599_000L),
                                                         ls2(PUB, PUB + 600_000L)));
    }

    /** No copy at all is the genuine miss the check was written for. */
    @Test
    public void aMissingCopyIsNotConfirmation() {
        assertFalse(RepublishLeaseSetJob.publishConfirmed(null, ls2(PUB, PUB + 600_000L)));
    }

    /**
     * Two LeaseSets of the same generation differ only in their leases, so the
     * published stamp decides, and an equal stamp is the same generation - the
     * mint keeps it strictly increasing, so nothing newer can share it.
     */
    @Test
    public void theSameStampIsTheSameGeneration() {
        LeaseSet2 ours = ls2(PUB, PUB + 600_000L);
        LeaseSet2 theirs = ls2(PUB, PUB + 540_000L);
        assertTrue(RepublishLeaseSetJob.publishConfirmed(theirs, ours));
    }

    /** Legacy type 1 has no stamp, so its lease dates decide. */
    @Test
    public void legacyLeaseSetsCompareOnLeaseDates() {
        LeaseSet ours = ls1(PUB + 600_000L);
        assertTrue(RepublishLeaseSetJob.publishConfirmed(ls1(PUB + 600_000L), ours));
        assertFalse(RepublishLeaseSetJob.publishConfirmed(ls1(PUB + 500_000L), ours));
    }

    /** A legacy copy on the floodfill is not the LeaseSet2 we published. */
    @Test
    public void aDifferentTypeIsNotConfirmation() {
        LeaseSet2 ours = ls2(PUB, PUB + 600_000L);
        assertFalse(RepublishLeaseSetJob.publishConfirmed(ls1(PUB + 300_000L), ours));
    }

    /** The row says how fresh each side is, in the units the rest of the job uses. */
    @Test
    public void theRowNamesTheRemainingLifetime() {
        long now = PUB + 100_000L;
        LeaseSet ls = ls2(PUB, PUB + 600_000L);
        assertTrue(RepublishLeaseSetJob.expiryWords(ls, now).startsWith("expires in "));
        assertTrue(RepublishLeaseSetJob.expiryWords(ls, PUB + 700_000L).startsWith("expired "));
        assertTrue(RepublishLeaseSetJob.expiryWords(null, now).equals("missing"));
    }
}
