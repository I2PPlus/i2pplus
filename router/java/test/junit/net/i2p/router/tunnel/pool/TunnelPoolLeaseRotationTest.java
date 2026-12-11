package net.i2p.router.tunnel.pool;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertTrue;
import static org.junit.Assume.assumeTrue;
import static org.mockito.Mockito.mock;

import org.junit.BeforeClass;
import org.junit.Test;

import net.i2p.data.DatabaseEntry;
import net.i2p.data.Hash;
import net.i2p.data.LeaseSet;
import net.i2p.router.RouterContext;
import net.i2p.router.RouterTestHelper;
import net.i2p.router.TunnelPoolSettings;

/**
 * <p>Tests when a pool rotates its oldest LeaseSet lease for propagation.
 *
 * <p>Rotation exists to make the wire copy differ from the last one published, so
 * the floodfills see a new entry and re-flood it. That is only needed when the
 * assembled set is a byte-for-byte repeat — the same tunnels yielding the same
 * earliest lease end. The rule used to be "earliest is at or before the previous
 * publication's", which also fired when the set had already changed to a shorter
 * earliest lease; the copy was new already, and the lease rotation spent was the
 * shortest one in the set. Measured over 37 minutes before the affordability guard:
 * 43 rotations manufactured 41 of the 56 "not enough leases" warnings.
 *
 * <p>Rotation also had to spend the right lease. The pool's lease set is ordered
 * newest-first, and the rotation took {@code first()} — the longest-dated lease —
 * while the date a floodfill compares is the shortest one:
 * {@code KademliaNetworkDatabaseFacade.isNewer()} reads
 * {@code LeaseSet.getEarliestLeaseDate()} for a legacy LeaseSet. Dropping the long
 * lease left that date exactly where it was, the copy was refused as not newer,
 * and the pool lost its freshest tunnel for nothing.
 *
 * <p>Rotation only applies to a legacy LeaseSet at all. A floodfill compares the
 * publish stamp when both copies are LS2, and every destination this router
 * publishes is an LS2, so the rotation was moving a date nobody reads while
 * removing a working tunnel from the pool.
 *
 * @see TunnelPool#shouldRotateLease(long, long, boolean)
 * @see TunnelPool#rotatesLeasesForPropagation(int)
 * @since 0.9.72+
 */
public class TunnelPoolLeaseRotationTest {

    /**
     * <p>JUnit fixture object; every test builds its own pool, so the instance
     * carries no state.
     */
    public TunnelPoolLeaseRotationTest() {
    }

    /** <p>Shared router context for the pools and tunnels this test builds. */
    private static RouterContext _ctx;

    /** <p>One minute in milliseconds, for the lifetimes below. */
    private static final long MINUTE = 60 * 1000L;

    /**
     * <p>Builds the router context every test in this class reads.
     */
    @BeforeClass
    public static void setUp() {
        _ctx = RouterTestHelper.newContext();
    }

    /**
     * <p>A started client inbound pool wanting the given number of tunnels.
     *
     * <p>{@code _alive} is set directly rather than through {@code startup()},
     * which also publishes an initial LeaseSet and creates rate stats.
     *
     * @param quantity tunnels the pool is configured to hold, its LeaseSet target
     * @return a pool over the shared context, never null
     */
    private static TunnelPool pool(int quantity) {
        return pool(quantity, DatabaseEntry.KEY_TYPE_LEASESET);
    }

    /**
     * <p>A started client inbound pool wanting the given number of tunnels and
     * publishing its LeaseSet in the given wire format.
     *
     * @param quantity tunnels the pool is configured to hold, its LeaseSet target
     * @param leaseSetType the format the client publishes, a {@link DatabaseEntry}
     *                     key type
     * @return a pool over the shared context, never null
     */
    private static TunnelPool pool(int quantity, int leaseSetType) {
        assumeTrue("No RouterContext available", _ctx != null);
        TunnelPoolSettings settings = new TunnelPoolSettings(true);
        settings.setQuantity(quantity);
        settings.setLeaseSetType(leaseSetType);
        TunnelPool pool = new TunnelPool(_ctx, mock(TunnelPoolManager.class), settings,
                                         mock(TunnelPeerSelector.class));
        pool._alive = true;
        return pool;
    }

