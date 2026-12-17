package net.i2p.router.networkdb.kademlia;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import java.util.LinkedHashMap;
import java.util.Map;
import java.util.TreeMap;
import org.junit.Test;

/**
 * <p>The one row a run of RouterInfo drops writes, and how often it is due.
 *
 * <p>It replaced a row per drop. Over 264 minutes on a live floodfill that family
 * wrote 44,663 rows at 170 a minute, 5.02 MB, with a collapse ratio of 1.0 - every
 * event was a different router, so a per-key throttle could not help - and each row
 * said "Lookup failure" for a drop that the ban-list skip and the expiry trim had
 * caused just as often. The LeaseSet half of the same removal was already counted
 * rather than logged one by one; this is the RouterInfo half doing the same, with the
 * reason the caller knows and the removal does not.
 *
 * @since 0.9.72+
 */
public class RouterDropRowTest {

    /** <p>Builds nothing - the row and the interval test are statics and take their inputs as arguments. */
    public RouterDropRowTest() {}

    /**
     * <p>Every reason sits at the same level of one row, each with the count it
     * accounts for, and the reasons are written in a fixed order so two runs of the
     * same tally read the same way.
     */
    @Test
    public void theRowTalliesEveryReasonAtTheSameLevel() {
        Map<String, Long> counts = new TreeMap<>();
        counts.put(KademliaNetworkDatabaseFacade.DROP_LOOKUP_FAILED, 170L);
        counts.put(KademliaNetworkDatabaseFacade.DROP_BANLISTED, 12L);
        counts.put(KademliaNetworkDatabaseFacade.DROP_EXPIRED, 42L);
        assertEquals("Dropping RouterInfos -> Banlisted: 12 * Expired or trimmed: 42 * " +
                     "Lookup failed: 170", KademliaNetworkDatabaseFacade.routerDropRow(counts));
    }

    /**
     * <p>A single reason gets no separators beside it - a tally of one is not a list.
     */
    @Test
    public void aSingleReasonIsNotAList() {
        Map<String, Long> counts = new TreeMap<>();
        counts.put(KademliaNetworkDatabaseFacade.DROP_LOOKUP_FAILED, 1L);
        assertEquals("Dropping RouterInfos -> Lookup failed: 1",
                     KademliaNetworkDatabaseFacade.routerDropRow(counts));
    }

    /**
     * <p>All four reasons at once, with counts wide enough to matter, and no rendered
     * line runs past the log page. The tally is the kind of value the house rules wrap
     * rather than truncate.
     */
    @Test
    public void theTallyWrapsRatherThanRunPastThePage() {
        Map<String, Long> counts = new TreeMap<>();
        counts.put(KademliaNetworkDatabaseFacade.DROP_LOOKUP_FAILED, 44663L);
        counts.put(KademliaNetworkDatabaseFacade.DROP_BANLISTED, 1234L);
        counts.put(KademliaNetworkDatabaseFacade.DROP_EXPIRED, 5678L);
        counts.put(KademliaNetworkDatabaseFacade.DROP_UNREACHABLE, 9012L);
        String row = KademliaNetworkDatabaseFacade.routerDropRow(counts);
        String[] lines = row.split("\n");
        assertTrue("the tally needs more than one line: " + row, lines.length > 1);
        for (String line : lines) {
            assertTrue("line runs " + line.length() + " chars: " + line,
                       line.length() <= KademliaNetworkDatabaseFacade.DROP_ROW_LINE_MAX);
        }
        // every reason still present, exactly once
        for (String reason : new String[] {KademliaNetworkDatabaseFacade.DROP_LOOKUP_FAILED,
                                           KademliaNetworkDatabaseFacade.DROP_BANLISTED,
                                           KademliaNetworkDatabaseFacade.DROP_EXPIRED,
                                           KademliaNetworkDatabaseFacade.DROP_UNREACHABLE}) {
            assertEquals(row, 1, row.split(reason, -1).length - 1);
        }
    }

    /**
     * <p>No router hash on the row. The old row named one router per drop and none of
     * the 44,663 hashes in 264 minutes was acted on, and a bracketed value the console
     * linkifier cannot resolve reads as a dead link.
     */
    @Test
    public void theRowNamesNoRouter() {
        Map<String, Long> counts = new TreeMap<>();
        counts.put(KademliaNetworkDatabaseFacade.DROP_EXPIRED, 7L);
        String row = KademliaNetworkDatabaseFacade.routerDropRow(counts);
        assertFalse(row, row.contains("["));
        assertFalse(row, row.contains("RouterInfo ["));
    }

    /**
     * <p>The first drop writes a row, the next minute's drops do not, and the row is
     * due again once the interval has passed - measured at 170 drops a minute, one row
     * per interval is a 170-fold cut.
     */
    @Test
    public void oneRowPerInterval() {
        long interval = KademliaNetworkDatabaseFacade.DROP_ROW_INTERVAL_MS;
        assertTrue("the first row is always due", KademliaNetworkDatabaseFacade.dropRowDue(1000, 0, interval));
        // 59,999ms after a row written at 1ms - not yet
        assertFalse(KademliaNetworkDatabaseFacade.dropRowDue(interval, 1, interval));
        // 60,001ms after it - due
        assertTrue(KademliaNetworkDatabaseFacade.dropRowDue(interval + 2, 1, interval));
        assertFalse(KademliaNetworkDatabaseFacade.dropRowDue(90_000, 60_000, interval));
        assertTrue(KademliaNetworkDatabaseFacade.dropRowDue(120_001, 60_000, interval));
    }

    /**
     * <p>The reason names are prose a reader at 3am can parse, not code identifiers,
     * and they are the four the drop path actually reaches.
     */
    @Test
    public void theReasonNamesAreProse() {
        String[] reasons = {KademliaNetworkDatabaseFacade.DROP_LOOKUP_FAILED,
                            KademliaNetworkDatabaseFacade.DROP_BANLISTED,
                            KademliaNetworkDatabaseFacade.DROP_EXPIRED,
                            KademliaNetworkDatabaseFacade.DROP_UNREACHABLE};
        Map<String, Long> counts = new LinkedHashMap<>();
        for (String reason : reasons) {
            assertTrue(reason, reason.length() > 0);
            assertTrue(reason, Character.isUpperCase(reason.charAt(0)));
            assertFalse(reason, reason.contains("_"));
            counts.put(reason, 1L);
        }
        assertEquals(4, counts.size());
    }
}
