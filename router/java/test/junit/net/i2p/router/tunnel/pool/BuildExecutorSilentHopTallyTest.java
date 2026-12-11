package net.i2p.router.tunnel.pool;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import java.util.HashMap;
import java.util.Map;

import org.junit.Test;

import net.i2p.data.Hash;

/**
 * <p>Pins the tally that says whether "open session, no answer" build failures are
 * spread over the fabric or concentrated on a few peers.
 *
 * <p>That classification is the dominant build failure on a live router - 8,367 of
 * 10,492 client build expiries in seven hours on 2026-12-07 - and the tree
 * deliberately declines to punish it on a single event
 * ({@link BuildExecutor#shouldChargeGhostMark}), because an established peer that
 * did not answer may be innocent. Nothing could say how the failures were
 * distributed, so no penalty could be justified either way. The tally is the
 * measurement that has to exist first.
 *
 * @since 0.9.72+
 */
public class BuildExecutorSilentHopTallyTest {

    /**
     * <p>One instance per test method, as JUnit builds a fresh test object for each
     * one; the class holds only the fixture hashes the pure helpers are called
     * with.
     *
     * @since 0.9.72+
     */
    public BuildExecutorSilentHopTallyTest() {}

    /**
     * <p>A deterministic peer hash - the same seed always yields the same Base 64, so
     * the ordering assertions are not at the mercy of a random draw.
     *
     * @param seed written into every byte of the hash
     * @return a peer hash whose Base 64 form is fixed for that seed
     */
    private static Hash peer(byte seed) {
        byte[] data = new byte[Hash.HASH_LENGTH];
        java.util.Arrays.fill(data, seed);
        return new Hash(data);
    }

    /**
     * <p>Only the hop the request was actually dispatched to is credited, and only for
     * the ambiguous classification the tally exists to characterise.
     */
    @Test
    public void testOnlyTheContactedSilentHopIsCredited() {
        String silent = BuildExecutor.HOP_ESTABLISHED_SILENT;
        String unreachable = BuildExecutor.HOP_UNREACHABLE;
        assertTrue(BuildExecutor.countsTowardSilentHopTally(true, silent));
        assertFalse("a hop that never saw the request is not the peer's silence",
                    BuildExecutor.countsTowardSilentHopTally(false, silent));
        assertFalse("an unreachable hop already carries its own consequence",
                    BuildExecutor.countsTowardSilentHopTally(true, unreachable));
        assertFalse(BuildExecutor.countsTowardSilentHopTally(true, null));
    }

    /**
     * <p>The row names the peers that absorbed the most silence, largest first, and
     * renders each as a hash the log viewer can resolve.
     */
    @Test
    public void testTheRowNamesThePeersLargestFirst() {
        Map<Hash, Integer> credits = new HashMap<Hash, Integer>();
        credits.put(peer((byte) 1), Integer.valueOf(41));
        credits.put(peer((byte) 2), Integer.valueOf(7));
        credits.put(peer((byte) 3), Integer.valueOf(152));
        String line = BuildExecutor.silentHopTallyLine(credits);
        assertTrue("first line must carry the total: " + line,
                   line.startsWith("Builds expired with an open session and no answer -> " +
                                   "200 credits across 3 peers"));
        // the peers may be packed onto the subject line or wrapped onto the next, so
        // the ordering is checked on the row as one sequence
        String flat = line.replace("\n* ", " * ");
        int most = flat.indexOf("]: 152");
        int middle = flat.indexOf("]: 41");
        int least = flat.indexOf("]: 7");
        assertTrue("ordered by credits: " + flat, most >= 0 && most < middle && middle < least);
        for (String entry : line.split("\n")) {
            assertTrue("over 100: " + entry, entry.length() <= 100);
        }
    }

    /**
     * <p>Only the top peers are named: a window can spread over hundreds of them, and
     * the row that says "across 214 peers" plus the five worst is the finding - the
     * long tail is what tells us it is the fabric, and the count carries that.
     */
    @Test
    public void testOnlyTheTopPeersAreNamed() {
        Map<Hash, Integer> credits = new HashMap<Hash, Integer>();
        for (int i = 0; i < 40; i++) {
            credits.put(peer((byte) (i + 1)), Integer.valueOf(i + 1));
        }
        String line = BuildExecutor.silentHopTallyLine(credits);
        assertEquals("named peers: " + line, BuildExecutor.SILENT_HOP_TOP_PEERS, countPeers(line));
        assertTrue("the total names every peer it spread across: " + line,
                   line.contains("across 40 peers"));
        for (String entry : line.split("\n")) {
            assertTrue("over 100: " + entry, entry.length() <= 100);
        }
    }

    /**
     * <p>Counts the peer segments in a rendered row, each one a bracketed hash
     * followed by its credits.
     *
     * @param line the row as rendered
     * @return how many peers it names
     */
    private static int countPeers(String line) {
        int n = 0;
        for (int i = line.indexOf("]: "); i >= 0; i = line.indexOf("]: ", i + 3)) {n++;}
        return n;
    }

    /**
     * <p>An empty window still yields a readable row rather than an empty string or a
     * crash - the row is written on a threshold, and a cleared map can reach it.
     */
    @Test
    public void testAnEmptyWindowStillWritesARow() {
        assertEquals("Builds expired with an open session and no answer -> 0 credits across 0 peers",
                     BuildExecutor.silentHopTallyLine(new HashMap<Hash, Integer>()));
    }

    /**
     * <p>The window is sized to the measured failure rate - about 20 credits a minute
     * on a live router - so the row is roughly one per ten minutes, not one per
     * expiry, which is the 110-a-minute mistake the LeaseSet drop row made.
     */
    @Test
    public void testTheWindowIsSizedToTheFailureRate() {
        assertTrue("a window of " + BuildExecutor.SILENT_HOP_TALLY +
                   " credits is at least a minute of measured failures",
                   BuildExecutor.SILENT_HOP_TALLY >= 20);
        assertTrue("and no more than an hour of them", BuildExecutor.SILENT_HOP_TALLY <= 1200);
        assertTrue("the row names at least three peers", BuildExecutor.SILENT_HOP_TOP_PEERS >= 3);
    }
}
