package net.i2p.router.networkdb.kademlia;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import org.junit.Test;

import net.i2p.data.Hash;

/**
 * <p>What the router says about a NetDb lookup it ran.
 *
 * <p>The outcome record read {@code Search for key [qkdh3rxw] found locally}, 861
 * times in eleven minutes, for a lookup whose entry arrived from a peer - the
 * opposite of locally - and it tagged a RouterInfo key in the eight character
 * Base 32 form the console log viewer reads as a lease set, so the record linked to
 * the wrong kind of entry. The failure half named no outcome, the search's own
 * detail line printed a full 60 character key and two bare numbers, and a lookup
 * dropped for want of exploratory tunnels was not recorded at all.
 *
 * @since 0.9.72+
 */
public class NetDbLookupLineTest {

    /**
     * <p>Runs the cases. The line builders are static and take the tags and the
     * numbers directly, so no search job, facade or router is needed.
     */
    public NetDbLookupLineTest() {
    }

    /** <p>A key with predictable bytes. */
    private static Hash key() {
        byte[] data = new byte[Hash.HASH_LENGTH];
        for (int i = 0; i < data.length; i++) {data[i] = (byte) (i + 3);}
        return new Hash(data);
    }

    /** <p>The peer tag the call sites pass in, as the log viewer renders it. */
    private static final String PEER = "[hn3m0h]";

    /**
     * <p>A RouterInfo key is tagged in the six character Base 64 form. The viewer
     * parses an eight character Base 32 string as a lease set, so the other form
     * links the record to an entry that does not exist.
     */
    @Test
    public void aRouterInfoKeyIsTaggedAsARouter() {
        String tag = FloodSearchJob.keyTag(key(), false);
        assertTrue(tag, tag.matches("\\[[A-Za-z0-9~_-]{6}]"));
        assertEquals(tag, '[' + key().toShortBase64() + ']', tag);
    }

    /**
     * <p>A LeaseSet key is tagged in the eight character Base 32 form, the one the
     * viewer resolves as a destination.
     */
    @Test
    public void aLeaseSetKeyIsTaggedAsADestination() {
        String tag = FloodSearchJob.keyTag(key(), true);
        assertTrue(tag, tag.matches("\\[[A-Za-z0-9~_-]{8}]"));
        assertEquals(tag, '[' + key().toShortBase32() + ']', tag);
    }

    /**
     * <p>The two forms differ - a single tag length cannot link both kinds of entry.
     */
    @Test
    public void theTwoKeyFormsDiffer() {
        assertFalse(FloodSearchJob.keyTag(key(), true).equals(FloodSearchJob.keyTag(key(), false)));
    }

    /**
     * <p>A successful lookup says an entry arrived from a peer. "found locally"
     * described the opposite of what happens: the entry comes in over a tunnel.
     */
    @Test
    public void aSuccessfulLookupNamesWhereTheEntryCameFrom() {
        String s = FloodOnlyLookupMatchJob.lookupResultLine(FloodSearchJob.keyTag(key(), false), true);
        assertTrue(s, s.endsWith("succeeded -> A peer sent the entry"));
        assertFalse(s, s.contains("locally"));
    }

    /**
     * <p>A failed lookup says what the router does next, instead of ending on the
     * word "failed" with no outcome, as the old failure half did.
     */
    @Test
    public void aFailedLookupNamesItsOutcome() {
        String s = FloodOnlyLookupMatchJob.lookupResultLine(FloodSearchJob.keyTag(key(), false), false);
        assertTrue(s, s.endsWith("failed -> No entry arrived, running the failure job"));
        assertTrue(s, s.contains("NetDb lookup for " + FloodSearchJob.keyTag(key(), false)));
    }

    /**
     * <p>Both halves use the same subject and the same arrow position, so a reader
     * grepping one finds the other.
     */
    @Test
    public void bothHalvesReadAlike() {
        String tag = FloodSearchJob.keyTag(key(), true);
        String ok = FloodOnlyLookupMatchJob.lookupResultLine(tag, true);
        String bad = FloodOnlyLookupMatchJob.lookupResultLine(tag, false);
        assertTrue(ok, ok.startsWith("NetDb lookup for " + tag));
        assertTrue(bad, bad.startsWith("NetDb lookup for " + tag));
        assertEquals(ok, 1, ok.split("->", -1).length - 1);
        assertEquals(bad, 1, bad.split("->", -1).length - 1);
    }

