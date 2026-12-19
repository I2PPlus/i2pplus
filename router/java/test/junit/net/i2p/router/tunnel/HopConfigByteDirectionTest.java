package net.i2p.router.tunnel;

import static org.junit.Assert.assertArrayEquals;
import static org.junit.Assert.assertEquals;

import org.junit.Test;

/**
 * <p>The two directions of bytes across one transit hop.
 * <p>
 * Pins {@link HopConfig#incrementProcessedBytes(int, boolean)} and the sampling
 * window the transit stats read. A transit hop both takes messages off a tunnel and
 * puts them on one, and the router has only ever counted the messages, then priced
 * them at 1024 bytes each. Counting the sizes is what makes the transit rate a
 * measurement, and keeping the two directions apart is what stops a hop that only
 * receives from looking like it also sent.
 *
 * @since 0.9.72+
 */
public class HopConfigByteDirectionTest {

    /**
     * <p>Runs the cases; each one builds its own hop.
     */
    public HopConfigByteDirectionTest() {
    }

    /**
     * <p>A byte recorded as inbound never appears in the outbound total, and the
     * other way round. The two counters are what the transit page's two rows read.
     */
    @Test
    public void theDirectionsStayApart() {
        HopConfig hop = new HopConfig();
        hop.incrementProcessedBytes(100, true);
        hop.incrementProcessedBytes(40, false);
        assertEquals(100, hop.getProcessedBytesIn());
        assertEquals(40, hop.getProcessedBytesOut());
    }

    /**
     * <p>A zero or negative size is ignored rather than stored, so a caller that has
     * no size to report cannot make the total negative and cannot buy itself a free
     * window sample.
     */
    @Test
    public void nonPositiveSizesAreIgnored() {
        HopConfig hop = new HopConfig();
        hop.incrementProcessedBytes(0, true);
        hop.incrementProcessedBytes(-50, false);
        assertEquals(0, hop.getProcessedBytesIn());
        assertEquals(0, hop.getProcessedBytesOut());
    }

    /**
     * <p>The window read returns what accrued since the previous read and then starts
     * a new window, so the coalesce job never double-counts a hop's bytes across two
     * samples.
     */
    @Test
    public void theWindowReadResets() {
        HopConfig hop = new HopConfig();
        hop.incrementProcessedBytes(70, true);
        hop.incrementProcessedBytes(30, false);
        assertArrayEquals("first window carries both directions",
                          new long[] {70, 30}, hop.getAndResetRecentBytesCount());
        assertArrayEquals("a second read with no traffic is empty",
                          new long[] {0, 0}, hop.getAndResetRecentBytesCount());
        hop.incrementProcessedBytes(5, false);
        assertArrayEquals("only the new bytes are in the next window",
                          new long[] {0, 5}, hop.getAndResetRecentBytesCount());
        assertEquals("the lifetime totals are unaffected by the window read",
                     70, hop.getProcessedBytesIn());
        assertEquals(35, hop.getProcessedBytesOut());
    }

    /**
     * <p>A hop that has never carried anything reads as zero in both directions, so
     * the stats report an idle tunnel rather than an absent one.
     */
    @Test
    public void aFreshHopReadsZero() {
        HopConfig hop = new HopConfig();
        assertEquals(0, hop.getProcessedBytesIn());
        assertEquals(0, hop.getProcessedBytesOut());
        assertArrayEquals(new long[] {0, 0}, hop.getAndResetRecentBytesCount());
    }
}
