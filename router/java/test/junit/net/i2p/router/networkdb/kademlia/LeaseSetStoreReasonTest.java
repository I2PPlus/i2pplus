package net.i2p.router.networkdb.kademlia;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;

import net.i2p.client.I2PClientFactory;
import net.i2p.data.DatabaseEntry;
import net.i2p.data.Destination;
import net.i2p.data.Hash;
import net.i2p.data.Lease2;
import net.i2p.data.LeaseSet;
import net.i2p.data.LeaseSet2;
import net.i2p.data.TunnelId;

import org.junit.Test;

/**
 * <p>Why a LeaseSet store is refused, in the one line the caller writes.
 *
 * <p>The validators used to log their own reason and return it as well, so the
 * store path wrote the same rejection twice: the live log held 45,419
 * "Invalid NetDbStore attempt!" lines beside 45,423 "Store validation failed"
 * lines for the same 45.4k stores, 42,850 of them for one destination. They now
 * return the reason and say nothing, and the caller - the only site holding the
 * key, the LeaseSet's shape and its dates together - writes one entry. That
 * makes the returned string the whole finding, so these cases pin that it
 * carries what the dropped log lines used to.
 *
 * @since 0.9.72+
 */
public class LeaseSetStoreReasonTest {

    /** <p>Holds no state; each case builds its own LeaseSets. */
    public LeaseSetStoreReasonTest() {}

    /** <p>One hour, the unit the two clock-skew windows are compared in. */
    private static final long HOUR = 60L*60*1000;

    /** <p>One minute, the unit lease dates are written to in the refusal row.</p> */
    private static final long MINUTE = 60L*1000;

    /**
     * <p>A destination to publish a LeaseSet under.
     *
     * @return a fresh destination
     */
    private static Destination dest() {
        try {
            ByteArrayOutputStream out = new ByteArrayOutputStream();
            I2PClientFactory.createClient().createDestination(out);
            return Destination.create(new ByteArrayInputStream(out.toByteArray()));
        } catch (Exception e) {
            throw new RuntimeException("dest gen failed", e);
        }
    }

    /**
     * <p>A LeaseSet published under its own destination, unsigned - the cases here
     * stop at the key and the dates, before the signature is reached.
     *
     * @param d the destination the lease set is published under
     * @return a LeaseSet whose hash is its destination's hash
     */
    private static LeaseSet leaseSet(Destination d) {
        LeaseSet ls = new LeaseSet();
        ls.setDestination(d);
        return ls;
    }

    /** <p>A LeaseSet stored under the hash of its own destination is not refused. */
    @Test
    public void ownKeyIsAccepted() {
        LeaseSet ls = leaseSet(dest());
        assertNull(KademliaNetworkDatabaseFacade.validateKeyMatch(ls.getHash(), ls));
    }

    /**
     * <p>The reason for a mismatched key names the destination the LeaseSet really
     * belongs to. The caller already prints the key it was stored under, and
     * the two hashes side by side are what tells a floodfill operator which of
     * the two the sender got wrong - the detail the validator's own log line
     * used to be the only place carrying it.
     */
    @Test
    public void mismatchedKeyReasonNamesTheRealDestination() {
        LeaseSet ls = leaseSet(dest());
        Hash other = dest().calculateHash();
        String err = KademliaNetworkDatabaseFacade.validateKeyMatch(other, ls);
        assertNotNull(err);
        assertTrue("no LeaseSet hash in the reason: " + err,
                   err.contains('[' + ls.getHash().toShortBase32() + ']'));
        // the caller supplies the key and the wrapper; the reason must not repeat them
        assertTrue("the reason repeats the key: " + err,
                   !err.contains(other.toShortBase32()));
        assertTrue("the reason carries the store wrapper: " + err,
                   !err.contains("NetDbStore"));
    }

