package net.i2p.router.networkdb.kademlia;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import java.lang.reflect.Method;

import net.i2p.data.Hash;
import net.i2p.data.Lease;
import net.i2p.data.LeaseSet;
import net.i2p.data.LeaseSet2;
import net.i2p.data.TunnelId;
import net.i2p.data.router.RouterInfo;

import org.junit.Test;

/**
 * <p>What the row says when a store is refused because we already hold the entry.
 * <p>The old row claimed "Local copy is newer", and that is not what the rule does:
 * {@link KademliaNetworkDatabaseFacade#shouldAcceptLeaseSet} refuses an incoming copy
 * that is <em>equal</em> as well as older, and equal is the common case - every
 * floodfill closest to a key forwards the same generation, so the second and later
 * deliveries compare equal on the publish date. Measured live on 2026-12-16, one
 * destination was refused 18,394 times in one minute, 80% of a 103,034-row ring, and
 * the row named neither the date it compared nor the router that pushed the copy.
 * <p>These tests pin what the row has to carry: which of the two kinds of copy it is,
 * the date that decided it, the sender, and that all of it fits on one line.
 *
 * @since 0.9.72+
 */
public class KademliaDuplicateStoreRowTest {

    /** <p>Runs the static row builders; they hold no state. */
    public KademliaDuplicateStoreRowTest() {}

    /** <p>An LS2 is compared on its publish date, not on its lease dates. */
    @Test
    public void anLs2IsComparedOnItsPublishDate() {
        long now = 1_700_000_000_000L;
        LeaseSet2 ls2 = new LeaseSet2();
        ls2.setPublished(now - 5 * 60 * 1000L);
        assertEquals(now - 5 * 60 * 1000L, KademliaNetworkDatabaseFacade.comparedDate(ls2));
    }

    /**
     * <p>A v1 LeaseSet is compared on the earliest lease date, and with two leases it
     * is the earlier of the two - the same value {@code isNewer} reads.
     */
    @Test
    public void aV1LeaseSetIsComparedOnItsEarliestLease() {
        long now = 1_700_000_000_000L;
        LeaseSet ls = new LeaseSet();
        ls.addLease(lease(now - 60 * 60 * 1000L));
        ls.addLease(lease(now - 20 * 60 * 1000L));
        assertEquals(now - 60 * 60 * 1000L, KademliaNetworkDatabaseFacade.comparedDate(ls));
    }

    /**
     * <p>An equal incoming copy is a duplicate, not a "newer" one: the refusal also
     * covers the equal case, and hedging it as "the same or newer" is what hid the
     * duplicate-flood finding, because the equal case is the common one.
     */
    @Test
    public void theRowCallsAnEqualCopyADuplicateNotANewerOne() {
        long now = 1_700_000_000_000L;
        String row = KademliaNetworkDatabaseFacade.duplicateStoreRow(key(1), ls2(now - 60 * 1000L),
                                                                    ls2(now - 60 * 1000L), now);
        assertFalse(row, row.contains("stale"));
        assertTrue(row, row.startsWith("Not storing duplicate LeaseSet ["));
        assertTrue(row, row.contains("-> Published: 60s ago"));
    }

    /**
     * <p>Two copies of one generation carry one date, and the row prints it once. The
     * old row printed the same value under two labels - "Held: 13m ago * Incoming: 13m
     * ago" - which makes the reader diff two strings to learn they match, after the
     * subject has already called the copy a duplicate.
     */
    @Test
    public void equalGenerationsPrintTheDateOnce() {
        long now = 1_700_000_000_000L;
        String row = KademliaNetworkDatabaseFacade.duplicateStoreRow(key(1), ls2(now - 5 * 60 * 1000L),
                                                                    ls2(now - 5 * 60 * 1000L), now);
        assertTrue(row, row.endsWith("-> Published: 5m ago"));
        assertFalse(row, row.contains("Ours"));
        assertFalse(row, row.contains("Theirs"));
    }

    /**
     * <p>A peer holding a stale copy prints both dates, which is the only way a reader
     * can tell an echo apart from a floodfill that needs repairing.
     */
    @Test
    public void anOlderIncomingCopyPrintsItsOwnDate() {
        long now = 1_700_000_000_000L;
        String row = KademliaNetworkDatabaseFacade.duplicateStoreRow(key(1), ls2(now - 5 * 60 * 1000L),
                                                                    ls2(now - 20 * 60 * 1000L), now);
        assertTrue(row, row.startsWith("Not storing stale LeaseSet ["));
        assertTrue(row, row.endsWith("-> Ours: 5m ago * Theirs: 20m ago"));
    }

