package net.i2p.router.networkdb.kademlia;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import java.util.regex.Pattern;
import net.i2p.data.Hash;
import org.junit.Test;

/**
 * <p>What the row says when a RouterInfo store arrives at a floodfill.
 * <p>The row used to open with {@code [MainNetDb]}, which the console linkifier parses as
 * a router hash and renders as a dead link, wrap the publish time onto a continuation
 * line, print that time as a wall-clock value, and append "reply req." or "unsolicited"
 * as a bare suffix. It named the sender's capability string and left out the one thing
 * worth knowing - whether the store answered a lookup we sent or was pushed at us.
 * Measured live on 2026-12-16: 13,149 of these rows in a 29-minute ring, 6.8% of the
 * log, two lines each, with a second row at DEBUG repeating them.
 *
 * @since 0.9.72+
 */
public class RouterInfoStoreRowTest {

    /** <p>A wall-clock year, the form the row used to print and must not print again. */
    private static final Pattern YEAR = Pattern.compile("\\b(19|20)\\d{2}\\b");

    /** <p>Builds the rows; they hold no state. */
    public RouterInfoStoreRowTest() {}

    /**
     * <p>The edge the store arrived on is the finding: a client publish asks for a reply,
     * a flood does not, and the old row buried that in a " reply req." suffix printed only
     * for one of the two cases and never for the other.
     */
    @Test
    public void theRowNamesTheEdgeItArrivedOn() {
        long now = 1_700_000_000_000L;
        String reply = row("MainNetDb", key(1), key(2), true, now - 10 * 60 * 1000L, now);
        String pushed = row("MainNetDb", key(1), key(2), false, now - 10 * 60 * 1000L, now);
        assertTrue(reply, reply.contains("-> RouterInfo store answering our lookup ["));
        assertTrue(pushed, pushed.contains("-> RouterInfo store pushed to us ["));
    }

    /**
     * <p>One row, one line, inside the length limit. The old row spent two lines on every
     * store, which at 13,149 stores in 29 minutes is 6.8% of the log on its own.
     */
    @Test
    public void theRowIsOneLineAndFits() {
        long now = 1_700_000_000_000L;
        long published = now - 13 * 60 * 1000L;
        for (boolean reply : new boolean[] {true, false}) {
            for (Hash from : new Hash[] {key(2), key(1), null}) {
                String row = row("MainNetDb", key(1), from, reply, published, now);
                assertFalse(row, row.contains("\n"));
                assertTrue("[" + row + "]", row.length() <= 100);
            }
        }
    }

    /**
     * <p>The NetDb that received the store leads the row as a word. Brackets are reserved
     * for hashes, so {@code [MainNetDb]} read as a broken link and hid the hash that
     * belongs in that position.
     */
    @Test
    public void theNetDbLeadsTheRowWithoutBrackets() {
        long now = 1_700_000_000_000L;
        String row = row("ClientNetDb", key(1), key(2), false, now - 60 * 1000L, now);
        assertTrue(row, row.startsWith("ClientNetDb -> "));
        assertFalse(row, row.contains("[MainNetDb]"));
        assertFalse(row, row.contains("[ClientNetDb]"));
    }

    /**
     * <p>The publish date is an age. A wall-clock time makes the reader subtract the
     * row's own timestamp to learn whether the router published a generation ago or an
     * hour ago, which is the whole question the row is answering.
     */
    @Test
    public void thePublishDateIsAnAgeNotAWallClockTime() {
        long now = 1_700_000_000_000L;
        String row = row("MainNetDb", key(1), key(2), false, now - 13 * 60 * 1000L, now);
        assertTrue(row, row.endsWith(" * Published: 13m ago"));
        assertFalse(row, YEAR.matcher(row).find());
        assertFalse(row, row.contains(String.valueOf(now)));
    }

    /**
     * <p>The sender is named three ways: the router the entry names, in words, since
     * printing one hash twice reads as two routers; any other router as a six-character
     * bracketed base64 hash, the form the console linkifier parses; and a tunnel-delivered
     * store as unknown rather than left off the row.
     */
    @Test
    public void theSenderIsNamedInWordsOrAsABracketedRouterHash() {
        long now = 1_700_000_000_000L;
        Hash router = key(1);
        String self = row("MainNetDb", router, router, false, now - 60 * 1000L, now);
        assertTrue(self, self.contains(" * From that router "));
        String hash = router.toShortBase64();
        assertEquals(6, hash.length());
        assertFalse(self, self.contains("[" + hash + "] ["));

        String other = row("MainNetDb", router, key(9), false, now - 60 * 1000L, now);
        assertTrue(other, other.contains(" * From [" + key(9).toShortBase64() + "] "));

        String unknown = row("MainNetDb", router, null, false, now - 60 * 1000L, now);
        assertTrue(unknown, unknown.contains(" * From [unknown] "));
    }

    /**
     * <p>The store row and the refusal row name the same sender the same way, so a reader
     * who greps one finding finds the other. Both go through
     * {@link HandleFloodfillDatabaseStoreMessageJob#senderLabel}.
     */
    @Test
    public void theStoreRowAndTheRefusalRowNameTheSenderAlike() {
        long now = 1_700_000_000_000L;
        for (Hash from : new Hash[] {key(1), key(2), null}) {
            String store = row("MainNetDb", key(1), from, false, now, now);
            String refusal = refusal(key(1), from, now, now);
            String label = HandleFloodfillDatabaseStoreMessageJob.senderLabel(key(1), from);
            assertTrue(store, store.contains(" * From " + label));
            assertTrue(refusal, refusal.contains(" -> Sent by " + label));
        }
    }

    /**
     * <p>The refusal row for the same sender, named short enough to read at a glance.
     *
     * @param key the router the entry names
     * @param from the router that sent it, or null for a tunnel-delivered store
     * @param heldDate the publish date of the copy we hold
     * @param incomingDate the publish date of the copy that was refused
     * @return the row {@link HandleFloodfillDatabaseStoreMessageJob#refusedRouterInfoRow} builds
     */
    private static String refusal(Hash key, Hash from, long heldDate, long incomingDate) {
        return HandleFloodfillDatabaseStoreMessageJob.refusedRouterInfoRow(key, from, heldDate,
                                                                          incomingDate);
    }

    /**
     * <p>The row under test, named short enough to read at a glance.
     *
     * @param facade the NetDb that received the store
     * @param key the router the store names
     * @param from the router that sent it, or null for a tunnel-delivered store
     * @param isReply true if it answers a lookup we sent
     * @param published the store's publish date, in ms since the epoch
     * @param now the current time, in ms since the epoch
     * @return the row {@link HandleFloodfillDatabaseStoreMessageJob#routerInfoStoreRow} builds
     */
    private static String row(String facade, Hash key, Hash from, boolean isReply, long published,
                              long now) {
        return HandleFloodfillDatabaseStoreMessageJob.routerInfoStoreRow(facade, key, from, isReply,
                                                                        published, now);
    }

    /**
     * <p>A distinct 32-byte hash, filled from {@code b}, so each argument is a different
     * router or destination.
     *
     * @param b the byte every position of the hash is filled with
     * @return a Hash no other call with a different {@code b} returns
     */
    private static Hash key(int b) {
        byte[] bytes = new byte[Hash.HASH_LENGTH];
        for (int i = 0; i < bytes.length; i++) {
            bytes[i] = (byte) (i + b);
        }
        return new Hash(bytes);
    }
}
