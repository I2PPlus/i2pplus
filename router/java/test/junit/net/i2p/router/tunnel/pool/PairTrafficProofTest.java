package net.i2p.router.tunnel.pool;

import static org.junit.Assert.*;
import static org.mockito.Mockito.*;

import java.lang.reflect.Field;
import java.util.List;

import org.junit.Assume;
import org.junit.BeforeClass;
import org.junit.Test;

import net.i2p.router.RouterContext;
import net.i2p.router.RouterTestHelper;
import net.i2p.router.TunnelInfo;
import net.i2p.router.TunnelPoolSettings;
import net.i2p.router.tunnel.TunnelCreatorConfig;

/**
 * <p>Tests that one direction of a client destination proves the other.  An
 * outbound tunnel's own real-traffic stamp moves only when a guaranteed message
 * comes back ACKed, so a bulk streaming transfer leaves it stale while the
 * inbound half of the same destination delivers megabytes a second — and a
 * working tunnel mid-transfer was condemned on test failures whose reply leg
 * belonged to a different tunnel.  The pair's clocks are therefore read
 * together: the newer of the two is the proof, it refills the exemption budget
 * once per advance, and the log says which leg supplied it.
 *
 * @since 0.9.72+
 */
public class PairTrafficProofTest {

    /**
     * <p>Runs the pair-attribution cases. The proof and the exemption budget are decided
     * from their inputs, and the pools a tally test needs are built per test.
     */
    public PairTrafficProofTest() {}

    /** <p>Shared live context for the real pools the tally tests need. */
    private static RouterContext _ctx;

    /**
     * <p>Build the context once for the whole class.
     */
    @BeforeClass
    public static void setUp() {
        _ctx = RouterTestHelper.newContext();
    }

    /**
     * <p>Real pool over a real context; manager and peer selector are mocks.
     *
     * @param isInbound true to build a client inbound pool, false for an
     *                  outbound one
     * @return a live {@link TunnelPool} with an empty tunnel list
     */
    private static TunnelPool createPool(boolean isInbound) {
        TunnelPoolManager mgr = mock(TunnelPoolManager.class);
        TunnelPeerSelector sel = mock(TunnelPeerSelector.class);
        return new TunnelPool(_ctx, mgr, new TunnelPoolSettings(isInbound), sel);
    }

    /**
     * <p>Inject a tunnel into the pool's private list, bypassing build side effects.
     *
     * @param pool the pool to seed
     * @param cfg the config appended as if it had just been built
     * @throws Exception if the pool's private {@code _tunnels} field is gone or
     *                   reflection is not allowed to open it
     */
    private static void injectTunnel(TunnelPool pool, TunnelCreatorConfig cfg) throws Exception {
        Field field = TunnelPool.class.getDeclaredField("_tunnels");
        field.setAccessible(true);
        @SuppressWarnings("unchecked")
        List<TunnelInfo> tunnels = (List<TunnelInfo>) field.get(pool);
        tunnels.add(cfg);
    }

    /**
     * <p>A pooled config in the given direction.
     *
     * @param isInbound true for a client inbound tunnel, false for an outbound one
     * @param pool the owning pool, used for the parent-tunnel lookups the config
     *             does when the pool visits it
     * @return a config whose real-traffic marker is still unset
     * @throws Exception not expected; the constructor used here throws nothing checked
     */
    private static PooledTunnelCreatorConfig config(boolean isInbound, TunnelPool pool) throws Exception {
        return new PooledTunnelCreatorConfig(_ctx, 3, isInbound, null, pool);
    }

    /**
     * <p>Set the real-traffic marker to a chosen wall-clock time.  It is private
     * and normally stamped with the current time, and the pairing decisions
     * under test are all about the gap between two stamps.
     *
     * @param cfg the config to stamp
     * @param ms the wall-clock time to install, in ms
     * @throws Exception if the marker field is gone or reflection is refused
     */
    private static void stampTraffic(TunnelCreatorConfig cfg, long ms) throws Exception {
        Field field = TunnelCreatorConfig.class.getDeclaredField("_lastRealTraffic");
        field.setAccessible(true);
        field.setLong(cfg, ms);
    }

