package net.i2p.router.tunnel.pool;

import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import org.junit.Test;

/**
 * <p>Unit tests for {@link TunnelPool#holdsLeaseForUnreachableGateway(boolean, boolean)},
 * the decision about whether a candidate lease can carry a visitor's bytes.
 * <p>An advertised lease is an instruction to the rest of the network: send bytes to
 * this gateway and tunnel id. The pool used to ask only its own recorded session-loss
 * stamp that question, and that stamp exists only once a health walk has seen the
 * session go - so a hop whose session died between walks, or a tunnel that has never
 * been walked, was published as if it worked and the pool found out afterwards.
 * <p>Measured on a live router on 2026-12-22 over 35 minutes: 51 published leases named
 * a gateway this router held no transport session to, and 10 rows in 14 minutes dropped
 * an already-advertised tunnel for exactly that missing session.
 *
 * @since 0.9.72+
 */
public class TunnelPoolLeaseGatewayTest {

    /**
     * <p>Test case carrying the decision cases; every case calls a static, so no pool,
     * tunnel or transport session is needed.
     */
    public TunnelPoolLeaseGatewayTest() {
    }

    /**
     * <p>A gateway we hold no session to cannot carry anything, stamped loss or not.
     * This is the case the recorded stamp alone missed: a tunnel with no stamp because
     * no health walk has looked at it yet is still unusable.
     */
    @Test
    public void aLeaseWhoseGatewayIsUnreachableIsHeldAside() {
        assertTrue(TunnelPool.holdsLeaseForUnreachableGateway(false, false));
        assertTrue(TunnelPool.holdsLeaseForUnreachableGateway(true, false));
    }

    /**
     * <p>A tunnel with nothing against it is advertised: no recorded loss and a live
     * session to its gateway.
     */
    @Test
    public void aLeaseOverALiveGatewayIsAdvertised() {
        assertFalse(TunnelPool.holdsLeaseForUnreachableGateway(false, true));
    }

    /**
     * <p>A stamped loss stays held even when the transport now reports a session. The
     * stamp is the pool's own observation and the two facts are read at different
     * moments; a lease is not worth re-offering on a race between them, because the
     * set is only ever thinned when a reachable lease exists anyway.
     */
    @Test
    public void aStampedLossIsHeldEvenIfTheTransportHasCaughtUp() {
        assertTrue(TunnelPool.holdsLeaseForUnreachableGateway(true, true));
    }

    /**
     * <p>Holding is not dropping. With no reachable lease in the set, nothing is
     * withheld: a destination that may be reachable beats one that certainly is not,
     * which is why the caller gates the hold on the set already having one.
     */
    @Test
    public void nothingIsWithheldWhenNoLeaseIsReachable() {
        assertFalse(TunnelPool.withholdDeadLease(0));
        assertTrue(TunnelPool.withholdDeadLease(1));
    }
}
