package net.i2p.router.tunnel.pool;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertTrue;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import java.util.HashMap;
import java.util.Map;

import org.junit.Test;

/**
 * <p>Pins the per-pool tally row for failed tunnel test rounds.
 * <p>The per-hop tally names peers, and it answered its own question on a live router on
 * 2026-12-23 by refuting the reason it was written: 40 failed rounds spread over 29
 * peers, the worst carrying 3, so no handful of selected peers was eating our rounds.
 * That left the question "which pools cannot get a round answered", which a per-hop
 * tally cannot answer at all - blame spreads across thirty gateways by construction
 * when ten pools are running. These tests pin the row that does answer it, including
 * the direction in the key, since outbound rounds went unanswered 151 times in 206
 * against 56 in 205 inbound.
 *
 * @since 0.9.72+
 */
public class TunnelPoolManagerTestPoolTallyTest {

    /** <p>JUnit fixture object; every test calls the static helpers directly. */
    public TunnelPoolManagerTestPoolTallyTest() {
    }

    /** <p>A map in the shape the tally is called with. */
    private static Map<String, Integer> credits(Object... pairs) {
        Map<String, Integer> m = new HashMap<String, Integer>();
        for (int i = 0; i < pairs.length; i += 2) {
            m.put((String) pairs[i], Integer.valueOf(((Integer) pairs[i + 1]).intValue()));
        }
        return m;
    }

    /** <p>The row opens with the event, the arrow, then the total and how many pools
     * it is spread over - the reading that says whether one pool is broken or every
     * pool is.
     * @since 0.9.72+
     */
    @Test
    public void rowOpensWithTotalAndPoolCount() {
        String line = TunnelPoolManager.testFailedPoolTallyLine(credits("out skank.i2p", 40));
        assertTrue(line, line.startsWith(
                       "Tunnel test failures by pool -> 40 rounds across 1 pool"));
    }

    /** <p>The heaviest pool is named first.
     * @since 0.9.72+
     */
    @Test
    public void heaviestPoolIsNamedFirst() {
        String line = TunnelPoolManager.testFailedPoolTallyLine(credits("out wall.i2p", 3,
                                                                       "out skank.i2p", 17));
        int first = line.indexOf('*');
        int second = line.indexOf('*', first + 1);
        assertTrue(line, line.substring(first, second).contains("out skank.i2p: 17"));
        assertTrue(line, line.substring(second).contains("out wall.i2p: 3"));
    }

    /** <p>Equal charges break by name, not insertion order, so a pool cannot drift
     * between positions from one row to the next.
     * @since 0.9.72+
     */
    @Test
    public void tiesAreBrokenByName() {
        String a = TunnelPoolManager.testFailedPoolTallyLine(
                       credits("out alpha", 5, "out beta", 5));
        String b = TunnelPoolManager.testFailedPoolTallyLine(
                       credits("out beta", 5, "out alpha", 5));
        assertEquals(a, b);
    }

    /** <p>Inbound and outbound charges to the same pool are different findings and
     * must not be merged into one segment.
     * @since 0.9.72+
     */
    @Test
    public void directionIsPartOfTheKey() {
        String line = TunnelPoolManager.testFailedPoolTallyLine(credits("out skank.i2p", 9,
                                                                       "in skank.i2p", 1));
        assertTrue(line, line.contains("2 pools"));
        assertTrue(line, line.contains("out skank.i2p: 9"));
        assertTrue(line, line.contains("in skank.i2p: 1"));
    }

    /** <p>Only the top pools are named; the rest are counted so the reader knows how
     * much of the total the named pools do not explain.
     * @since 0.9.72+
     */
    @Test
    public void excessPoolsAreCountedNotNamed() {
        Map<String, Integer> m = new HashMap<String, Integer>();
        for (int i = 0; i < 12; i++) {
            m.put("out pool-" + i, Integer.valueOf(12 - i));
        }
        String line = TunnelPoolManager.testFailedPoolTallyLine(m);
        assertTrue(line, line.contains("12 pools"));
        assertTrue(line, line.contains("Pools not named: 6"));
    }

    /** <p>No emitted line runs past the house limit even with every named pool
     * present: the pools pack onto continuation lines.
     * @since 0.9.72+
     */
    @Test
    public void noEmittedLineIsOverLong() {
        Map<String, Integer> m = new HashMap<String, Integer>();
        for (int i = 0; i < 8; i++) {
            m.put("out destination-" + i + ".i2p", Integer.valueOf(40 - i));
        }
        for (String s : TunnelPoolManager.testFailedPoolTallyLine(m).split("\n")) {
            assertTrue(s + " (" + s.length() + ")", s.length() <= 100);
        }
    }

    /** <p>An inbound tunnel under test is keyed "in", an outbound one "out", and the
     * pool names itself the way the log names it.
     * @since 0.9.72+
     */
    @Test
    public void keyIsDirectionThenPoolName() {
        TunnelPool pool = mock(TunnelPool.class);
        when(pool.toString()).thenReturn("Client pool skank.i2p");
        PooledTunnelCreatorConfig in = mock(PooledTunnelCreatorConfig.class);
        when(in.isInbound()).thenReturn(Boolean.TRUE);
        PooledTunnelCreatorConfig out = mock(PooledTunnelCreatorConfig.class);
        when(out.isInbound()).thenReturn(Boolean.FALSE);
        assertEquals("in Client pool skank.i2p", TestJob.testFailurePoolKey(pool, in));
        assertEquals("out Client pool skank.i2p", TestJob.testFailurePoolKey(pool, out));
    }

    /** <p>A missing config is an outbound round - the direction the pool manager can
     * still name a finding for - rather than a null key that counts nothing.
     * @since 0.9.72+
     */
    @Test
    public void missingConfigStillKeysAPool() {
        TunnelPool pool = mock(TunnelPool.class);
        when(pool.toString()).thenReturn("Client pool ZzzOT");
        assertEquals("out Client pool ZzzOT", TestJob.testFailurePoolKey(pool, null));
    }
}