    /**
     * <p>A pool with no tunnels has no proof, so pairing adds nothing to a tunnel
     * that has never carried data itself.
     *
     * @throws Exception not expected; the body only builds a pool
     */
    @Test
    public void testEmptyPoolHasNoProof() throws Exception {
        Assume.assumeTrue("No RouterContext available", _ctx != null);
        assertEquals(0, createPool(false).getNewestRealTraffic());
    }

    /**
     * <p>The pool reports the newest marker among its tunnels, and a tunnel that
     * never carried data contributes nothing to it.
     *
     * @throws Exception if the tunnel list or the marker cannot be injected
     */
    @Test
    public void testPoolReportsNewestRealTraffic() throws Exception {
        Assume.assumeTrue("No RouterContext available", _ctx != null);
        TunnelPool pool = createPool(true);
        long now = System.currentTimeMillis();
        injectTunnel(pool, config(true, pool));
        PooledTunnelCreatorConfig older = config(true, pool);
        stampTraffic(older, now - 60000);
        injectTunnel(pool, older);
        PooledTunnelCreatorConfig newer = config(true, pool);
        stampTraffic(newer, now - 5000);
        injectTunnel(pool, newer);
        PooledTunnelCreatorConfig never = config(true, pool);
        injectTunnel(pool, never);
        assertEquals("newest marker wins", now - 5000, pool.getNewestRealTraffic());
    }

    /**
     * <p>The proof clock is the newer of the two legs, and a leg that never
     * carried data reports nothing.
     */
    @Test
    public void testProofClockTakesTheNewerLeg() {
        long own = 1_700_000_000_000L;
        long pair = own + 1000;
        assertEquals(pair, TestJob.proofClockMs(own, pair));
        assertEquals(own, TestJob.proofClockMs(own, own - 1000));
        assertEquals(pair, TestJob.proofClockMs(0, pair));
        assertEquals(own, TestJob.proofClockMs(own, 0));
        assertEquals(0, TestJob.proofClockMs(0, 0));
    }

    /**
     * <p>The measured defect: an outbound tunnel whose own stamp is half an hour
     * old, mid-transfer through its pair, is stale on its own counters and
     * recent on the pair's.  The pairing is what keeps it in service.
     */
    @Test
    public void testStaleOwnStampIsRescuedByAFreshPair() {
        long now = System.currentTimeMillis();
        long staleOwn = now - (30 * 60 * 1000L);
        long freshPair = now - 5000;
        assertFalse("own leg alone is stale", TestJob.isRecentDataTransfer(staleOwn, now));
        assertTrue("the pair is the proof",
                   TestJob.isRecentDataTransfer(TestJob.proofClockMs(staleOwn, freshPair), now));
    }

    /**
     * <p>A pair that has gone quiet grants nothing: the shield ends when the
     * traffic ends, so a broken tunnel cannot coast on a transfer that stopped.
     */
    @Test
    public void testQuietPairGrantsNothing() {
        long now = System.currentTimeMillis();
        long staleOwn = now - (30 * 60 * 1000L);
        long stalePair = now - (20 * 60 * 1000L);
        assertFalse(TestJob.isRecentDataTransfer(TestJob.proofClockMs(staleOwn, stalePair), now));
    }

    /**
     * <p>Only a strictly newer pair stamp counts as the source, so a tunnel that
     * proved itself is never reported as shielded by its partner.
     */
    @Test
    public void testProofSourceNamesThePairedLeg() {
        assertTrue(TestJob.proofFromPair(1000, 1001));
        assertFalse(TestJob.proofFromPair(1001, 1000));
        assertFalse("equal stamps are the tunnel's own proof", TestJob.proofFromPair(1000, 1000));
        assertFalse(TestJob.proofFromPair(0, 0));
        assertEquals("", TestJob.proofSourceSegment(false));
        assertEquals("\n* Proof: Paired leg", TestJob.proofSourceSegment(true));
    }