    /**
     * <p>Neither row wraps. Both cases fit inside the line-length limit, and a single
     * trailing clause on a {@code * } continuation line is a wrapping defect, not a
     * formatting choice - the row the reader skims at 3am is one row.
     */
    @Test
    public void neitherRowWrapsOntoAContinuationLine() {
        long now = 1_700_000_000_000L;
        long older = now - 90 * 60 * 1000L;
        for (String row : new String[] {
                KademliaNetworkDatabaseFacade.duplicateStoreRow(key(1), ls2(now), ls2(now), now),
                KademliaNetworkDatabaseFacade.duplicateStoreRow(key(1), ls2(now), ls2(older), now),
                KademliaNetworkDatabaseFacade.duplicateRouterInfoRow(key(2), ri(now), ri(now), now),
                KademliaNetworkDatabaseFacade.duplicateRouterInfoRow(key(2), ri(now), ri(older), now)}) {
            assertFalse(row, row.contains("\n"));
            assertTrue("[" + row + "]", row.length() <= 100);
        }
    }

    /**
     * <p>Dates are relative to the row's own timestamp. A 13-digit epoch value makes
     * the reader do arithmetic, and a missing date says "unset" rather than "0".
     */
    @Test
    public void theDatesAreRelativeAndNeverEpochValues() {
        long now = 1_700_000_000_000L;
        String row = KademliaNetworkDatabaseFacade.duplicateStoreRow(key(1), ls2(now - 2 * 60 * 60 * 1000L),
                                                                    ls2(0), now);
        assertTrue(row, row.contains("Ours: 2h ago"));
        assertTrue(row, row.contains("Theirs: unset"));
        assertFalse(row, row.contains(String.valueOf(now)));
    }

    /**
     * <p>The sender is named as a six-character base64 hash in brackets, the form the
     * console linkifier parses. A router is never the eight-character base32 form,
     * which reads as a destination.
     */
    @Test
    public void theSenderIsNamedAsABracketedRouterHash() {
        Hash from = key(2);
        long now = 1_700_000_000_000L;
        String row = HandleFloodfillDatabaseStoreMessageJob.refusedStoreRow(key(1), from, now, now);
        String hash = from.toShortBase64();
        assertEquals(6, hash.length());
        assertTrue(row, row.endsWith("-> Sent by [" + hash + "]"));
        assertTrue(row, row.startsWith("Not storing duplicate LeaseSet ["));
    }

    /**
     * <p>A publish delivered through a tunnel carries no router hash. The row says so
     * instead of leaving the reader to guess whether the sender was ourself.
     */
    @Test
    public void anUnknownSenderIsNamedUnknown() {
        long now = 1_700_000_000_000L;
        String row = HandleFloodfillDatabaseStoreMessageJob.refusedStoreRow(key(1), null, now,
                                                                           now - 60 * 1000L);
        assertTrue(row, row.endsWith("-> Sent by [unknown]"));
        assertTrue(row, row.startsWith("Not storing stale LeaseSet ["));
    }

    /**
     * <p>The subject calls the copy stale or a duplicate, never both and never a hedge,
     * because the caller has already refused the entry and only two answers exist.
     * "Duplicate" is the common one - every floodfill closest to a key forwards the same
     * generation: 93.7% of the dated refusal rows in the 2026-12-16 ring. The old
     * hedged "the same or newer" hid that.
     */
    @Test
    public void theSubjectSaysStaleOrDuplicateNotBoth() {
        long now = 1_700_000_000_000L;
        assertEquals("stale", KademliaNetworkDatabaseFacade.refusalKind(now, now - 1));
        assertEquals("duplicate", KademliaNetworkDatabaseFacade.refusalKind(now, now));
        // Unreachable from a refusal, but pinned so the two answers stay distinct.
        assertEquals("duplicate", KademliaNetworkDatabaseFacade.refusalKind(now - 1, now));
        String same = KademliaNetworkDatabaseFacade.duplicateStoreRow(key(1), ls2(now), ls2(now), now);
        assertTrue(same, same.startsWith("Not storing duplicate LeaseSet ["));
        long older = now - 60 * 1000L;
        String newer = KademliaNetworkDatabaseFacade.duplicateStoreRow(key(1), ls2(now), ls2(older), now);
        assertTrue(newer, newer.startsWith("Not storing stale LeaseSet ["));
    }

    /**
     * <p>The two rows written for one refusal - the facade's, which names the dates, and
     * the store job's, which names the sender - have to call the copy the same thing, or
     * a reader grepping for one finding gets two vocabularies.
     */
    @Test
    public void theFacadeRowAndTheJobRowAgreeOnTheKind() {
        long now = 1_700_000_000_000L;
        long older = now - 60 * 1000L;
        for (long[] pair : new long[][] {{now, now}, {now, older}}) {
            String facade = KademliaNetworkDatabaseFacade.duplicateStoreRow(key(1), ls2(pair[0]),
                                                                           ls2(pair[1]), now);
            String job = HandleFloodfillDatabaseStoreMessageJob.refusedStoreRow(key(1), key(2),
                                                                               pair[0], pair[1]);
            String kind = KademliaNetworkDatabaseFacade.refusalKind(pair[0], pair[1]);
            assertTrue(facade, facade.contains("Not storing " + kind + " LeaseSet ["));
            assertTrue(job, job.contains("Not storing " + kind + " LeaseSet ["));
        }
    }

