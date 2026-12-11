package net.i2p.router.networkdb.kademlia;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import org.junit.Test;

import net.i2p.data.Hash;

/**
 * <p>What the router says about a netdb search reply.
 *
 * <p>One reply produced two info records: the selector's "Processing search
 * reply from [x] via IterativeLookup for [y]" and the job's "IterativeLookup ->
 * DbSearchReplyMsg" with its counts on a second line. 7,841 records in an
 * 18-minute ring, and neither line said which search it belonged to. The job's
 * tally was written as one sentence - "3 new, 5 old, and 1 invalid hashes" -
 * with no object on the first two counts, and its arrow pointed at an I2NP
 * message name.
 *
 * @since 0.9.72+
 */
public class SearchReplyLineTest {

    /**
     * <p>Runs the cases. The helpers under test are static and hold nothing, so no
     * search or job is needed.
     */
    public SearchReplyLineTest() {
    }

    /** <p>A hash whose bytes are all one value, so its rendering is predictable. */
    private static Hash hash(byte b) {
        byte[] data = new byte[Hash.HASH_LENGTH];
        for (int i = 0; i < data.length; i++) {data[i] = b;}
        return new Hash(data);
    }

    /** <p>The key we are looking up, and the peer that answered. */
    private static final Hash KEY = hash((byte) 1);
    private static final Hash FROM = hash((byte) 2);

    /**
     * <p>The job's line names both peers in the bracketed form the console
     * linkifier reads, and says what the router did with the reply.
     */
    @Test
    public void theJobLineNamesTheReplyItIsAbout() {
        String line = IterativeLookupJob.replyLine(KEY, FROM, 3, 5, 1);
        assertTrue(line, line.startsWith("Search reply processed -> Chasing the peers it names"));
        assertTrue(line, line.contains("* From: [" + FROM.toShortBase64() + "]"));
        assertTrue(line, line.contains("* Looking up: [" + KEY.toShortBase64() + "]"));
        assertEquals(6, FROM.toShortBase64().length());
    }

    /**
     * <p>The three counts are flat segments that each name what is being counted,
     * not a sentence with the object only on the last one.
     */
    @Test
    public void theCountsAreFlatSegmentsNamingTheirObject() {
        String line = IterativeLookupJob.replyLine(KEY, FROM, 3, 5, 1);
        assertTrue(line, line.endsWith("* New Peers: 3 * Queried Peers: 5 * Invalid Peers: 1"));
        assertFalse(line, line.contains("Processed:"));
        assertFalse(line, line.contains(" new, "));
    }

    /**
     * <p>The line does not stop at naming the message type. An I2NP name is not an
     * outcome, and the old line's arrow pointed at one.
     */
    @Test
    public void theLineSaysWhatHappenedNotWhatArrived() {
        String line = IterativeLookupJob.replyLine(KEY, FROM, 0, 0, 0);
        assertFalse(line, line.contains("DbSearchReplyMsg"));
        assertFalse(line, line.contains("DbStoreReplyMsg"));
        assertTrue(line, line.contains("-> Chasing the peers it names"));
    }

    /**
     * <p>A reply that named nothing usable still renders, with all three counts at
     * zero, so a run of empty replies can be counted.
     */
    @Test
    public void anEmptyReplyStillRenders() {
        assertEquals("Search reply processed -> Chasing the peers it names" +
                     "\n* From: [" + FROM.toShortBase64() + "] * Looking up: [" + KEY.toShortBase64() + "]" +
                     "\n* New Peers: 0 * Queried Peers: 0 * Invalid Peers: 0",
                     IterativeLookupJob.replyLine(KEY, FROM, 0, 0, 0));
    }

    /**
     * <p>The selector's line names the hand-off and nothing else - the counts
     * belong to the job's line, so the pair no longer says the same thing twice.
     */
    @Test
    public void theSelectorLineCarriesNoCounts() {
        String line = IterativeLookupSelector.replyQueuedLine(KEY, FROM);
        assertTrue(line, line.startsWith("Search reply received -> Queued a job to process it"));
        assertTrue(line, line.contains("* From: [" + FROM.toShortBase64() + "]"));
        assertTrue(line, line.contains("* Looking up: [" + KEY.toShortBase64() + "]"));
        assertFalse(line, line.contains("Peers:"));
    }

    /**
     * <p>The two lines are not the same record: one is the hand-off, the other the
     * result of processing it.
     */
    @Test
    public void theTwoLinesSayDifferentThings() {
        String queued = IterativeLookupSelector.replyQueuedLine(KEY, FROM);
        String done = IterativeLookupJob.replyLine(KEY, FROM, 1, 1, 0);
        assertFalse(queued.equals(done));
        assertTrue(queued, !queued.contains("processed"));
        assertTrue(done, !done.contains("Queued a job"));
    }
}
