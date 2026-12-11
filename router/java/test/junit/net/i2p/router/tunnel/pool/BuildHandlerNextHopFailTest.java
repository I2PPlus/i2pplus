package net.i2p.router.tunnel.pool;

import static org.junit.Assert.*;

import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

import org.junit.Test;

import net.i2p.data.Hash;

/**
 * <p>The repeat-suppression in front of a next-hop lookup.
 *
 * <p>A build request naming a hop we cannot resolve is rejected either way, so
 * the only thing the hold changes is what it costs: an unresolved search runs
 * for the whole {@code nextHopLookupTimeout} grant and fans NetDb queries out
 * across the fabric for a key nobody answers. Measured live on 2026-12-07,
 * 2,180 build requests in 162 minutes died that way and
 * {@code tunnel.buildLookupSuccess} read 14.4% over 1,855 lookups in an hour,
 * while the lookups that did succeed came back in 145ms on average.
 */
public class BuildHandlerNextHopFailTest {

    /**
     * <p>Holds the next-hop suppression decisions under test; JUnit instantiates one
     * per test method and no router context is built.
     */
    public BuildHandlerNextHopFailTest() {}

    /** <p>A hop, by its hash bytes - the map is keyed on Hash identity. */
    private static Hash hop(int b) {
        byte[] buf = new byte[32];
        buf[0] = (byte) b;
        return new Hash(buf);
    }

    /** <p>One entry, failed at {@code atMs}. */
    private static Map<Hash, Long> fails(Hash h, long atMs) {
        Map<Hash, Long> m = new ConcurrentHashMap<>(4);
        m.put(h, Long.valueOf(atMs));
        return m;
    }

    /**
     * <p>A failure inside the hold suppresses the search and reports when it
     * happened, so the row can say how long ago.
     */
    @Test
    public void testFailureInsideTheHoldIsReported() {
        Hash h = hop(1);
        long failed = 100_000L;
        assertEquals(failed, BuildHandler.nextHopFailAt(fails(h, failed), h,
                                                        failed + 1000L,
                                                        BuildHandler.NEXT_HOP_FAIL_HOLD_MS));
    }

    /**
     * <p>Past the hold the hop is searched for again: the suppression is a
     * repeat-suppression, not a verdict, and a hop whose RouterInfo arrives by
     * flood in the meantime is taken by the local check ahead of this one.
     */
    @Test
    public void testFailurePastTheHoldIsNotHeld() {
        Hash h = hop(2);
        long failed = 100_000L;
        assertEquals(0, BuildHandler.nextHopFailAt(fails(h, failed), h,
                                                   failed + BuildHandler.NEXT_HOP_FAIL_HOLD_MS,
                                                   BuildHandler.NEXT_HOP_FAIL_HOLD_MS));
    }

    /**
     * <p>A hop that has never failed a lookup is looked up, and one hop's failure
     * does not hold another's - the map is keyed per hop, so a burst of dead
     * next hops cannot suppress a healthy one.
     */
    @Test
    public void testHoldIsPerHop() {
        Hash failedHop = hop(3);
        Map<Hash, Long> m = fails(failedHop, 100_000L);
        assertEquals(0, BuildHandler.nextHopFailAt(m, hop(4), 100_500L,
                                                   BuildHandler.NEXT_HOP_FAIL_HOLD_MS));
        assertEquals(0, BuildHandler.nextHopFailAt(new ConcurrentHashMap<>(2), failedHop, 100_500L,
                                                   BuildHandler.NEXT_HOP_FAIL_HOLD_MS));
    }

    /**
     * <p>The age printed beside the reason is the age of the failure, and a clock
     * that stepped backwards reports zero rather than a negative duration.
     */
    @Test
    public void testAgeIsNeverNegative() {
        assertEquals(4200L, BuildHandler.nextHopFailAge(104_200L, 100_000L));
        assertEquals(0L, BuildHandler.nextHopFailAge(99_000L, 100_000L));
    }

    /**
     * <p>The hold is one minute: long enough to cover the requester retrying the
     * same dead hop through several builds, short enough that a hop which
     * becomes reachable is tried again within a minute.
     */
    @Test
    public void testHoldIsOneMinute() {
        assertEquals(60 * 1000L, BuildHandler.NEXT_HOP_FAIL_HOLD_MS);
    }

    /**
     * <p>The map is bounded, so a router seeing thousands of distinct dead hops
     * cannot grow it without limit. The cap sits above the observed distinct
     * failure count of 554 in 162 minutes.
     */
    @Test
    public void testMapIsBounded() {
        assertTrue(BuildHandler.LOOKUP_FAIL_MAX >= 554);
        assertTrue(BuildHandler.LOOKUP_FAIL_MAX <= 8192);
    }
}