    /**
     * <p>A LeaseSet with no published identity has no hash to compare the key
     * against, which is a different fact from a mismatch - and the old code
     * reached straight for {@code getHash().toShortBase32()} on it, so the store
     * path threw instead of reporting why it refused.
     */
    @Test
    public void noPublishedDestinationSaysSo() {
        LeaseSet ls = new LeaseSet();
        String err = KademliaNetworkDatabaseFacade.validateKeyMatch(dest().calculateHash(), ls);
        assertNotNull("no reason for an entry with no destination", err);
        assertTrue("the reason claims a mismatch instead: " + err,
                   err.contains("publishes no destination"));
        assertTrue("the reason puts a hash in the bracketed form the console links: " + err,
                   !err.contains("["));
    }

    /** <p>A LeaseSet whose dates are near now is not refused for its dates. */
    @Test
    public void nearDatesAreNotRefused() {
        long now = 1_700_000_000_000L;
        assertNull(KademliaNetworkDatabaseFacade.checkFutureExpiration(
                     DatabaseEntry.KEY_TYPE_LEASESET, now + 60*1000L, now));
    }

    /**
     * <p>A LeaseSet expiring well past the clock-skew window is refused, and the
     * reason says which window it failed - the number the dropped log line
     * carried and the reader needs to tell a skewed destination from a broken
     * clock of our own.
     */
    @Test
    public void farFutureExpiryReasonNamesTheWindow() {
        long now = 1_700_000_000_000L;
        String err = KademliaNetworkDatabaseFacade.checkFutureExpiration(
                       DatabaseEntry.KEY_TYPE_LEASESET, now + 30 * HOUR, now);
        assertNotNull(err);
        assertTrue("no clock-skew window in the reason: " + err, err.contains("clock-skew limit"));
    }

    /**
     * <p>A meta LeaseSet is held to the wider window - four hours is inside it and
     * outside the plain one - and past that window the reason names the window
     * that actually applied to it, not the plain one.
     */
    @Test
    public void metaLeaseSetGetsTheWiderWindow() {
        long now = 1_700_000_000_000L;
        assertNull(KademliaNetworkDatabaseFacade.checkFutureExpiration(
                     DatabaseEntry.KEY_TYPE_META_LS2, now + 4 * HOUR, now));
        String err = KademliaNetworkDatabaseFacade.checkFutureExpiration(
                       DatabaseEntry.KEY_TYPE_META_LS2, now + 24 * 60 * HOUR, now);
        assertNotNull(err);
        assertTrue("no clock-skew window in the reason: " + err, err.contains("clock-skew limit"));
    }

    /**
     * <p>The two windows are different, so a date that is refused for one type is
     * accepted for the other - which is what makes the type-specific limit a
     * real branch and not one constant printed twice.
     */
    @Test
    public void thePlainWindowIsTighterThanTheMetaOne() {
        long now = 1_700_000_000_000L;
        long when = now + 4 * HOUR;
        assertNotNull(KademliaNetworkDatabaseFacade.checkFutureExpiration(
                        DatabaseEntry.KEY_TYPE_LEASESET, when, now));
        assertNull(KademliaNetworkDatabaseFacade.checkFutureExpiration(
                     DatabaseEntry.KEY_TYPE_META_LS2, when, now));
    }

    // ----- the expiry segment of the store-refusal row -----

    /**
     * <p>An LS2's expiry is normally the end of its last lease, which the row has
     * already printed as the end of its lease window. The live row read
     * {@code Valid: in 3m to in 9m * Expires: in 9m} - one value twice, and the
     * second copy pushed the segments line onto a third rendered line.
     */
    @Test
    public void anExpiryThatRepeatsTheLeaseRangeIsNotWritten() {
        long now = 1_700_000_000_000L;
        long latest = now + 9 * MINUTE;
        assertFalse(KademliaNetworkDatabaseFacade.reportsExpiry(latest, latest, now));
        // a few seconds apart is one fact at the resolution the row prints
        assertFalse(KademliaNetworkDatabaseFacade.reportsExpiry(latest + 4 * 1000L,
                                                                latest, now));
    }

