package net.i2p.addressbook;

import static org.junit.Assert.assertEquals;

import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.Map;
import java.util.Set;

import org.junit.Test;

/**
 * <p>How many hosts one host-check cycle may claim as reachable,
 * {@link HostChecker#countReachable}.
 *
 * <p>The results map is loaded from hosts_check.txt and keeps every host the
 * address book has ever checked - 2,619 of them on a live install - while a
 * cycle probes at most 200 names. Counting reachability out of the whole map
 * therefore reported more reachable hosts than the cycle probed: one cycle of
 * 182 probes reported 1,014 reachable, and a cycle cut short by a restart
 * reported 1,014 reachable from 0 probes. Only the hosts this cycle sent a
 * probe to may be counted.
 *
 * @since 0.9.72+
 */
public class HostCheckerCycleCountTest {

    /** <p>Runs the counting; it holds no state. */
    public HostCheckerCycleCountTest() {}

    /**
     * <p>A reachable host the cycle never probed is not this cycle's result -
     * the 1,014 of the measured row, none of which this cycle asked.
     */
    @Test
    public void anUnprobedHostIsNotCounted() {
        Map<String, HostChecker.PingResult> results = new HashMap<>();
        results.put("old.i2p", new HostChecker.PingResult(true, 1L, 120L, "wip"));
        assertEquals(0, HostChecker.countReachable(results, Collections.singleton("probed.i2p")));
    }

    /**
     * <p>A probed host with no recorded result counts as unreachable: the probe
     * was submitted and never answered, which is what a cycle interrupted by a
     * restart leaves behind.
     */
    @Test
    public void aProbedHostWithNoResultIsNotCounted() {
        Set<String> probed = new HashSet<>();
        probed.add("silent.i2p");
        assertEquals(0, HostChecker.countReachable(new HashMap<String, HostChecker.PingResult>(), probed));
    }

    /** <p>Reachable and unreachable probes are told apart, and counted once each. */
    @Test
    public void probesAreCountedByTheirOwnResult() {
        Map<String, HostChecker.PingResult> results = new HashMap<>();
        results.put("up.i2p", new HostChecker.PingResult(true, 1L, 240L, "wip"));
        results.put("down.i2p", new HostChecker.PingResult(false, 1L, -1L, "wip"));
        results.put("stale.i2p", new HostChecker.PingResult(true, 1L, 240L, "wip"));
        Set<String> probed = new HashSet<>();
        probed.add("up.i2p");
        probed.add("down.i2p");
        probed.add("missing.i2p");
        assertEquals(1, HostChecker.countReachable(results, probed));
    }

    /**
     * <p>No probes, no reachable hosts - the row a cycle interrupted by a
     * shutdown wrote as "1014 / 0 reachable".
     */
    @Test
    public void noProbesMeansNothingWasReachable() {
        Map<String, HostChecker.PingResult> results = new HashMap<>();
        for (int i = 0; i < 1014; i++) {
            results.put("host" + i + ".i2p", new HostChecker.PingResult(true, 1L, 100L, "wip"));
        }
        assertEquals(0, HostChecker.countReachable(results, Collections.<String>emptySet()));
    }
}
