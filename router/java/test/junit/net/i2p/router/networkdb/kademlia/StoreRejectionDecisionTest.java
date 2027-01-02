package net.i2p.router.networkdb.kademlia;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import net.i2p.data.Base32;
import net.i2p.data.Hash;
import org.junit.Test;

/**
 * <p>The pure decisions behind a rejected LeaseSet store: how long the key stays
 * rejected, how the rejection is reported, and what the failure line adds when
 * its own two hashes look identical.
 * <p>
 * A store that fails validation leaves the NetDb empty, so the next send to
 * that destination re-probes and usually gets the same bad entry back. One
 * live router fetched one destination 1,639 times in 133 minutes, and every
 * fetch wrote a two-line WARN whose key and LeaseSet hashes printed the same 8
 * characters, so the line read as a contradiction.
 * <p>Printing the full 52-character forms did not settle it either: every
 * key-mismatch rejection in a 1 GB log set printed the same 52 characters twice
 * and then named byte 0 as the first difference, which cannot both be true, and
 * the two forms spent two rows each. Both sides of the line are now rendered
 * from the bytes each hash holds at that moment, so what is left to report is
 * where the two part company and whether one side's cached rendering is out of
 * date - the last group of cases pins that reasoning.
 *
 * @since 0.9.72+
 */
public class StoreRejectionDecisionTest {

    /** <p>A fixed instant for every window boundary in these tests. */
    private static final long NOW = 1_700_000_000_000L;

    /**
     * <p>Declares the no-arg constructor the class would otherwise inherit, so
     * the test class itself is documented.
     *
     * @since 0.9.72+
     */
    public StoreRejectionDecisionTest() {
    }

    /**
     * <p>A key that was never rejected is not held rejected, and the null entry
     * the map returns for it is the whole signal.
     *
     * @since 0.9.72+
     */
    @Test
    public void testNeverRejectedIsNotRejected() {
        assertFalse(KademliaNetworkDatabaseFacade.storeRejected(null, NOW));
    }

    /**
     * <p>The window is open until its expiry instant and closed at it: the entry
     * is dropped from the map on the first read after it lapses.
     *
     * @since 0.9.72+
     */
    @Test
    public void testWindowClosesAtItsExpiry() {
        assertTrue(KademliaNetworkDatabaseFacade.storeRejected(
                       Long.valueOf(NOW + 1), NOW));
        assertFalse(KademliaNetworkDatabaseFacade.storeRejected(
                        Long.valueOf(NOW), NOW));
        assertFalse(KademliaNetworkDatabaseFacade.storeRejected(
                        Long.valueOf(NOW - 1), NOW));
    }

    /**
     * <p>The window is 30 minutes: long enough to break a re-probe loop that runs
     * once a probe interval, and short enough that a destination which
     * republishes a good LeaseSet is reachable again well inside its own
     * 90-minute lifetime.
     *
     * @since 0.9.72+
     */
    @Test
    public void testWindowIsHalfAnHour() {
        long window = KademliaNetworkDatabaseFacade.STORE_REJECT_MS;
        assertEquals(30 * 60 * 1000L, window);
        assertTrue("longer than any re-probe interval", window > 60 * 1000L);
        assertTrue("shorter than a LeaseSet lifetime",
                   window < 90 * 60 * 1000L);
    }

    /**
     * <p>One key per destination: the rejection belongs to the destination, so a
     * destination whose LeaseSet is refused never hides behind another's
     * counter, and the same destination keeps one counter across occurrences.
     *
     * @since 0.9.72+
     */
    @Test
    public void testReportKeyIsPerDestination() {
        String a = KademliaNetworkDatabaseFacade.storeRejectKey(hash(0x01));
        assertEquals("stable across occurrences", a,
                     KademliaNetworkDatabaseFacade.storeRejectKey(
                         hash(0x01)));
        assertFalse("one key per destination",
                    a.equals(KademliaNetworkDatabaseFacade.storeRejectKey(
                                 hash(0x02))));
    }