    /**
     * <p>An expiry past the last lease end is a fact the lease range does not carry,
     * and with no lease dates at all it is the only date the row can give.
     */
    @Test
    public void anExpiryBeyondTheLeaseRangeIsWritten() {
        long now = 1_700_000_000_000L;
        assertTrue(KademliaNetworkDatabaseFacade.reportsExpiry(now + 20 * MINUTE,
                                                               now + 9 * MINUTE, now));
        assertTrue(KademliaNetworkDatabaseFacade.reportsExpiry(now + 20 * MINUTE, 0, now));
    }

    /** <p>An unset expiry is not a date, and "unset" beside a real range is clutter.</p> */
    @Test
    public void anUnsetExpiryIsNotWritten() {
        long now = 1_700_000_000_000L;
        assertFalse(KademliaNetworkDatabaseFacade.reportsExpiry(0, now + 9 * MINUTE, now));
        assertFalse(KademliaNetworkDatabaseFacade.reportsExpiry(-1, 0, now));
    }

    // ----- the lease window segment of the store-refusal row -----

    /**
     * <p>Leases that have not started yet are the common case for a refused store - a
     * destination publishing a LeaseSet whose first lease begins in the future - and the
     * row has to say so. The live row read {@code Valid: in 165.6s to in 9m}, which reads
     * as a broken range and never answers the question the reader is asking: is this
     * entry usable now? The preposition now sits on the key, so the value is a bare
     * duration and no segment starts with a lowercase word.
     */
    @Test
    public void aWindowThatHasNotStartedSaysItHasNotStarted() {
        long now = 1_700_000_000_000L;
        String seg = KademliaNetworkDatabaseFacade.leaseWindow(now + 165_600L,
                                                               now + 9 * MINUTE, now);
        assertEquals("Usable in: 165.6s * Leases expire in: 9m", seg);
    }

    /**
     * <p>A window open right now is a single fact: how long it stays open. Both bounds
     * are printed only when the start bound carries information the end bound does not.
     */
    @Test
    public void anOpenWindowGivesItsEnd() {
        long now = 1_700_000_000_000L;
        assertEquals("Leases expire in: 9m",
                     KademliaNetworkDatabaseFacade.leaseWindow(now - 5 * MINUTE,
                                                               now + 9 * MINUTE, now));
        // a start bound in the past is not a fact worth a second date
        assertEquals("Leases expire in: 9m",
                     KademliaNetworkDatabaseFacade.leaseWindow(1, now + 9 * MINUTE, now));
    }

    /**
     * <p>Every lease already ended is the reason the store was refused, and the row used
     * to print it as a range whose two bounds were both in the past - "Valid: 4m ago to
     * 1m ago" - which reads as though the entry were still valid.
     */
    @Test
    public void anExpiredWindowSaysItExpired() {
        long now = 1_700_000_000_000L;
        assertEquals("Leases expired: 60s ago",
                     KademliaNetworkDatabaseFacade.leaseWindow(now - 4 * MINUTE,
                                                               now - MINUTE, now));
    }

    /**
     * <p>No end bound means there is no window to report, and a segment reading
     * "Valid: unset to unset" is clutter beside a row that already says why the store
     * was refused.
     */
    @Test
    public void noEndBoundReportsNothing() {
        long now = 1_700_000_000_000L;
        assertNull(KademliaNetworkDatabaseFacade.leaseWindow(0, 0, now));
        assertNull(KademliaNetworkDatabaseFacade.leaseWindow(now + MINUTE, -1, now));
    }

    /**
     * <p>The old form put the relative-date helper on both ends of the segment, so the
     * rendered text carried "in" twice and the reader had to work out which bound was
     * which. No state renders that way, and no segment value starts with a bare
     * preposition - the key carries the direction, the value is the duration.
     */
    @Test
    public void theSegmentNeverDoublesItsPreposition() {
        long now = 1_700_000_000_000L;
        for (String seg : new String[] {
                KademliaNetworkDatabaseFacade.leaseWindow(now + 165_600L, now + 9 * MINUTE, now),
                KademliaNetworkDatabaseFacade.leaseWindow(now - 5 * MINUTE, now + 9 * MINUTE, now),
                KademliaNetworkDatabaseFacade.leaseWindow(now - 4 * MINUTE, now - MINUTE, now) }) {
            assertNotNull(seg);
            assertFalse("one preposition for one date: " + seg, seg.contains(" to in "));
            assertFalse("one preposition for one date: " + seg, seg.contains(" ago to "));
            assertFalse("no bare range: " + seg, seg.startsWith("Valid: "));
            assertFalse("the key carries the direction: " + seg, seg.contains(": in "));
        }
    }

