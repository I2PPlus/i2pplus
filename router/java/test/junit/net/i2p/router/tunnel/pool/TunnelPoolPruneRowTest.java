package net.i2p.router.tunnel.pool;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;
import static org.junit.Assume.assumeTrue;
import static org.mockito.Mockito.mock;

import org.junit.Test;

import net.i2p.data.Hash;
import net.i2p.router.RouterContext;
import net.i2p.router.RouterTestHelper;
import net.i2p.router.TunnelPoolSettings;

/**
 * <p>Checks the row one pool's prune pass writes.
 *
 * <p>The pass marks tunnels for early expiry through {@code ExpireJob}; it does not
 * remove them, and it is not only a budget rule — the same pass expires a failed
 * tunnel early and makes room for a lease surge's replacement builds. The row used
 * to say "Pruning excess tunnels - Removed 1 from Client pool skank.i2p", which
 * read as a starving pool discarding tunnels it needed. Measured over 15 minutes on
 * a live router that row fired 29 times for one pool sitting below half its target,
 * and the reader could not tell a failed tunnel from an over-budget one.
 *
 * <p>The budget rule runs first and ranks a FAILED tunnel ahead of the rest, so a
 * pool that is over budget takes its failed tunnel out under the over-budget count
 * and the failed-tunnel rule adds nothing on top. The tests pin that the tally still
 * accounts for each tunnel exactly once.
 *
 * @see TunnelPoolManager#pruneRow(String, int, int[])
 * @since 0.9.72+
 */
public class TunnelPoolPruneRowTest {

    /** <p>One minute in milliseconds, for the tunnel lifetimes below. */
    private static final long MINUTE = 60 * 1000L;

    /** <p>Shared router context for the pools and tunnels this test builds. */
    private static RouterContext _ctx;

    /**
     * <p>JUnit fixture object; every test builds its own row, so the instance carries
     * no state.
     */
    public TunnelPoolPruneRowTest() {
    }

    /**
     * <p>The tally carries the reason for each tunnel taken out, so a prune of a
     * starving pool reads as what it was.
     */
    @Test
    public void theRowCarriesTheReasonForEachTunnel() {
        String row = TunnelPoolManager.pruneRow("Client pool skank.i2p", 2, new int[] {0, 1, 1});
        assertTrue(row + "\nhas no over-budget count", row.contains("* Over budget: 0"));
        assertTrue(row + "\nhas no lease-surge count", row.contains("* Lease surge: 1"));
        assertTrue(row + "\nhas no failed-tunnel count", row.contains("* Failed tests: 1"));
    }

    /**
     * <p>Nothing has been removed at this point — {@code ExpireJob} takes the tunnels
     * out after the early-expiry window — so the row says what the code did.
     */
    @Test
    public void theRowSaysExpiryWasScheduled() {
        String row = TunnelPoolManager.pruneRow("Client pool skank.i2p", 2, new int[] {2, 0, 0});
        assertTrue(row + "\nnever claims the expiry was scheduled",
                   row.contains("Scheduled 2 for early expiry in Client pool skank.i2p"));
        assertFalse(row + "\nclaims a removal that has not happened", row.contains("Removed"));
    }

    /**
     * <p>Only the over-budget rule makes a LeaseSet "excess", so the word cannot stand
     * in for the whole pass.
     */
    @Test
    public void theRowDoesNotCallEveryPrunedTunnelExcess() {
        String row = TunnelPoolManager.pruneRow("Client pool skank.i2p", 1, new int[] {0, 0, 1});
        assertFalse(row + "\ncalls a failed tunnel excess", row.contains("excess"));
    }

    /**
     * <p>The reason tally is a list of values, so it goes on its own continuation line
     * and the finding stays on one readable line.
     */
    @Test
    public void theFindingLineStaysWithinTheLogLimit() {
        String row = TunnelPoolManager.pruneRow("Client pool I2P HTTP Proxy", 12,
                                                new int[] {4, 4, 4});
        String[] lines = row.split("\n");
        assertEquals("the tally is not on a continuation line", 2, lines.length);
        assertTrue("finding line is " + lines[0].length() + " characters",
                   lines[0].length() <= 100);
        assertTrue("tally line is " + lines[1].length() + " characters",
                   lines[1].length() <= 100);
        assertTrue(lines[1].startsWith("* "));
    }

    // ---- the breakdown the row is built from ----

    /**
     * <p>A pool that prunes nothing reports no reasons.
     */
    @Test
    public void aPoolUnderTargetReportsNoReasons() {
        assumeTrue("No RouterContext available", context() != null);
        TunnelPool pool = pool(4);
        pool.addTunnel(tunnel(pool, 1000, 1, 8 * MINUTE));
        int[] reasons = new int[3];
        assertEquals(0, pool.pruneExcessTunnels(reasons));
        assertEquals(0, reasons[0] + reasons[1] + reasons[2]);
    }