    /**
     * <p>When the two 8-character forms the failure line prints are the same while
     * the bytes are not, the line says so and names where they part company -
     * the reader cannot tell a coincidence of truncation from a wrong line
     * otherwise. No full 52-character form is printed: it is the byte offset
     * that answers, and the form spent a whole row.
     *
     * @since 0.9.72+
     */
    @Test
    public void testIdenticalShortFormsNameTheDifferingByte() {
        Hash key = hash(0x01);
        Hash ls = samePrefixDifferentTail(0x01);
        String clause = clause(key, ls, true);
        assertEquals(differs(31), clause);
        assertFalse("no 52-character form on the line: " + clause,
                    clause.contains(ls.toBase32()));
    }

    /**
     * <p>Two hashes that really are the same 32 bytes, refused even though the key
     * check is what failed. The line has to say the hashes agree rather than
     * leave a reader to compare 52 characters by eye and conclude the key check
     * is broken.
     *
     * @since 0.9.72+
     */
    @Test
    public void testByteIdenticalHashesFlagTheContradiction() {
        Hash key = hash(0x01);
        Hash same = hash(0x01);
        String clause = clause(key, same, true);
        assertTrue("the verdict is there: " + clause,
                   clause.contains("The two hashes are byte-identical"));
        assertTrue("and it names what disagrees: " + clause,
                   clause.contains("(the key check disagrees with the entry)"));
        assertFalse("no second arrow below the rejection's own: " + clause,
                    clause.contains("->"));
        assertFalse("no byte offset when there is none: " + clause,
                    clause.contains("Differ at byte"));
    }

    /**
     * <p>The live case: a LeaseSet expired 39h ago. The key check passed, so the
     * reason on the first line is the whole story and the hash clause adds
     * nothing - 4 of these in one log set, each spending three lines to repeat
     * a destination the line had already named.
     *
     * @since 0.9.72+
     */
    @Test
    public void testAStaleEntryAddsNothing() {
        Hash key = hash(0x01);
        assertEquals("", clause(key, hash(0x01), false));
        assertEquals("", clause(key, samePrefixDifferentTail(0x01), false));
    }

    /**
     * <p>The verdict is about bytes, not the rendered forms: hashes that part
     * company at byte 7 say byte 7, which tells a real difference from a
     * truncated rendering.
     *
     * @since 0.9.72+
     */
    @Test
    public void testTheVerdictNamesTheDifferingByte() {
        byte[] a = new byte[32];
        byte[] b = new byte[32];
        a[0] = 0x11;
        b[0] = 0x11;
        a[7] = (byte) 0x80;
        Hash key = new Hash(a);
        Hash ls = new Hash(b);
        assertEquals(differs(7), clause(key, ls, true));
    }

    /**
     * <p>When the short forms already differ, the failure line says everything it
     * needs to and the clause adds nothing.
     *
     * @since 0.9.72+
     */
    @Test
    public void testDifferentShortFormsAddNothing() {
        assertEquals("", clause(hash(0x01), hash(0x02), true));
        assertEquals("", clause(hash(0x01), null, true));
        assertEquals("", clause(null, hash(0x01), true));
    }

    /**
     * <p>The premise the finding rests on: a base32 form cannot outlive a change
     * to byte 0 without changing, because its first character is the top five
     * bits of that byte and its second carries the other three. So a failure
     * line printing one form twice beside "first difference at byte 0" is
     * printing a stale rendering, not a matching pair.
     *
     * @since 0.9.72+
     */
    @Test
    public void testByteZeroAlwaysShowsInTheFirstTwoCharacters() {
        Hash h = hash(0x01);
        String before = h.toBase32();
        h.toByteArray()[0] = (byte) 0x80;
        String after = Base32.encode(h.toByteArray()) + ".b32.i2p";
        assertFalse("byte 0 left the form untouched: " + before,
                    before.substring(0, 2).equals(after.substring(0, 2)));
    }

