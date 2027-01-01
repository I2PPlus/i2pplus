package net.i2p.router.tunnel.pool;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertTrue;

import org.junit.Test;

/**
 * <p>Unit tests for {@link TunnelPool#deadLeaseRepublishLine(String, int, int)} and
 * {@link TunnelPool#deadLeaseNothingRow(String, int, int)}, the rows a pool writes
 * when it republishes because an advertised lease has no transport session to its
 * local hop.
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
        String row = TunnelPool.deadLeaseRepublishLine("Client pool ZzzOT", 1, 8);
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
        assertTrue(TunnelPool.deadLeaseRepublishLine("Client pool ZzzOT", 1, 1),
                   TunnelPool.deadLeaseRepublishLine("Client pool ZzzOT", 1, 1).contains("Dead leases: 1 of 1"));
        assertTrue(TunnelPool.deadLeaseRepublishLine("Client pool ZzzOT", 8, 8),
                   TunnelPool.deadLeaseRepublishLine("Client pool ZzzOT", 8, 8).contains("Dead leases: 8 of 8"));
        assertTrue(TunnelPool.deadLeaseRepublishLine("Client pool ZzzOT", 1, 8),
                   TunnelPool.deadLeaseRepublishLine("Client pool ZzzOT", 1, 8).contains("Dead leases: 1 of 8"));
    }

    /** <p>The subject still names what the pool is doing, for grepping. */
    @Test
    public void subjectStillNamesTheRepublish() {
        String row = TunnelPool.deadLeaseRepublishLine("Client pool ZzzOT", 2, 4);
        assertTrue(row, row.startsWith("Client pool ZzzOT ->" +
                                       " Republishing the LeaseSet, a lease has no session"));
    }

    /**
     * <p>The row for a pool with nothing to publish says so in words. Hand-joined it
     * ran 106 columns on a live router - the pool label, the finding and the two
     * counts in one run, with the count that says how bad it is past the page.
     */
    @Test
    public void nothingToPublishSaysSoInWords() {
        String row = TunnelPool.deadLeaseNothingRow("Outbound exploratory pool", 4, 4);
        assertTrue(row, row.startsWith("Outbound exploratory pool ->" +
                                       " Republishing the LeaseSet to keep it flooded"));
        assertTrue(row, row.contains("No advertised lease has a session"));
        assertTrue(row, row.contains("Dead leases: 4 of 4"));
        assertEquals(row, 2, row.split("\n").length);
    }

    /** <p>Every emitted line stays inside the house limit. */
    @Test
    public void everyEmittedLineFitsTheLimit() {
        String[] rows = {
            TunnelPool.deadLeaseRepublishLine("Client pool I2PSnark - Pool 5", 1, 8),
            TunnelPool.deadLeaseRepublishLine("Outbound exploratory pool", 9, 9),
            TunnelPool.deadLeaseRepublishLine("Inbound exploratory pool", 4, 64),
            TunnelPool.deadLeaseNothingRow("Client pool I2PSnark - Pool 5", 9, 9),
            TunnelPool.deadLeaseNothingRow("Outbound exploratory pool", 4, 64),
        };
        for (String row : rows) {
            for (String emitted : row.split("\n")) {
                assertTrue("over 100 (" + emitted.length() + "): " + emitted,
                           emitted.length() <= 100);
            }
        }
    }
}