    // ----- the LS2-only segments of the store-refusal row -----

    /**
     * <p>A version 1 LeaseSet has no publication or expiry field of its own, and the
     * row used to ask for them through the shared LeaseSet getters - which answer -1
     * there - so a v1 store refusal printed dates it never had.
     */
    @Test
    public void aVersionOneLeaseSetCarriesNoLs2Dates() {
        long now = 1_700_000_000_000L;
        LeaseSet v1 = new LeaseSet();
        assertNull(KademliaNetworkDatabaseFacade.ls2Published(v1, now));
        assertNull(KademliaNetworkDatabaseFacade.ls2Expiry(v1, now + 9 * MINUTE, now));
    }

    /**
     * <p>An LS2 that arrived on the wire has a publication date, and it is the one
     * value that tells the reader whether this is a fresh publish or a replay of an old
     * one - the case that matters when the store is being refused.
     */
    @Test
    public void anLs2NamesItsPublicationOffset() {
        long now = 1_700_000_000_000L;
        LeaseSet2 ls2 = new LeaseSet2();
        // setPublished() rounds to the second, the resolution the wire carries
        ls2.setPublished(now - 29_400L);
        assertEquals("Published: 29s ago",
                     KademliaNetworkDatabaseFacade.ls2Published(ls2, now));
    }

    /**
     * <p>The expiry segment is the publication segment's mirror: absent for v1, and for
     * an LS2 present only when it says something the lease window does not.
     */
    @Test
    public void theExpirySegmentFollowsTheLeaseWindow() {
        long now = 1_700_000_000_000L;
        LeaseSet2 ls2 = new LeaseSet2();
        Lease2 lease = new Lease2();
        lease.setGateway(Hash.create(new byte[32]));
        TunnelId tid = new TunnelId();
        tid.setTunnelId(7);
        lease.setTunnelId(tid);
        lease.setEndDate(now + 20 * MINUTE);
        ls2.addLease(lease);
        assertEquals("LeaseSet expires in: 20m",
                     KademliaNetworkDatabaseFacade.ls2Expiry(ls2, now + 9 * MINUTE, now));
        // the same instant as the last lease end is one fact, already printed
        assertNull(KademliaNetworkDatabaseFacade.ls2Expiry(ls2, ls2.getExpires(), now));
    }

    /**
     * <p>A refused LS2 row prints the lease window and the entry's own expiry, and the
     * live rows did: {@code * Expires in: 9m} on the window's line and {@code * Expires
     * in: 10m} on the next, one key with two numbers, which reads as a row that
     * contradicts itself rather than as two dates. Each key names what it measures.
     */
    @Test
    public void theTwoExpiryKeysDiffer() {
        long now = 1_700_000_000_000L;
        LeaseSet2 ls2 = new LeaseSet2();
        Lease2 lease = new Lease2();
        lease.setGateway(Hash.create(new byte[32]));
        TunnelId tid = new TunnelId();
        tid.setTunnelId(7);
        lease.setTunnelId(tid);
        lease.setEndDate(now + 20 * MINUTE);
        ls2.addLease(lease);
        String window = KademliaNetworkDatabaseFacade.leaseWindow(now, now + 9 * MINUTE, now);
        String expiry = KademliaNetworkDatabaseFacade.ls2Expiry(ls2, now + 9 * MINUTE, now);
        assertEquals("Leases expire in: 9m", window);
        assertEquals("LeaseSet expires in: 20m", expiry);
    }
}