    /**
     * <p>The live case: the key's form was rendered long before the store was
     * refused, and its backing array was rewritten in between, so the two forms
     * agree while the bytes do not. The line has to name which side is out of
     * date and the form it replaced, and it must not accuse the side that is
     * honest.
     *
     * @since 0.9.72+
     */
    @Test
    public void testARewrittenFormNamesTheFormItReplaced() {
        Hash key = hash(0x01);
        Hash ls = hash(0x01);
        // Rendered once up front, as other lines about this destination do
        String was = key.toShortBase32();
        // and then the backing array rewritten under the live hash
        key.toByteArray()[0] = (byte) 0x7f;
        String clause = clause(key, ls, true);
        String tail = "Key rendered as the LeaseSet [" + was + "] before its bytes were rewritten";
        // the stale form is the form the other side still holds, so the row says so
        assertEquals("\n* " + tail, clause);
        assertTrue("the coincidence with the other side is named: " + clause,
                   clause.contains("the LeaseSet [" + was + ']'));
        assertTrue("the form is an 8-character base32 hash: " + was, was.matches("[a-z2-7]{8}"));
    }

    /**
     * <p>The measured live case: 78 of 84 key-mismatch refusals on one router said
     * the LeaseSet form was stale, and the destination the head named - the live
     * bytes, which after a rewrite are whatever the byte cache wrote there -
     * appeared nowhere else in 3h19m, while the key beside it appeared in 35 other
     * rows. The row asserted the rewrite and withheld the one value that says who
     * the LeaseSet belongs to: the form it was rendered as, which is also the
     * identity it was stored and looked up under.
     *
     * @since 0.9.72+
     */
    @Test
    public void testTheRewrittenLeaseSetFormNamesTheRealDestination() {
        Hash key = hash(0x11);
        Hash ls = hash(0x22);
        String was = ls.toShortBase32();
        ls.toByteArray()[0] = (byte) 0x7f;
        String clause = clause(key, ls, true);
        assertEquals(rewritten("LeaseSet", was), clause);
        assertTrue("the payload's own form is on the row: " + clause,
                   clause.contains('[' + was + ']'));
        String live = KademliaNetworkDatabaseFacade.liveShortBase32(ls);
        assertFalse("the head already names the live bytes: " + clause,
                    clause.contains('[' + live + ']'));
        String emitted = clause.substring(2);
        assertTrue("the row runs " + emitted.length() + " chars: " + emitted,
                   emitted.length() <= 100);
    }

    /**
     * <p>The first line is rendered from live bytes, so a key whose array was
     * rewritten is named by what it holds now - the contradiction the cached
     * forms produced never reaches the log.
     *
     * @since 0.9.72+
     */
    @Test
    public void testTheShortFormFollowsTheCurrentBytes() {
        Hash key = hash(0x01);
        key.toShortBase32();
        key.toByteArray()[0] = (byte) 0x7f;
        String live = Base32.encode(key.toByteArray()).substring(0, 8);
        assertEquals(live, KademliaNetworkDatabaseFacade.liveShortBase32(key));
        assertFalse("the cached form is not reused: " + live,
                    live.equals(key.toShortBase32()));
    }

    /**
     * <p>A hash whose cached form still matches its bytes is not reported as
     * stale, so an ordinary mismatch stays the one row that names the byte.
     *
     * @since 0.9.72+
     */
    @Test
    public void testAHonestMismatchClaimsNoStaleForm() {
        Hash key = samePrefixDifferentTail(0x01);
        Hash ls = hash(0x01);
        key.toShortBase32();
        ls.toShortBase32();
        String clause = clause(key, ls, true);
        assertEquals("still names the byte: " + clause, differs(31), clause);
        assertFalse("no stale-form claim: " + clause,
                    clause.contains("is stale"));
    }

