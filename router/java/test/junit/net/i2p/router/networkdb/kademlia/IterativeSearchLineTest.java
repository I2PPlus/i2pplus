package net.i2p.router.networkdb.kademlia;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import org.junit.Test;

import net.i2p.data.Hash;

/**
 * <p>How one iterative NetDb search describes itself as it runs.
 *
 * <p>The search-start record pointed its arrow at a value - {@code New Search for
 * LeaseSet [esujyuuj] -> Routing key: [i6LBKA]} - and bracketed the routing key, so
 * the console log viewer linked it as a router that does not exist; 933 of those
 * lines landed in an eleven-minute ring, beside 680 {@code widening candidates ->
 * Beta confirmation} lines that never said what was widened. The same entry was
 * called a "Router" by two records and a "RouterInfo" by their siblings, and the
 * package held two helpers building the same key tag.
 *
 * @since 0.9.72+
 */
public class IterativeSearchLineTest {

    /**
     * <p>Runs the cases. The line builders are static and take the tags and the
     * numbers directly, so no search job, facade or router is needed.
     */
    public IterativeSearchLineTest() {
    }

    /** <p>A key with predictable bytes. */
    private static Hash key(int b) {
        byte[] data = new byte[Hash.HASH_LENGTH];
        for (int i = 0; i < data.length; i++) {data[i] = (byte) (i + b);}
        return new Hash(data);
    }

    /** <p>The entry kind words, for both kinds of entry. */
    @Test
    public void bothEntryKindsAreNamedInFull() {
        assertEquals("LeaseSet", IterativeSearchJob.entryKind(true));
        assertEquals("RouterInfo", IterativeSearchJob.entryKind(false));
    }

    /**
     * <p>The routing key is eight characters of its Base 64 with no brackets. The
     * viewer reads a bracketed six-character Base 64 string as a router hash, and
     * a LeaseSet's routing key is not a router's hash at all.
     */
    @Test
    public void theRoutingKeyIsEightCharactersAndUnbracketed() {
        String tag = IterativeSearchJob.routingKeyFingerprint(key(1));
        assertTrue(tag, tag.matches("[A-Za-z0-9~_-]{8}"));
        assertEquals(tag, key(1).toBase64().substring(0, 8), tag);
    }

    /**
     * <p>A search that never got a routing key says so instead of printing null.
     */
    @Test
    public void aMissingRoutingKeySaysSo() {
        assertEquals("no key", IterativeSearchJob.routingKeyFingerprint(null));
    }

    /**
     * <p>The search-start record points its arrow at what the search does, and the
     * routing key and the timeout follow it as named values with units.
     */
    @Test
    public void theStartRecordPointsAtTheAction() {
        String s = IterativeSearchJob.searchStartLine(IterativeSearchJob.entryKind(true),
                                                      FloodSearchJob.keyTag(key(2), true),
                                                      IterativeSearchJob.routingKeyFingerprint(key(3)),
                                                      15000, "ClientNetDb [qixj3agv]");
        String first = s.split("\n")[0];
        assertTrue(first, first.startsWith("New search for LeaseSet ["));
        assertTrue(first, first.contains("-> Querying the closest peers * Timeout: 15s"));
        String second = s.split("\n")[1];
        assertTrue(second, second.startsWith("* Routing key: "));
        assertTrue(second, second.contains(" * DbId: ClientNetDb ["));
    }

    /**
     * <p>The routing key carries no brackets anywhere on the record - the one bracket
     * pair is the entry key, which the viewer resolves.
     */
    @Test
    public void theStartRecordBracketsOnlyResolvableValues() {
        String s = IterativeSearchJob.searchStartLine(IterativeSearchJob.entryKind(false),
                                                      FloodSearchJob.keyTag(key(2), false),
                                                      IterativeSearchJob.routingKeyFingerprint(key(3)),
                                                      8000, "MainNetDb");
        assertEquals(s, 1, s.chars().filter(c -> c == '[').count());
        assertEquals(s, 1, s.chars().filter(c -> c == ']').count());
        assertFalse(s, s.contains("Routing key: ["));
    }

    /**
     * <p>A RouterInfo search is named in full, the same words its sibling records
     * use, so one grep finds every record about it.
     */
    @Test
    public void aRouterInfoSearchIsNotCalledARouter() {
        String s = IterativeSearchJob.searchStartLine(IterativeSearchJob.entryKind(false),
                                                      FloodSearchJob.keyTag(key(2), false),
                                                      IterativeSearchJob.routingKeyFingerprint(key(3)),
                                                      8000, "MainNetDb");
        assertTrue(s, s.contains("New search for RouterInfo "));
        assertFalse(s, s.contains(" Router "));
        assertFalse(s, s.contains("Router ["));
    }

    /**
     * <p>The widened record says what was widened and how many candidates the search
     * now holds - the old line said only "widening candidates", a gerund that
     * named neither the list nor its size.
     */
    @Test
    public void theWidenedRecordSaysWhatGrewAndByHowMuch() {
        String s = IterativeSearchJob.widenedLine(IterativeSearchJob.entryKind(true),
                                                  FloodSearchJob.keyTag(key(4), true), 123);
        String first = s.split("\n")[0];
        assertTrue(first, first.contains("widened its candidates -> Querying the beta peers"));
        assertTrue(s.split("\n")[1], s.split("\n")[1].equals("* Candidates: 123"));
    }

    /**
     * <p>Both records use one arrow, and it never dangles at the end of a rendered
     * line, with the widest values the fields carry.
     */
    @Test
    public void everyEmittedLineFitsTheBudget() {
        String start = IterativeSearchJob.searchStartLine(IterativeSearchJob.entryKind(true),
                                                          FloodSearchJob.keyTag(key(5), true),
                                                          IterativeSearchJob.routingKeyFingerprint(key(6)),
                                                          1_000_000_000L, "ClientNetDb [qixj3agv]");
        String widened = IterativeSearchJob.widenedLine(IterativeSearchJob.entryKind(false),
                                                        FloodSearchJob.keyTag(key(5), false), 1234567);
        for (String record : new String[] {start, widened}) {
            assertEquals(record, 1, record.split("->", -1).length - 1);
            for (String part : record.split("\n")) {
                assertTrue(part + " (" + part.length() + ')', part.length() <= 100);
                assertFalse("dangling arrow: " + part, part.endsWith("->"));
            }
        }
    }
}
