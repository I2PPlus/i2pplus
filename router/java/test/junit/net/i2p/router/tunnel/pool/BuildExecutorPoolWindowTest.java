package net.i2p.router.tunnel.pool;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotEquals;
import static org.junit.Assert.assertTrue;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import org.junit.Test;

import net.i2p.data.Hash;
import net.i2p.router.tunnel.pool.BuildExecutor.Result;

/**
 * <p>Whether the build window can say which pool a build was for, and what each
 * pool's success rate is over it.
 * <p>
 * Exploratory and client builds are picked by different selectors under
 * different peer rules, so the one combined rate is a policy artifact: a live
 * router measured 31% for exploratory builds against 58% for client builds, and
 * the 47% it reported named neither. Splitting them means the pool bit has to
 * travel in the same window entry as the outcome, so a reader never pairs a
 * result with the wrong pool.
 * <p>
 * The other property these tests pin is the difference between 0% and nothing
 * to measure. A router that has built only for its client tunnels has no
 * exploratory sample at all, and reporting that as a 0% rate would read as a
 * pool failing rather than a pool not tried.
 *
 * @since 0.9.72+
 */
public class BuildExecutorPoolWindowTest {

    /** <p>Runs the window decisions; it holds no state. */
    public BuildExecutorPoolWindowTest() {
    }

    /** <p>One window entry. */
    private static byte entry(Result r, boolean inbound, boolean exploratory) {
        return BuildExecutor.windowEntry(r, inbound, exploratory);
    }

    // ---- packing round-trip ----

    /** <p>Every outcome survives packing in both pools and both directions. */
    @Test
    public void everyResultRoundTripsInEveryPool() {
        for (Result r : Result.values()) {
            for (boolean inbound : new boolean[] {false, true}) {
                for (boolean exploratory : new boolean[] {false, true}) {
                    byte e = entry(r, inbound, exploratory);
                    assertEquals("result survives packing: " + r, r, BuildExecutor.windowResult(e));
                    assertEquals("direction survives packing: " + r,
                                 inbound, BuildExecutor.windowInbound(e));
                    assertEquals("pool survives packing: " + r,
                                 exploratory, BuildExecutor.windowExploratory(e));
                }
            }
        }
    }

    /**
     * <p>The pool flag is independent of the direction flag: the same outcome in
     * each of the four combinations gives four different entries, and reading
     * one flag never disturbs the other.
     */
    @Test
    public void poolAndDirectionAreIndependent() {
        byte a = entry(Result.SUCCESS, true, true);
        byte b = entry(Result.SUCCESS, true, false);
        byte c = entry(Result.SUCCESS, false, true);
        byte d = entry(Result.SUCCESS, false, false);
        assertNotEquals(a, b);
        assertNotEquals(a, c);
        assertNotEquals(a, d);
        assertNotEquals(b, c);
        assertNotEquals(b, d);
        assertNotEquals(c, d);
        for (byte e : new byte[] {a, b, c, d}) {
            assertEquals(Result.SUCCESS, BuildExecutor.windowResult(e));
        }
        assertTrue(BuildExecutor.windowExploratory(a));
        assertFalse(BuildExecutor.windowExploratory(b));
        assertTrue(BuildExecutor.windowInbound(a));
        assertFalse(BuildExecutor.windowInbound(c));
    }

    // ---- per-pool rates ----

    /**
     * <p>A pool's rate counts only that pool's builds. The combined rate blends
     * the two, and the whole point of splitting them is that they differ.
     */
    @Test
    public void poolRateCountsOnlyItsOwnBuilds() {
        byte[] window = new byte[] {
            entry(Result.SUCCESS, true, true),
            entry(Result.SUCCESS, false, true),
            entry(Result.TIMEOUT, true, true),
            entry(Result.TIMEOUT, true, false),
            entry(Result.REJECT, false, false),
            entry(Result.TIMEOUT, true, false),
        };
        // 2 of 3 exploratory builds succeeded
        assertEquals(66, BuildExecutor.poolSuccessRate(window, window.length, true));
        // none of the three client builds did
        assertEquals(0, BuildExecutor.poolSuccessRate(window, window.length, false));
    }