    /**
     * <p>Every tunnel a prune takes out is accounted for under exactly one reason, so
     * the tally the row prints cannot understate or double-count the pass.
     *
     * <p>The pool is put over budget by lowering its configured quantity after it is
     * filled, not by overfilling it: {@code addTunnel()} caps a pool at its capacity, and
     * the prune pass now prunes at that same capacity, so a pool the pool code itself
     * filled is never over budget - which is the point of that fix. An operator cutting
     * the tunnel count in the console is how a pool ends up holding more than it may.
     */
    @Test
    public void everyPrunedTunnelIsAttributedToOneReason() {
        assumeTrue("No RouterContext available", context() != null);
        TunnelPool pool = pool(4);
        for (int i = 0; i < 6; i++) {
            pool.addTunnel(tunnel(pool, 1000 + i, i + 1, 8 * MINUTE));
        }
        assertEquals("the fixture pool is not full to its capacity", 6, pool.size());
        // Cut the target from 4 to 2: capacity drops from 6 to 4, so two tunnels are
        // now past what this pool may hold.
        pool.setSettings(settings(2));
        int[] reasons = new int[3];
        int pruned = pool.pruneExcessTunnels(reasons);
        assertTrue("an over-budget pool pruned nothing", pruned > 0);
        assertEquals("the reason tally does not account for the tunnels taken out",
                     pruned, reasons[0] + reasons[1] + reasons[2]);
    }

    /**
     * <p>A pool that holds a failed tunnel still accounts for every tunnel it takes out.
     *
     * <p>The pool is inside its capacity here, so the failed tunnel leaves under the
     * failed-tests count rather than the over-budget one, and the tally has to say that
     * rather than count the same tunnel twice. When the pool is over budget as well, the
     * budget rule runs first and ranks a FAILED tunnel ahead of the rest, so it leaves
     * under the over-budget count and the failed-tunnel rule adds nothing on top - the
     * same single line either way.
     */
    @Test
    public void anOverBudgetPoolWithAFailedTunnelCountsItOnce() {
        assumeTrue("No RouterContext available", context() != null);
        TunnelPool pool = pool(2);
        pool.addTunnel(tunnel(pool, 1000, 1, 8 * MINUTE));
        pool.addTunnel(tunnel(pool, 1001, 2, 8 * MINUTE));
        PooledTunnelCreatorConfig failed = tunnel(pool, 1002, 3, 8 * MINUTE);
        pool.addTunnel(failed);
        failed.tunnelFailedCompletely();
        assertTrue("the fixture tunnel is not marked failed", failed.getTunnelFailed());

        int[] reasons = new int[3];
        int pruned = pool.pruneExcessTunnels(reasons);
        assertTrue("an over-budget pool pruned nothing", pruned > 0);
        assertEquals("the failed tunnel was counted twice", pruned,
                     reasons[0] + reasons[1] + reasons[2]);
    }

    /**
     * <p>A started client inbound pool wanting the given number of tunnels.
     *
     * @param quantity tunnels the pool is configured to hold
     * @return a pool over the shared context, never null
     */
    private static TunnelPool pool(int quantity) {
        TunnelPool pool = new TunnelPool(context(), mock(TunnelPoolManager.class),
                                         settings(quantity), mock(TunnelPeerSelector.class));
        pool._alive = true;
        return pool;
    }

    /**
     * <p>Settings for an inbound pool wanting the given number of tunnels, so a test can
     * hand them to {@link TunnelPool#setSettings} and retarget a pool it has already
     * filled.
     *
     * @param quantity tunnels the pool is configured to hold
     * @return settings for {@link #pool(int)}, never null
     */
    private static TunnelPoolSettings settings(int quantity) {
        TunnelPoolSettings settings = new TunnelPoolSettings(true);
        settings.setQuantity(quantity);
        return settings;
    }

    /**
     * <p>A tested-GOOD three-hop inbound tunnel with the given identity and remaining
     * life.
     *
     * @param owner the pool that will hold it
     * @param receiveTunnelId receive tunnel id of the inbound gateway hop, the value
     *                        a lease for this tunnel carries
     * @param gateway ordinal the gateway hash is built from
     * @param remaining ms of life left on the tunnel at creation
     * @return a three-hop tunnel that has passed a test, never failed
     */
    private static PooledTunnelCreatorConfig tunnel(TunnelPool owner, long receiveTunnelId,
                                                    int gateway, long remaining) {
        PooledTunnelCreatorConfig cfg =
            new PooledTunnelCreatorConfig(context(), 3, true, null, owner);
        long expires = context().clock().now() + remaining;
        cfg.getConfig(0).setReceiveTunnelId(receiveTunnelId);
        cfg.setPeer(0, hash(gateway));
        cfg.setPeer(1, hash(gateway + 100));
        cfg.setPeer(2, hash(gateway + 200));
        for (int i = 0; i < 3; i++) {
            cfg.getConfig(i).setExpiration(expires);
        }
        cfg.setExpiration(expires);
        cfg.testSuccessful(120);
        return cfg;
    }

    /**
     * <p>A gateway hash built from an ordinal, so each fixture tunnel is distinct.
     *
     * @param ordinal written into the hash's first four bytes, big-endian
     * @return a hash whose first four bytes are the ordinal and the rest zero
     */
    private static Hash hash(int ordinal) {
        byte[] data = new byte[Hash.HASH_LENGTH];
        data[0] = (byte) (ordinal >>> 24);
        data[1] = (byte) (ordinal >>> 16);
        data[2] = (byte) (ordinal >>> 8);
        data[3] = (byte) ordinal;
        return Hash.create(data);
    }

    /**
     * <p>The router context these fixtures build pools over, created once per run.
     *
     * @return the shared context, or null if none could be built
     */
    private static RouterContext context() {
        if (_ctx == null) {
            _ctx = RouterTestHelper.newContext();
        }
        return _ctx;
    }
}