    /**
     * <p>When both sides were rewritten, one row says so and names both forms -
     * neither form on the line can be trusted, and the two halves are one finding
     * about the byte cache that has to be read together to tell a coincidence from
     * a shared array.
     *
     * @since 0.9.72+
     */
    @Test
    public void testBothRewrittenFormsAreNamedOnce() {
        Hash key = hash(0x01);
        Hash ls = hash(0x01);
        String keyWas = key.toShortBase32();
        String lsWas = ls.toShortBase32();
        key.toByteArray()[0] = (byte) 0x7f;
        ls.toByteArray()[31] = (byte) 0x55;
        String clause = clause(key, ls, true);
        assertEquals(rewritten("Key", keyWas, lsWas), clause);
        assertFalse("one continuation row: " + clause, clause.substring(2).contains("\n"));
    }

    /**
     * <p>Every row the clause adds is an emitted line, so none of them may pass
     * the house limit - the 52-character forms this clause used to print ran
     * past it on their own.
     *
     * @since 0.9.72+
     */
    @Test
    public void everyAddedRowStaysWithinTheLineLimit() {
        Hash key = hash(0x01);
        Hash ls = samePrefixDifferentTail(0x01);
        key.toShortBase32();
        ls.toShortBase32();
        key.toByteArray()[31] = (byte) 0x55;
        ls.toByteArray()[31] = (byte) 0x66;
        String[] cases = {clause(key, ls, true),
                          clause(hash(0x01), hash(0x01), true),
                          clause(hash(0x01), hash(0x02), true)};
        for (String clause : cases) {
            for (String row : clause.split("\n")) {
                assertTrue("row over 100 chars (" + row.length() + "): " + row,
                           row.length() <= 100);
            }
        }
    }

    /**
     * <p>Runs the clause builder the store-failure line appends to.
     *
     * @param key the key the LeaseSet was stored under
     * @param ls the hash the LeaseSet carries, may be null
     * @param keyMismatch true when the rejection was the key check
     * @return the continuation rows the line would add
     */
    private static String clause(Hash key, Hash ls, boolean keyMismatch) {
        return KademliaNetworkDatabaseFacade.hashMismatchClause(key, ls,
                                                                keyMismatch);
    }

    /**
     * <p>The row the clause adds when the two printed forms match but the bytes do
     * not - spelled out here so the assertions stay one line.
     *
     * @param at the byte where the two hashes part company
     * @return the continuation row the clause is expected to produce
     */
    private static String differs(int at) {
        return "\n* Differ at byte " + at + " of 32 (the first 8 characters match)";
    }

    /**
     * <p>The row naming a side whose bytes were rewritten, with the form it was
     * rendered as beforehand.
     *
     * @param who the side whose backing array no longer matches its rendering
     * @param was the short form it was rendered as, one per side named
     * @return the continuation row the clause is expected to produce
     */
    private static String rewritten(String who, String... was) {
        StringBuilder sb = new StringBuilder("\n* ");
        sb.append(who).append(" rendered as ");
        for (int i = 0; i < was.length; i++) {
            // the second side is named beside its own form, so the two forms cannot
            // be read the wrong way round
            if (i > 0) {sb.append(" and ").append(i == 1 ? "LeaseSet" : "side").append(" as ");}
            sb.append('[').append(was[i]).append(']');
        }
        return sb.append(was.length > 1 ? " before their bytes were rewritten"
                                        : " before its bytes were rewritten").toString();
    }

    /**
     * <p>A hash whose first byte is given and the rest zero, so its 8-character
     * short form is fixed by that byte and the four that follow it.
     *
     * @param first the first byte of the hash
     * @return a 32-byte hash
     */
    private static Hash hash(int first) {
        byte[] data = new byte[32];
        data[0] = (byte) first;
        return new Hash(data);
    }

    /**
     * <p>A hash sharing the first five bytes of {@link #hash(int)}, so the same
     * short form, but differing in the tail - which is what makes the two
     * hashes unequal while their short forms match.
     *
     * @param first the first byte, shared with the hash it is paired with
     * @return a 32-byte hash unequal to, but short-form-identical to, it
     */
    private static Hash samePrefixDifferentTail(int first) {
        byte[] data = new byte[32];
        data[0] = (byte) first;
        data[31] = (byte) 0xff;
        return new Hash(data);
    }
}
