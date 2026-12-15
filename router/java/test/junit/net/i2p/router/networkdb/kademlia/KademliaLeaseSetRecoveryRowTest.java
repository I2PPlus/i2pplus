package net.i2p.router.networkdb.kademlia;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import java.util.concurrent.ConcurrentHashMap;

import net.i2p.data.DataHelper;
import net.i2p.data.Hash;

import org.junit.Test;

/**
 * <p>When the end of a failing LeaseSet search run gets reported.
 * <p>A destination that has been unreachable for hours ends its outage silently.
 * Measured live on 2026-12-15: searches for one destination failed from 15:20 to
 * 17:44 - 67 distinct routers answered that they held no match - and its LeaseSet
 * arrived between two log rows 76 seconds apart with no successful search row and
 * no store row for it anywhere in the ring. The outage was only visible as its
 * failures; the recovery was invisible.
 * <p>These cases pin what opens a run, what closes it, and what the row says. A run
 * shorter than two minutes is a tunnel blip the next attempt already fixed, so it
 * earns nothing; one row per run is what keeps the long ones readable.
 *
 * @since 0.9.72+
 */
public class KademliaLeaseSetRecoveryRowTest {

    /** <p>Runs the helpers; they hold no state. */
    public KademliaLeaseSetRecoveryRowTest() {}

    /**
     * <p>A run is reported once it is long enough to be an outage, and not before.
     * The boundary is inclusive: a run of exactly the threshold has already refused
     * several lookups.
     */
    @Test
    public void recoveryIsReportedOnceTheRunIsLongEnough() {
        long now = 1_700_000_000_000L;
        long min = KademliaNetworkDatabaseFacade.SEARCH_RECOVERY_MIN_RUN_MS;
        assertFalse(KademliaNetworkDatabaseFacade.reportsSearchRecovery(null, now));
        assertFalse(KademliaNetworkDatabaseFacade.reportsSearchRecovery(Long.valueOf(now), now));
        assertFalse(KademliaNetworkDatabaseFacade.reportsSearchRecovery(
                    Long.valueOf(now - min + 1), now));
        assertTrue(KademliaNetworkDatabaseFacade.reportsSearchRecovery(
                   Long.valueOf(now - min), now));
        assertTrue(KademliaNetworkDatabaseFacade.reportsSearchRecovery(
                   Long.valueOf(now - 2L * 60 * 60 * 1000), now));
    }

    /**
     * <p>The run starts at the first failure, not the last. A two-hour outage is
     * probed many times, and reporting the gap between the last two probes would
     * call it seconds.
     */
    @Test
    public void theRunStartsAtTheFirstFailure() {
        ConcurrentHashMap<Hash, Long> runs = new ConcurrentHashMap<>();
        Hash key = hash(1);
        long start = 1_700_000_000_000L;
        KademliaNetworkDatabaseFacade.noteFailingRun(runs, key, start);
        KademliaNetworkDatabaseFacade.noteFailingRun(runs, key, start + 60_000L);
        KademliaNetworkDatabaseFacade.noteFailingRun(runs, key, start + 7_200_000L);
        assertEquals("the run start moved off the first failure",
                     Long.valueOf(start), runs.get(key));
    }

    /**
     * <p>A tracker at its cap drops the runs that have aged out before it refuses
     * to track a new one, so a long-lived router does not stop measuring because
     * the first 512 destinations it ever failed are still in the map.
     */
    @Test
    public void agedRunsAreDroppedBeforeTheTrackerRefuses() {
        ConcurrentHashMap<Hash, Long> runs = new ConcurrentHashMap<>();
        long now = 1_700_000_000_000L;
        long aged = now - KademliaNetworkDatabaseFacade.SEARCH_FAIL_TRACK_MS - 1;
        for (int i = 0; i < KademliaNetworkDatabaseFacade.SEARCH_FAIL_TRACK_MAX; i++)
            runs.put(hash(i), Long.valueOf(aged));
        KademliaNetworkDatabaseFacade.noteFailingRun(runs, hash(9_999), now);
        assertEquals("aged runs were not swept", 1, runs.size());
        assertEquals(Long.valueOf(now), runs.get(hash(9_999)));
    }

    /**
     * <p>With every tracked run still live, a new one is not tracked at all - the
     * tracker does not evict a destination whose outage is still running to make
     * room for one that just started.
     */
    @Test
    public void aFullTrackerOfLiveRunsTracksNothingNew() {
        ConcurrentHashMap<Hash, Long> runs = new ConcurrentHashMap<>();
        long now = 1_700_000_000_000L;
        for (int i = 0; i < KademliaNetworkDatabaseFacade.SEARCH_FAIL_TRACK_MAX; i++)
            runs.put(hash(i), Long.valueOf(now));
        KademliaNetworkDatabaseFacade.noteFailingRun(runs, hash(9_999), now);
        assertEquals("a live run was evicted to make room",
                     KademliaNetworkDatabaseFacade.SEARCH_FAIL_TRACK_MAX, runs.size());
        assertFalse(runs.containsKey(hash(9_999)));
    }

    /**
     * <p>The row names the destination in the bracketed eight-character base32 form
     * the console linkifier parses, points the arrow at the finding, and carries the
     * run length from the house duration formatter - no epoch timestamps for the
     * reader to subtract.
     */
    @Test
    public void theRowNamesTheDestinationAndTheRunLength() {
        Hash key = hash(7);
        long now = 1_700_000_000_000L;
        long start = now - (2L * 60 + 10) * 60 * 1000;
        String row = KademliaNetworkDatabaseFacade.searchRecoveryRow(key, start, now);
        assertTrue(row, row.startsWith("LeaseSet for [" +
                                       KademliaNetworkDatabaseFacade.liveShortBase32(key) + "]"));
        assertTrue(row, row.contains(" -> Searches for it had been failing for "));
        assertTrue(row, row.endsWith(DataHelper.formatDuration(now - start)));
        assertFalse("an epoch timestamp leaked into the row: " + row, row.contains("1700"));
    }

    /**
     * <p>A destination hash from an index, so each case works on distinct keys.
     *
     * @param i the index, varied into the hash bytes
     * @return a 32-byte hash, never null
     */
    private static Hash hash(int i) {
        byte[] data = new byte[Hash.HASH_LENGTH];
        data[0] = (byte) (i >>> 24);
        data[1] = (byte) (i >>> 16);
        data[2] = (byte) (i >>> 8);
        data[3] = (byte) i;
        data[4] = 0x5a;
        return new Hash(data);
    }
}