    /**
     * <p>A window holding no builds of the pool asked about reports -1, not 0.
     * The caller uses that to skip the write, so a router that has built only
     * client tunnels does not report an exploratory pool at 0% successful.
     */
    @Test
    public void noSampleIsNotZeroPercent() {
        byte[] window = new byte[] {
            entry(Result.SUCCESS, true, false),
            entry(Result.TIMEOUT, false, false),
        };
        assertEquals(-1, BuildExecutor.poolSuccessRate(window, window.length, true));
        assertEquals(50, BuildExecutor.poolSuccessRate(window, window.length, false));
    }

    /** <p>An empty window has no rate for either pool. */
    @Test
    public void emptyWindowHasNoRate() {
        assertEquals(-1, BuildExecutor.poolSuccessRate(new byte[0], 0, true));
        assertEquals(-1, BuildExecutor.poolSuccessRate(new byte[0], 0, false));
    }

    /**
     * <p>Only the first {@code count} entries are read. The window is a ring, so a
     * caller that has not filled it yet must not be shown entries from a lap
     * that has not happened.
     */
    @Test
    public void onlyTheGivenCountIsRead() {
        byte[] window = new byte[] {
            entry(Result.SUCCESS, true, true),
            entry(Result.SUCCESS, false, true),
            entry(Result.TIMEOUT, true, false),
            entry(Result.TIMEOUT, false, false),
        };
        // the two client entries sit past the count, so this is the exploratory
        // sample alone: 2 of 2
        assertEquals(100, BuildExecutor.poolSuccessRate(window, 2, true));
        assertEquals(-1, BuildExecutor.poolSuccessRate(window, 2, false));
    }

    /** <p>A rejected build is a failure, not a timeout and not a success. */
    @Test
    public void everyNonSuccessCountsAgainstThePool() {
        byte[] window = new byte[] {
            entry(Result.SUCCESS, true, true),
            entry(Result.REJECT, true, true),
            entry(Result.BAD_RESPONSE, true, true),
            entry(Result.NO_TUNNELS, true, true),
            entry(Result.NO_NETDB, true, true),
            entry(Result.SKIPPED, true, true),
            entry(Result.OTHER_FAILURE, true, true),
            entry(Result.DUP_ID, true, true),
            entry(Result.TIMEOUT, true, true),
        };
        assertEquals(11, BuildExecutor.poolSuccessRate(window, window.length, true));
    }

    // ---- stat names ----

    /**
     * <p>The pool rate names sit beside the existing exploratory and client build
     * counters, so a reader looking for the exploratory failure rate finds it in
     * the same family as the exploratory expire and reject counts.
     */
    @Test
    public void poolStatNamesMatchTheExistingFamily() {
        assertEquals("tunnel.buildExploratorySuccessRate",
                     BuildExecutor.buildPoolStat(true, "SuccessRate"));
        assertEquals("tunnel.buildClientSuccessRate",
                     BuildExecutor.buildPoolStat(false, "SuccessRate"));
    }

    // ---- which pool a build belongs to ----

    /**
     * <p>An exploratory build has no destination - no client is waiting on the far
     * end - which is the test the build path uses to tell the pools apart.
     */
    @Test
    public void exploratoryBuildIsTheOneWithNoDestination() {
        PooledTunnelCreatorConfig exploratory = mock(PooledTunnelCreatorConfig.class);
        when(exploratory.getDestination()).thenReturn(null);
        assertTrue(BuildExecutor.isExploratoryBuild(exploratory));

        PooledTunnelCreatorConfig client = mock(PooledTunnelCreatorConfig.class);
        when(client.getDestination()).thenReturn(new Hash());
        assertFalse(BuildExecutor.isExploratoryBuild(client));
    }

    /** <p>A missing config is treated as a client build, never as an unknown pool. */
    @Test
    public void nullConfigIsNotExploratory() {
        assertFalse(BuildExecutor.isExploratoryBuild(null));
    }
}
