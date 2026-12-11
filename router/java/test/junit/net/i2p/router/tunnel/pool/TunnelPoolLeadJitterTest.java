package net.i2p.router.tunnel.pool;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertTrue;

import java.util.HashSet;
import java.util.Set;

import org.junit.Test;

/**
 * <p>Per-tunnel replacement lead time - what spreads a pool's replacement builds
 * out instead of letting them all land in one pass.
 *
 * <p>A pool's tunnels are built in a batch, so they expire in a batch, so their
 * replacements are built in a batch, and the pool stays phase-locked for its whole
 * life. Measured on a live router over 2h on 2026-12-08: one client pool held 10
 * tunnels and reported 7 of them expiring at once ({@code Safe: 3 * Expiring: 7})
 * against the 3 an even spread gives with a 3-minute window on a 10-minute
 * lifetime; its healthy count changed 110 times in those two hours and 947
 * replacement rounds ran. The tunnels were not dying - the pool's service was
 * collapsing in waves, and every wave bought builds against a dispatch budget that
 * was already short.
 *
 * <p>These pins hold the jitter inside its range, stable per tunnel, and wide
 * enough to break a batch of expiries that sit seconds apart - the case a plain
 * modulo would leave untouched.
 *
 * @since 0.9.72+
 */
public class TunnelPoolLeadJitterTest {

    /**
     * <p>Holds no state - the rule under test is a static of {@link TunnelPool} and
     * every input is an argument.
     */
    public TunnelPoolLeadJitterTest() {}

    /** <p>Ten tunnels built in one pass, expiring one second apart. */
    private static final long BATCH_START = 1_764_000_000_000L;

    /** <p>The jitter is always inside [0, the documented maximum). */
    @Test
    public void jitterStaysInsideItsRange() {
        for (long expiry = BATCH_START; expiry < BATCH_START + 100_000L; expiry += 7_777L) {
            long jitter = TunnelPool.replacementLeadJitterMs(expiry);
            assertTrue("jitter " + jitter + " is negative for expiry " + expiry, jitter >= 0);
            assertTrue("jitter " + jitter + " exceeds the maximum for expiry " + expiry,
                       jitter < TunnelPool.REPLACEMENT_LEAD_JITTER_MS);
        }
    }

    /**
     * <p>One tunnel keeps one lead time. A value that moved between sweeps would flip
     * the classification back and forth and buy extra replacement builds, which is
     * the opposite of what the jitter is for.
     */
    @Test
    public void jitterIsStableForOneTunnel() {
        long expiry = BATCH_START + 9 * 1000L;
        long first = TunnelPool.replacementLeadJitterMs(expiry);
        for (int i = 0; i < 100; i++) {
            assertEquals("the same expiry must keep its lead time", first,
                         TunnelPool.replacementLeadJitterMs(expiry));
        }
    }

    /**
     * <p>The case the jitter exists for: a batch of tunnels expiring seconds apart
     * must not all be handed the same window, or the pool replaces the whole batch
     * in one pass exactly as it does today.
     */
    @Test
    public void batchedExpiriesGetDifferentLeadTimes() {
        Set<Long> leads = new HashSet<>();
        long min = Long.MAX_VALUE;
        long max = Long.MIN_VALUE;
        for (int i = 0; i < 10; i++) {
            long jitter = TunnelPool.replacementLeadJitterMs(BATCH_START + i * 1000L);
            leads.add(Long.valueOf(jitter));
            min = Math.min(min, jitter);
            max = Math.max(max, jitter);
        }
        assertTrue("only " + leads.size() + " of 10 batched tunnels got their own lead time",
                   leads.size() >= 8);
        long spread = max - min;
        assertTrue("spread " + spread + "ms is too narrow to break a 3-minute window",
                   spread > TunnelPool.REPLACEMENT_LEAD_JITTER_MS / 2);
    }

    /**
     * <p>The jitter only ever classifies a tunnel as expiring <em>earlier</em>: a
     * tunnel that counts as safe with its own window also counts as safe against
     * the pool's window, so no tunnel can lose the replacement it would otherwise
     * have had building against it.
     */
    @Test
    public void leadTimeOnlyEverStartsAReplacementEarlier() {
        long threshold = BATCH_START + TunnelPool.PRE_BUILD_WINDOW_MS;
        for (long expiry = BATCH_START; expiry < BATCH_START + 20 * 60 * 1000L; expiry += 13_000L) {
            long own = threshold + TunnelPool.replacementLeadJitterMs(expiry);
            if (expiry > own) {
                assertTrue("a tunnel safe on its own window must be safe on the pool's",
                           expiry > threshold);
            }
        }
    }

    /**
     * <p>The extra lead time is bounded so a pool cannot spend its whole lifetime in
     * build mode: the widened window stays under the pool's own pre-build cap.
     */
    @Test
    public void widenedWindowStaysUnderThePreBuildCap() {
        long maxWindow = TunnelPool.PRE_BUILD_WINDOW_MS + TunnelPool.REPLACEMENT_LEAD_JITTER_MS;
        assertTrue("base plus jitter (" + maxWindow + "ms) must stay under the cap " +
                   TunnelPool.MAX_PRE_BUILD_WINDOW_MS + "ms",
                   maxWindow <= TunnelPool.MAX_PRE_BUILD_WINDOW_MS);
    }

    /** <p>Absurd timestamps are still inside the range and never throw. */
    @Test
    public void extremeTimestampsStayInRange() {
        long[] extremes = {0L, -1L, Long.MAX_VALUE, Long.MIN_VALUE, Long.MAX_VALUE / 2};
        for (long expiry : extremes) {
            long jitter = TunnelPool.replacementLeadJitterMs(expiry);
            assertTrue("jitter " + jitter + " out of range for " + expiry,
                       jitter >= 0 && jitter < TunnelPool.REPLACEMENT_LEAD_JITTER_MS);
        }
    }
}