    /**
     * <p>A lookup that went out carries how long the router will wait, with the unit
     * the formatter supplies - the timeout is a duration, not a bare number.
     */
    @Test
    public void theSentRecordCarriesTheWait() {
        String s = SingleSearchJob.lookupSentLine(FloodSearchJob.keyTag(key(), false), PEER, 8000);
        assertTrue(s, s.endsWith("-> Awaiting the reply for 8s"));
        assertFalse(s, s.contains("SingleSearch"));
    }

    /**
     * <p>A lookup dropped for want of exploratory tunnels is recorded at all, and says
     * why: nothing else in the log shows the attempt was made and abandoned.
     */
    @Test
    public void aLookupThatNeverWentOutSaysWhy() {
        String s = SingleSearchJob.notSentLine(FloodSearchJob.keyTag(key(), false), PEER);
        assertTrue(s, s.contains("not sent -> No exploratory tunnels to " + PEER));
    }

    /**
     * <p>The search's own detail line names its timings with units instead of
     * printing two bare numbers, and a deadline that had already passed says so
     * rather than reporting a negative time left.
     */
    @Test
    public void theSearchDetailFormatsItsDurations() {
        String tag = FloodSearchJob.keyTag(key(), false);
        String open = FloodOnlySearchJob.searchFailedLine(tag, 2, 3400, 1500, 1);
        assertTrue(open, open.contains("* Elapsed: 3400ms"));
        assertTrue(open, open.contains("* Time left: 1500ms"));
        assertTrue(open, open.contains("* Peers not answering: 2"));
        String late = FloodOnlySearchJob.searchFailedLine(tag, 0, 9000, -1500, 3);
        assertTrue(late, late.contains("* Deadline passed by: 1500ms"));
        assertFalse(late, late.contains("-1500"));
        assertFalse(late, late.contains("Time left"));
    }

    /**
     * <p>The success detail carries the elapsed time and the callbacks it releases, so
     * the info outcome above it does not have to.
     */
    @Test
    public void theSuccessDetailCarriesItsNumbers() {
        String s = FloodOnlySearchJob.searchSucceededLine(FloodSearchJob.keyTag(key(), true), 65_000, 2);
        assertTrue(s, s.split("\n")[0].endsWith("succeeded -> Running the find jobs"));
        assertTrue(s, s.contains("* Elapsed: 65s * Find jobs: 2"));
    }

    /**
     * <p>Only hashes are bracketed - a bracketed number or class name reads as a
     * broken link in the console log viewer.
     */
    @Test
    public void onlyHashesAreBracketed() {
        String tag = FloodSearchJob.keyTag(key(), false);
        String[] lines = {
            FloodOnlyLookupMatchJob.lookupResultLine(tag, true),
            FloodOnlyLookupMatchJob.lookupResultLine(tag, false),
            SingleSearchJob.lookupSentLine(tag, PEER, 8000),
            SingleSearchJob.notSentLine(tag, PEER),
            FloodOnlySearchJob.searchSucceededLine(tag, 1200, 1),
            FloodOnlySearchJob.searchFailedLine(tag, 1, 1200, 900, 1),
        };
        int[] brackets = {1, 1, 2, 2, 1, 1};
        for (int i = 0; i < lines.length; i++) {
            assertEquals(lines[i], brackets[i], lines[i].chars().filter(c -> c == '[').count());
            assertEquals(lines[i], brackets[i], lines[i].chars().filter(c -> c == ']').count());
        }
    }

    /**
     * <p>Every emitted line fits the log budget, with the widest values the fields
     * carry, and no arrow dangles at the end of a line.
     */
    @Test
    public void everyEmittedLineFitsTheBudget() {
        String tag = FloodSearchJob.keyTag(key(), true);
        String[] records = {
            FloodOnlyLookupMatchJob.lookupResultLine(tag, true),
            FloodOnlyLookupMatchJob.lookupResultLine(tag, false),
            SingleSearchJob.lookupSentLine(tag, PEER, 8000),
            SingleSearchJob.notSentLine(tag, PEER),
            FloodOnlySearchJob.searchSucceededLine(tag, 1_000_000_000L, 1234567),
            FloodOnlySearchJob.searchFailedLine(tag, 1234567, 1_000_000_000L, -1_000_000_000L, 1234567),
        };
        for (String record : records) {
            for (String part : record.split("\n")) {
                assertTrue(part + " (" + part.length() + ')', part.length() <= 100);
                assertFalse("dangling arrow: " + part, part.endsWith("->"));
            }
        }
    }
}