    /**
     * <p>The proof row is its own continuation row rather than a tail on the value
     * rows, which are already at the house limit once the tunnel description is
     * in them.
     */
    @Test
    public void testProofRowKeepsTheEntryWithinLimits() {
        String entry = TestJob.keepDataCarryingLine(
                "Outbound Client tunnel [I2P HTTP Proxy / nm5nyqfc]", 1024, 3, 3, 5000) +
                TestJob.proofSourceSegment(true);
        for (String line : entry.split("\n")) {
            assertTrue("line over 100 chars (" + line.length() + "): " + line, line.length() <= 100);
        }
        assertTrue(entry.contains("Proof: Paired leg"));
    }

    /**
     * <p>One advance in the pair's clock buys one refill of the exemption budget,
     * and the same stamp cannot buy a second.  Without a refill the single
     * exemption is spent on the first shielded failure and the tunnel is
     * condemned by the next three, which is what dropped a tunnel that was
     * mid-transfer.
     *
     * @throws Exception not expected; the body only builds a config
     */
    @Test
    public void testPairRefillGrantsOneExemptionPerAdvance() throws Exception {
        Assume.assumeTrue("No RouterContext available", _ctx != null);
        TunnelPool pool = createPool(false);
        PooledTunnelCreatorConfig cfg = config(false, pool);
        long stamp = System.currentTimeMillis();
        cfg.incrementRecentTestExemptions();
        assertEquals(1, cfg.getRecentTestExemptions());

        assertTrue("fresh pair traffic refills", cfg.refillExemptionsFromPairTraffic(stamp));
        assertEquals(0, cfg.getRecentTestExemptions());

        cfg.incrementRecentTestExemptions();
        assertFalse("the same pair stamp is already credited",
                    cfg.refillExemptionsFromPairTraffic(stamp));
        assertEquals(1, cfg.getRecentTestExemptions());

        assertTrue("newer pair traffic refills again",
                   cfg.refillExemptionsFromPairTraffic(stamp + 1000));
        assertEquals(0, cfg.getRecentTestExemptions());
    }

    /**
     * <p>The tunnel's own traffic is the stronger proof and consumes the pair
     * evidence of the same instant, so a pair stamp no newer than it cannot buy
     * a second refill a moment later.
     *
     * @throws Exception not expected; the body only builds a config
     */
    @Test
    public void testOwnTrafficConsumesAnOlderPairStamp() throws Exception {
        Assume.assumeTrue("No RouterContext available", _ctx != null);
        TunnelPool pool = createPool(false);
        PooledTunnelCreatorConfig cfg = config(false, pool);
        cfg.incrementRecentTestExemptions();
        cfg.recordRealTraffic();
        long own = cfg.getLastRealTraffic();
        assertTrue(own > 0);
        assertEquals("own traffic refilled the budget", 0, cfg.getRecentTestExemptions());
        assertFalse(cfg.refillExemptionsFromPairTraffic(own - 1));
        assertTrue(cfg.refillExemptionsFromPairTraffic(own + 5000));
    }

    /**
     * <p>No pair pool, and a pool that never carried data, both report 0 and
     * refill nothing.
     *
     * @throws Exception not expected; the body only builds a config
     */
    @Test
    public void testNoPairStampRefillsNothing() throws Exception {
        Assume.assumeTrue("No RouterContext available", _ctx != null);
        TunnelPool pool = createPool(false);
        PooledTunnelCreatorConfig cfg = config(false, pool);
        cfg.incrementRecentTestExemptions();
        cfg.incrementRecentTestExemptions();
        assertFalse(cfg.refillExemptionsFromPairTraffic(0));
        assertFalse(cfg.refillExemptionsFromPairTraffic(-5));
        assertEquals(2, cfg.getRecentTestExemptions());
        assertEquals(0, cfg.getLastPairRefill());
    }
}