    /**
     * <p>A tested-GOOD three-hop inbound tunnel with the given identity and remaining
     * life, every hop carrying the expiration the way
     * {@code TunnelPool.createConfig()} sets it.
     *
     * @param owner the pool that will hold it
     * @param receiveTunnelId receive tunnel id of the inbound gateway hop, the
     *                        value a lease for this tunnel carries
     * @param gateway ordinal the gateway hash is built from
     * @param remaining ms of life left on the tunnel at creation
     * @return a three-hop tunnel that has passed a test, never failed
     */
    private static PooledTunnelCreatorConfig tunnel(TunnelPool owner, long receiveTunnelId,
                                                    int gateway, long remaining) {
        PooledTunnelCreatorConfig cfg =
            new PooledTunnelCreatorConfig(_ctx, 3, true, null, owner);
        long expires = _ctx.clock().now() + remaining;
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

    // ---- the decision ----

    /**
     * <p>A stable tunnel set — the same earliest lease end as the last publication —
     * rotates, which is the case rotation was written for.
     *
     * <p>Without it a healthy pool republishes a byte-identical LeaseSet every
     * pass, the floodfills never see a new entry, and the destination slowly fades
     * out of the network.
     */
    @Test
    public void aRepeatOfThePreviousPublicationRotates() {
        long last = _ctx.clock().now() + 5 * MINUTE;
        assertTrue("a byte-identical LeaseSet was not re-flooded",
                   TunnelPool.shouldRotateLease(last, last, true));
    }

    /**
     * <p>A set whose earliest lease is shorter than the last publication's does not
     * rotate — the copy is already new, and the lease rotation would spend the
     * shortest lease the set has.
     *
     * <p>This is the regression: a re-mint that widened the eligibility floor to
     * advertise a near-expiry tunnel had that same tunnel rotated straight back
     * out, and a pool that had just been told to publish what it holds published
     * one lease fewer than it was holding.
     */
    @Test
    public void aShorterEarliestLeaseDoesNotRotate() {
        long last = _ctx.clock().now() + 7 * MINUTE;
        assertFalse("a changed LeaseSet paid for a rotation it did not need",
                    TunnelPool.shouldRotateLease(last - MINUTE, last, true));
    }

    /**
     * <p>A set whose earliest lease is longer than the last publication's does not
     * rotate either — a fresher lease is a different copy like a shorter one is.
     */
    @Test
    public void aLongerEarliestLeaseDoesNotRotate() {
        long last = _ctx.clock().now() + 5 * MINUTE;
        assertFalse(TunnelPool.shouldRotateLease(last + MINUTE, last, true));
    }

    /**
     * <p>Nothing rotates before anything has been published, so the first LeaseSet
     * keeps every lease it can assemble.
     */
    @Test
    public void theFirstPublicationNeverRotates() {
        long earliest = _ctx.clock().now() + 5 * MINUTE;
        assertFalse(TunnelPool.shouldRotateLease(earliest, 0, true));
        assertFalse("a rotated-out marker left over from another pool must not rotate us",
                    TunnelPool.shouldRotateLease(earliest, -1, true));
    }

    /**
     * <p>A pool that has never published GOOD tunnels does not rotate — it has no
     * previous publication to distinguish itself from, and rotation spends a lease
     * the thin set cannot afford.
     */
    @Test
    public void aPoolThatNeverPublishedGoodTunnelsDoesNotRotate() {
        long earliest = _ctx.clock().now() + 5 * MINUTE;
        assertFalse(TunnelPool.shouldRotateLease(earliest, earliest, false));
    }

    /**
     * <p>A lease with no usable end date cannot be the rotation marker.
     */
    @Test
    public void anUnusableEarliestLeaseDoesNotRotate() {
        assertFalse(TunnelPool.shouldRotateLease(0, 0, true));
        assertFalse(TunnelPool.shouldRotateLease(-1, -1, true));
    }

    // ---- the behaviour that follows from it ----

    /**
     * <p>A pool that has already published keeps a near-expiry lease a widened mint
     * added, instead of rotating it straight back out.
     *
     * <p>The normal mint advertises only the healthy tunnel and records that
     * lease as the previous publication's earliest. The emergency mint then leads
     * with a shorter lease, so the copy is already new and the rotation rule must
     * leave it alone — otherwise the widening buys nothing on a pool that has
     * published before, which is every pool in a running router.
     */
    @Test
    public void aPublishedPoolKeepsTheLeaseAWidenedMintAdded() {
        TunnelPool pool = pool(2);
        pool.addTunnel(tunnel(pool, 1000, 1, 8 * MINUTE));
        pool.addTunnel(tunnel(pool, 1001, 2, 2 * MINUTE));

        LeaseSet normal = pool.getInboundTunnelsAsLeaseSet();
        assertNotNull(normal);
        assertEquals("the normal mint advertised a tunnel inside its floor",
                     1, normal.getLeaseCount());

        LeaseSet wide =
            pool.getInboundTunnelsAsLeaseSet(TunnelPool.EMERGENCY_LEASE_MIN_REMAINING_MS);
        assertNotNull(wide);
        assertEquals("the widened lease was rotated straight back out",
                     2, wide.getLeaseCount());
    }

    /**
     * <p>A stable pool still rotates on a later mint, and the copy it publishes is
     * newer by the test a floodfill applies, so the propagation the rule exists
     * for actually happens.
     *
     * <p>Two mints of the same tunnel set lead with the same earliest lease end,
     * and {@code KademliaNetworkDatabaseFacade.isNewer()} compares exactly that
     * date for a legacy LeaseSet: equal means the copy is refused and the
     * destination fades out of the network. The rotation has to lift the earliest
     * date, which means dropping the shortest-dated lease.
     *
     * <p>Both mints use the widened floor because the normal path answers from the
     * cached LeaseSet, and a cached copy is never re-assembled and never rotated.
     */
    @Test
    public void aStablePoolStillRotatesOnTheSecondMint() {
        TunnelPool pool = pool(2);
        pool.addTunnel(tunnel(pool, 1000, 1, 8 * MINUTE));
        pool.addTunnel(tunnel(pool, 1001, 2, 9 * MINUTE));

        LeaseSet first =
            pool.getInboundTunnelsAsLeaseSet(TunnelPool.EMERGENCY_LEASE_MIN_REMAINING_MS);
        assertNotNull(first);
        assertEquals(2, first.getLeaseCount());

        LeaseSet second =
            pool.getInboundTunnelsAsLeaseSet(TunnelPool.EMERGENCY_LEASE_MIN_REMAINING_MS);
        assertNotNull(second);
        assertEquals("the second mint of a stable set did not rotate for propagation",
                     1, second.getLeaseCount());
        assertEquals("the rotation spent the wrong lease — the pool lost its freshest " +
                     "tunnel and the copy's earliest date did not move",
                     1001L, second.getLease(0).getTunnelId().getTunnelId());
        assertTrue("the floodfill would refuse the second copy as not newer — earliest " +
                   first.getEarliestLeaseDate() + ", second " + second.getEarliestLeaseDate(),
                   second.getEarliestLeaseDate() > first.getEarliestLeaseDate());
    }

    // ---- the wire-format gate ----

    /**
     * <p>Only a legacy LeaseSet is made new by dropping a lease.
     *
     * <p>{@code KademliaNetworkDatabaseFacade.isNewer()} compares the publish stamp
     * when both copies are LS2, and the client stamps every publication at least a
     * second past the previous one, so an LS2 destination is re-flooded with its
     * lease dates untouched. Every destination this router publishes is an LS2 —
     * {@code RequestLeaseSetMessageHandler} defaults to that format and overrides a
     * client that asks for the legacy one — so the ungated rotation was spending a
     * healthy tunnel on every republish of every pool.
     */
    @Test
    public void onlyALegacyLeaseSetIsMadeNewByDroppingALease() {
        assertTrue("a legacy LeaseSet stopped being re-flooded",
                   TunnelPool.rotatesLeasesForPropagation(DatabaseEntry.KEY_TYPE_LEASESET));
        assertFalse("an LS2 pool paid for a rotation no floodfill could see",
                    TunnelPool.rotatesLeasesForPropagation(DatabaseEntry.KEY_TYPE_LS2));
        assertFalse("an encrypted LS2 pool rotated",
                    TunnelPool.rotatesLeasesForPropagation(
                            DatabaseEntry.KEY_TYPE_ENCRYPTED_LS2));
        assertFalse("a meta LS2 pool rotated",
                    TunnelPool.rotatesLeasesForPropagation(DatabaseEntry.KEY_TYPE_META_LS2));
    }

    /**
     * <p>A pool publishing an LS2 keeps both leases on a second mint of the same
     * tunnel set. The copy is new to the floodfills by its publish stamp, so the
     * pool has nothing to buy and loses no tunnel.
     */
    @Test
    public void anLS2PoolKeepsEveryLeaseOnTheSecondMint() {
        TunnelPool pool = pool(2, DatabaseEntry.KEY_TYPE_LS2);
        pool.addTunnel(tunnel(pool, 1000, 1, 8 * MINUTE));
        pool.addTunnel(tunnel(pool, 1001, 2, 9 * MINUTE));

        LeaseSet first =
            pool.getInboundTunnelsAsLeaseSet(TunnelPool.EMERGENCY_LEASE_MIN_REMAINING_MS);
        assertNotNull(first);
        assertEquals(2, first.getLeaseCount());

        LeaseSet second =
            pool.getInboundTunnelsAsLeaseSet(TunnelPool.EMERGENCY_LEASE_MIN_REMAINING_MS);
        assertNotNull(second);
        assertEquals("an LS2 pool dropped a working tunnel for a date no floodfill reads",
                     2, second.getLeaseCount());
    }
}
