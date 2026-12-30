package net.i2p.router.networkdb.kademlia;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import org.junit.Test;

import net.i2p.data.Hash;

/**
 * <p>The rows for a floodfill that refuses to flood an entry.
 *
 * <p>Both used to read "Too many recent stores -&gt; Not flooding key [x]" and "Too many
 * floods in flight -&gt; Not flooding key [x]": the entry was called a "key", "too many" was
 * never a number, and neither row was throttled, so one entry re-published past its
 * allowance wrote the same sentence 106 times in 159 minutes on a live router - one row
 * every 90 seconds, each naming the same entry and nothing new. The rows now name the entry
 * and the rule it broke, and the repeats collapse into a tally.
 *
 * @since 0.9.72+
 */
public class FloodRefusalRowTest {

    /** <p>The longest a rendered log line may run. */
    private static final int MAX_LINE = 100;

    /**
     * <p>Runs the cases. The rows are statics over their arguments, so no facade, job or
     * network is needed.
     */
    public FloodRefusalRowTest() {
    }

    /**
     * <p>A hash built from a known byte pattern, so the same fill always renders the same
     * tag.
     *
     * @param fill the byte every element of the data is set to
     * @return a hash with 32 bytes of data, never null
     */
    private static Hash hash(byte fill) {
        byte[] data = new byte[Hash.HASH_LENGTH];
        for (int i = 0; i < data.length; i++) {
            data[i] = fill;
        }
        return new Hash(data);
    }

    /**
     * <p>The per-key refusal names the entry, then the allowance it broke, with the number
     * the allowance actually carries - a reader told "more than 3" can check the router's
     * own behaviour against it.
     */
    @Test
    public void theAllowanceRefusalNamesTheEntryAndItsNumber() {
        int limit = FloodThrottler.MAX_FLOODS;
        String row = HandleFloodfillDatabaseStoreMessageJob.floodThrottledRow("gre62g3s", limit);
        assertEquals("Not flooding [gre62g3s] -> More than 3 stores for it recently", row);
        assertFalse("the entry is not called a key: " + row, row.contains("key ["));
    }

    /**
     * <p>The slot refusal names the router's own limit, which is the finding: the entry was
     * turned away because this router runs 16 floods at once and all 16 were busy.
     */
    @Test
    public void theSlotRefusalNamesTheRouterLimit() {
        int slots = FloodThrottler.MAX_CONCURRENT_FLOODS;
        String row = HandleFloodfillDatabaseStoreMessageJob.floodSlotRow("gre62g3s", slots);
        assertEquals("Not flooding [gre62g3s] -> All 16 flood slots busy", row);
    }

    /**
     * <p>Both rows are one line and inside the column with the longest entry tag a lease
     * set can carry.
     */
    @Test
    public void bothRowsFitOneLine() {
        int limit = FloodThrottler.MAX_FLOODS;
        int slots = FloodThrottler.MAX_CONCURRENT_FLOODS;
        String allowance = HandleFloodfillDatabaseStoreMessageJob.floodThrottledRow("abcdefgh",
                                                                                  limit);
        String busy = HandleFloodfillDatabaseStoreMessageJob.floodSlotRow("abcdefgh", slots);
        for (String row : new String[] {allowance, busy }) {
            assertEquals("one rendered line: " + row, 1, row.split("\n").length);
            assertTrue("line runs " + row.length() + " chars: " + row, row.length() <= MAX_LINE);
        }
    }

    /**
     * <p>The repeats of the allowance refusal collapse per entry, so the identity has to be
     * the entry alone: the same entry always maps to the same identity, a different entry
     * never does, and a message with no key still has one to collapse under.
     */
    @Test
    public void theAllowanceIdentityIsTheEntryAlone() {
        Hash key = hash((byte) 7);
        String mine = HandleFloodfillDatabaseStoreMessageJob.floodRefusalRowKey(key);
        String other = HandleFloodfillDatabaseStoreMessageJob.floodRefusalRowKey(hash((byte) 9));
        assertEquals(mine, HandleFloodfillDatabaseStoreMessageJob.floodRefusalRowKey(key));
        assertFalse("one entry is not another: " + mine + " / " + other, mine.equals(other));
        assertTrue("no key still has an identity",
                   HandleFloodfillDatabaseStoreMessageJob.floodRefusalRowKey(null).length() > 0);
    }

    /**
     * <p>The slot refusals share one identity, because every entry is refused by the same
     * condition at the same moment - collapsing them per entry would name a different entry
     * each time and hide how many floods were refused.
     */
    @Test
    public void theSlotIdentityIsShared() {
        assertEquals("netdb-flood-slots",
                     HandleFloodfillDatabaseStoreMessageJob.FLOOD_SLOT_REFUSAL_ROW_KEY);
        String perEntry = HandleFloodfillDatabaseStoreMessageJob.floodRefusalRowKey(hash((byte) 11));
        assertFalse("the two refusals stay separate conditions",
                    HandleFloodfillDatabaseStoreMessageJob.FLOOD_SLOT_REFUSAL_ROW_KEY
                        .equals(perEntry));
    }
}