    /**
     * <p>The RouterInfo row gets the same correction: the check is
     * {@code held.getPublished() >= incoming.getPublished()}, so an equal publish date
     * is refused too, and the row has to say which case it is and carry the date that
     * decided it.
     */
    @Test
    public void theRouterInfoRowNamesTheKindAndTheDecidingDate() {
        long now = 1_700_000_000_000L;
        long fiveMinutesAgo = now - 5 * 60 * 1000L;
        RouterInfo held = ri(fiveMinutesAgo);
        String row = KademliaNetworkDatabaseFacade.duplicateRouterInfoRow(key(2), held,
                                                                         ri(fiveMinutesAgo), now);
        assertFalse(row, row.contains("stale"));
        assertTrue(row, row.startsWith("Not storing duplicate RouterInfo ["));
        assertTrue(row, row.endsWith("-> Published: 5m ago"));
        String older = KademliaNetworkDatabaseFacade.duplicateRouterInfoRow(key(2), held,
                                                                           ri(now - 30 * 60 * 1000L), now);
        assertTrue(older, older.startsWith("Not storing stale RouterInfo ["));
        assertTrue(older, older.endsWith("-> Ours: 5m ago * Theirs: 30m ago"));
    }

    /**
     * <p>A refused RouterInfo store is reported but never pushed back. A router
     * publishes its own RouterInfo on its own schedule, so a floodfill holding an older
     * one is corrected at the next publish, and the traffic would be the expensive kind:
     * 41,533 refusals over 5,699 routers in the 2026-12-16 ring, each one a full
     * RouterInfo rather than the lease set we do push. Pinning the shape of the push
     * keeps a RouterInfo overload from being added without that argument being weighed.
     */
    @Test
    public void onlyLeaseSetsAreEverPushedBack() {
        Method[] methods = FloodfillNetworkDatabaseFacade.class.getDeclaredMethods();
        int pushes = 0;
        for (Method m : methods) {
            if (!"pushNewerLeaseSet".equals(m.getName())) {continue;}
            pushes++;
            assertEquals(LeaseSet.class, m.getParameterTypes()[1]);
        }
        assertEquals("exactly one push-back entry point", 1, pushes);
    }

    /**
     * <p>A router that sent its own RouterInfo is named in words. The key and the
     * sender are the same router for this entry type, and printing one hash twice
     * reads as two routers.
     */
    @Test
    public void aRouterThatSentItsOwnInfoIsNamedInWords() {
        Hash h = key(4);
        long now = 1_700_000_000_000L;
        String row = HandleFloodfillDatabaseStoreMessageJob.refusedRouterInfoRow(h, h, now, now);
        assertTrue(row, row.endsWith("-> Sent by that router"));
        String hash = h.toShortBase64();
        assertEquals(row, row.indexOf(hash), row.lastIndexOf(hash));
    }

    /** <p>A router other than the one the entry names is a bracketed hash. */
    @Test
    public void anotherRouterIsNamedAsABracketedHash() {
        long now = 1_700_000_000_000L;
        String row = HandleFloodfillDatabaseStoreMessageJob.refusedRouterInfoRow(key(5), key(6), now, now);
        assertTrue(row, row.endsWith("-> Sent by [" + key(6).toShortBase64() + "]"));
    }

    /** <p>No sender at all is named unknown rather than left off the row. */
    @Test
    public void anUnknownRouterInfoSenderIsNamedUnknown() {
        long now = 1_700_000_000_000L;
        String row = HandleFloodfillDatabaseStoreMessageJob.refusedRouterInfoRow(key(5), null, now, now);
        assertTrue(row, row.endsWith("-> Sent by [unknown]"));
    }

    /** <p>A RouterInfo published at {@code published}. */
    private static RouterInfo ri(long published) {
        RouterInfo ri = new RouterInfo();
        ri.setPublished(published);
        return ri;
    }

    /** <p>A LeaseSet2 published at {@code published}. */
    private static LeaseSet2 ls2(long published) {
        LeaseSet2 ls2 = new LeaseSet2();
        ls2.setPublished(published);
        return ls2;
    }

    /** <p>A v1 lease ending at {@code end}. */
    private static Lease lease(long end) {
        Lease lease = new Lease();
        lease.setGateway(key(3));
        TunnelId id = new TunnelId(7);
        lease.setTunnelId(id);
        lease.setEndDate(end);
        return lease;
    }

    /** <p>A distinct 32-byte hash, filled from {@code b}. */
    private static Hash key(int b) {
        byte[] bytes = new byte[32];
        for (int i = 0; i < bytes.length; i++) {
            bytes[i] = (byte) (i + b);
        }
        return new Hash(bytes);
    }
}
