package net.i2p.router.tunnel.pool;

import static org.junit.Assert.assertTrue;

import org.junit.Test;

/**
 * <p>Unit tests for {@link TunnelPool#deadLeaseRepublishLine(int, int)}, the row a
 * pool writes when it republishes because an advertised lease has no transport
 * session to its local hop.
 * <p>The row used to carry the dead count alone - {@code Leases: 1} - which cannot
 * be read as either of the two states it fires on. One dead lease among eight
 * advertised is corrected by the republish, which withholds it; one dead lease among
 * one is a pool with nothing to publish, and the republish only refreshes lifetimes
 * to keep the destination findable. Measured on a live router on 2026-12-22, 18 of
 * these rows fired in 14 minutes across the pools hosting our own destinations, and
 * none of them said which state the pool was in.
 *
 * @since 0.9.72+
 */
public class TunnelPoolDeadLeaseRowTest {

    /**
     * <p>Tests how the row reports the dead leases against the set they were taken
     * from.
     */
    public TunnelPoolDeadLeaseRowTest() {}

    /** <p>The dead count carries the advertised total it is a part of. */
    @Test
    public void deadCountCarriesItsDenominator() {
        String row = TunnelPool.deadLeaseRepublishLine(1, 8);
        assertTrue(row, row.contains("Dead leases: 1 of 8"));
        // the old form named no object and no total
        assertTrue(row, !row.contains(" * Leases: 1"));
    }

    /**
     * <p>The state the republish cannot fix - every advertised lease dead - reads
     * differently from a single bad lease in a healthy set.
     */
    @Test
    public void whollyDeadSetIsDistinguishable() {
        assertTrue(TunnelPool.deadLeaseRepublishLine(1, 1),
                   TunnelPool.deadLeaseRepublishLine(1, 1).contains("Dead leases: 1 of 1"));
        assertTrue(TunnelPool.deadLeaseRepublishLine(8, 8),
                   TunnelPool.deadLeaseRepublishLine(8, 8).contains("Dead leases: 8 of 8"));
        assertTrue(TunnelPool.deadLeaseRepublishLine(1, 8),
                   TunnelPool.deadLeaseRepublishLine(1, 8).contains("Dead leases: 1 of 8"));
    }

    /** <p>The subject still names what the pool is doing, for grepping. */
    @Test
    public void subjectStillNamesTheRepublish() {
        String row = TunnelPool.deadLeaseRepublishLine(2, 4);
        assertTrue(row, row.startsWith("Republishing the LeaseSet, a lease has no session"));
    }

    /** <p>Every emitted line stays inside the house limit. */
    @Test
    public void everyEmittedLineFitsTheLimit() {
        String[] rows = {
            TunnelPool.deadLeaseRepublishLine(1, 8),
            TunnelPool.deadLeaseRepublishLine(9, 9),
            TunnelPool.deadLeaseRepublishLine(4, 64),
        };
        for (String row : rows) {
            for (String emitted : row.split("\n")) {
                assertTrue("over 100 (" + emitted.length() + "): " + emitted,
                           emitted.length() <= 100);
            }
        }
    }
}
