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
 * <p>These tests pin what the row has to carry: which of the two kinds of copy it is, the
 * date that decided it, the one delivery fact that discriminates for that entry type — the
 * sender on a RouterInfo refusal, the sub-NetDb on a LeaseSet one — and that all of it fits
 * on one line. Delivery facts sit before the arrow, the dates after it.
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
                KademliaNetworkDatabaseFacade.duplicateStoreRow(key(1), ls2(now), ls2(older), now,
                                                               "ClientNetDb [by7luzwh]"),
                KademliaNetworkDatabaseFacade.duplicateRouterInfoRow(key(2), ri(now), ri(now), now),
                KademliaNetworkDatabaseFacade.duplicateRouterInfoRow(key(2), ri(now), ri(older), now),
                KademliaNetworkDatabaseFacade.duplicateRouterInfoRow(key(2), ri(now), ri(older), now,
                                                                    sender(key(2), key(3)))}) {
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
     * <p>The sender rides on the RouterInfo refusal row before the arrow, with the rest of
     * the delivery facts, as a six-character base64 hash in brackets — the form the console
     * linkifier parses. A router is never the eight-character base32 form, which reads as a
     * destination.
     */
    @Test
    public void theSenderIsNamedAsABracketedRouterHash() {
        Hash from = key(2);
        long now = 1_700_000_000_000L;
        String row = riRow(key(1), ri(now), ri(now), now, sender(key(1), from));
        String hash = from.toShortBase64();
        assertEquals(6, hash.length());
        assertTrue(row, row.contains(" from [" + hash + "] -> "));
        assertTrue(row, row.startsWith("Not storing duplicate RouterInfo ["));
    }

    /**
     * <p>A publish delivered through a tunnel carries no router hash, and neither does a
     * flood. The row leaves the sender off rather than naming a router no one answers to.
     */
    @Test
    public void anUnknownSenderIsLeftOffTheRow() {
        long now = 1_700_000_000_000L;
        long older = now - 60 * 1000L;
        String row = riRow(key(1), ri(now), ri(older), now, sender(key(1), null));
        assertFalse(row, row.contains(" from "));
        assertTrue(row, row.endsWith(" * Theirs: " + KademliaNetworkDatabaseFacade.leaseDate(older, now)));
        assertTrue(row, row.startsWith("Not storing stale RouterInfo ["));
    }

    /**
     * <p>A refused LeaseSet names the NetDb that refused it, after the hash and before the
     * dates, and names no sender. 16 client sub-NetDbs live on this router and one key is
     * refused in several of them, so a refusal that does not say which one cannot be read
     * against the receipt row that pairs with it; but 98.1% of the 93,423 LeaseSet refusals
     * in a 217-minute ring carried no sender at all, and sender plus sub-NetDb put the stale
     * case past the line-length limit. A RouterInfo is never in a client sub-NetDb, so its
     * row leaves the NetDb off and keeps the sender.
     */
    @Test
    public void aRefusedLeaseSetNamesTheNetDbThatRefusedIt() {
        long now = 1_700_000_000_000L;
        String row = KademliaNetworkDatabaseFacade.duplicateStoreRow(key(1), ls2(now), ls2(now), now,
                                                                    "ClientNetDb [by7luzwh]");
        assertTrue(row, row.matches("Not storing duplicate LeaseSet \\[[a-z2-7]{8}]" +
                                   " to ClientNetDb \\[by7luzwh] -> .*"));
        String main = KademliaNetworkDatabaseFacade.duplicateStoreRow(key(1), ls2(now), ls2(now), now,
                                                                     "MainNetDb");
        assertTrue(main, main.contains("] to MainNetDb -> "));
        assertFalse(main, main.contains(" from "));
        String bare = KademliaNetworkDatabaseFacade.duplicateStoreRow(key(1), ls2(now), ls2(now), now);
        assertFalse(bare, bare.contains(" to "));
        String unlabeled = KademliaNetworkDatabaseFacade.duplicateStoreRow(key(1), ls2(now),
                                                                         ls2(now), now, null);
        assertEquals(bare, unlabeled);
    }

    /**
     * <p>A refusal is one row. The store job used to write a second one beside the
     * facade's, carrying only the sender, because the facade never learns who delivered
     * the copy - so one refused store cost two rows, 1,408 and 2,420 of them in an
     * 8.6-minute ring, and the reader had to join two rows to see the whole finding. The
     * sender now travels to the row that decides the refusal, and a caller with no
     * delivery to report passes null and gets the row it always had.
     */
    @Test
    public void oneRefusalIsOneRowCarryingTheDatesAndTheSender() {
        long now = 1_700_000_000_000L;
        long held = now - 5 * 60 * 1000L;
        long older = now - 20 * 60 * 1000L;
        String merged = riRow(key(1), ri(held), ri(older), now, sender(key(1), key(2)));
        assertTrue(merged, merged.contains("Ours: 5m ago * Theirs: 20m ago"));
        assertTrue(merged, merged.contains(" from [" + key(2).toShortBase64() + "] -> "));
        // no delivery to report: the row reads exactly as it did before the sender moved
        String bare = riRow(key(1), ri(held), ri(older), now, null);
        assertEquals(bare, KademliaNetworkDatabaseFacade.duplicateRouterInfoRow(key(1), ri(held),
                                                                              ri(older), now));
        assertFalse(bare, bare.contains(" from "));
        assertEquals("", KademliaNetworkDatabaseFacade.refusalSender(null));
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
     * <p>The LeaseSet row and the RouterInfo row call the same comparison the same two
     * names, so a reader grepping one finding finds the other. Both are decided by
     * {@link KademliaNetworkDatabaseFacade#refusalKind}.
     */
    @Test
    public void theLeaseSetRowAndTheRouterInfoRowAgreeOnTheKind() {
        long now = 1_700_000_000_000L;
        long older = now - 60 * 1000L;
        for (long[] pair : new long[][] {{now, now}, {now, older}}) {
            String leaseSet = KademliaNetworkDatabaseFacade.duplicateStoreRow(key(1), ls2(pair[0]),
                                                                             ls2(pair[1]), now);
            String routerInfo = KademliaNetworkDatabaseFacade.duplicateRouterInfoRow(key(2), ri(pair[0]),
                                                                                    ri(pair[1]), now);
            String kind = KademliaNetworkDatabaseFacade.refusalKind(pair[0], pair[1]);
            assertTrue(leaseSet, leaseSet.contains("Not storing " + kind + " LeaseSet ["));
            assertTrue(routerInfo, routerInfo.contains("Not storing " + kind + " RouterInfo ["));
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
        String row = KademliaNetworkDatabaseFacade.duplicateRouterInfoRow(h, ri(now), ri(now), now,
                                                                         sender(h, h));
        assertTrue(row, row.contains(" from that router -> "));
        String hash = h.toShortBase64();
        assertEquals(row, row.indexOf(hash), row.lastIndexOf(hash));
    }

    /** <p>A router other than the one the entry names is a bracketed hash. */
    @Test
    public void anotherRouterIsNamedAsABracketedHash() {
        long now = 1_700_000_000_000L;
        String row = KademliaNetworkDatabaseFacade.duplicateRouterInfoRow(key(5), ri(now), ri(now), now,
                                                                         sender(key(5), key(6)));
        assertTrue(row, row.contains(" from [" + key(6).toShortBase64() + "] -> "));
    }

    /** <p>No sender at all leaves the {@code from} clause off the row entirely. */
    @Test
    public void anUnknownRouterInfoSenderIsLeftOffTheRow() {
        long now = 1_700_000_000_000L;
        String row = KademliaNetworkDatabaseFacade.duplicateRouterInfoRow(key(5), ri(now), ri(now), now,
                                                                         sender(key(5), null));
        assertFalse(row, row.contains(" from "));
    }

    /**
     * <p>How the store job names the deliverer, the label it hands to the store call so
     * the refusal row can carry it.
     *
     * @param key the entry the store names
     * @param from the router that sent it, or null
     * @return the label {@link HandleFloodfillDatabaseStoreMessageJob#senderLabel} builds
     */
    private static String sender(Hash key, Hash from) {
        return HandleFloodfillDatabaseStoreMessageJob.senderLabel(key, from);
    }

    /**
     * <p>The RouterInfo refusal row, spelled short enough that the assertions around it stay
     * on one line.
     *
     * @param key the router the store was attempted for
     * @param held the copy we already hold
     * @param incoming the copy that was refused
     * @param now the current time, in ms since the epoch
     * @param senderLabel the words naming the deliverer, or null to leave it off the row
     * @return the row {@link KademliaNetworkDatabaseFacade#duplicateRouterInfoRow} builds
     */
    private static String riRow(Hash key, RouterInfo held, RouterInfo incoming, long now,
                                String senderLabel) {
        return KademliaNetworkDatabaseFacade.duplicateRouterInfoRow(key, held, incoming, now, senderLabel);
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
